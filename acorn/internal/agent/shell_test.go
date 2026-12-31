package agent

import (
	"strings"
	"testing"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

func TestShellSizeAndTerm(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.send(1, &protocol.OpenShell{Term: "vt220", Cols: 100, Rows: 40})
	s.data(1, []byte("echo \"size=$(stty size) term=$TERM.\"\n"))
	if got := s.readUntil(t, 1, `size=(\d+ \d+ term=\w+)\.`); got != "40 100 term=vt220" {
		t.Fatalf("got %q", got)
	}
}

func TestShellWinch(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.shell(t, 1)
	s.data(1, []byte("echo \"size=$(stty size).\"\n"))
	if got := s.readUntil(t, 1, `size=(\d+ \d+)\.`); got != "24 80" {
		t.Fatalf("size = %q, want 24 80", got)
	}
	s.send(1, &protocol.Winch{Cols: 100, Rows: 40})
	s.data(1, []byte("echo \"new=$(stty size).\"\n"))
	if got := s.readUntil(t, 1, `new=(\d+ \d+)\.`); got != "40 100" {
		t.Fatalf("size = %q, want 40 100", got)
	}
}

func TestShellExitStatus(t *testing.T) {
	for command, want := range map[string]int{"exit 3\n": 3, "kill -KILL $$\n": 137} {
		s := startTestSession(t)
		// DATA right behind the open.
		s.send(1, &protocol.OpenShell{Term: "xterm", Cols: 80, Rows: 24})
		s.data(1, []byte(command))
		r := s.finish(t, 1)
		if r.exit != want || r.last() != protocol.TypeClose || r.types[len(r.types)-2] != protocol.TypeExit {
			t.Errorf("%q: exit %d, frames %v; want %d, EXIT, CLOSE", command, r.exit, r.types, want)
		}
		s.stop()
	}
}

func TestShellCloseWriteSendsEOF(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.shell(t, 1)
	s.data(1, []byte("sleep 0.5; echo after-$((1+1))\n"))
	s.closeWrite(1)
	s.closeWrite(1)
	s.send(1, &protocol.Winch{Cols: 90, Rows: 30})
	s.readUntil(t, 1, `after-2`)
	if r := s.finish(t, 1); r.exit != 0 {
		t.Fatalf("exit = %d, want 0", r.exit)
	}
	s.assertAlive(t, 3)
}

func TestExitedShellsReleaseTheirPTY(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	run := func(id uint32) {
		s.shell(t, id)
		s.data(id, []byte("exit\n"))
		s.finish(t, id)
	}
	run(1)
	before := openFDs(t)
	for id := uint32(3); id < 23; id += 2 {
		run(id)
	}
	eventually(t, "file descriptors accumulate", func() bool { return openFDs(t) <= before+1 })
}

// A job still holding the terminal must not hold back the exit status.
func TestShellExitsDespiteBackgroundHolder(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.shell(t, 1)
	s.data(1, []byte("(trap '' HUP; sleep 30) & echo pid=$!.; exit 0\n"))
	child := pidFrom(t, s.readUntil(t, 1, `pid=(\d+)\.`))
	defer kill(child)
	if r := s.finish(t, 1); r.exit != 0 {
		t.Fatalf("exit = %d", r.exit)
	}
}

func TestCloseKillsShellJobs(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.shell(t, 1)
	// A foreground job that ignores the hangup.
	s.data(1, []byte("sh -c 'trap \"\" HUP; echo pid=$$.; exec sleep 30'\n"))
	child := pidFrom(t, s.readUntil(t, 1, `pid=(\d+)\.`))
	defer kill(child)
	s.closeStream(1)
	s.await(t, 1, protocol.TypeClose)
	eventually(t, "foreground job survived CLOSE", func() bool { return !running(child) })
}

func TestShellEnvAndCwd(t *testing.T) {
	home, dir := t.TempDir(), t.TempDir()
	t.Setenv("HOME", home)
	s := startTestSession(t)
	defer s.stop()
	s.send(1, &protocol.OpenShell{Term: "xterm", Cols: 80, Rows: 24, Env: map[string]string{"FOO": "bar"}, Cwd: dir})
	s.data(1, []byte("echo \"v=$FOO:$PWD.\"\n"))
	if got := s.readUntil(t, 1, `v=(bar:\S*)\.`); got != "bar:"+dir {
		t.Fatalf("got %q, want %q", got, "bar:"+dir)
	}
	s.shell(t, 3)
	s.data(3, []byte("echo \"d=$(pwd).\"\n"))
	if got := s.readUntil(t, 3, `d=(/\S*)\.`); got != home {
		t.Fatalf("default cwd = %q, want %q", got, home)
	}
}

func TestShellRunsCommandOnPTY(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.send(1, &protocol.OpenShell{Term: "vt220", Cols: 100, Rows: 40, Command: `tty; echo "size=$(stty size) term=$TERM"; exit 3`})
	r := s.finish(t, 1)
	out := r.stdout.String()
	if !strings.Contains(out, "/dev/pts/") || !strings.Contains(out, "size=40 100 term=vt220") {
		t.Errorf("output %q", out)
	}
	if r.exit != 3 || r.last() != protocol.TypeClose || r.types[len(r.types)-2] != protocol.TypeExit {
		t.Errorf("exit %d, frames %v; want 3, EXIT, CLOSE", r.exit, r.types)
	}
}
