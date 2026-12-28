package agent

import (
	"context"
	"errors"
	"math"
	"sync"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

var (
	errCreditOverflow = errors.New("agent: flow-control credit overflows u32")
	errWindowExceeded = errors.New("agent: flow-control window exceeded")
)

// flow is one stream's flow control, counted in DATA and STDERR payload bytes.
// Each direction starts with protocol.InitialWindow. It is safe for concurrent
// use; an error from Grant or Received means the stream must be reset.
//
// Senders read first and take credit second: read a chunk from the source, then
// pass the bytes read to Send, and read again only once it has returned.
//
//	n, err := source.Read(buf)
//	if n > 0 {
//		sendErr := f.Send(ctx, buf[:n], emit)
//	}
//
// Credit cannot be handed back, so it must not be taken before the number of
// bytes is known: a short read would lose the rest for good, and a reader idle on
// stdout would hold window that STDERR needs. Without credit a sender therefore
// holds at most the one chunk it has read; keep buf well below the window, e.g.
// 32 KiB.
type flow struct {
	mu sync.Mutex
	// credit is what may still be sent.
	credit uint32
	// granted is closed and replaced whenever credit arrives.
	granted chan struct{}
	// unreturned is what the peer has sent and has not had credit back for.
	unreturned int
}

func newFlow() *flow {
	return &flow{credit: protocol.InitialWindow, granted: make(chan struct{})}
}

// Acquire waits until there is send credit and takes up to n bytes of it,
// returning how many it took. It fails only when ctx is cancelled. n must count
// bytes already in hand; Send does that.
func (f *flow) Acquire(ctx context.Context, n int) (int, error) {
	for {
		if err := ctx.Err(); err != nil {
			return 0, err
		}
		f.mu.Lock()
		if f.credit > 0 {
			// uint64 holds any u32 even where int is 32 bits.
			took := int(min(uint64(n), uint64(f.credit)))
			f.credit -= uint32(took)
			f.mu.Unlock()
			return took, nil
		}
		granted := f.granted
		f.mu.Unlock()

		select {
		case <-granted:
		case <-ctx.Done():
		}
	}
}

// Send passes p to emit in as many pieces as the send credit requires, waiting
// for credit between them. emit writes one DATA or STDERR frame and must not
// keep the slice. An error leaves the rest of p unsent.
func (f *flow) Send(ctx context.Context, p []byte, emit func([]byte) error) error {
	for len(p) > 0 {
		n, err := f.Acquire(ctx, len(p))
		if err != nil {
			return err
		}
		if err := emit(p[:n]); err != nil {
			return err
		}
		p = p[n:]
	}
	return nil
}

// Grant adds the credit of a WINDOW frame from the peer.
func (f *flow) Grant(n uint32) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if n > math.MaxUint32-f.credit {
		return errCreditOverflow
	}
	f.credit += n
	close(f.granted)
	f.granted = make(chan struct{})
	return nil
}

// Received counts n bytes from the peer against the window it was given.
func (f *flow) Received(n int) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if n > protocol.InitialWindow-f.unreturned {
		return errWindowExceeded
	}
	f.unreturned += n
	return nil
}

// Consumed reopens the window by n received bytes that the consumer has taken.
// Call it before sending the peer the matching WINDOW, so that data sent on the
// strength of that frame is not refused.
func (f *flow) Consumed(n int) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.unreturned -= n
}
