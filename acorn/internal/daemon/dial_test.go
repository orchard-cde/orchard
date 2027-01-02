package daemon

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/pem"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
	"github.com/orchard-cde/orchard/acorn/internal/agent"
	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

const testSecret = "super-secret-256-bit-value-do-not-log"

func testConfig(url string) Config {
	return Config{
		URL:     url,
		GroveID: "11111111-2222-3333-4444-555555555555",
		Secret:  testSecret,
	}
}

func writeCA(t *testing.T, server *httptest.Server) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "ca.pem")
	pemBytes := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: server.Certificate().Raw})
	if err := os.WriteFile(path, pemBytes, 0600); err != nil {
		t.Fatal(err)
	}
	return path
}

// tlsWsServer starts a TLS server that upgrades /acorn/v1/connect to WebSocket
// and calls onConn for each upgraded connection.
func tlsWsServer(t *testing.T, onConn func(*websocket.Conn, *http.Request)) (*httptest.Server, string) {
	t.Helper()
	upgrader := websocket.Upgrader{}
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/acorn/v1/connect" {
			http.NotFound(w, r)
			return
		}
		conn, err := upgrader.Upgrade(w, r, nil)
		if err != nil {
			return
		}
		defer conn.Close()
		onConn(conn, r)
	}))
	t.Cleanup(srv.Close)
	return srv, "wss" + strings.TrimPrefix(srv.URL, "https") + "/acorn/v1/connect"
}

func expectedAuth(cfg Config) string {
	return "Basic " + base64.StdEncoding.EncodeToString([]byte(cfg.GroveID+":"+cfg.Secret))
}

func TestDaemonConnectsWithBasicAuthAndRejectsUntrustedCert(t *testing.T) {
	var mu sync.Mutex
	var headers []string
	var hellos int
	srv, wsURL := tlsWsServer(t, func(conn *websocket.Conn, r *http.Request) {
		mu.Lock()
		headers = append(headers, r.Header.Get("Authorization"))
		mu.Unlock()
		// Act as the gateway: send HELLO and wait for HELLO_OK.
		payload, _ := protocol.Marshal(&protocol.Hello{Version: protocol.Version, GatewayBuild: "test"})
		wire, _ := protocol.EncodeFrame(protocol.NewFrame(protocol.TypeHello, 0, payload))
		_ = conn.WriteMessage(websocket.BinaryMessage, wire)
		_, _, err := conn.ReadMessage()
		if err == nil {
			mu.Lock()
			hellos++
			mu.Unlock()
		}
	})

	cfg := testConfig(wsURL)
	cfg.CAFile = writeCA(t, srv)
	var logBuf bytes.Buffer
	logger := slog.New(slog.NewTextHandler(&logBuf, nil))
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	r := &Runner{
		Config:       cfg,
		Info:         agent.Info{AgentVersion: "test", OS: "linux", Arch: "amd64"},
		Logger:       logger,
		PingInterval: time.Second,
		Sleep: func(ctx context.Context, d time.Duration) error {
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-time.After(10 * time.Millisecond):
				return nil
			}
		},
	}
	err := r.Run(ctx)
	if !errors.Is(err, context.DeadlineExceeded) && !errors.Is(err, context.Canceled) {
		t.Fatalf("Run: %v", err)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(headers) == 0 || hellos == 0 {
		t.Fatalf("got %d connections and %d handshakes, want >=1", len(headers), hellos)
	}
	for _, h := range headers {
		if h != expectedAuth(cfg) {
			t.Fatalf("Authorization = %q, want %q", h, expectedAuth(cfg))
		}
	}
	if strings.Contains(logBuf.String(), testSecret) || strings.Contains(logBuf.String(), base64.StdEncoding.EncodeToString([]byte(cfg.GroveID+":"+testSecret))) {
		t.Fatalf("secret leaked in logs: %s", logBuf.String())
	}

	// Same TLS server without caFile must be refused.
	untrusted := testConfig(wsURL)
	conn, resp, err := (&Runner{Config: untrusted}).dial(context.Background())
	if err == nil {
		_ = conn.Close()
		t.Fatal("dial with untrusted CA succeeded")
	}
	if resp != nil {
		_ = resp.Body.Close()
	}
	if !strings.Contains(err.Error(), "certificate") {
		t.Fatalf("dial error = %v, want certificate error", err)
	}
}

func TestDaemonReconnectsAfterServerCloses(t *testing.T) {
	var mu sync.Mutex
	connections := 0
	srv, wsURL := tlsWsServer(t, func(conn *websocket.Conn, r *http.Request) {
		mu.Lock()
		connections++
		mu.Unlock()
		_ = conn.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(websocket.CloseNormalClosure, ""), time.Now().Add(time.Second))
	})
	cfg := testConfig(wsURL)
	cfg.CAFile = writeCA(t, srv)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	r := &Runner{
		Config: cfg,
		Info:   agent.Info{AgentVersion: "test"},
		Sleep:  func(ctx context.Context, d time.Duration) error { return nil },
	}
	_ = r.Run(ctx)
	mu.Lock()
	defer mu.Unlock()
	if connections < 2 {
		t.Fatalf("connections = %d, want >= 2 (reconnect)", connections)
	}
}

func TestDaemonBackoffAfter401(t *testing.T) {
	var mu sync.Mutex
	var delays []time.Duration
	var statuses []int
	var logBuf bytes.Buffer
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	r := &Runner{
		Config: testConfig("wss://gateway.example:8443/acorn/v1/connect"),
		Logger: slog.New(slog.NewTextHandler(&logBuf, nil)),
		Dial: func(ctx context.Context, cfg Config) (*websocket.Conn, *http.Response, error) {
			mu.Lock()
			statuses = append(statuses, http.StatusUnauthorized)
			mu.Unlock()
			return nil, &http.Response{
				StatusCode: http.StatusUnauthorized,
				Status:     "401 Unauthorized",
				Body:       http.NoBody,
			}, errors.New("websocket: bad handshake")
		},
		Sleep: func(ctx context.Context, d time.Duration) error {
			mu.Lock()
			delays = append(delays, d)
			done := len(delays) >= 7
			mu.Unlock()
			if done {
				cancel()
				return ctx.Err()
			}
			return nil
		},
	}
	_ = r.Run(ctx)
	mu.Lock()
	defer mu.Unlock()
	if len(delays) < 7 {
		t.Fatalf("delays = %v, want 7", delays)
	}
	// With injected Rand=nil the jitter keeps each delay within [0.75*d, d].
	bounds := []time.Duration{time.Second, 2 * time.Second, 4 * time.Second, 8 * time.Second, 16 * time.Second, 32 * time.Second, 60 * time.Second}
	for i, want := range bounds {
		if delays[i] < want*3/4 || delays[i] > want {
			t.Fatalf("delay[%d] = %v, want within [0.75*%v, %v]", i, delays[i], want, want)
		}
	}
	if len(statuses) < 7 {
		t.Fatalf("dials = %d, want >= 7", len(statuses))
	}
	if strings.Contains(logBuf.String(), testSecret) || strings.Contains(logBuf.String(), base64.StdEncoding.EncodeToString([]byte(r.Config.GroveID+":"+testSecret))) {
		t.Fatalf("secret leaked in logs: %s", logBuf.String())
	}
}

func TestDaemonDetectsDeadLinkByPing(t *testing.T) {
	var mu sync.Mutex
	connections := 0
	// Server upgrades and reads but never replies to pings; the read deadline
	// must expire and trigger a reconnect.
	srv, wsURL := tlsWsServer(t, func(conn *websocket.Conn, r *http.Request) {
		mu.Lock()
		connections++
		mu.Unlock()
		conn.SetPingHandler(func(string) error { return nil })
		for {
			if _, _, err := conn.ReadMessage(); err != nil {
				return
			}
		}
	})
	cfg := testConfig(wsURL)
	cfg.CAFile = writeCA(t, srv)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	r := &Runner{
		Config:       cfg,
		Info:         agent.Info{AgentVersion: "test"},
		PingInterval: 30 * time.Millisecond,
		Sleep:        func(ctx context.Context, d time.Duration) error { return nil },
	}
	_ = r.Run(ctx)
	mu.Lock()
	defer mu.Unlock()
	if connections < 2 {
		t.Fatalf("connections = %d, want >= 2 after dead link", connections)
	}
}
