// Package agent runs the acorn side of a gateway session over a byte stream.
package agent

import (
	"cmp"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"slices"
	"sync"
	"sync/atomic"
	"time"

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
// Every stream is torn down before Serve returns, and nothing is written to w
// afterwards. A read of r that is in progress then is not interrupted.
func Serve(ctx context.Context, r io.Reader, w io.Writer, info Info) error {
	ctx, cancel := context.WithCancelCause(ctx)
	out := &frameWriter{w: w, failed: cancel}
	s := &session{
		in:      readFrames(ctx, r),
		out:     out,
		streams: make(map[uint32]*stream),
		ctx:     ctx,
		cancel:  cancel,
	}

	err := s.handshake(ctx, info)
	for err == nil {
		var f protocol.Frame
		if f, err = s.next(ctx); err == nil {
			err = s.dispatch(f)
		}
	}
	s.shutdown()
	if errors.Is(err, io.EOF) {
		return nil
	}
	return err
}

// teardownTimeout bounds the wait for streams at session end. Only a system
// call that cannot be interrupted, or a transport that stopped taking writes,
// gets near it.
const teardownTimeout = 5 * time.Second

// shutdown tears every stream down and waits for their goroutines.
func (s *session) shutdown() {
	s.cancel(nil)
	done := make(chan struct{})
	go func() {
		s.running.Wait()
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(teardownTimeout):
	}
	s.out.seal()
}

type session struct {
	in           <-chan readResult
	out          *frameWriter
	lastStreamID uint32
	// skipped are the odd ids below lastStreamID that were never opened.
	skipped []idRange
	mu      sync.Mutex
	streams map[uint32]*stream
	running sync.WaitGroup
	ctx     context.Context
	cancel  context.CancelCauseFunc
}

type idRange struct{ from, to uint32 }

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
		return protocol.Frame{}, context.Cause(ctx)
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
	// ERROR is the last frame: streams stop sending first.
	s.cancel(nil)
	s.out.seal()
	sendErr := s.out.sendLast(0, &protocol.SessionError{Code: code, Message: cause.Error()})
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
	case protocol.TypeData, protocol.TypeWindow, protocol.TypeWinch, protocol.TypeSignal,
		protocol.TypeStreamErr, protocol.TypeExit:
		return s.dispatchStream(f)
	case protocol.TypeCloseWrite, protocol.TypeCloseRead, protocol.TypeClose:
		if len(f.Payload) != 0 {
			return s.abort(protocol.CodeProtocol,
				fmt.Errorf("%s: %w: %d extra bytes", f.Header.Type, protocol.ErrTrailingData, len(f.Payload)))
		}
		return s.dispatchStream(f)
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

// handleOpen starts what the request asks for, so that it is ready for the
// frames that follow, and hands it to a goroutine of its own.
func (s *session) handleOpen(f protocol.Frame, id uint32, request protocol.Message) error {
	if id%2 == 0 || id <= s.lastStreamID {
		return s.violation(f)
	}
	if next := s.lastStreamID + 1 + s.lastStreamID%2; id > next {
		s.skipped = append(s.skipped, idRange{next, id - 2})
	}
	s.lastStreamID = id

	ctx, cancel := context.WithCancelCause(s.ctx)
	st := &stream{id: id, session: s, ctx: ctx, cancel: cancel, flow: newFlow(), in: newInbox()}

	var err error
	code := protocol.CodeUnsupported
	answered := true // OPEN_OK is sent here rather than by the stream
	switch r := request.(type) {
	case *protocol.OpenShell:
		if err = validatePtyOpen(r); err != nil {
			code = protocol.CodeProtocol
			break
		}
		st.backend, err = startShell(r)
	case *protocol.OpenExec:
		if err = validateExecOpen(r); err != nil {
			code = protocol.CodeProtocol
			break
		}
		st.backend, err = startExec(r)
	case *protocol.OpenSftp:
		st.backend = newSftpServer(ctx)
	case *protocol.OpenTcp:
		st.backend, err = newTcpForward(ctx, r)
		answered = false
	default:
		err = errors.New("stream type not implemented")
	}
	if err != nil {
		cancel(nil)
		return s.openErr(id, code, err.Error())
	}

	s.mu.Lock()
	s.streams[id] = st
	s.mu.Unlock()

	var sendErr error
	if answered {
		sendErr = s.out.send(id, &protocol.OpenOk{})
	}
	s.running.Add(1)
	go func() {
		defer s.running.Done()
		st.run()
	}()
	return sendErr
}

func (s *session) openErr(id uint32, code uint32, msg string) error {
	return s.out.send(id, &protocol.OpenErr{Code: code, Message: msg})
}

func (s *session) lookup(id uint32) *stream {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.streams[id]
}

func (s *session) remove(id uint32) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.streams, id)
}

// opened reports whether the gateway has sent an open for this id.
func (s *session) opened(id uint32) bool {
	if id%2 == 0 || id > s.lastStreamID {
		return false
	}
	i, _ := slices.BinarySearchFunc(s.skipped, id, func(r idRange, id uint32) int { return cmp.Compare(r.to, id) })
	return i == len(s.skipped) || id < s.skipped[i].from
}

// dispatchStream passes a non-open frame to its stream. It never blocks on the
// stream. Frames for a stream that has closed or failed are ignored; a
// malformed one still ends the session.
func (s *session) dispatchStream(f protocol.Frame) error {
	id := f.Header.StreamID
	if !s.opened(id) {
		return s.violation(f)
	}

	var (
		window protocol.Window
		winch  protocol.Winch
		sig    protocol.Signal
		reset  protocol.StreamErr
		exit   protocol.Exit
		m      protocol.Message
	)
	switch f.Header.Type {
	case protocol.TypeWindow:
		m = &window
	case protocol.TypeWinch:
		m = &winch
	case protocol.TypeSignal:
		m = &sig
	case protocol.TypeStreamErr:
		m = &reset
	case protocol.TypeExit:
		m = &exit
	}
	if m != nil {
		if err := protocol.Unmarshal(f.Payload, m); err != nil {
			return s.abort(protocol.CodeProtocol, err)
		}
	}

	st := s.lookup(id)
	if st == nil {
		return nil
	}
	if f.Header.Type == protocol.TypeExit {
		return s.violation(f) // only the agent sends EXIT
	}
	if st.ctx.Err() != nil {
		return nil
	}

	switch f.Header.Type {
	case protocol.TypeData:
		// An empty frame holds nothing, so it is dropped and costs no window.
		if len(f.Payload) == 0 {
			return nil
		}
		if err := st.flow.Received(len(f.Payload)); err != nil {
			st.fail(fmt.Errorf("inbound flow: %w", err))
			return nil
		}
		st.in.push(f.Payload)
	case protocol.TypeWindow:
		if err := st.flow.Grant(window.Budget); err != nil {
			st.fail(err)
		}
	case protocol.TypeWinch:
		if r, ok := st.backend.(resizer); ok {
			r.resize(winch.Cols, winch.Rows)
		}
	case protocol.TypeSignal:
		if r, ok := st.backend.(signaller); ok {
			r.signal(sig.Name)
		}
	case protocol.TypeStreamErr:
		st.cancel(errPeerReset)
	case protocol.TypeCloseWrite:
		st.in.closeWrite()
	case protocol.TypeClose:
		st.cancel(errPeerClosed)
	}
	return nil // CLOSE_READ is ignored
}

func validatePtyOpen(r *protocol.OpenShell) error {
	if r.Cols == 0 || r.Rows == 0 {
		return fmt.Errorf("pty: cols and rows must be non-zero")
	}
	return nil
}

func validateExecOpen(r *protocol.OpenExec) error {
	if r.Command == "" {
		return fmt.Errorf("exec: command is empty")
	}
	return nil
}

// frameWriter is the session's single writer: all frames go through it so that
// concurrent streams cannot interleave.
type frameWriter struct {
	mu     sync.Mutex
	w      io.Writer
	sealed atomic.Bool
	// failed, if set, is told of the first write error, which ends the session.
	failed context.CancelCauseFunc
}

var errSealed = errors.New("agent: session has ended")

// seal refuses every later frame but the session's last.
func (w *frameWriter) seal() { w.sealed.Store(true) }

func (w *frameWriter) send(streamID uint32, m protocol.Message) error {
	payload, err := protocol.Marshal(m)
	if err != nil {
		return err
	}
	return w.writeFrame(protocol.NewFrame(m.Type(), streamID, payload))
}

// sendLast writes the frame that ends a sealed session.
func (w *frameWriter) sendLast(streamID uint32, m protocol.Message) error {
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
	if w.sealed.Load() {
		return errSealed
	}
	err := protocol.WriteFrame(w.w, f)
	if err != nil && w.failed != nil {
		w.failed(err)
	}
	return err
}
