package agent

import (
	"testing"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

// Input is queued as one run of bytes, but WINDOW must still give back what
// each of its frames was charged.
func TestWindowReturnsEveryInputFramesCharge(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.exec(t, 1, "cat >/dev/null")
	charged := 0
	for _, n := range []int{1, 1, 1, chunkSize + 1, 0, 1} {
		s.data(1, make([]byte, n))
		if n > 0 {
			charged += n + overhead
		}
	}
	returned := 0
	for returned < charged {
		f, err := s.next()
		if err != nil {
			t.Fatalf("returned %d of %d: %v", returned, charged, err)
		}
		if f.Header.Type == protocol.TypeWindow {
			var w protocol.Window
			decode(t, f, &w)
			returned += int(w.Budget)
		}
	}
	if returned != charged {
		t.Fatalf("returned %d, charged %d", returned, charged)
	}
}
