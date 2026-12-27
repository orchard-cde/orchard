package main

import (
	"bytes"
	"io"
	"log/slog"
	"testing"
)

func testLogger() *slog.Logger {
	return slog.New(slog.NewTextHandler(io.Discard, nil))
}

func TestVersionCommandPrintsVersion(t *testing.T) {
	var out bytes.Buffer
	code := run([]string{"version"}, &out, testLogger())
	if code != 0 {
		t.Fatalf("exit code = %d, want 0", code)
	}
	if got := out.String(); got != "dev\n" {
		t.Fatalf("output = %q, want %q", got, "dev\n")
	}
}

func TestUnknownCommandReturnsError(t *testing.T) {
	var out bytes.Buffer
	code := run([]string{"nope"}, &out, testLogger())
	if code == 0 {
		t.Fatalf("exit code = 0, want non-zero")
	}
}
