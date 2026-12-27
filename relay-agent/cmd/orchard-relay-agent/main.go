package main

import (
	"fmt"
	"io"
	"log/slog"
	"os"
)

var version = "dev"

func main() {
	logger := slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelInfo}))
	os.Exit(run(os.Args[1:], os.Stdout, logger))
}

func run(args []string, out io.Writer, logger *slog.Logger) int {
	if len(args) == 0 {
		fmt.Fprintln(out, "usage: orchard-relay-agent <version|serve>")
		return 2
	}
	switch args[0] {
	case "version":
		fmt.Fprintln(out, version)
		return 0
	case "serve":
		logger.Info("serve requested", "status", "not_implemented")
		_, _ = io.Copy(io.Discard, os.Stdin)
		return 0
	default:
		logger.Error("unknown command", "command", args[0])
		fmt.Fprintf(out, "unknown command: %s\n", args[0])
		return 2
	}
}
