package protocol

// Payload encoding (v1): big-endian, every integer field is a u32; string and
// bytes are a u32 length followed by the raw bytes (strings are UTF-8); a
// map<string,string> is a u32 count followed by key/value strings, with keys
// strictly ascending by their UTF-8 bytes. Fields appear in struct order and no
// bytes may follow the last one.

import (
	"encoding/binary"
	"errors"
	"fmt"
	"slices"
	"sort"
	"unicode/utf8"
)

// Codes carried by SessionError, OpenErr and StreamErr, shared with the Java
// gateway codec.
const (
	CodeUnsupportedVersion uint32 = 1
	CodeProtocol           uint32 = 2
	CodeUnsupported        uint32 = 3
)

var (
	ErrTruncatedMessage = errors.New("protocol: truncated message")
	ErrTrailingData     = errors.New("protocol: trailing data after message")
	ErrFieldTooLarge    = errors.New("protocol: field exceeds 64 KiB")
	ErrTooManyEntries   = errors.New("protocol: map exceeds 1024 entries")
	ErrUnsortedMap      = errors.New("protocol: map keys not strictly ascending")
	ErrInvalidUTF8      = errors.New("protocol: string is not valid UTF-8")
)

// Message is a typed frame payload. DATA, STDERR and the CLOSE frames carry
// raw or empty payloads and have no Message.
type Message interface {
	Type() FrameType
	encode(*encoder)
	decode(*decoder)
}

// Marshal encodes a message as a frame payload.
func Marshal(m Message) ([]byte, error) {
	e := &encoder{}
	m.encode(e)
	if e.err != nil {
		return nil, fmt.Errorf("%s: %w", m.Type(), e.err)
	}
	if len(e.buf) > MaxFramePayload {
		return nil, fmt.Errorf("%s: %w: %d", m.Type(), ErrPayloadTooLarge, len(e.buf))
	}
	return e.buf, nil
}

// Unmarshal decodes a frame payload into m, whose contents are unspecified if
// an error is returned.
func Unmarshal(payload []byte, m Message) error {
	if len(payload) > MaxFramePayload {
		return fmt.Errorf("%s: %w: %d", m.Type(), ErrPayloadTooLarge, len(payload))
	}
	d := &decoder{buf: payload}
	m.decode(d)
	if d.err == nil && len(d.buf) != 0 {
		d.err = fmt.Errorf("%w: %d extra bytes", ErrTrailingData, len(d.buf))
	}
	if d.err != nil {
		return fmt.Errorf("%s: %w", m.Type(), d.err)
	}
	return nil
}

// encoder accumulates a payload; the first error sticks.
type encoder struct {
	buf []byte
	err error
}

func (e *encoder) fail(err error) {
	if e.err == nil {
		e.err = err
	}
}

func (e *encoder) u32(v uint32) {
	e.buf = binary.BigEndian.AppendUint32(e.buf, v)
}

func (e *encoder) bytes(v []byte) {
	if len(v) > MaxString {
		e.fail(fmt.Errorf("%w: %d", ErrFieldTooLarge, len(v)))
		return
	}
	e.u32(uint32(len(v)))
	e.buf = append(e.buf, v...)
}

func (e *encoder) string(v string) {
	if !utf8.ValidString(v) {
		e.fail(ErrInvalidUTF8)
		return
	}
	e.bytes([]byte(v))
}

func (e *encoder) stringMap(v map[string]string) {
	if len(v) > MaxMapEntries {
		e.fail(fmt.Errorf("%w: %d", ErrTooManyEntries, len(v)))
		return
	}
	e.u32(uint32(len(v)))
	keys := make([]string, 0, len(v))
	for k := range v {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	for _, k := range keys {
		e.string(k)
		e.string(v[k])
	}
}

// decoder consumes a payload; after the first error every read returns zero.
type decoder struct {
	buf []byte
	err error
}

func (d *decoder) take(n int) []byte {
	if d.err != nil {
		return nil
	}
	if n > len(d.buf) {
		d.err = fmt.Errorf("%w: need %d bytes, have %d", ErrTruncatedMessage, n, len(d.buf))
		return nil
	}
	v := d.buf[:n]
	d.buf = d.buf[n:]
	return v
}

func (d *decoder) u32() uint32 {
	v := d.take(4)
	if v == nil {
		return 0
	}
	return binary.BigEndian.Uint32(v)
}

// bytes returns a view into the payload, or nil for an empty field.
func (d *decoder) bytes() []byte {
	n := d.u32()
	if d.err == nil && n > MaxString {
		d.err = fmt.Errorf("%w: %d", ErrFieldTooLarge, n)
	}
	if d.err != nil || n == 0 {
		return nil
	}
	return d.take(int(n))
}

func (d *decoder) string() string {
	v := d.bytes()
	if !utf8.Valid(v) {
		d.err = ErrInvalidUTF8
		return ""
	}
	return string(v)
}

// stringMap returns nil for an empty map.
func (d *decoder) stringMap() map[string]string {
	n := d.u32()
	if d.err == nil && n > MaxMapEntries {
		d.err = fmt.Errorf("%w: %d", ErrTooManyEntries, n)
	}
	if d.err != nil || n == 0 {
		return nil
	}
	m := make(map[string]string, n)
	var previous string
	for i := uint32(0); i < n; i++ {
		k := d.string()
		v := d.string()
		if d.err != nil {
			return nil
		}
		if i > 0 && k <= previous {
			d.err = ErrUnsortedMap
			return nil
		}
		m[k], previous = v, k
	}
	return m
}

// Hello is the gateway's first frame, on stream 0.
type Hello struct {
	Version      uint32 `json:"version"`
	GatewayBuild string `json:"gateway_build"`
}

func (*Hello) Type() FrameType { return TypeHello }

func (m *Hello) encode(e *encoder) {
	e.u32(m.Version)
	e.string(m.GatewayBuild)
}

func (m *Hello) decode(d *decoder) {
	m.Version = d.u32()
	m.GatewayBuild = d.string()
}

// HelloOk is the agent's reply to Hello.
type HelloOk struct {
	Version      uint32 `json:"version"`
	AgentVersion string `json:"agent_version"`
	OS           string `json:"os"`
	Arch         string `json:"arch"`
	Capabilities uint32 `json:"capabilities"`
}

func (*HelloOk) Type() FrameType { return TypeHelloOK }

func (m *HelloOk) encode(e *encoder) {
	e.u32(m.Version)
	e.string(m.AgentVersion)
	e.string(m.OS)
	e.string(m.Arch)
	e.u32(m.Capabilities)
}

func (m *HelloOk) decode(d *decoder) {
	m.Version = d.u32()
	m.AgentVersion = d.string()
	m.OS = d.string()
	m.Arch = d.string()
	m.Capabilities = d.u32()
}

// SessionError is the payload of an ERROR frame on stream 0.
type SessionError struct {
	Code    uint32 `json:"code"`
	Message string `json:"message"`
}

func (*SessionError) Type() FrameType { return TypeError }

func (m *SessionError) encode(e *encoder) {
	e.u32(m.Code)
	e.string(m.Message)
}

func (m *SessionError) decode(d *decoder) {
	m.Code = d.u32()
	m.Message = d.string()
}

// OpenShell asks for a PTY shell. PtyModes is the opaque pty-req mode string.
// An empty Command means the login shell.
type OpenShell struct {
	Cols     uint32            `json:"cols"`
	Rows     uint32            `json:"rows"`
	Term     string            `json:"term"`
	Env      map[string]string `json:"env"`
	Cwd      string            `json:"cwd"`
	UserHint string            `json:"user_hint"`
	PtyModes []byte            `json:"-"`
	Command  string            `json:"command"`
}

func (*OpenShell) Type() FrameType { return TypeOpenShell }

func (m *OpenShell) encode(e *encoder) {
	e.u32(m.Cols)
	e.u32(m.Rows)
	e.string(m.Term)
	e.stringMap(m.Env)
	e.string(m.Cwd)
	e.string(m.UserHint)
	e.bytes(m.PtyModes)
	e.string(m.Command)
}

func (m *OpenShell) decode(d *decoder) {
	m.Cols = d.u32()
	m.Rows = d.u32()
	m.Term = d.string()
	m.Env = d.stringMap()
	m.Cwd = d.string()
	m.UserHint = d.string()
	m.PtyModes = slices.Clone(d.bytes())
	m.Command = d.string()
}

// OpenExec asks to run a command.
type OpenExec struct {
	Command string            `json:"command"`
	Env     map[string]string `json:"env"`
	Cwd     string            `json:"cwd"`
}

func (*OpenExec) Type() FrameType { return TypeOpenExec }

func (m *OpenExec) encode(e *encoder) {
	e.string(m.Command)
	e.stringMap(m.Env)
	e.string(m.Cwd)
}

func (m *OpenExec) decode(d *decoder) {
	m.Command = d.string()
	m.Env = d.stringMap()
	m.Cwd = d.string()
}

// OpenSftp asks for an SFTP server on the stream.
type OpenSftp struct{}

func (*OpenSftp) Type() FrameType { return TypeOpenSftp }
func (*OpenSftp) encode(*encoder) {}
func (*OpenSftp) decode(*decoder) {}

// OpenTcp asks for a connection to a direct-tcpip target. The codec does not
// judge the target; whoever dials it must require a host and a port in 1..65535.
type OpenTcp struct {
	Host string `json:"host"`
	Port uint32 `json:"port"`
}

func (*OpenTcp) Type() FrameType { return TypeOpenTcp }

func (m *OpenTcp) encode(e *encoder) {
	e.string(m.Host)
	e.u32(m.Port)
}

func (m *OpenTcp) decode(d *decoder) {
	m.Host = d.string()
	m.Port = d.u32()
}

// OpenOk accepts an open request.
type OpenOk struct{}

func (*OpenOk) Type() FrameType { return TypeOpenOK }
func (*OpenOk) encode(*encoder) {}
func (*OpenOk) decode(*decoder) {}

// OpenErr refuses an open request.
type OpenErr struct {
	Code    uint32 `json:"code"`
	Message string `json:"message"`
}

func (*OpenErr) Type() FrameType { return TypeOpenErr }

func (m *OpenErr) encode(e *encoder) {
	e.u32(m.Code)
	e.string(m.Message)
}

func (m *OpenErr) decode(d *decoder) {
	m.Code = d.u32()
	m.Message = d.string()
}

// Winch changes a PTY window size.
type Winch struct {
	Cols uint32 `json:"cols"`
	Rows uint32 `json:"rows"`
}

func (*Winch) Type() FrameType { return TypeWinch }

func (m *Winch) encode(e *encoder) {
	e.u32(m.Cols)
	e.u32(m.Rows)
}

func (m *Winch) decode(d *decoder) {
	m.Cols = d.u32()
	m.Rows = d.u32()
}

// Signal delivers an SSH signal name such as "INT".
type Signal struct {
	Name string `json:"name"`
}

func (*Signal) Type() FrameType { return TypeSignal }

func (m *Signal) encode(e *encoder) { e.string(m.Name) }

func (m *Signal) decode(d *decoder) { m.Name = d.string() }

// Exit reports a shell or exec exit status.
type Exit struct {
	Status uint32 `json:"status"`
}

func (*Exit) Type() FrameType { return TypeExit }

func (m *Exit) encode(e *encoder) { e.u32(m.Status) }

func (m *Exit) decode(d *decoder) { m.Status = d.u32() }

// StreamErr aborts a stream.
type StreamErr struct {
	Code    uint32 `json:"code"`
	Message string `json:"message"`
}

func (*StreamErr) Type() FrameType { return TypeStreamErr }

func (m *StreamErr) encode(e *encoder) {
	e.u32(m.Code)
	e.string(m.Message)
}

func (m *StreamErr) decode(d *decoder) {
	m.Code = d.u32()
	m.Message = d.string()
}

// Window returns flow-control budget, the charge of DATA and STDERR frames
// (see FrameOverhead), to a stream's sender.
type Window struct {
	Budget uint32 `json:"budget"`
}

func (*Window) Type() FrameType { return TypeWindow }

func (m *Window) encode(e *encoder) { e.u32(m.Budget) }

func (m *Window) decode(d *decoder) { m.Budget = d.u32() }
