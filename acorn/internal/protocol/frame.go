// Package protocol implements the v1 acorn multiplexed frame codec.
//
// Wire layout (all integers unsigned, big-endian):
//
//	magic[4] | ver u8 | type u8 | flags u8 | reserved u8 | stream_id u32 | payload_len u32 | payload[payload_len]
//
// Stream 0 is reserved for session control. Gateway-opened streams use odd
// stream ids, agent-opened streams use even ids; ids are monotonic and never
// reused within a session.
package protocol

import (
	"bytes"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
)

const (
	Magic   = "ORC1"
	Version = 1

	HeaderLen = 16

	MaxFramePayload = 1 << 20 // 1 MiB
	MaxString       = 64 << 10
	MaxMapEntries   = 1024

	// InitialWindow is what DATA and STDERR frames may be charged, either way, on
	// a stream before the receiver returns budget with WINDOW.
	InitialWindow = 256 << 10
	// FrameOverhead is charged against the window for every DATA and STDERR
	// frame on top of its payload length, so that small frames cannot queue
	// without bound. Provisional, pending the benchmark of the limits. It must
	// equal Frame.FRAME_OVERHEAD in the gateway.
	FrameOverhead = 64
)

// FrameType identifies the kind of frame on the wire. Values are fixed for v1
// and shared with the Java gateway codec.
type FrameType uint8

const (
	TypeHello      FrameType = 1
	TypeHelloOK    FrameType = 2
	TypeError      FrameType = 3
	TypeOpenShell  FrameType = 4
	TypeOpenExec   FrameType = 5
	TypeOpenSftp   FrameType = 6
	TypeOpenTcp    FrameType = 7
	TypeOpenOK     FrameType = 8
	TypeOpenErr    FrameType = 9
	TypeData       FrameType = 10
	TypeStderr     FrameType = 11
	TypeWinch      FrameType = 12
	TypeSignal     FrameType = 13
	TypeExit       FrameType = 14
	TypeCloseWrite FrameType = 15
	TypeCloseRead  FrameType = 16
	TypeClose      FrameType = 17
	TypeStreamErr  FrameType = 18
	TypeWindow     FrameType = 19
)

func (t FrameType) Valid() bool {
	return t >= TypeHello && t <= TypeWindow
}

func (t FrameType) String() string {
	switch t {
	case TypeHello:
		return "HELLO"
	case TypeHelloOK:
		return "HELLO_OK"
	case TypeError:
		return "ERROR"
	case TypeOpenShell:
		return "OPEN_SHELL"
	case TypeOpenExec:
		return "OPEN_EXEC"
	case TypeOpenSftp:
		return "OPEN_SFTP"
	case TypeOpenTcp:
		return "OPEN_TCP"
	case TypeOpenOK:
		return "OPEN_OK"
	case TypeOpenErr:
		return "OPEN_ERR"
	case TypeData:
		return "DATA"
	case TypeStderr:
		return "STDERR"
	case TypeWinch:
		return "WINCH"
	case TypeSignal:
		return "SIGNAL"
	case TypeExit:
		return "EXIT"
	case TypeCloseWrite:
		return "CLOSE_WRITE"
	case TypeCloseRead:
		return "CLOSE_READ"
	case TypeClose:
		return "CLOSE"
	case TypeStreamErr:
		return "STREAM_ERR"
	case TypeWindow:
		return "WINDOW"
	default:
		return fmt.Sprintf("UNKNOWN(%d)", uint8(t))
	}
}

var (
	ErrBadMagic           = errors.New("protocol: bad magic")
	ErrUnsupportedVersion = errors.New("protocol: unsupported version")
	ErrUnknownType        = errors.New("protocol: unknown frame type")
	ErrNonzeroReserved    = errors.New("protocol: reserved byte must be zero")
	ErrPayloadTooLarge    = errors.New("protocol: payload exceeds 1 MiB")
	ErrTruncatedHeader    = errors.New("protocol: truncated frame header")
	ErrTruncatedPayload   = errors.New("protocol: truncated frame payload")
	ErrTrailingBytes      = errors.New("protocol: trailing bytes after frame")
)

// Header is the fixed 16-byte prefix of a frame. PayloadLen is derived from
// the payload by EncodeFrame/WriteFrame and set from the wire by ReadFrame.
type Header struct {
	Magic      string
	Version    uint8
	Type       FrameType
	Flags      uint8
	Reserved   uint8
	StreamID   uint32
	PayloadLen uint32
}

type Frame struct {
	Header  Header
	Payload []byte
}

// NewFrame builds a v1 frame with the standard magic, version and payload length.
func NewFrame(t FrameType, streamID uint32, payload []byte) Frame {
	return Frame{
		Header: Header{
			Magic:      Magic,
			Version:    Version,
			Type:       t,
			StreamID:   streamID,
			PayloadLen: uint32(len(payload)),
		},
		Payload: payload,
	}
}

func validateHeader(h Header, payloadLen int) error {
	if h.Magic != Magic {
		return fmt.Errorf("%w: %q", ErrBadMagic, h.Magic)
	}
	if h.Version != Version {
		return fmt.Errorf("%w: %d", ErrUnsupportedVersion, h.Version)
	}
	if !h.Type.Valid() {
		return fmt.Errorf("%w: %d", ErrUnknownType, uint8(h.Type))
	}
	if h.Reserved != 0 {
		return fmt.Errorf("%w: %d", ErrNonzeroReserved, h.Reserved)
	}
	if payloadLen > MaxFramePayload {
		return fmt.Errorf("%w: %d", ErrPayloadTooLarge, payloadLen)
	}
	return nil
}

// EncodeFrame validates and serializes a single frame.
func EncodeFrame(f Frame) ([]byte, error) {
	if err := validateHeader(f.Header, len(f.Payload)); err != nil {
		return nil, err
	}
	wire := make([]byte, HeaderLen+len(f.Payload))
	copy(wire[:4], Magic)
	wire[4] = Version
	wire[5] = uint8(f.Header.Type)
	wire[6] = f.Header.Flags
	wire[7] = f.Header.Reserved
	binary.BigEndian.PutUint32(wire[8:12], f.Header.StreamID)
	binary.BigEndian.PutUint32(wire[12:16], uint32(len(f.Payload)))
	copy(wire[HeaderLen:], f.Payload)
	return wire, nil
}

// WriteFrame validates and writes one frame to w. Callers serialize writes
// per connection to prevent interleaving.
func WriteFrame(w io.Writer, f Frame) error {
	wire, err := EncodeFrame(f)
	if err != nil {
		return err
	}
	n, err := w.Write(wire)
	if err != nil {
		return err
	}
	if n != len(wire) {
		return io.ErrShortWrite
	}
	return nil
}

// ReadFrame reads exactly one frame from r, leaving any subsequent stream bytes
// unread for the next call.
func ReadFrame(r io.Reader) (Frame, error) {
	var raw [HeaderLen]byte
	if _, err := io.ReadFull(r, raw[:]); err != nil {
		if errors.Is(err, io.EOF) {
			return Frame{}, io.EOF
		}
		if errors.Is(err, io.ErrUnexpectedEOF) {
			return Frame{}, ErrTruncatedHeader
		}
		return Frame{}, err
	}

	h := Header{
		Magic:      string(raw[:4]),
		Version:    raw[4],
		Type:       FrameType(raw[5]),
		Flags:      raw[6],
		Reserved:   raw[7],
		StreamID:   binary.BigEndian.Uint32(raw[8:12]),
		PayloadLen: binary.BigEndian.Uint32(raw[12:16]),
	}
	if h.PayloadLen > MaxFramePayload {
		return Frame{}, fmt.Errorf("%w: %d", ErrPayloadTooLarge, h.PayloadLen)
	}
	if err := validateHeader(h, int(h.PayloadLen)); err != nil {
		return Frame{}, err
	}

	payload := make([]byte, h.PayloadLen)
	if _, err := io.ReadFull(r, payload); err != nil {
		if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
			return Frame{}, ErrTruncatedPayload
		}
		return Frame{}, err
	}
	return Frame{Header: h, Payload: payload}, nil
}

// DecodeFrame reads a single frame from a complete byte slice and rejects any
// trailing bytes after it.
func DecodeFrame(wire []byte) (Frame, error) {
	r := bytes.NewReader(wire)
	f, err := ReadFrame(r)
	if err != nil {
		return Frame{}, err
	}
	if r.Len() != 0 {
		return Frame{}, fmt.Errorf("%w: %d extra bytes", ErrTrailingBytes, r.Len())
	}
	return f, nil
}
