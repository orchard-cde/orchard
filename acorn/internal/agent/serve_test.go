package agent

import (
	"bytes"
	"context"
	"errors"
	"io"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

var testInfo = Info{AgentVersion: "1.2.3", OS: "linux", Arch: "arm64", Capabilities: 5}

func frame(t *testing.T, streamID uint32, m protocol.Message) protocol.Frame {
	t.Helper()
	payload, err := protocol.Marshal(m)
	if err != nil {
		t.Fatalf("Marshal: %v", err)
	}
	return protocol.NewFrame(m.Type(), streamID, payload)
}

func wire(t *testing.T, frames ...protocol.Frame) []byte {
	t.Helper()
	var buf bytes.Buffer
	for _, f := range frames {
		if err := protocol.WriteFrame(&buf, f); err != nil {
			t.Fatalf("WriteFrame: %v", err)
		}
	}
	return buf.Bytes()
}

func hello(t *testing.T) protocol.Frame {
	return frame(t, 0, &protocol.Hello{Version: protocol.Version, GatewayBuild: "test"})
}

func serve(t *testing.T, input []byte) ([]protocol.Frame, error) {
	t.Helper()
	var out bytes.Buffer
	serveErr := Serve(context.Background(), bytes.NewReader(input), &out, testInfo)
	return readAll(t, &out), serveErr
}

func readAll(t *testing.T, r io.Reader) []protocol.Frame {
	t.Helper()
	var frames []protocol.Frame
	for {
		f, err := protocol.ReadFrame(r)
		if errors.Is(err, io.EOF) {
			return frames
		}
		if err != nil {
			t.Fatalf("output is not a clean frame stream: %v", err)
		}
		frames = append(frames, f)
	}
}

func decode(t *testing.T, f protocol.Frame, m protocol.Message) {
	t.Helper()
	if f.Header.Type != m.Type() {
		t.Fatalf("frame type = %v, want %v", f.Header.Type, m.Type())
	}
	if err := protocol.Unmarshal(f.Payload, m); err != nil {
		t.Fatalf("Unmarshal: %v", err)
	}
}

func TestServeAnswersHello(t *testing.T) {
	out, err := serve(t, wire(t, hello(t)))
	if err != nil {
		t.Fatalf("Serve: %v", err)
	}
	if len(out) != 1 || out[0].Header.StreamID != 0 {
		t.Fatalf("output = %+v, want one frame on stream 0", out)
	}
	var ok protocol.HelloOk
	decode(t, out[0], &ok)
	want := protocol.HelloOk{Version: protocol.Version, AgentVersion: "1.2.3", OS: "linux", Arch: "arm64", Capabilities: 5}
	if ok != want {
		t.Fatalf("HELLO_OK = %+v, want %+v", ok, want)
	}
}

func TestServeExitsCleanlyOnEmptyInput(t *testing.T) {
	out, err := serve(t, nil)
	if err != nil || len(out) != 0 {
		t.Fatalf("Serve = %v with %d frames, want nil and none", err, len(out))
	}
}

func TestServeRejectsBadHandshake(t *testing.T) {
	futureFrame := wire(t, hello(t))
	futureFrame[4] = 2
	// A later HELLO may carry fields this agent does not know.
	futureHello := hello(t)
	futureHello.Payload = append(bytes.Clone(futureHello.Payload), 0xaa)
	futureHello.Payload[3] = 2
	futureHello.Header.PayloadLen++

	badMagic := wire(t, hello(t))
	badMagic[0] = 'X'

	cases := []struct {
		name  string
		input []byte
		code  uint32
		want  error
	}{
		{"hello_version", wire(t, frame(t, 0, &protocol.Hello{Version: 2})), protocol.CodeUnsupportedVersion, protocol.ErrUnsupportedVersion},
		{"hello_version_with_new_fields", wire(t, futureHello), protocol.CodeUnsupportedVersion, protocol.ErrUnsupportedVersion},
		{"frame_version", futureFrame, protocol.CodeUnsupportedVersion, protocol.ErrUnsupportedVersion},
		{"bad_magic", badMagic, protocol.CodeProtocol, protocol.ErrBadMagic},
		{"first_frame_not_hello", wire(t, frame(t, 1, &protocol.OpenSftp{})), protocol.CodeProtocol, ErrProtocolViolation},
		{"hello_on_nonzero_stream", wire(t, frame(t, 1, &protocol.Hello{Version: 1})), protocol.CodeProtocol, ErrProtocolViolation},
		{"malformed_hello", wire(t, protocol.NewFrame(protocol.TypeHello, 0, []byte{0, 0})), protocol.CodeProtocol, protocol.ErrTruncatedMessage},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			// A following valid HELLO must not rescue the session.
			out, err := serve(t, append(bytes.Clone(tc.input), wire(t, hello(t))...))
			if !errors.Is(err, tc.want) {
				t.Fatalf("Serve error = %v, want %v", err, tc.want)
			}
			if len(out) != 1 || out[0].Header.StreamID != 0 {
				t.Fatalf("output = %+v, want one frame on stream 0", out)
			}
			var got protocol.SessionError
			decode(t, out[0], &got)
			if got.Code != tc.code || got.Message == "" {
				t.Fatalf("ERROR = %+v, want code %d with a message", got, tc.code)
			}
		})
	}
}

func TestServeRefusesStreamsItCannotHandle(t *testing.T) {
	out, err := serve(t, wire(t,
		hello(t),
		frame(t, 1, &protocol.OpenShell{Term: "xterm"}),
		frame(t, 3, &protocol.OpenExec{Command: ""}),
		protocol.NewFrame(protocol.TypeOpenShell, 5, []byte{1}),
		protocol.NewFrame(protocol.TypeOpenExec, 7, []byte{1}),
		protocol.NewFrame(protocol.TypeOpenSftp, 9, []byte{1}),
		protocol.NewFrame(protocol.TypeOpenTcp, 11, []byte{1}),
	))
	if err != nil {
		t.Fatalf("Serve: %v", err)
	}
	wantIDs := []uint32{1, 3, 5, 7, 9, 11}
	wantCodes := []uint32{
		protocol.CodeProtocol, protocol.CodeProtocol, protocol.CodeProtocol,
		protocol.CodeProtocol, protocol.CodeProtocol, protocol.CodeProtocol,
	}
	if len(out) != 1+len(wantIDs) {
		t.Fatalf("got %d frames, want %d", len(out), 1+len(wantIDs))
	}
	for i, f := range out[1:] {
		var got protocol.OpenErr
		decode(t, f, &got)
		if f.Header.StreamID != wantIDs[i] || got.Code != wantCodes[i] {
			t.Fatalf("reply %d = stream %d %+v, want stream %d code %d", i, f.Header.StreamID, got, wantIDs[i], wantCodes[i])
		}
	}
}

func TestServeEndsSessionOnProtocolViolation(t *testing.T) {
	// An invalid OPEN_SHELL returns OPEN_ERR without registering a stream, but
	// still advances lastStreamID like a real refused open.
	open := func(id uint32) protocol.Frame { return frame(t, id, &protocol.OpenShell{Term: "xterm"}) }
	cases := []struct {
		name   string
		frames []protocol.Frame
		before int // OPEN_ERR replies sent before the violation
	}{
		{"open_on_stream_0", []protocol.Frame{open(0)}, 0},
		{"open_on_even_stream", []protocol.Frame{open(2)}, 0},
		{"reused_stream_id", []protocol.Frame{open(1), open(1)}, 1},
		{"decreasing_stream_id", []protocol.Frame{open(5), open(3)}, 1},
		{"data_on_stream_0", []protocol.Frame{protocol.NewFrame(protocol.TypeData, 0, nil)}, 0},
		{"second_hello", []protocol.Frame{hello(t)}, 0},
		{"agent_only_type", []protocol.Frame{frame(t, 1, &protocol.Exit{})}, 0},
		{"data_on_never_opened_stream", []protocol.Frame{protocol.NewFrame(protocol.TypeData, 3, nil)}, 0},
		{"data_past_last_opened_stream", []protocol.Frame{open(1), protocol.NewFrame(protocol.TypeData, 3, nil)}, 1},
		{"data_on_even_stream", []protocol.Frame{open(3), protocol.NewFrame(protocol.TypeData, 2, nil)}, 1},
		{"close_on_never_opened_stream", []protocol.Frame{protocol.NewFrame(protocol.TypeClose, 1, nil)}, 0},
		{"window_on_stream_0", []protocol.Frame{frame(t, 0, &protocol.Window{Budget: 1})}, 0},
		{"window_on_never_opened_stream", []protocol.Frame{frame(t, 1, &protocol.Window{Budget: 1})}, 0},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			frames := append([]protocol.Frame{hello(t)}, tc.frames...)
			out, err := serve(t, wire(t, append(frames, open(99))...))
			if !errors.Is(err, ErrProtocolViolation) {
				t.Fatalf("Serve error = %v, want %v", err, ErrProtocolViolation)
			}
			if len(out) != 2+tc.before {
				t.Fatalf("got %d frames, want %d", len(out), 2+tc.before)
			}
			var got protocol.SessionError
			decode(t, out[len(out)-1], &got)
			if got.Code != protocol.CodeProtocol {
				t.Fatalf("ERROR code = %d, want %d", got.Code, protocol.CodeProtocol)
			}
		})
	}
}

// Frames already in flight when an open is refused are not an error.
func TestServeIgnoresFramesAfterRefusedOpen(t *testing.T) {
	out, err := serve(t, wire(t,
		hello(t),
		frame(t, 1, &protocol.OpenExec{Command: ""}),
		protocol.NewFrame(protocol.TypeData, 1, []byte("x")),
		frame(t, 1, &protocol.Window{Budget: 1}),
		frame(t, 1, &protocol.Winch{Cols: 1, Rows: 1}),
		frame(t, 1, &protocol.Signal{Name: "INT"}),
		frame(t, 1, &protocol.StreamErr{Code: 2}),
		frame(t, 1, &protocol.Exit{}),
		protocol.NewFrame(protocol.TypeCloseWrite, 1, nil),
		protocol.NewFrame(protocol.TypeCloseRead, 1, nil),
		protocol.NewFrame(protocol.TypeClose, 1, nil),
		frame(t, 3, &protocol.OpenExec{Command: ""}),
	))
	if err != nil {
		t.Fatalf("Serve: %v", err)
	}
	if len(out) != 3 || out[2].Header.Type != protocol.TypeOpenErr || out[2].Header.StreamID != 3 {
		t.Fatalf("output = %+v, want HELLO_OK and two OPEN_ERR", out)
	}
}

// An id the gateway skipped was never opened.
func TestServeRejectsFramesForSkippedStreamID(t *testing.T) {
	_, err := serve(t, wire(t,
		hello(t),
		frame(t, 5, &protocol.OpenExec{Command: ""}),
		protocol.NewFrame(protocol.TypeData, 3, nil),
	))
	if !errors.Is(err, ErrProtocolViolation) {
		t.Fatalf("Serve error = %v, want %v", err, ErrProtocolViolation)
	}
}

func TestServeEndsSessionOnMalformedStreamFrame(t *testing.T) {
	bad := func(ft protocol.FrameType, payload ...byte) protocol.Frame {
		return protocol.NewFrame(ft, 1, payload)
	}
	cases := []struct {
		name  string
		frame protocol.Frame
		want  error
	}{
		{"winch", bad(protocol.TypeWinch, 0, 0, 0, 80), protocol.ErrTruncatedMessage},
		{"signal", bad(protocol.TypeSignal, 0, 0, 0, 3), protocol.ErrTruncatedMessage},
		{"stream_err", bad(protocol.TypeStreamErr, 0), protocol.ErrTruncatedMessage},
		{"window", bad(protocol.TypeWindow, 0, 0, 1), protocol.ErrTruncatedMessage},
		{"window_trailing", bad(protocol.TypeWindow, 0, 0, 0, 1, 0), protocol.ErrTrailingData},
		{"close_write", bad(protocol.TypeCloseWrite, 0), protocol.ErrTrailingData},
		{"close_read", bad(protocol.TypeCloseRead, 0), protocol.ErrTrailingData},
		{"close", bad(protocol.TypeClose, 0), protocol.ErrTrailingData},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			out, err := serve(t, wire(t, hello(t), frame(t, 1, &protocol.OpenSftp{}), tc.frame,
				frame(t, 3, &protocol.OpenSftp{})))
			if !errors.Is(err, tc.want) {
				t.Fatalf("Serve error = %v, want %v", err, tc.want)
			}
			// HELLO_OK, OPEN_OK, ERROR and nothing for the later open.
			if len(out) != 3 || out[2].Header.StreamID != 0 {
				t.Fatalf("output = %+v, want an ERROR on stream 0 last of three", out)
			}
			var got protocol.SessionError
			decode(t, out[2], &got)
			if got.Code != protocol.CodeProtocol {
				t.Fatalf("ERROR code = %d, want %d", got.Code, protocol.CodeProtocol)
			}
		})
	}
}

func TestServeStopsOnPeerError(t *testing.T) {
	out, err := serve(t, wire(t, hello(t), frame(t, 0, &protocol.SessionError{Code: 2, Message: "gateway gave up"})))
	if !errors.Is(err, ErrPeer) {
		t.Fatalf("Serve error = %v, want %v", err, ErrPeer)
	}
	if len(out) != 1 {
		t.Fatalf("got %d frames, want only HELLO_OK", len(out))
	}
}

func TestServeReportsTruncatedInput(t *testing.T) {
	input := wire(t, hello(t), frame(t, 1, &protocol.OpenSftp{}))
	_, err := serve(t, input[:len(input)-1])
	if !errors.Is(err, protocol.ErrTruncatedHeader) {
		t.Fatalf("Serve error = %v, want %v", err, protocol.ErrTruncatedHeader)
	}
}

type failingWriter struct{}

func (failingWriter) Write([]byte) (int, error) { return 0, io.ErrClosedPipe }

func TestServeReturnsWriteErrors(t *testing.T) {
	err := Serve(context.Background(), bytes.NewReader(wire(t, hello(t))), failingWriter{}, testInfo)
	if !errors.Is(err, io.ErrClosedPipe) {
		t.Fatalf("Serve error = %v, want %v", err, io.ErrClosedPipe)
	}
}

func TestServeStopsWhenContextIsCancelled(t *testing.T) {
	in, inW := io.Pipe()
	defer inW.Close()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- Serve(ctx, in, io.Discard, testInfo) }()
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("Serve error = %v, want %v", err, context.Canceled)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("Serve did not return after cancel")
	}
}

// overlapWriter records whether two Write calls were ever in progress at once.
// Its own lock keeps the buffer intact, so that the overlap is what fails.
type overlapWriter struct {
	inFlight   atomic.Int32
	overlapped atomic.Bool
	mu         sync.Mutex
	buf        bytes.Buffer
}

func (w *overlapWriter) Write(p []byte) (int, error) {
	if w.inFlight.Add(1) > 1 {
		w.overlapped.Store(true)
	}
	defer w.inFlight.Add(-1)
	time.Sleep(time.Millisecond)
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.buf.Write(p)
}

func TestFrameWriterSerializesConcurrentSends(t *testing.T) {
	out := &overlapWriter{}
	w := &frameWriter{w: out}
	const senders = 50
	var wg sync.WaitGroup
	for i := 0; i < senders; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if err := w.send(uint32(2*i+1), &protocol.Exit{Status: uint32(i)}); err != nil {
				t.Errorf("send: %v", err)
			}
		}()
	}
	wg.Wait()
	if out.overlapped.Load() {
		t.Error("Write calls overlapped")
	}
	if got := len(readAll(t, &out.buf)); got != senders {
		t.Fatalf("got %d frames, want %d", got, senders)
	}
}
