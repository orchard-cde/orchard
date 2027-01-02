package agent

import (
	"bytes"
	"io"
	"net"
	"strconv"
	"syscall"
	"testing"
	"time"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

func tcpEchoServer(t *testing.T) (string, uint32) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	t.Cleanup(func() { _ = ln.Close() })
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}()
		}
	}()
	host, portStr, _ := net.SplitHostPort(ln.Addr().String())
	port, _ := strconv.Atoi(portStr)
	return host, uint32(port)
}

func TestTcpEchoHalfClose(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	host, port := tcpEchoServer(t)
	const sid = 1
	s.send(sid, &protocol.OpenTcp{Host: host, Port: port})
	s.expect(t, protocol.TypeOpenOK, sid)

	c := &clientIO{s: s, streamID: sid}
	if _, err := c.Write([]byte("ping")); err != nil {
		t.Fatalf("Write: %v", err)
	}
	s.closeWrite(sid)
	got, err := io.ReadAll(c)
	if err != nil {
		t.Fatalf("ReadAll: %v", err)
	}
	if string(got) != "ping" {
		t.Fatalf("echo = %q, want %q", got, "ping")
	}
}

func TestTcpDialFailureDoesNotAffectOtherStream(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	// A port nobody listens on.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	closedPort := uint32(ln.Addr().(*net.TCPAddr).Port)
	_ = ln.Close()

	s.send(1, &protocol.OpenTcp{Host: "127.0.0.1", Port: closedPort})
	f := s.expect(t, protocol.TypeOpenErr, 1)
	var oe protocol.OpenErr
	if err := protocol.Unmarshal(f.Payload, &oe); err != nil {
		t.Fatalf("Unmarshal OpenErr: %v", err)
	}
	if oe.Code != protocol.CodeUnsupported || oe.Message == "" {
		t.Fatalf("OpenErr = %+v, want unsupported with message", oe)
	}

	host, port := tcpEchoServer(t)
	s.send(3, &protocol.OpenTcp{Host: host, Port: port})
	s.expect(t, protocol.TypeOpenOK, 3)
	c := &clientIO{s: s, streamID: 3}
	_, _ = c.Write([]byte("second"))
	s.closeWrite(3)
	got, err := io.ReadAll(c)
	if err != nil {
		t.Fatalf("ReadAll: %v", err)
	}
	if string(got) != "second" {
		t.Fatalf("echo = %q, want %q", got, "second")
	}
}

func TestTcpInvalidTarget(t *testing.T) {
	cases := []protocol.OpenTcp{
		{Host: "", Port: 80},
		{Host: "127.0.0.1", Port: 0},
		{Host: "127.0.0.1", Port: 65536},
	}
	for i, req := range cases {
		s := startTestSession(t)
		s.send(1, &req)
		f := s.expect(t, protocol.TypeOpenErr, 1)
		var oe protocol.OpenErr
		if err := protocol.Unmarshal(f.Payload, &oe); err != nil {
			t.Fatalf("case %d Unmarshal OpenErr: %v", i, err)
		}
		if oe.Code != protocol.CodeUnsupported {
			t.Fatalf("case %d OpenErr code = %d, want %d", i, oe.Code, protocol.CodeUnsupported)
		}
		s.stop()
	}
}

// tcpTarget runs handle for each connection to a loopback listener.
func tcpTarget(t *testing.T, handle func(*net.TCPConn)) uint32 {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	t.Cleanup(func() { _ = ln.Close() })
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go handle(conn.(*net.TCPConn))
		}
	}()
	return uint32(ln.Addr().(*net.TCPAddr).Port)
}

func (s *testSession) tcp(t *testing.T, id, port uint32) {
	t.Helper()
	s.send(id, &protocol.OpenTcp{Host: "127.0.0.1", Port: port})
	s.await(t, id, protocol.TypeOpenOK)
}

func TestNoWindowIsSentAtOpen(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	_, port := tcpEchoServer(t)
	for i, open := range []protocol.Message{
		&protocol.OpenSftp{},
		&protocol.OpenTcp{Host: "127.0.0.1", Port: port},
		&protocol.OpenExec{Command: "sleep 30"},
	} {
		id := uint32(2*i + 1)
		s.send(id, open)
		f, err := s.next()
		if err != nil || f.Header.Type != protocol.TypeOpenOK || f.Header.StreamID != id {
			t.Fatalf("first frame for %d = %s on %d, %v; want OPEN_OK", id, f.Header.Type, f.Header.StreamID, err)
		}
	}
}

// A gateway that honours the window moves far more than one window of data.
func TestTcpLargeEchoHonouringWindow(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	_, port := tcpEchoServer(t)
	s.tcp(t, 1, port)

	const total = 4 << 20
	sent, received, budget := 0, 0, protocol.InitialWindow
	for received < total {
		for sent < total && budget > overhead {
			n := min(32<<10, budget-overhead, total-sent)
			s.data(1, bytes.Repeat([]byte{'a'}, n))
			sent += n
			budget -= n + overhead
		}
		f, err := s.next()
		if err != nil {
			t.Fatalf("after %d of %d bytes: %v", received, total, err)
		}
		switch f.Header.Type {
		case protocol.TypeData:
			received += len(f.Payload)
			s.send(1, &protocol.Window{Budget: uint32(len(f.Payload) + overhead)})
		case protocol.TypeWindow:
			var w protocol.Window
			decode(t, f, &w)
			budget += int(w.Budget)
		default:
			t.Fatalf("unexpected %s", f.Header.Type)
		}
	}
}

func TestTcpCompletesAfterBothDirectionsEnd(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	_, port := tcpEchoServer(t)
	s.tcp(t, 1, port)
	s.data(1, []byte("ping"))
	s.closeWrite(1)
	s.closeWrite(1)
	r := s.finish(t, 1)
	if r.stdout.String() != "ping" || r.exit != noExit || r.last() != protocol.TypeClose ||
		r.types[len(r.types)-2] != protocol.TypeCloseWrite {
		t.Fatalf("stdout %q, frames %v; want ping, CLOSE_WRITE, CLOSE", r.stdout.String(), r.types)
	}
}

func TestTcpDataAfterTargetClosed(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	port := tcpTarget(t, func(c *net.TCPConn) { _ = c.Close() })
	s.tcp(t, 1, port)
	s.await(t, 1, protocol.TypeCloseWrite)
	// The first write after the close may succeed; later ones cannot.
	for i := 0; i < 4; i++ {
		s.data(1, []byte("late"))
		time.Sleep(50 * time.Millisecond)
	}
	s.closeWrite(1)
	if r := s.finish(t, 1); r.last() != protocol.TypeClose {
		t.Fatalf("frames = %v, want CLOSE", r.types)
	}
	s.assertAlive(t, 3)
}

func TestTcpResetSendsStreamError(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	port := tcpTarget(t, func(c *net.TCPConn) {
		_, _ = c.Read(make([]byte, 1))
		_ = c.SetLinger(0)
		_ = c.Close()
	})
	s.tcp(t, 1, port)
	s.data(1, []byte("x"))
	if r := s.finish(t, 1); r.last() != protocol.TypeStreamErr {
		t.Fatalf("frames = %v, want STREAM_ERR", r.types)
	}
	s.assertAlive(t, 3)
}

func TestTcpCloseOfIdleTarget(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	closed := make(chan struct{})
	port := tcpTarget(t, func(c *net.TCPConn) {
		_, _ = io.Copy(io.Discard, c)
		close(closed)
	})
	s.tcp(t, 1, port)
	s.closeStream(1)
	s.await(t, 1, protocol.TypeClose)
	s.assertAlive(t, 3)
	s.assertAlive(t, 5)
	select {
	case <-closed:
	case <-time.After(deadline):
		t.Fatal("the target connection stayed open")
	}
}

// A CLOSE right behind the data must not lose what was sent before CLOSE_WRITE.
func TestTcpCloseFlushesEndedInput(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	got := make(chan string, 1)
	port := tcpTarget(t, func(c *net.TCPConn) {
		b, _ := io.ReadAll(c)
		got <- string(b)
	})
	s.tcp(t, 1, port)
	s.data(1, []byte("last words"))
	s.closeWrite(1)
	s.closeStream(1)
	select {
	case b := <-got:
		if b != "last words" {
			t.Fatalf("target got %q", b)
		}
	case <-time.After(deadline):
		t.Fatal("target saw no end of input")
	}
}

// blackhole returns a loopback port on which further connects hang, because
// the accept queue of a listener that never accepts is full.
func blackhole(t *testing.T) uint32 {
	t.Helper()
	fd, err := syscall.Socket(syscall.AF_INET, syscall.SOCK_STREAM, 0)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = syscall.Close(fd) })
	if err := syscall.Bind(fd, &syscall.SockaddrInet4{Addr: [4]byte{127, 0, 0, 1}}); err != nil {
		t.Fatal(err)
	}
	if err := syscall.Listen(fd, 0); err != nil {
		t.Fatal(err)
	}
	sa, err := syscall.Getsockname(fd)
	if err != nil {
		t.Fatal(err)
	}
	port := sa.(*syscall.SockaddrInet4).Port
	for i := 0; i < 8; i++ {
		c, err := net.DialTimeout("tcp", "127.0.0.1:"+strconv.Itoa(port), 200*time.Millisecond)
		if err != nil {
			return uint32(port)
		}
		t.Cleanup(func() { _ = c.Close() })
	}
	t.Skip("this kernel does not drop connects to a full accept queue")
	return 0
}

func TestTcpSlowDialDoesNotBlockOtherStreams(t *testing.T) {
	port := blackhole(t)
	s := startTestSession(t)
	defer s.stop()
	start := time.Now()
	s.send(1, &protocol.OpenTcp{Host: "127.0.0.1", Port: port})
	s.data(1, []byte("early"))
	s.assertAlive(t, 3)
	if d := time.Since(start); d > 3*time.Second {
		t.Fatalf("a pending dial held up another open for %v", d)
	}
	// CLOSE while the open is pending releases it.
	s.closeStream(1)
	s.await(t, 1, protocol.TypeClose)
	if d := time.Since(start); d > 5*time.Second {
		t.Fatalf("CLOSE did not cancel the dial: %v", d)
	}
}
