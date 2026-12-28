package agent

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"syscall"

	"github.com/creack/pty"
	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

// shellStream runs a PTY shell and bridges it to the acorn protocol.
type shellStream struct {
	streamID   uint32
	ctx        context.Context
	cancel     context.CancelFunc
	cmd        *exec.Cmd
	pty        *os.File
	done       chan struct{}
	exitStatus uint32
	sendFrame  func(protocol.Frame) error
	flow       *flow
}

// newShellStream creates a PTY shell stream.
func newShellStream(streamID uint32, open *protocol.OpenShell, sendFrame func(protocol.Frame) error) *shellStream {
	ctx, cancel := context.WithCancel(context.Background())
	return &shellStream{
		streamID:  streamID,
		ctx:       ctx,
		cancel:    cancel,
		done:      make(chan struct{}),
		sendFrame: sendFrame,
		flow:      newFlow(),
	}
}

// StreamID returns the stream ID.
func (s *shellStream) StreamID() uint32 { return s.streamID }

// Data writes payload to the PTY master.
func (s *shellStream) Data(p []byte) error {
	_, err := s.pty.Write(p)
	return err
}

// CloseWrite closes the PTY write end (EOF).
func (s *shellStream) CloseWrite() error {
	return s.pty.Close()
}

// Close terminates the shell and sends EXIT.
func (s *shellStream) Close() error {
	s.cancel()
	if s.cmd.Process != nil {
		_ = s.cmd.Process.Signal(syscall.SIGKILL)
	}
	<-s.done
	return s.cmd.Wait()
}

// Control handles control frames.
func (s *shellStream) Control(f protocol.Frame) error {
	switch f.Header.Type {
	case protocol.TypeWindow:
		var w protocol.Window
		if err := protocol.Unmarshal(f.Payload, &w); err != nil {
			return err
		}
		return s.flow.Grant(w.Budget)
	case protocol.TypeWinch:
		var w protocol.Winch
		if err := protocol.Unmarshal(f.Payload, &w); err != nil {
			return err
		}
		if s.pty != nil {
			return pty.Setsize(s.pty, &pty.Winsize{
				Cols: uint16(w.Cols),
				Rows: uint16(w.Rows),
			})
		}
		return fmt.Errorf("PTY not available")
	case protocol.TypeSignal:
		var sig protocol.Signal
		if err := protocol.Unmarshal(f.Payload, &sig); err != nil {
			return err
		}
		signal, ok := signalByName(sig.Name)
		if !ok {
			return fmt.Errorf("unknown signal: %s", sig.Name)
		}
		if s.cmd.Process != nil {
			return s.cmd.Process.Signal(signal)
		}
		return fmt.Errorf("process not running")
	default:
		return nil
	}
}

// Abort cancels the context and kills the process.
func (s *shellStream) Abort() {
	s.cancel()
	if s.cmd.Process != nil {
		_ = s.cmd.Process.Signal(syscall.SIGKILL)
	}
}

func (s *shellStream) start() {
	s.cmd = exec.CommandContext(s.ctx, "/bin/sh", "-l")

	f, err := pty.Start(s.cmd)
	if err != nil {
		close(s.done)
		return
	}
	s.pty = f

	// Read from PTY master in a goroutine.
	go func() {
		buf := make([]byte, 32*1024)
		for {
			n, err := f.Read(buf)
			if n > 0 {
				emit := func(p []byte) error {
					return s.sendFrame(protocol.NewFrame(protocol.TypeData, s.streamID, p))
				}
				_ = s.flow.Send(s.ctx, buf[:n], emit)
			}
			if err != nil {
				return
			}
		}
	}()

	// Wait for the process to exit.
	s.cmd.Wait()
	s.exitStatus = uint32(s.cmd.ProcessState.ExitCode())

	// Send EXIT frame.
	payload, _ := protocol.Marshal(&protocol.Exit{Status: s.exitStatus})
	_ = s.sendFrame(protocol.NewFrame(protocol.TypeExit, s.streamID, payload))

	// Send CLOSE_WRITE.
	_ = s.sendFrame(protocol.NewFrame(protocol.TypeCloseWrite, s.streamID, nil))

	close(s.done)
}
