package agent

import (
	"context"
	"errors"
	"io"
	"sync"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

const chunkSize = 32 << 10

var (
	errPeerClosed = errors.New("agent: stream closed by the gateway")
	errPeerReset  = errors.New("agent: stream reset by the gateway")
)

// backend is what one stream is connected to: a process, an SFTP server or a
// socket.
type backend interface {
	// run bridges the backend to the stream and returns once it has completed,
	// or once kill has forced it to. No goroutine it started outlives it.
	run(st *stream) result
	// kill interrupts whatever run is blocked on. It does not block.
	kill()
}

// optional backend behaviour.
type (
	signaller interface{ signal(name string) }
	resizer   interface{ resize(cols, rows uint32) }
)

// result is how a stream that ran to completion is closed.
type result struct {
	exit *uint32 // EXIT status, sent before CLOSE
	err  error   // STREAM_ERR instead of CLOSE
}

// stream is one multiplexed stream. The dispatcher only ever queues to it, so a
// stalled stream holds up nobody else; its own goroutine does all the blocking
// work and sends all its frames.
type stream struct {
	id      uint32
	session *session
	backend backend
	// ctx ends when the stream is to be torn down; its cause says why.
	ctx    context.Context
	cancel context.CancelCauseFunc
	flow   *flow
	in     *inbox
}

func (st *stream) send(t protocol.FrameType, payload []byte) error {
	return st.session.out.writeFrame(protocol.NewFrame(t, st.id, payload))
}

func (st *stream) sendMessage(m protocol.Message) {
	_ = st.session.out.send(st.id, m)
}

// fail tears the stream down and reports why to the gateway.
func (st *stream) fail(err error) { st.cancel(err) }

// run is the stream's goroutine and the only teardown path.
func (st *stream) run() {
	done := make(chan result, 1)
	go func() { done <- st.backend.run(st) }()

	var res result
	select {
	case res = <-done:
	case <-st.ctx.Done():
		st.backend.kill()
		res = <-done
	}
	st.finish(res)
}

// finish sends the stream's last frames. Nothing else is sending on the stream
// by now, so CLOSE is sent at most once and nothing follows it.
func (st *stream) finish(res result) {
	cause := context.Cause(st.ctx)
	st.cancel(nil)
	defer st.session.remove(st.id)

	switch {
	case st.session.ctx.Err() != nil, errors.Is(cause, errPeerReset):
	case errors.Is(cause, errPeerClosed):
		var refused *openError
		if errors.As(res.err, &refused) {
			st.sendMessage(&protocol.OpenErr{Code: protocol.CodeUnsupported, Message: "closed before the open completed"})
		}
		_ = st.send(protocol.TypeClose, nil)
	case cause != nil:
		st.sendMessage(&protocol.StreamErr{Code: protocol.CodeUnsupported, Message: cause.Error()})
	default:
		var refused *openError
		switch {
		case errors.As(res.err, &refused):
			st.sendMessage(&protocol.OpenErr{Code: protocol.CodeUnsupported, Message: refused.Error()})
		case res.err != nil:
			st.sendMessage(&protocol.StreamErr{Code: protocol.CodeUnsupported, Message: res.err.Error()})
		default:
			if res.exit != nil {
				st.sendMessage(&protocol.Exit{Status: *res.exit})
			}
			_ = st.send(protocol.TypeClose, nil)
		}
	}
}

// openError is an open that failed on the stream's own goroutine.
type openError struct{ err error }

func (e *openError) Error() string { return e.err.Error() }

// consume passes queued input to w, returning window for what w has taken, until
// the gateway's CLOSE_WRITE (nil), stop, or a failed write.
func (st *stream) consume(stop context.Context, w io.Writer) error {
	for {
		p, charge, err := st.in.take(stop)
		if errors.Is(err, io.EOF) {
			return nil
		}
		if err != nil {
			return err
		}
		for len(p) > 0 {
			n := min(len(p), chunkSize)
			if _, err := w.Write(p[:n]); err != nil {
				st.in.discard()
				return err
			}
			p = p[n:]
			// The per-frame overhead goes back with the last of the batch.
			back := n
			if len(p) == 0 {
				back = charge
			}
			charge -= back
			st.taken(back)
		}
	}
}

// taken reopens the window by n of the charge for input the consumer has taken.
func (st *stream) taken(n int) {
	st.flow.Consumed(n)
	st.sendMessage(&protocol.Window{Budget: uint32(n)})
}

// produce sends everything read from r as frames of the given type, under the
// send window. It returns the read error, or why it could not send.
func (st *stream) produce(r io.Reader, t protocol.FrameType) error {
	buf := make([]byte, chunkSize)
	for {
		n, err := r.Read(buf)
		if n > 0 {
			if sendErr := st.flow.Send(st.ctx, buf[:n], func(p []byte) error { return st.send(t, p) }); sendErr != nil {
				return sendErr
			}
		}
		if err != nil {
			return err
		}
	}
}

// inbox queues a stream's input. The inbound window bounds it.
type inbox struct {
	mu  sync.Mutex
	buf []byte
	// frames is how many frames buf came from.
	frames    int
	eof       bool
	discarded bool
	ready     chan struct{}
}

func newInbox() *inbox { return &inbox{ready: make(chan struct{}, 1)} }

func (q *inbox) wake() {
	select {
	case q.ready <- struct{}{}:
	default:
	}
}

// push queues the payload of one frame, unless input has ended or nobody will take it.
func (q *inbox) push(p []byte) {
	q.mu.Lock()
	if !q.eof && !q.discarded {
		q.buf = append(q.buf, p...)
		q.frames++
	}
	q.mu.Unlock()
	q.wake()
}

func (q *inbox) closeWrite() {
	q.mu.Lock()
	q.eof = true
	q.mu.Unlock()
	q.wake()
}

func (q *inbox) ended() bool {
	q.mu.Lock()
	defer q.mu.Unlock()
	return q.eof
}

// discard drops what is queued and everything still to come.
func (q *inbox) discard() {
	q.mu.Lock()
	defer q.mu.Unlock()
	q.discarded, q.buf, q.frames = true, nil, 0
}

// take returns all queued bytes and what their frames were charged, waiting for
// some. io.EOF follows the last of them once the gateway has sent CLOSE_WRITE.
func (q *inbox) take(ctx context.Context) ([]byte, int, error) {
	for {
		if err := ctx.Err(); err != nil {
			return nil, 0, err
		}
		q.mu.Lock()
		p, eof := q.buf, q.eof
		charge := len(p) + q.frames*protocol.FrameOverhead
		q.buf, q.frames = nil, 0
		q.mu.Unlock()
		if len(p) > 0 {
			return p, charge, nil
		}
		if eof {
			return nil, 0, io.EOF
		}
		select {
		case <-q.ready:
		case <-ctx.Done():
		}
	}
}
