package agent

import (
	"context"
	"io"
	"sync"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

// streamIO adapts a protocol stream to io.ReadWriteCloser. Reads consume DATA
// frames delivered through Data(); writes emit DATA frames under flow control.
// A CloseWrite from the peer produces io.EOF on Read.
type streamIO struct {
	streamID  uint32
	ctx       context.Context
	cancel    context.CancelFunc
	sendFrame func(protocol.Frame) error
	flow      *flow

	inbound   chan []byte
	eof       chan struct{}
	done      chan struct{}
	closeOnce sync.Once
	mu        sync.Mutex
	pending   []byte
}

func newStreamIO(streamID uint32, sendFrame func(protocol.Frame) error) *streamIO {
	ctx, cancel := context.WithCancel(context.Background())
	return &streamIO{
		streamID:  streamID,
		ctx:       ctx,
		cancel:    cancel,
		sendFrame: sendFrame,
		flow:      newFlow(),
		inbound:   make(chan []byte),
		eof:       make(chan struct{}),
		done:      make(chan struct{}),
	}
}

func (s *streamIO) Data(p []byte) error {
	chunk := append([]byte(nil), p...)
	select {
	case s.inbound <- chunk:
		return nil
	case <-s.eof:
		return io.ErrClosedPipe
	case <-s.done:
		return io.ErrClosedPipe
	case <-s.ctx.Done():
		return s.ctx.Err()
	}
}

func (s *streamIO) CloseWrite() error {
	s.closeOnce.Do(func() { close(s.eof) })
	return nil
}

func (s *streamIO) Control(f protocol.Frame) error {
	if f.Header.Type != protocol.TypeWindow {
		return nil
	}
	var w protocol.Window
	if err := protocol.Unmarshal(f.Payload, &w); err != nil {
		return err
	}
	return s.flow.Grant(w.Budget)
}

func (s *streamIO) Abort() {
	s.cancel()
}

func (s *streamIO) Read(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for len(s.pending) == 0 {
		select {
		case chunk := <-s.inbound:
			s.pending = chunk
		case <-s.eof:
			return 0, io.EOF
		case <-s.done:
			return 0, io.ErrClosedPipe
		case <-s.ctx.Done():
			return 0, io.ErrClosedPipe
		}
	}
	n := copy(p, s.pending)
	s.pending = s.pending[n:]
	return n, nil
}

func (s *streamIO) Write(p []byte) (int, error) {
	if err := s.flow.Send(s.ctx, p, func(chunk []byte) error {
		return s.sendFrame(protocol.NewFrame(protocol.TypeData, s.streamID, chunk))
	}); err != nil {
		return 0, err
	}
	return len(p), nil
}

func (s *streamIO) Close() error {
	s.cancel()
	select {
	case <-s.done:
	default:
		close(s.done)
	}
	return nil
}
