package agent

import (
	"context"
	"fmt"
	"io"
	"os/exec"
	"syscall"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

// execStream runs a command and bridges it to the acorn protocol.
type execStream struct {
	streamID   uint32
	ctx        context.Context
	cancel     context.CancelFunc
	cmd        *exec.Cmd
	stdin      io.WriteCloser
	stdout     io.ReadCloser
	stderr     io.ReadCloser
	done       chan struct{}
	exitStatus uint32
	sendFrame  func(protocol.Frame) error
	flow       *flow
}

// newExecStream creates an exec stream for the given command.
func newExecStream(streamID uint32, command string, sendFrame func(protocol.Frame) error) *execStream {
	ctx, cancel := context.WithCancel(context.Background())
	return &execStream{
		streamID:  streamID,
		ctx:       ctx,
		cancel:    cancel,
		done:      make(chan struct{}),
		sendFrame: sendFrame,
		flow:      newFlow(),
	}
}

// StreamID returns the stream ID.
func (e *execStream) StreamID() uint32 { return e.streamID }

// Data writes payload to the command's stdin.
func (e *execStream) Data(p []byte) error {
	_, err := e.stdin.Write(p)
	return err
}

// CloseWrite closes the command's stdin (EOF).
func (e *execStream) CloseWrite() error {
	return e.stdin.Close()
}

// Close terminates the command and sends EXIT.
func (e *execStream) Close() error {
	e.cancel()
	if e.cmd.Process != nil {
		_ = e.cmd.Process.Signal(syscall.SIGKILL)
	}
	e.waitAndExit()
	return e.cmd.Wait()
}

// Control handles control frames.
func (e *execStream) Control(f protocol.Frame) error {
	switch f.Header.Type {
	case protocol.TypeWindow:
		var w protocol.Window
		if err := protocol.Unmarshal(f.Payload, &w); err != nil {
			return err
		}
		return e.flow.Grant(w.Budget)
	case protocol.TypeWinch:
		// WINCH is not applicable to exec (only shell).
		return nil
	case protocol.TypeSignal:
		var sig protocol.Signal
		if err := protocol.Unmarshal(f.Payload, &sig); err != nil {
			return err
		}
		signal, ok := signalByName(sig.Name)
		if !ok {
			return fmt.Errorf("unknown signal: %s", sig.Name)
		}
		if e.cmd.Process != nil {
			return e.cmd.Process.Signal(signal)
		}
		return fmt.Errorf("process not running")
	default:
		return nil
	}
}

// Abort cancels the context and kills the process.
func (e *execStream) Abort() {
	e.cancel()
	if e.cmd.Process != nil {
		_ = e.cmd.Process.Signal(syscall.SIGKILL)
	}
}

func (e *execStream) start() {
	e.cmd = exec.CommandContext(e.ctx, "/bin/sh", "-c", "")
	e.cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	var err error

	e.stdin, err = e.cmd.StdinPipe()
	if err != nil {
		e.exitStatus = 0
		e.done <- struct{}{}
		return
	}

	e.stdout, err = e.cmd.StdoutPipe()
	if err != nil {
		_ = e.stdin.Close()
		e.exitStatus = 0
		e.done <- struct{}{}
		return
	}

	e.stderr, err = e.cmd.StderrPipe()
	if err != nil {
		_ = e.stdin.Close()
		_ = e.stdout.Close()
		e.exitStatus = 0
		e.done <- struct{}{}
		return
	}

	err = e.cmd.Start()
	if err != nil {
		_ = e.stdin.Close()
		e.exitStatus = 0
		e.done <- struct{}{}
		return
	}

	// Goroutines for stdout and stderr.
	stdoutDone := make(chan struct{})
	stderrDone := make(chan struct{})

	go func() {
		e.readLoop(e.stdout, protocol.TypeData, stdoutDone)
		close(stdoutDone)
	}()
	go func() {
		e.readLoop(e.stderr, protocol.TypeStderr, stderrDone)
		close(stderrDone)
	}()

	// Wait for the process to exit.
	e.cmd.Wait()
	e.exitStatus = uint32(e.cmd.ProcessState.ExitCode())

	// Wait for read goroutines.
	<-stdoutDone
	<-stderrDone

	// Close stdin to unblock the process (it may still be reading).
	_ = e.stdin.Close()

	// Send EXIT frame.
	_ = e.sendFrame(protocol.NewFrame(protocol.TypeExit, e.streamID, func() []byte {
		p, _ := protocol.Marshal(&protocol.Exit{Status: e.exitStatus})
		return p
	}()))

	// Send CLOSE_WRITE (stdin is done).
	_ = e.sendFrame(protocol.NewFrame(protocol.TypeCloseWrite, e.streamID, nil))

	close(e.done)
}

// readLoop reads from a pipe and sends DATA or STDERR frames.
func (e *execStream) readLoop(r io.Reader, frameType protocol.FrameType, done chan struct{}) {
	buf := make([]byte, 32*1024)
	for {
		n, err := r.Read(buf)
		if n > 0 {
			emit := func(p []byte) error {
				return e.sendFrame(protocol.NewFrame(frameType, e.streamID, p))
			}
			_ = e.flow.Send(e.ctx, buf[:n], emit)
		}
		if err != nil {
			if err == io.EOF {
				return
			}
			return
		}
	}
}

func (e *execStream) waitAndExit() {
	<-e.done
}

// signalByName maps SSH signal names to syscall signals.
func signalByName(name string) (syscall.Signal, bool) {
	switch name {
	case "HUP":
		return syscall.SIGHUP, true
	case "INT":
		return syscall.SIGINT, true
	case "QUIT":
		return syscall.SIGQUIT, true
	case "TERM":
		return syscall.SIGTERM, true
	case "USR1":
		return syscall.SIGUSR1, true
	case "USR2":
		return syscall.SIGUSR2, true
	case "CHLD":
		return syscall.SIGCHLD, true
	case "CONT":
		return syscall.SIGCONT, true
	case "STOP":
		return syscall.SIGSTOP, true
	case "TSTP":
		return syscall.SIGTSTP, true
	default:
		return 0, false
	}
}

func validatePtyOpen(r *protocol.OpenShell) error {
	if r.Cols == 0 || r.Rows == 0 {
		return fmt.Errorf("pty: cols and rows must be non-zero")
	}
	return nil
}

func validateExecOpen(r *protocol.OpenExec) error {
	if r.Command == "" {
		return fmt.Errorf("exec: command is empty")
	}
	return nil
}
