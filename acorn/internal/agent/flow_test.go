package agent

import (
	"context"
	"errors"
	"io"
	"math"
	"slices"
	"sync"
	"testing"
	"time"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

const window = protocol.InitialWindow

const overhead = protocol.FrameOverhead

// largest is the biggest payload one frame can carry in an unused window.
const largest = window - overhead

type acquired struct {
	n   int
	err error
}

func acquireAsync(ctx context.Context, f *flow, n int) <-chan acquired {
	ch := make(chan acquired, 1)
	go func() {
		got, err := f.Acquire(ctx, n)
		ch <- acquired{got, err}
	}()
	return ch
}

func await(t *testing.T, ch <-chan acquired) acquired {
	t.Helper()
	select {
	case got := <-ch:
		return got
	case <-time.After(5 * time.Second):
		t.Fatal("Acquire did not return")
		return acquired{}
	}
}

func assertBlocked(t *testing.T, ch <-chan acquired) {
	t.Helper()
	select {
	case got := <-ch:
		t.Fatalf("Acquire = %d, %v; want it to block", got.n, got.err)
	case <-time.After(20 * time.Millisecond):
	}
}

// drain uses up the whole send window.
func drain(t *testing.T, f *flow) {
	t.Helper()
	if got := await(t, acquireAsync(context.Background(), f, window)); got.n != largest || got.err != nil {
		t.Fatalf("Acquire = %d, %v; want %d", got.n, got.err, largest)
	}
}

func TestInitialWindow(t *testing.T) {
	if protocol.InitialWindow != 262144 {
		t.Fatalf("InitialWindow = %d, want 262144", protocol.InitialWindow)
	}
}

// The gateway's Frame.FRAME_OVERHEAD must be the same number.
func TestFrameOverhead(t *testing.T) {
	if protocol.FrameOverhead != 64 {
		t.Fatalf("FrameOverhead = %d, want 64", protocol.FrameOverhead)
	}
}

func TestSendChargesPayloadPlusOverhead(t *testing.T) {
	f := newFlow()
	var p pieces
	if err := awaitSend(t, sendAsync(context.Background(), f, "a", &p)); err != nil {
		t.Fatalf("Send: %v", err)
	}
	if want := uint32(window - 1 - overhead); f.budget != want {
		t.Fatalf("budget = %d, want %d", f.budget, want)
	}
}

func TestReceivedStopsSmallFramesAtTheWindow(t *testing.T) {
	f := newFlow()
	frames := 0
	for f.Received(1) == nil {
		frames++
	}
	if want := window / (1 + overhead); frames != want {
		t.Fatalf("accepted %d 1-byte frames, want %d", frames, want)
	}
}

func TestBudgetForTheOverheadAloneCarriesNothing(t *testing.T) {
	f := newFlow()
	drain(t, f)
	if err := f.Grant(overhead); err != nil {
		t.Fatalf("Grant: %v", err)
	}
	ch := acquireAsync(context.Background(), f, 1)
	assertBlocked(t, ch)
	if err := f.Grant(1); err != nil {
		t.Fatalf("Grant: %v", err)
	}
	if got := await(t, ch); got.n != 1 || got.err != nil {
		t.Fatalf("Acquire = %d, %v; want 1", got.n, got.err)
	}
}

func TestAcquireTakesAtMostTheAvailableBudget(t *testing.T) {
	f := newFlow()
	for _, tc := range []struct{ ask, want int }{{100, 100}, {window, window - 100 - 2*overhead}} {
		if got := await(t, acquireAsync(context.Background(), f, tc.ask)); got.n != tc.want || got.err != nil {
			t.Fatalf("Acquire(%d) = %d, %v; want %d", tc.ask, got.n, got.err, tc.want)
		}
	}
}

func TestAcquireBlocksUntilGrant(t *testing.T) {
	f := newFlow()
	drain(t, f)
	ch := acquireAsync(context.Background(), f, 100)
	assertBlocked(t, ch)
	if err := f.Grant(overhead + 10); err != nil {
		t.Fatalf("Grant: %v", err)
	}
	if got := await(t, ch); got.n != 10 || got.err != nil {
		t.Fatalf("Acquire = %d, %v; want 10", got.n, got.err)
	}
}

// DATA and STDERR of a stream share one window, so two senders may be waiting.
func TestGrantWakesEveryWaiter(t *testing.T) {
	f := newFlow()
	drain(t, f)
	first := acquireAsync(context.Background(), f, 1)
	second := acquireAsync(context.Background(), f, 1)
	assertBlocked(t, first)
	assertBlocked(t, second)
	if err := f.Grant(2 * (overhead + 1)); err != nil {
		t.Fatalf("Grant: %v", err)
	}
	for _, ch := range []<-chan acquired{first, second} {
		if got := await(t, ch); got.n != 1 || got.err != nil {
			t.Fatalf("Acquire = %d, %v; want 1", got.n, got.err)
		}
	}
}

func TestAcquireReturnsWhenCancelled(t *testing.T) {
	f := newFlow()
	drain(t, f)
	ctx, cancel := context.WithCancel(context.Background())
	ch := acquireAsync(ctx, f, 1)
	assertBlocked(t, ch)
	cancel()
	if got := await(t, ch); got.n != 0 || !errors.Is(got.err, context.Canceled) {
		t.Fatalf("Acquire = %d, %v; want 0, %v", got.n, got.err, context.Canceled)
	}
}

func TestAcquireTakesNothingWhenAlreadyCancelled(t *testing.T) {
	f := newFlow()
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if n, err := f.Acquire(ctx, 1); n != 0 || !errors.Is(err, context.Canceled) {
		t.Fatalf("Acquire = %d, %v; want 0, %v", n, err, context.Canceled)
	}
	drain(t, f)
}

func TestGrantRejectsOverflow(t *testing.T) {
	f := newFlow()
	if err := f.Grant(math.MaxUint32 - window); err != nil {
		t.Fatalf("Grant up to the u32 maximum: %v", err)
	}
	if err := f.Grant(1); !errors.Is(err, errBudgetOverflow) {
		t.Fatalf("Grant past the u32 maximum = %v, want %v", err, errBudgetOverflow)
	}
	// The refused grant left the budget as it was.
	got := await(t, acquireAsync(context.Background(), f, math.MaxInt))
	if uint64(got.n) != math.MaxUint32-overhead || got.err != nil {
		t.Fatalf("Acquire = %d, %v; want %d", got.n, got.err, uint64(math.MaxUint32-overhead))
	}
}

func TestReceivedEnforcesTheWindow(t *testing.T) {
	f := newFlow()
	if err := f.Received(largest - overhead - 1); err != nil {
		t.Fatalf("Received: %v", err)
	}
	if err := f.Received(1); err != nil {
		t.Fatalf("Received filling the window: %v", err)
	}
	if err := f.Received(1); !errors.Is(err, errWindowExceeded) {
		t.Fatalf("Received past the window = %v, want %v", err, errWindowExceeded)
	}
}

func TestConsumedReopensTheWindow(t *testing.T) {
	f := newFlow()
	if err := f.Received(largest); err != nil {
		t.Fatalf("Received: %v", err)
	}
	f.Consumed(10 + overhead)
	if err := f.Received(10); err != nil {
		t.Fatalf("Received after Consumed: %v", err)
	}
	if err := f.Received(1); !errors.Is(err, errWindowExceeded) {
		t.Fatalf("Received past the window = %v, want %v", err, errWindowExceeded)
	}
}

func TestDirectionsAreIndependent(t *testing.T) {
	f := newFlow()
	drain(t, f)
	if err := f.Received(largest); err != nil {
		t.Fatalf("Received with no send budget left: %v", err)
	}
}

// Run with -race: the dispatcher grants while stream goroutines acquire.
func TestConcurrentAcquireAndGrant(t *testing.T) {
	f := newFlow()
	drain(t, f)
	const senders = 8
	var wg sync.WaitGroup
	for i := 0; i < senders; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if _, err := f.Acquire(context.Background(), 1); err != nil {
				t.Errorf("Acquire: %v", err)
			}
		}()
	}
	for i := 0; i < senders; i++ {
		if err := f.Grant(overhead + 1); err != nil {
			t.Fatalf("Grant: %v", err)
		}
	}
	wg.Wait()
}

// pieces collects what Send emits.
type pieces struct {
	mu  sync.Mutex
	got []string
}

func (p *pieces) emit(b []byte) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.got = append(p.got, string(b))
	return nil
}

func (p *pieces) list() []string {
	p.mu.Lock()
	defer p.mu.Unlock()
	return slices.Clone(p.got)
}

func sendAsync(ctx context.Context, f *flow, data string, p *pieces) <-chan error {
	done := make(chan error, 1)
	go func() { done <- f.Send(ctx, []byte(data), p.emit) }()
	return done
}

func awaitSend(t *testing.T, done <-chan error) error {
	t.Helper()
	select {
	case err := <-done:
		return err
	case <-time.After(5 * time.Second):
		t.Fatal("Send did not return")
		return nil
	}
}

// Shell output is mostly short reads into a much larger buffer.
func TestSendTakesBudgetOnlyForTheBytesSent(t *testing.T) {
	f := newFlow()
	var p pieces
	buf := make([]byte, 32<<10)
	const reads = 100
	for i := 0; i < reads; i++ {
		n := copy(buf, "$ ")
		if err := awaitSend(t, sendAsync(context.Background(), f, string(buf[:n]), &p)); err != nil {
			t.Fatalf("Send: %v", err)
		}
	}
	got := await(t, acquireAsync(context.Background(), f, window))
	if want := largest - (2+overhead)*reads; got.n != want || got.err != nil {
		t.Fatalf("budget left = %d, %v; want %d", got.n, got.err, want)
	}
}

func TestSendSplitsToTheBudgetAndWaitsForMore(t *testing.T) {
	f := newFlow()
	drain(t, f)
	if err := f.Grant(overhead + 3); err != nil {
		t.Fatalf("Grant: %v", err)
	}
	var p pieces
	done := sendAsync(context.Background(), f, "abcdefgh", &p)
	select {
	case err := <-done:
		t.Fatalf("Send = %v with 3 of 8 bytes of budget; want it to block", err)
	case <-time.After(20 * time.Millisecond):
	}
	if got := p.list(); !slices.Equal(got, []string{"abc"}) {
		t.Fatalf("emitted %q before the grant, want [abc]", got)
	}
	if err := f.Grant(overhead + 100); err != nil {
		t.Fatalf("Grant: %v", err)
	}
	if err := awaitSend(t, done); err != nil {
		t.Fatalf("Send: %v", err)
	}
	if got := p.list(); !slices.Equal(got, []string{"abc", "defgh"}) {
		t.Fatalf("emitted %q, want [abc defgh]", got)
	}
}

func TestSendReturnsWhenCancelled(t *testing.T) {
	f := newFlow()
	drain(t, f)
	ctx, cancel := context.WithCancel(context.Background())
	var p pieces
	done := sendAsync(ctx, f, "a", &p)
	cancel()
	if err := awaitSend(t, done); !errors.Is(err, context.Canceled) {
		t.Fatalf("Send = %v, want %v", err, context.Canceled)
	}
	if got := p.list(); len(got) != 0 {
		t.Fatalf("emitted %q without budget", got)
	}
}

func TestSendStopsAtTheFirstEmitError(t *testing.T) {
	f := newFlow()
	drain(t, f)
	if err := f.Grant(overhead + 1); err != nil {
		t.Fatalf("Grant: %v", err)
	}
	// Bounded, so that carrying on past the error fails rather than hangs.
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	calls := 0
	err := f.Send(ctx, []byte("ab"), func([]byte) error {
		calls++
		return io.ErrClosedPipe
	})
	if !errors.Is(err, io.ErrClosedPipe) || calls != 1 {
		t.Fatalf("Send = %v after %d calls, want %v after 1", err, calls, io.ErrClosedPipe)
	}
}
