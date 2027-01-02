package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"os"
	"os/signal"
	"runtime"
	"syscall"

	"github.com/orchard-cde/orchard/acorn/internal/agent"
	"github.com/orchard-cde/orchard/acorn/internal/daemon"
)

var version = "dev"

func main() {
	logger := slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelInfo}))
	os.Exit(run(os.Args[1:], os.Stdin, os.Stdout, logger))
}

func run(args []string, in io.Reader, out io.Writer, logger *slog.Logger) int {
	if len(args) == 0 {
		fmt.Fprintln(out, "usage: orchard-acorn <version|serve|daemon>")
		return 2
	}
	switch args[0] {
	case "version":
		fmt.Fprintln(out, version)
		return 0
	case "serve":
		// stdout belongs to the protocol from here on.
		info := agent.Info{AgentVersion: version, OS: runtime.GOOS, Arch: runtime.GOARCH}
		if err := agent.Serve(context.Background(), in, out, info); err != nil {
			logger.Error("session failed", "error", err)
			return 1
		}
		return 0
	case "daemon":
		if len(args) != 3 || args[1] != "--config" {
			fmt.Fprintln(out, "usage: orchard-acorn daemon --config <path>")
			return 2
		}
		cfg, err := daemon.Load(args[2])
		if err != nil {
			logger.Error("invalid daemon config", "error", err)
			return 2
		}
		ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer cancel()
		runner := &daemon.Runner{
			Config: cfg,
			Info:   agent.Info{AgentVersion: version, OS: runtime.GOOS, Arch: runtime.GOARCH},
			Logger: logger,
		}
		if err := runner.Run(ctx); err != nil && !errors.Is(err, context.Canceled) {
			logger.Error("daemon stopped", "error", err)
			return 1
		}
		return 0
	default:
		logger.Error("unknown command", "command", args[0])
		fmt.Fprintf(out, "unknown command: %s\n", args[0])
		return 2
	}
}
