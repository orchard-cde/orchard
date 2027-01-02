package agent

import (
	"bytes"
	"context"
	"errors"
	"io"
	"sync"
	"testing"
	"time"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

// testSession drives Serve over in-memory pipes, letting a test act as the gateway.
type testSession struct {
	inW     *io.PipeWriter
	outR    *io.PipeReader
	frames  chan protocol.Frame
	readErr chan error
	cancel  context.CancelFunc
	done    chan error
	send_   chan protocol.Frame
	stopped chan struct{}
}

// deadline bounds every wait in the tests, so that a hang is a failure.
const deadline = 10 * time.Second

func startTestSession(t *testing.T) *testSession {
	t.Helper()
	inR, inW := io.Pipe()
	outR, outW := io.Pipe()
	ctx, cancel := context.WithCancel(context.Background())
	s := &testSession{
		inW:     inW,
		outR:    outR,
		frames:  make(chan protocol.Frame, 64),
		readErr: make(chan error, 1),
		cancel:  cancel,
		done:    make(chan error, 1),
		send_:   make(chan protocol.Frame, 4096),
		stopped: make(chan struct{}),
	}
	// Sending never blocks the test, even when the agent has stopped reading.
	go func() {
		for {
			select {
			case f := <-s.send_:
				_ = protocol.WriteFrame(s.inW, f)
			case <-s.stopped:
				return
			}
		}
	}()
	go func() {
		s.done <- Serve(ctx, inR, outW, testInfo)
	}()
	go func() {
		for {
			f, err := protocol.ReadFrame(outR)
			if err != nil {
				s.readErr <- err
				return
			}
			select {
			case s.frames <- f:
			case <-ctx.Done():
				return
			}
		}
	}()
	s.send(0, &protocol.Hello{Version: protocol.Version, GatewayBuild: "test"})
	s.expect(t, protocol.TypeHelloOK, 0)
	return s
}

func (s *testSession) sendFrame(f protocol.Frame) {
	s.send_ <- f
}

func (s *testSession) send(streamID uint32, m protocol.Message) {
	payload, _ := protocol.Marshal(m)
	s.sendFrame(protocol.NewFrame(m.Type(), streamID, payload))
}

func (s *testSession) data(streamID uint32, p []byte) {
	s.sendFrame(protocol.NewFrame(protocol.TypeData, streamID, p))
}

func (s *testSession) closeWrite(streamID uint32) {
	s.sendFrame(protocol.NewFrame(protocol.TypeCloseWrite, streamID, nil))
}

func (s *testSession) closeStream(streamID uint32) {
	s.sendFrame(protocol.NewFrame(protocol.TypeClose, streamID, nil))
}

func (s *testSession) next() (protocol.Frame, error) {
	select {
	case f := <-s.frames:
		return f, nil
	case err := <-s.readErr:
		return protocol.Frame{}, err
	case <-time.After(deadline):
		return protocol.Frame{}, errors.New("no frame from the agent before the deadline")
	}
}

func (s *testSession) expect(t *testing.T, typ protocol.FrameType, streamID uint32) protocol.Frame {
	t.Helper()
	for {
		f, err := s.next()
		if err != nil {
			t.Fatalf("reading agent output: %v", err)
		}
		if f.Header.Type == protocol.TypeWindow {
			continue
		}
		if f.Header.Type != typ || f.Header.StreamID != streamID {
			t.Fatalf("frame = %s on %d, want %s on %d", f.Header.Type, f.Header.StreamID, typ, streamID)
		}
		return f
	}
}

func (s *testSession) stop() {
	s.cancel()
	_ = s.inW.Close()
	_ = s.outR.Close()
	close(s.stopped)
	select {
	case <-s.done:
	case <-time.After(deadline):
		panic("Serve did not return after cancel")
	}
}

// clientIO is the gateway side of one protocol stream: an io.ReadWriteCloser
// that translates reads/writes to DATA frames.
type clientIO struct {
	s        *testSession
	streamID uint32
	mu       sync.Mutex
	pending  bytes.Buffer
}

func (c *clientIO) Read(p []byte) (int, error) {
	for {
		c.mu.Lock()
		if c.pending.Len() > 0 {
			n, _ := c.pending.Read(p)
			c.mu.Unlock()
			return n, nil
		}
		c.mu.Unlock()
		f, err := c.s.next()
		if err != nil {
			return 0, err
		}
		switch f.Header.Type {
		case protocol.TypeWindow, protocol.TypeOpenOK:
			continue
		case protocol.TypeData:
			if f.Header.StreamID != c.streamID {
				continue
			}
			c.mu.Lock()
			c.pending.Write(f.Payload)
			c.mu.Unlock()
		case protocol.TypeCloseWrite, protocol.TypeExit, protocol.TypeClose, protocol.TypeStreamErr:
			return 0, io.EOF
		default:
			return 0, io.ErrUnexpectedEOF
		}
	}
}

func (c *clientIO) Write(p []byte) (int, error) {
	c.s.data(c.streamID, p)
	return len(p), nil
}

func (c *clientIO) Close() error {
	c.s.closeStream(c.streamID)
	return nil
}
