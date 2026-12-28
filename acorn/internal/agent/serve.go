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
	s := &session{
		in:      readFrames(ctx, r),
		out:     &frameWriter{w: w},
		streams: make(map[uint32]*streamEntry),
		ctx:     ctx,
	}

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
	in           <-chan readResult
	out          *frameWriter
	lastStreamID uint32
	streams      map[uint32]*streamEntry
	streamsMu    sync.Mutex
	ctx          context.Context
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
		var req protocol.OpenShell
		if err := protocol.Unmarshal(f.Payload, &req); err != nil {
			return s.openErr(id, protocol.CodeProtocol, err.Error())
		}
		return s.handleOpen(f, id, &req)
	case protocol.TypeOpenExec:
		var req protocol.OpenExec
		if err := protocol.Unmarshal(f.Payload, &req); err != nil {
			return s.openErr(id, protocol.CodeProtocol, err.Error())
		}
		return s.handleOpen(f, id, &req)
	case protocol.TypeOpenSftp:
		var req protocol.OpenSftp
		if err := protocol.Unmarshal(f.Payload, &req); err != nil {
			return s.openErr(id, protocol.CodeProtocol, err.Error())
		}
		return s.handleOpen(f, id, &req)
	case protocol.TypeOpenTcp:
		var req protocol.OpenTcp
		if err := protocol.Unmarshal(f.Payload, &req); err != nil {
			return s.openErr(id, protocol.CodeProtocol, err.Error())
		}
		return s.handleOpen(f, id, &req)
	case protocol.TypeData:
		return s.dispatchStream(f, nil)
	case protocol.TypeWindow:
		return s.dispatchStream(f, nil)
	case protocol.TypeWinch:
		return s.dispatchStream(f, nil)
	case protocol.TypeSignal:
		return s.dispatchStream(f, nil)
	case protocol.TypeStreamErr:
		return s.dispatchStream(f, nil)
	case protocol.TypeCloseWrite, protocol.TypeCloseRead, protocol.TypeClose:
		if len(f.Payload) != 0 {
			return s.abort(protocol.CodeProtocol,
				fmt.Errorf("%s: %w: %d extra bytes", f.Header.Type, protocol.ErrTrailingData, len(f.Payload)))
		}
		return s.dispatchStream(f, nil)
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

// handleOpen registers a new stream handler for the given stream ID and
// sends OPEN_OK or OPEN_ERR back to the gateway.
func (s *session) handleOpen(f protocol.Frame, id uint32, request protocol.Message) error {
	if id%2 == 0 || id <= s.lastStreamID {
		return s.violation(f)
	}
	s.lastStreamID = id

	var st stream
	switch r := request.(type) {
	case *protocol.OpenShell:
		if err := validatePtyOpen(r); err != nil {
			return s.openErr(id, protocol.CodeProtocol, err.Error())
		}
		st = newShellStream(id, r, s.out.writeFrame)
	case *protocol.OpenExec:
		if err := validateExecOpen(r); err != nil {
			return s.openErr(id, protocol.CodeProtocol, err.Error())
		}
		st = newExecStream(id, r.Command, s.out.writeFrame)
	case *protocol.OpenSftp:
		st = newSftpStream(id, s.out.writeFrame)
	case *protocol.OpenTcp:
		tcp, err := newTcpStream(id, r, s.out.writeFrame)
		if err != nil {
			return s.openErr(id, protocol.CodeUnsupported, err.Error())
		}
		st = tcp
	default:
		return s.openErr(id, protocol.CodeUnsupported, "stream type not implemented")
	}

	e := &streamEntry{
		s:    st,
		f:    newFlow(),
		done: make(chan struct{}),
	}
	s.streamsMu.Lock()
	s.streams[id] = e
	s.streamsMu.Unlock()

	// Send initial window and open ok
	_ = s.out.send(id, &protocol.Window{Budget: protocol.InitialWindow})
	if err := s.out.send(id, &protocol.OpenOk{}); err != nil {
		s.unregister(id)
		return err
	}

	go func() {
		st.start()
		close(e.done)
	}()

	return nil
}

func (s *session) openErr(id uint32, code uint32, msg string) error {
	return s.out.send(id, &protocol.OpenErr{Code: code, Message: msg})
}

// dispatchStream dispatches a non-open frame to the stream identified by id.
func (s *session) dispatchStream(f protocol.Frame, _ protocol.Message) error {
	id := f.Header.StreamID
	if id%2 == 0 || id > s.lastStreamID {
		return s.violation(f)
	}

	s.streamsMu.Lock()
	e, ok := s.streams[id]
	s.streamsMu.Unlock()
	if !ok {
		return s.violation(f)
	}

	switch f.Header.Type {
	case protocol.TypeData:
		return s.dispatchData(f, e)
	case protocol.TypeWindow:
		return s.dispatchWindow(f, e)
	case protocol.TypeWinch:
		if err := e.s.Control(f); err != nil {
			return s.abort(protocol.CodeProtocol, err)
		}
		return nil
	case protocol.TypeSignal:
		if err := e.s.Control(f); err != nil {
			return s.abort(protocol.CodeProtocol, err)
		}
		return nil
	case protocol.TypeStreamErr:
		// Stream error from the gateway — stop the stream.
		var se protocol.StreamErr
		if err := protocol.Unmarshal(f.Payload, &se); err != nil {
			return s.abort(protocol.CodeProtocol, err)
		}
		e.s.Abort()
		return nil
	case protocol.TypeCloseWrite:
		return e.s.CloseWrite()
	case protocol.TypeCloseRead:
		return nil // ignore
	case protocol.TypeClose:
		e.s.Abort()
		s.closeStream(id)
		return nil
	}
	return s.violation(f)
}

// dispatchData handles inbound DATA frames: track the inbound window,
// deliver the payload, and send a WINDOW back.
func (s *session) dispatchData(f protocol.Frame, e *streamEntry) error {
	if err := e.f.Received(len(f.Payload)); err != nil {
		s.streamErr(f.Header.StreamID, protocol.CodeUnsupported, "inbound flow: %v", err)
		return err
	}
	if err := e.s.Data(f.Payload); err != nil {
		return err
	}
	e.f.Consumed(len(f.Payload))
	_ = s.out.send(f.Header.StreamID, &protocol.Window{Budget: uint32(len(f.Payload))})
	return nil
}

// dispatchWindow handles inbound WINDOW frames: grant outbound budget to the stream.
func (s *session) dispatchWindow(f protocol.Frame, e *streamEntry) error {
	if err := e.s.Control(f); err != nil {
		return s.abort(protocol.CodeProtocol, err)
	}
	return nil
}

// register adds a stream to the session's table.
func (s *session) register(sid uint32, e *streamEntry) {
	s.streamsMu.Lock()
	s.streams[sid] = e
	s.streamsMu.Unlock()
}

// unregister removes a stream from the session's table and waits for it to finish.
func (s *session) unregister(sid uint32) {
	s.streamsMu.Lock()
	e, ok := s.streams[sid]
	if ok {
		delete(s.streams, sid)
	}
	s.streamsMu.Unlock()
	if ok {
		<-e.done
	}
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

func (w *frameWriter) writeFrame(f protocol.Frame) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	return protocol.WriteFrame(w.w, f)
}
