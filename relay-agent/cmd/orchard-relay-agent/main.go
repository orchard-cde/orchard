package main

import (
	"fmt"
	"io"
	"os"
)

var version = "dev"

func main() {
	os.Exit(run(os.Args[1:], os.Stdout))
}

func run(args []string, out io.Writer) int {
	if len(args) == 0 {
		fmt.Fprintln(out, "usage: orchard-relay-agent <version|serve>")
		return 2
	}
	switch args[0] {
	case "version":
		fmt.Fprintln(out, version)
		return 0
	case "serve":
		// Protocol server is implemented in follow-up tasks. For now accept the
		// command so the binary shape is stable.
		_, _ = io.Copy(io.Discard, os.Stdin)
		return 0
	default:
		fmt.Fprintf(out, "unknown command: %s\n", args[0])
		return 2
	}
}
