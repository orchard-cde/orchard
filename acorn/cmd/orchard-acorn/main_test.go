package main

import (
	"bytes"
	"io"
	"log/slog"
	"runtime"
	"strings"
	"testing"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

func testLogger() *slog.Logger {
	return slog.New(slog.NewTextHandler(io.Discard, nil))
}

func TestVersionCommandPrintsVersion(t *testing.T) {
	var out bytes.Buffer
	code := run([]string{"version"}, strings.NewReader(""), &out, testLogger())
	if code != 0 {
		t.Fatalf("exit code = %d, want 0", code)
	}
	if got := out.String(); got != "dev\n" {
		t.Fatalf("output = %q, want %q", got, "dev\n")
	}
}

func TestUnknownCommandReturnsError(t *testing.T) {
	var out bytes.Buffer
	code := run([]string{"nope"}, strings.NewReader(""), &out, testLogger())
	if code == 0 {
		t.Fatalf("exit code = 0, want non-zero")
	}
}

func TestServeWritesOnlyFramesToStdout(t *testing.T) {
	payload, err := protocol.Marshal(&protocol.Hello{Version: protocol.Version})
	if err != nil {
		t.Fatalf("Marshal: %v", err)
	}
	var in, out bytes.Buffer
	if err := protocol.WriteFrame(&in, protocol.NewFrame(protocol.TypeHello, 0, payload)); err != nil {
		t.Fatalf("WriteFrame: %v", err)
	}

	if code := run([]string{"serve"}, &in, &out, testLogger()); code != 0 {
		t.Fatalf("exit code = %d, want 0", code)
	}
	f, err := protocol.DecodeFrame(out.Bytes())
	if err != nil {
		t.Fatalf("stdout is not exactly one frame: %v", err)
	}
	var ok protocol.HelloOk
	if err := protocol.Unmarshal(f.Payload, &ok); err != nil {
		t.Fatalf("Unmarshal: %v", err)
	}
	if ok.AgentVersion != version || ok.OS != runtime.GOOS || ok.Arch != runtime.GOARCH {
		t.Fatalf("HELLO_OK = %+v", ok)
	}
}

func TestServeFailureExitsNonzero(t *testing.T) {
	var out bytes.Buffer
	if code := run([]string{"serve"}, strings.NewReader("this is not a frame"), &out, testLogger()); code != 1 {
		t.Fatalf("exit code = %d, want 1", code)
	}
}
