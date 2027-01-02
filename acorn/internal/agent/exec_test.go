package agent

import (
	"io"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"testing"
	"time"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

func TestExecExitStatus(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.exec(t, 1, "echo out; echo err >&2; exit 7")
	r := s.finish(t, 1)
	if r.exit != 7 || r.stdout.String() != "out\n" || r.stderr.String() != "err\n" {
		t.Fatalf("exit %d, stdout %q, stderr %q", r.exit, r.stdout.String(), r.stderr.String())
	}
	n := len(r.types)
	if r.last() != protocol.TypeClose || r.types[n-2] != protocol.TypeExit {
		t.Fatalf("frames = %v, want EXIT then CLOSE last", r.types)
	}
}

func TestExecStdinEOF(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	// Sent without waiting for OPEN_OK, and CLOSE_WRITE repeated.
	s.send(1, &protocol.OpenExec{Command: "cat"})
	s.data(1, []byte("hello"))
	s.closeWrite(1)
	s.closeWrite(1)
	r := s.finish(t, 1)
	if r.exit != 0 || r.stdout.String() != "hello" {
		t.Fatalf("exit %d, stdout %q", r.exit, r.stdout.String())
	}
	// Late frames for the finished stream.
	s.data(1, []byte("late"))
	s.closeWrite(1)
	s.assertAlive(t, 3)
}

func TestExecOutputIsNotTruncated(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.exec(t, 1, "head -c 1000000 /dev/zero")
	if r := s.finish(t, 1); r.exit != 0 || r.stdout.Len() != 1000000 {
		t.Fatalf("exit %d with %d bytes, want 0 with 1000000", r.exit, r.stdout.Len())
	}
}

func TestExecDrainsBackgroundOutput(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.exec(t, 1, "(sleep 0.3; echo later) & echo now")
	if r := s.finish(t, 1); r.stdout.String() != "now\nlater\n" {
		t.Fatalf("stdout = %q", r.stdout.String())
	}
}

func TestExecSignalExitStatus(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.exec(t, 1, "kill -KILL $$")
	if r := s.finish(t, 1); r.exit != 137 {
		t.Fatalf("exit = %d, want 137", r.exit)
	}
}

func TestSignalKillsProcessGroup(t *testing.T) {
	for _, tc := range []struct {
		name   string
		status int
	}{{"TERM", 143}, {"KILL", 137}} {
		t.Run(tc.name, func(t *testing.T) {
			s := startTestSession(t)
			defer s.stop()
			s.exec(t, 1, "sleep 30 & echo pid=$!.; wait")
			child := pidFrom(t, s.readUntil(t, 1, `pid=(\d+)\.`))
			s.send(1, &protocol.Signal{Name: tc.name})
			if r := s.finish(t, 1); r.exit != tc.status {
				t.Fatalf("exit = %d, want %d", r.exit, tc.status)
			}
			eventually(t, "child survived the signal", func() bool { return !running(child) })
		})
	}
}

func TestSignalsThatCannotBeDeliveredAreIgnored(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.exec(t, 1, "read x; echo $x")
	s.send(1, &protocol.Signal{Name: "NOSUCH"})
	s.data(1, []byte("still here\n"))
	if r := s.finish(t, 1); r.stdout.String() != "still here\n" {
		t.Fatalf("stdout = %q", r.stdout.String())
	}
	s.send(1, &protocol.Signal{Name: "INT"}) // after exit
	s.assertAlive(t, 3)
}

func TestCloseKillsProcessGroup(t *testing.T) {
	for _, end := range []string{"close", "stream_err"} {
		t.Run(end, func(t *testing.T) {
			s := startTestSession(t)
			defer s.stop()
			s.exec(t, 1, "sleep 30 & echo pid=$!.; wait")
			child := pidFrom(t, s.readUntil(t, 1, `pid=(\d+)\.`))
			if end == "close" {
				s.closeStream(1)
				if r := s.finish(t, 1); r.exit != noExit || r.last() != protocol.TypeClose {
					t.Fatalf("frames = %v, want only CLOSE", r.types)
				}
			} else {
				s.send(1, &protocol.StreamErr{Code: 2, Message: "gone"})
			}
			eventually(t, "child survived", func() bool { return !running(child) })
			// Late frames of every kind.
			s.data(1, []byte("x"))
			s.send(1, &protocol.Window{Budget: 1})
			s.send(1, &protocol.Winch{Cols: 1, Rows: 1})
			s.send(1, &protocol.Signal{Name: "INT"})
			s.send(1, &protocol.Exit{})
			s.closeWrite(1)
			s.closeStream(1)
			s.assertAlive(t, 3)
		})
	}
}

func TestOpenExecThenImmediateClose(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	id := uint32(1)
	for i := 0; i < 30; i++ {
		s.send(id, &protocol.OpenExec{Command: "sleep 30"})
		s.closeStream(id)
		s.await(t, id, protocol.TypeClose)
		id += 2
	}
	s.assertAlive(t, id)
}

func TestInboundWindowOverrunResetsOnlyTheStream(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.exec(t, 1, "sleep 30")
	s.data(1, make([]byte, protocol.InitialWindow+1))
	if r := s.finish(t, 1); r.last() != protocol.TypeStreamErr {
		t.Fatalf("frames = %v, want STREAM_ERR", r.types)
	}
	s.data(1, []byte("x"))
	s.assertAlive(t, 3)
}

// A program that never reads stdin must not hold up anyone else.
func TestStalledStdinDoesNotBlockOtherStreams(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.exec(t, 1, "sleep 30")
	// Eight frames whose charges add up to exactly the window.
	chunk := make([]byte, 32<<10-overhead)
	for sent := 0; sent < protocol.InitialWindow; sent += len(chunk) + overhead {
		s.data(1, chunk)
	}
	s.exec(t, 3, "echo ok")
	if r := s.finish(t, 3); r.stdout.String() != "ok\n" {
		t.Fatalf("stdout = %q", r.stdout.String())
	}
	s.closeStream(1)
	s.await(t, 1, protocol.TypeClose)
}

func TestExecEnvAndCwd(t *testing.T) {
	home, dir := t.TempDir(), t.TempDir()
	t.Setenv("HOME", home)
	s := startTestSession(t)
	defer s.stop()
	s.send(1, &protocol.OpenExec{Command: `echo "$FOO $HOME"; pwd`, Env: map[string]string{"FOO": "bar"}, Cwd: dir})
	if r := s.finish(t, 1); r.stdout.String() != "bar "+home+"\n"+dir+"\n" {
		t.Fatalf("stdout = %q", r.stdout.String())
	}
	s.exec(t, 3, "pwd")
	if r := s.finish(t, 3); r.stdout.String() != home+"\n" {
		t.Fatalf("default cwd = %q, want %q", r.stdout.String(), home)
	}
	s.send(5, &protocol.OpenExec{Command: "pwd", Cwd: filepath.Join(dir, "missing")})
	if r := s.finish(t, 5); r.stdout.String() != home+"\n" {
		t.Fatalf("cwd for a missing directory = %q, want %q", r.stdout.String(), home)
	}
}

func TestSessionEndLeavesNothingBehind(t *testing.T) {
	// Started before the baseline: the target outlives the session. It must
	// not echo with io.Copy, which keeps splice pipes around.
	ln := tcpTarget(t, func(c *net.TCPConn) {
		defer c.Close()
		_, _ = io.Copy(io.Discard, c)
	})
	// The first session settles lazily created runtime goroutines and fds.
	startTestSession(t).stop()
	time.Sleep(50 * time.Millisecond)
	goroutines, fds := runtime.NumGoroutine(), openFDs(t)

	ticks := filepath.Join(t.TempDir(), "ticks")
	s := startTestSession(t)
	s.exec(t, 1, "echo pid=$$.; while :; do echo . >>"+ticks+"; sleep 0.02; done")
	loop := pidFrom(t, s.readUntil(t, 1, `pid=(\d+)\.`))
	s.shell(t, 3)
	s.data(3, []byte("echo pid=$$.\n"))
	shell := pidFrom(t, s.readUntil(t, 3, `pid=(\d+)\.`))
	s.assertAlive(t, 5)
	s.send(7, &protocol.OpenTcp{Host: "127.0.0.1", Port: ln})
	s.await(t, 7, protocol.TypeOpenOK)
	s.stop()

	// Serve has returned, so nothing may still be running.
	before, _ := os.ReadFile(ticks)
	time.Sleep(100 * time.Millisecond)
	after, _ := os.ReadFile(ticks)
	if len(after) != len(before) {
		t.Errorf("exec loop still writing after Serve returned: %d then %d bytes", len(before), len(after))
	}
	eventually(t, "exec process left", func() bool { return !running(loop) })
	eventually(t, "shell process left", func() bool { return !running(shell) })
	eventually(t, "goroutines left", func() bool { return runtime.NumGoroutine() <= goroutines })
	// The echo server's accepted connection closes once it sees EOF.
	eventually(t, "file descriptors left", func() bool { return openFDs(t) <= fds })
}
