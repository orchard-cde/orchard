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
// returning how many it took. It fails only when ctx is cancelled.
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
