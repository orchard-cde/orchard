package agent

import (
	"bytes"
	"os"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

const noExit = -1

// streamResult is everything the agent sent on one stream up to its last frame.
type streamResult struct {
	stdout, stderr bytes.Buffer
	exit           int
	types          []protocol.FrameType
}

func (r *streamResult) last() protocol.FrameType { return r.types[len(r.types)-1] }

// await skips frames until one of the given type arrives on the stream.
func (s *testSession) await(t *testing.T, id uint32, typ protocol.FrameType) protocol.Frame {
	t.Helper()
	for {
		f, err := s.next()
		if err != nil {
			t.Fatalf("waiting for %s on %d: %v", typ, id, err)
		}
		if f.Header.StreamID == id && f.Header.Type == typ {
			return f
		}
	}
}

// finish reads the stream to its CLOSE, STREAM_ERR or OPEN_ERR, returning
// window for everything it takes.
func (s *testSession) finish(t *testing.T, id uint32) *streamResult {
	t.Helper()
	r := &streamResult{exit: noExit}
	for {
		f, err := s.next()
		if err != nil {
			t.Fatalf("stream %d did not finish: %v (frames %v, stdout %d bytes)", id, err, r.types, r.stdout.Len())
		}
		if f.Header.StreamID != id || f.Header.Type == protocol.TypeWindow {
			continue
		}
		r.types = append(r.types, f.Header.Type)
		switch f.Header.Type {
		case protocol.TypeData, protocol.TypeStderr:
			if f.Header.Type == protocol.TypeData {
				r.stdout.Write(f.Payload)
			} else {
				r.stderr.Write(f.Payload)
			}
			s.send(id, &protocol.Window{Budget: uint32(len(f.Payload) + overhead)})
		case protocol.TypeExit:
			var e protocol.Exit
			decode(t, f, &e)
			r.exit = int(e.Status)
		case protocol.TypeClose, protocol.TypeStreamErr, protocol.TypeOpenErr:
			return r
		}
	}
}

// readUntil reads DATA on the stream until it matches, returning the first group.
func (s *testSession) readUntil(t *testing.T, id uint32, pattern string) string {
	t.Helper()
	re := regexp.MustCompile(pattern)
	var buf bytes.Buffer
	for {
		f, err := s.next()
		if err != nil {
			t.Fatalf("waiting for %q on %d: %v; got %q", pattern, id, err, buf.String())
		}
		if f.Header.StreamID != id {
			continue
		}
		switch f.Header.Type {
		case protocol.TypeData:
			buf.Write(f.Payload)
			if m := re.FindStringSubmatch(buf.String()); m != nil {
				return m[len(m)-1]
			}
		case protocol.TypeExit, protocol.TypeClose, protocol.TypeStreamErr, protocol.TypeOpenErr:
			t.Fatalf("stream %d ended with %s before %q; got %q", id, f.Header.Type, pattern, buf.String())
		}
	}
}

func (s *testSession) exec(t *testing.T, id uint32, command string) {
	t.Helper()
	s.send(id, &protocol.OpenExec{Command: command})
	s.await(t, id, protocol.TypeOpenOK)
}

func (s *testSession) shell(t *testing.T, id uint32) {
	t.Helper()
	s.send(id, &protocol.OpenShell{Term: "xterm", Cols: 80, Rows: 24})
	s.await(t, id, protocol.TypeOpenOK)
}

// assertAlive proves that the session still serves a new stream.
func (s *testSession) assertAlive(t *testing.T, id uint32) {
	t.Helper()
	s.send(id, &protocol.OpenSftp{})
	s.await(t, id, protocol.TypeOpenOK)
}

func eventually(t *testing.T, what string, ok func() bool) {
	t.Helper()
	until := time.Now().Add(5 * time.Second)
	for !ok() {
		if time.Now().After(until) {
			t.Fatal(what)
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// running reports whether the process exists and is not a zombie.
func running(pid int) bool {
	stat, err := os.ReadFile("/proc/" + strconv.Itoa(pid) + "/stat")
	if err != nil {
		return false
	}
	_, after, _ := strings.Cut(string(stat), ") ")
	return !strings.HasPrefix(after, "Z")
}

func pidFrom(t *testing.T, text string) int {
	t.Helper()
	pid, err := strconv.Atoi(text)
	if err != nil || pid <= 1 {
		t.Fatalf("pid = %q", text)
	}
	return pid
}

func openFDs(t *testing.T) int {
	t.Helper()
	entries, err := os.ReadDir("/proc/self/fd")
	if err != nil {
		t.Fatal(err)
	}
	return len(entries)
}

func kill(pid int) { _ = syscall.Kill(pid, syscall.SIGKILL) }
