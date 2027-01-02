package daemon

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"math/rand"
	"net"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
	"github.com/orchard-cde/orchard/acorn/internal/agent"
	// Images without ca-certificates still need to reach the gateway.
	_ "golang.org/x/crypto/x509roots/fallback"
)

const (
	defaultMinBackoff   = time.Second
	defaultMaxBackoff   = 60 * time.Second
	defaultPingInterval = 30 * time.Second
	// A session must last this long before the backoff starts over: a gateway
	// that accepts and then drops is not a healthy one.
	stableAfter = 30 * time.Second
)

// Runner holds the daemon's connection loop and its injectable dependencies.
type Runner struct {
	Config Config
	Info   agent.Info
	Logger *slog.Logger

	// Dial opens one WebSocket connection. Defaults to a wss dialer with the
	// Basic authorization header built from the config.
	Dial func(ctx context.Context, cfg Config) (*websocket.Conn, *http.Response, error)
	// Now is the clock that times sessions.
	Now   func() time.Time
	Sleep func(ctx context.Context, d time.Duration) error

	MinBackoff   time.Duration
	MaxBackoff   time.Duration
	PingInterval time.Duration
	Rand         *rand.Rand
}

func (r *Runner) minBackoff() time.Duration {
	if r.MinBackoff > 0 {
		return r.MinBackoff
	}
	return defaultMinBackoff
}

func (r *Runner) maxBackoff() time.Duration {
	if r.MaxBackoff > 0 {
		return r.MaxBackoff
	}
	return defaultMaxBackoff
}

func (r *Runner) pingInterval() time.Duration {
	if r.PingInterval > 0 {
		return r.PingInterval
	}
	return defaultPingInterval
}

func (r *Runner) logger() *slog.Logger {
	if r.Logger != nil {
		return r.Logger
	}
	return slog.Default()
}

func (r *Runner) sleep(ctx context.Context, d time.Duration) error {
	if r.Sleep != nil {
		return r.Sleep(ctx, d)
	}
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}

// backoff returns a jittered delay in [d, 2*d), capped at MaxBackoff.
func (r *Runner) backoff(attempt int) time.Duration {
	d := r.minBackoff()
	for i := 0; i < attempt; i++ {
		if d >= r.maxBackoff() {
			d = r.maxBackoff()
			break
		}
		d *= 2
		if d > r.maxBackoff() {
			d = r.maxBackoff()
		}
	}
	jitter := 0.25
	var fraction float64
	if r.Rand != nil {
		fraction = r.Rand.Float64()
	} else {
		fraction = rand.Float64()
	}
	// Scale so the result stays within [d/2, d] on average, never above max.
	delay := time.Duration(float64(d) * (1 - jitter + fraction*jitter))
	if delay < 0 {
		delay = 0
	}
	return delay
}

func (r *Runner) now() time.Time {
	if r.Now != nil {
		return r.Now()
	}
	return time.Now()
}

// Run reconnects to the gateway forever until ctx is cancelled. A rejected
// credential or unreachable gateway backs off; a dropped connection ends its
// streams and reconnects.
func (r *Runner) Run(ctx context.Context) error {
	if err := r.Config.Validate(); err != nil {
		return err
	}
	failures := 0
	for {
		if err := ctx.Err(); err != nil {
			return err
		}
		conn, resp, err := r.dial(ctx)
		if err != nil {
			if resp != nil {
				_ = resp.Body.Close()
				r.logger().Warn("gateway rejected connection", "status", resp.StatusCode)
			} else if !errors.Is(err, context.Canceled) {
				r.logger().Warn("gateway dial failed", "error", r.redact(err.Error()))
			}
			if sleepErr := r.sleep(ctx, r.backoff(failures)); sleepErr != nil {
				return sleepErr
			}
			failures++
			continue
		}
		start := r.now()
		r.serve(ctx, conn)
		_ = conn.Close()
		if err := ctx.Err(); err != nil {
			return err
		}
		if r.now().Sub(start) >= stableAfter {
			failures = 0
		}
		if sleepErr := r.sleep(ctx, r.backoff(failures)); sleepErr != nil {
			return sleepErr
		}
		failures++
	}
}

func (r *Runner) dial(ctx context.Context) (*websocket.Conn, *http.Response, error) {
	if r.Dial != nil {
		return r.Dial(ctx, r.Config)
	}
	roots, err := certPool(r.Config.CAFile)
	if err != nil {
		return nil, nil, err
	}
	dialer := websocket.Dialer{
		TLSClientConfig:  &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12},
		HandshakeTimeout: 15 * time.Second,
	}
	header := http.Header{}
	credential := base64.StdEncoding.EncodeToString([]byte(r.Config.GroveID + ":" + r.Config.Secret))
	header.Set("Authorization", "Basic "+credential)
	return dialer.DialContext(ctx, r.Config.URL, header)
}

func certPool(caFile string) (*x509.CertPool, error) {
	roots, err := x509.SystemCertPool()
	if err != nil || roots == nil {
		roots = x509.NewCertPool()
	}
	if caFile != "" {
		pem, err := os.ReadFile(caFile)
		if err != nil {
			return nil, fmt.Errorf("daemon: read CA file: %w", err)
		}
		if !roots.AppendCertsFromPEM(pem) {
			return nil, errors.New("daemon: CA file contains no certificates")
		}
	}
	return roots, nil
}

func (r *Runner) serve(ctx context.Context, conn *websocket.Conn) {
	done := make(chan struct{})
	defer close(done)
	go func() {
		select {
		case <-ctx.Done():
			_ = conn.Close()
		case <-done:
		}
	}()

	var writeMu sync.Mutex
	ping := r.pingInterval()
	conn.SetReadLimit(1 << 22)
	_ = conn.SetReadDeadline(time.Now().Add(2 * ping))
	conn.SetPongHandler(func(string) error {
		return conn.SetReadDeadline(time.Now().Add(2 * ping))
	})
	go func() {
		ticker := time.NewTicker(ping)
		defer ticker.Stop()
		for {
			select {
			case <-done:
				return
			case <-ticker.C:
				// WriteControl runs alongside data writes and has its own
				// deadline. Timing out behind a slow write is not a failure;
				// that write's deadline and the pong deadline cover a dead link.
				err := conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(ping))
				var timeout net.Error
				if err != nil && !(errors.As(err, &timeout) && timeout.Timeout()) {
					_ = conn.Close()
					return
				}
			}
		}
	}()

	writer := &wsWriter{conn: conn, mu: &writeMu, timeout: 2 * ping}
	if err := agent.Serve(ctx, &wsReader{conn: conn}, writer, r.Info); err != nil {
		if !errors.Is(err, io.EOF) && !errors.Is(err, context.Canceled) && !websocket.IsCloseError(err, websocket.CloseNormalClosure, websocket.CloseGoingAway) {
			r.logger().Warn("gateway session ended", "error", r.redact(err.Error()))
		}
	}
}

// redact removes the secret and its common encodings from any logged text.
func (r *Runner) redact(s string) string {
	secret := r.Config.Secret
	if secret == "" {
		return s
	}
	s = strings.ReplaceAll(s, secret, "[REDACTED]")
	if b := base64.StdEncoding.EncodeToString([]byte(secret)); b != "" {
		s = strings.ReplaceAll(s, b, "[REDACTED]")
	}
	if b := base64.StdEncoding.EncodeToString([]byte(r.Config.GroveID + ":" + secret)); b != "" {
		s = strings.ReplaceAll(s, b, "[REDACTED]")
	}
	if b := base64.RawURLEncoding.EncodeToString([]byte(secret)); b != "" {
		s = strings.ReplaceAll(s, b, "[REDACTED]")
	}
	return s
}

// wsReader turns binary WebSocket messages into a byte stream.
type wsReader struct {
	conn *websocket.Conn
	buf  []byte
}

func (r *wsReader) Read(p []byte) (int, error) {
	for len(r.buf) == 0 {
		typ, msg, err := r.conn.ReadMessage()
		if err != nil {
			// The link is gone. Closing releases any stream blocked writing to
			// it, so that the session can end.
			_ = r.conn.Close()
			if errors.Is(err, io.EOF) || websocket.IsCloseError(err, websocket.CloseNormalClosure, websocket.CloseGoingAway) {
				return 0, io.EOF
			}
			return 0, err
		}
		if typ != websocket.BinaryMessage {
			return 0, fmt.Errorf("daemon: expected binary websocket message, got %d", typ)
		}
		r.buf = msg
	}
	n := copy(p, r.buf)
	r.buf = r.buf[n:]
	return n, nil
}

// wsWriter sends each Write as one binary WebSocket message.
type wsWriter struct {
	conn    *websocket.Conn
	mu      *sync.Mutex
	timeout time.Duration
}

func (w *wsWriter) Write(p []byte) (int, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	timeout := w.timeout
	if timeout <= 0 {
		timeout = 2 * defaultPingInterval
	}
	if err := w.conn.SetWriteDeadline(time.Now().Add(timeout)); err != nil {
		return 0, err
	}
	if err := w.conn.WriteMessage(websocket.BinaryMessage, p); err != nil {
		return 0, err
	}
	return len(p), nil
}
