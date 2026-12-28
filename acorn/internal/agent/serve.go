// Package agent runs the acorn side of a gateway session over a byte stream.
package agent

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"sync"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

var (
	// ErrProtocolViolation reports a well-formed frame the gateway may not send.
	ErrProtocolViolation = errors.New("agent: protocol violation")
	// ErrPeer reports that the gateway ended the session with ERROR.
	ErrPeer = errors.New("agent: gateway reported an error")
)

// Info is what the agent says about itself in HELLO_OK.
type Info struct {
	AgentVersion string
	OS           string
	Arch         string
	Capabilities uint32
}

// Serve answers the gateway's HELLO and then dispatches frames from r until it
// reaches end of input, which is a clean exit, or ctx is cancelled. Anything
// that ends the session abnormally is returned; bad or unreadable input is also
// reported to the gateway in a best-effort ERROR frame. Only frames are written
// to w.
//
// A read of r that is in progress when Serve returns is not interrupted.
func Serve(ctx context.Context, r io.Reader, w io.Writer, info Info) error {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	s := &session{in: readFrames(ctx, r), out: &frameWriter{w: w}}

	err := s.handshake(ctx, info)
	for err == nil {
		var f protocol.Frame
		if f, err = s.next(ctx); err == nil {
			err = s.dispatch(f)
		}
	}
	if errors.Is(err, io.EOF) {
		return nil
	}
	return err
}

type session struct {
	in  <-chan readResult
	out *frameWriter
	// lastStreamID is the highest id the gateway has opened.
	lastStreamID uint32
}

type readResult struct {
	frame protocol.Frame
	err   error
}

// readFrames reads on its own goroutine so that cancellation is not held up by
// a blocked read. The channel is unbuffered: nothing is read ahead of the
// dispatcher beyond the one frame in hand.
func readFrames(ctx context.Context, r io.Reader) <-chan readResult {
	ch := make(chan readResult)
	go func() {
		for {
			f, err := protocol.ReadFrame(r)
			select {
			case ch <- readResult{f, err}:
			case <-ctx.Done():
				return
			}
			if err != nil {
				return
			}
		}
	}()
	return ch
}

func (s *session) next(ctx context.Context) (protocol.Frame, error) {
	select {
	case <-ctx.Done():
		return protocol.Frame{}, ctx.Err()
	case res := <-s.in:
		switch {
		case res.err == nil, errors.Is(res.err, io.EOF):
			return res.frame, res.err
		case errors.Is(res.err, protocol.ErrUnsupportedVersion):
			return res.frame, s.abort(protocol.CodeUnsupportedVersion, res.err)
		default:
			return res.frame, s.abort(protocol.CodeProtocol, res.err)
		}
	}
}

// abort tells the gateway why the session is ending and returns the cause.
func (s *session) abort(code uint32, cause error) error {
	sendErr := s.out.send(0, &protocol.SessionError{Code: code, Message: cause.Error()})
	return errors.Join(cause, sendErr)
}

func (s *session) violation(f protocol.Frame) error {
	return s.abort(protocol.CodeProtocol,
		fmt.Errorf("%w: unexpected %s on stream %d", ErrProtocolViolation, f.Header.Type, f.Header.StreamID))
}

func (s *session) handshake(ctx context.Context, info Info) error {
	f, err := s.next(ctx)
	if err != nil {
		return err
	}
	if f.Header.Type != protocol.TypeHello || f.Header.StreamID != 0 {
		return s.violation(f)
	}
	// The version is checked before the rest of the payload, whose layout
	// another version is free to change.
	if len(f.Payload) >= 4 {
		if v := binary.BigEndian.Uint32(f.Payload); v != protocol.Version {
			return s.abort(protocol.CodeUnsupportedVersion,
				fmt.Errorf("%w: HELLO version %d, agent speaks %d", protocol.ErrUnsupportedVersion, v, protocol.Version))
		}
	}
	var hello protocol.Hello
	if err := protocol.Unmarshal(f.Payload, &hello); err != nil {
		return s.abort(protocol.CodeProtocol, err)
	}
	return s.out.send(0, &protocol.HelloOk{
		Version:      protocol.Version,
		AgentVersion: info.AgentVersion,
		OS:           info.OS,
		Arch:         info.Arch,
		Capabilities: info.Capabilities,
	})
}

func (s *session) dispatch(f protocol.Frame) error {
	id := f.Header.StreamID
	switch f.Header.Type {
	case protocol.TypeOpenShell:
		return s.open(f, &protocol.OpenShell{})
	case protocol.TypeOpenExec:
		return s.open(f, &protocol.OpenExec{})
	case protocol.TypeOpenSftp:
		return s.open(f, &protocol.OpenSftp{})
	case protocol.TypeOpenTcp:
		return s.open(f, &protocol.OpenTcp{})
	case protocol.TypeData:
		return s.streamFrame(f, nil)
	case protocol.TypeWindow:
		return s.streamFrame(f, &protocol.Window{})
	case protocol.TypeWinch:
		return s.streamFrame(f, &protocol.Winch{})
	case protocol.TypeSignal:
		return s.streamFrame(f, &protocol.Signal{})
	case protocol.TypeStreamErr:
		return s.streamFrame(f, &protocol.StreamErr{})
	case protocol.TypeCloseWrite, protocol.TypeCloseRead, protocol.TypeClose:
		if len(f.Payload) != 0 {
			return s.abort(protocol.CodeProtocol,
				fmt.Errorf("%s: %w: %d extra bytes", f.Header.Type, protocol.ErrTrailingData, len(f.Payload)))
		}
		return s.streamFrame(f, nil)
	case protocol.TypeError:
		if id != 0 {
			return s.violation(f)
		}
		var e protocol.SessionError
		if err := protocol.Unmarshal(f.Payload, &e); err != nil {
			return s.abort(protocol.CodeProtocol, err)
		}
		return fmt.Errorf("%w: code %d: %s", ErrPeer, e.Code, e.Message)
	default:
		return s.violation(f)
	}
}

// streamFrame checks a frame for an existing stream; message is nil when the
// payload needs no decoding. Ids only grow, so every odd id up to the highest
// opened one counts as opened.
func (s *session) streamFrame(f protocol.Frame, message protocol.Message) error {
	if id := f.Header.StreamID; id%2 == 0 || id > s.lastStreamID {
		return s.violation(f)
	}
	if message != nil {
		if err := protocol.Unmarshal(f.Payload, message); err != nil {
			return s.abort(protocol.CodeProtocol, err)
		}
	}
	// No stream is ever live yet, and the gateway may have sent this before it
	// saw OPEN_ERR.
	return nil
}

// open validates an open request. No stream type is implemented yet, so every
// valid request is refused.
func (s *session) open(f protocol.Frame, request protocol.Message) error {
	id := f.Header.StreamID
	if id%2 == 0 || id <= s.lastStreamID {
		return s.violation(f)
	}
	s.lastStreamID = id

	reply := &protocol.OpenErr{Code: protocol.CodeUnsupported, Message: request.Type().String() + " is not implemented"}
	if err := protocol.Unmarshal(f.Payload, request); err != nil {
		reply = &protocol.OpenErr{Code: protocol.CodeProtocol, Message: err.Error()}
	}
	return s.out.send(id, reply)
}

// frameWriter is the session's single writer: all frames go through it so that
// concurrent streams cannot interleave.
type frameWriter struct {
	mu sync.Mutex
	w  io.Writer
}

func (w *frameWriter) send(streamID uint32, m protocol.Message) error {
	payload, err := protocol.Marshal(m)
	if err != nil {
		return err
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	return protocol.WriteFrame(w.w, protocol.NewFrame(m.Type(), streamID, payload))
}
