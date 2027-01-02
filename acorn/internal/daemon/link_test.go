package daemon

import (
	"context"
	"crypto/x509"
	"net/http"
	"os"
	"os/exec"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

// runWithDroppingGateway connects to a gateway that closes at once and returns
// the backoff delays between the connections.
func runWithDroppingGateway(t *testing.T, now func() time.Time, cycles int) []time.Duration {
	t.Helper()
	srv, wsURL := tlsWsServer(t, func(conn *websocket.Conn, _ *http.Request) {})
	cfg := testConfig(wsURL)
	cfg.CAFile = writeCA(t, srv)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	var mu sync.Mutex
	var delays []time.Duration
	r := &Runner{
		Config: cfg,
		Now:    now,
		Sleep: func(ctx context.Context, d time.Duration) error {
			mu.Lock()
			defer mu.Unlock()
			delays = append(delays, d)
			if len(delays) >= cycles {
				cancel()
				return context.Canceled
			}
			return nil
		},
	}
	_ = r.Run(ctx)
	if len(delays) < cycles {
		t.Fatalf("delays = %v, want %d", delays, cycles)
	}
	return delays
}

func TestDaemonBacksOffWhenConnectionsDropImmediately(t *testing.T) {
	delays := runWithDroppingGateway(t, nil, 4)
	for i, d := range []time.Duration{time.Second, 2 * time.Second, 4 * time.Second, 8 * time.Second} {
		if delays[i] < d*3/4 || delays[i] > d {
			t.Fatalf("delays = %v, want them to double from 1s", delays)
		}
	}
}

func TestDaemonResetsBackoffAfterAStableConnection(t *testing.T) {
	// Every reading is an hour after the last, so each session lasted an hour.
	var mu sync.Mutex
	clock := time.Unix(0, 0)
	now := func() time.Time {
		mu.Lock()
		defer mu.Unlock()
		clock = clock.Add(time.Hour)
		return clock
	}
	for _, d := range runWithDroppingGateway(t, now, 3) {
		if d > time.Second {
			t.Fatalf("delay = %v after a stable session, want at most 1s", d)
		}
	}
}

// The ping must not leave behind a deadline that fails a later data write.
func TestDataWriteHasItsOwnDeadline(t *testing.T) {
	srv, wsURL := tlsWsServer(t, func(conn *websocket.Conn, _ *http.Request) {
		for {
			if _, _, err := conn.ReadMessage(); err != nil {
				return
			}
		}
	})
	cfg := testConfig(wsURL)
	cfg.CAFile = writeCA(t, srv)
	conn, _, err := (&Runner{Config: cfg}).dial(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	_ = conn.SetWriteDeadline(time.Now().Add(-time.Second))
	if _, err := (&wsWriter{conn: conn, mu: &sync.Mutex{}}).Write([]byte("data")); err != nil {
		t.Fatalf("Write after an expired deadline: %v", err)
	}
}

// An image without ca-certificates still has roots.
func TestEmbeddedRootsWhenTheSystemHasNone(t *testing.T) {
	if os.Getenv("ACORN_NO_SYSTEM_ROOTS") == "1" {
		roots, err := certPool("")
		if err != nil {
			t.Fatal(err)
		}
		if roots.Equal(x509.NewCertPool()) {
			t.Fatal("no root certificates")
		}
		return
	}
	cmd := exec.Command(os.Args[0], "-test.run=^TestEmbeddedRootsWhenTheSystemHasNone$")
	cmd.Env = append(os.Environ(), "ACORN_NO_SYSTEM_ROOTS=1",
		"SSL_CERT_FILE=/nonexistent", "SSL_CERT_DIR=/nonexistent")
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("%v: %s", err, out)
	}
}
