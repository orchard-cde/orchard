package agent

import (
	"io"
	"net"
	"strconv"
	"testing"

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
