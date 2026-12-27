package agent

import (
	"context"
	"errors"
	"math"
	"sync"
	"testing"
	"time"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

const window = protocol.InitialWindow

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
	if got := await(t, acquireAsync(context.Background(), f, window)); got.n != window || got.err != nil {
		t.Fatalf("Acquire = %d, %v; want %d", got.n, got.err, window)
	}
}

func TestInitialWindow(t *testing.T) {
	if protocol.InitialWindow != 262144 {
		t.Fatalf("InitialWindow = %d, want 262144", protocol.InitialWindow)
	}
}

func TestAcquireTakesAtMostTheAvailableCredit(t *testing.T) {
	f := newFlow()
	for _, tc := range []struct{ ask, want int }{{100, 100}, {window, window - 100}} {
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
	if err := f.Grant(10); err != nil {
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
	if err := f.Grant(2); err != nil {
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
	if err := f.Grant(1); !errors.Is(err, errCreditOverflow) {
		t.Fatalf("Grant past the u32 maximum = %v, want %v", err, errCreditOverflow)
	}
	// The refused grant left the credit as it was.
	got := await(t, acquireAsync(context.Background(), f, math.MaxInt))
	if uint64(got.n) != math.MaxUint32 || got.err != nil {
		t.Fatalf("Acquire = %d, %v; want %d", got.n, got.err, uint64(math.MaxUint32))
	}
}

func TestReceivedEnforcesTheWindow(t *testing.T) {
	f := newFlow()
	if err := f.Received(window - 1); err != nil {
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
	if err := f.Received(window); err != nil {
		t.Fatalf("Received: %v", err)
	}
	f.Consumed(10)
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
	if err := f.Received(window); err != nil {
		t.Fatalf("Received with no send credit left: %v", err)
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
		if err := f.Grant(1); err != nil {
			t.Fatalf("Grant: %v", err)
		}
	}
	wg.Wait()
}
