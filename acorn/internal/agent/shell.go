package agent

import (
	"context"
	"os"
	"os/exec"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/creack/pty"
	"github.com/orchard-cde/orchard/acorn/internal/protocol"
	"golang.org/x/sys/unix"
)

const (
	// After the shell exits, its terminal is drained until it has been quiet
	// this long, or has given this much, so that a job still holding it cannot
	// hold back the exit status.
	ptyDrainIdle  = 100 * time.Millisecond
	ptyDrainLimit = 1 << 20

	endOfTransmission = 0x04
)

// shellProcess is a shell leading its own session on a PTY.
type shellProcess struct {
	cmd    *exec.Cmd
	master *os.File
}

// startShell starts the login shell, or a shell running req.Command if there is
// one. It is running when startShell returns.
func startShell(req *protocol.OpenShell) (*shellProcess, error) {
	cmd := exec.Command("/bin/sh", "-l")
	if req.Command != "" {
		cmd = exec.Command("/bin/sh", "-c", req.Command)
	}
	cmd.Dir = processDir(req.Cwd)
	// The terminal reports its size; fixed values would go stale on a resize.
	env := withoutSize(environ(cmd.Dir, req.Env))
	if req.Term != "" {
		env = append(env, "TERM="+req.Term)
	}
	cmd.Env = env
	blocking, err := pty.StartWithSize(cmd, winsize(req.Cols, req.Rows))
	if err != nil {
		return nil, err
	}
	master, err := pollable(blocking)
	if err != nil {
		signalGroup(cmd.Process.Pid, syscall.SIGKILL)
		_ = cmd.Wait()
		return nil, err
	}
	return &shellProcess{cmd: cmd, master: master}, nil
}

// pollable replaces f with a non-blocking file on the same terminal, so that
// Close and read deadlines interrupt it. The pty package's use of Fd leaves f
// in blocking mode.
func pollable(f *os.File) (*os.File, error) {
	defer f.Close()
	fd, err := unix.FcntlInt(f.Fd(), unix.F_DUPFD_CLOEXEC, 0)
	if err != nil {
		return nil, err
	}
	if err := unix.SetNonblock(fd, true); err != nil {
		_ = unix.Close(fd)
		return nil, err
	}
	return os.NewFile(uintptr(fd), f.Name()), nil
}

// withoutSize removes LINES and COLUMNS.
func withoutSize(env []string) []string {
	kept := env[:0]
	for _, e := range env {
		if !strings.HasPrefix(e, "LINES=") && !strings.HasPrefix(e, "COLUMNS=") {
			kept = append(kept, e)
		}
	}
	return kept
}

func winsize(cols, rows uint32) *pty.Winsize {
	return &pty.Winsize{Cols: uint16(cols), Rows: uint16(rows)}
}

func (p *shellProcess) run(st *stream) result {
	inputCtx, stopInput := context.WithCancel(st.ctx)
	var input sync.WaitGroup
	input.Add(1)
	go func() {
		defer input.Done()
		// The PTY stays open after CLOSE_WRITE: closing it would hang up the
		// shell and lose its output.
		if st.consume(inputCtx, p.master) == nil {
			_, _ = p.master.Write([]byte{endOfTransmission})
		}
	}()

	exited := make(chan struct{})
	output := make(chan struct{})
	go func() {
		defer close(output)
		p.output(st, exited)
	}()

	_ = p.cmd.Wait()
	close(exited)
	_ = p.master.SetReadDeadline(time.Now().Add(ptyDrainIdle))
	<-output

	stopInput()
	_ = p.master.Close()
	input.Wait()

	status := exitStatus(p.cmd.ProcessState)
	return result{exit: &status}
}

// output sends what the terminal prints until every holder of it has gone or,
// once the shell has exited, until the drain bounds are reached.
func (p *shellProcess) output(st *stream, exited <-chan struct{}) {
	buf := make([]byte, chunkSize)
	drained := 0
	for {
		after := false
		select {
		case <-exited:
			after = true
			_ = p.master.SetReadDeadline(time.Now().Add(ptyDrainIdle))
		default:
		}
		n, err := p.master.Read(buf)
		if n > 0 {
			if st.flow.Send(st.ctx, buf[:n], func(b []byte) error { return st.send(protocol.TypeData, b) }) != nil {
				return
			}
		}
		if after {
			drained += n
		}
		if err != nil || drained >= ptyDrainLimit {
			return
		}
	}
}

// control runs f on the master's descriptor, unless it has been closed. Unlike
// Fd, it leaves the descriptor non-blocking.
func (p *shellProcess) control(f func(fd int)) {
	if conn, err := p.master.SyscallConn(); err == nil {
		_ = conn.Control(func(fd uintptr) { f(int(fd)) })
	}
}

// foreground is the process group in the terminal's foreground.
func (p *shellProcess) foreground() int {
	pgid := 0
	p.control(func(fd int) { pgid, _ = unix.IoctlGetInt(fd, unix.TIOCGPGRP) })
	return pgid
}

// signalGroups signals the foreground job as well as the shell: job control
// gives each job a group of its own.
func (p *shellProcess) signalGroups(sig syscall.Signal) {
	shell := p.cmd.Process.Pid
	if fg := p.foreground(); fg != shell {
		signalGroup(fg, sig)
	}
	signalGroup(shell, sig)
}

func (p *shellProcess) signal(name string) {
	if sig, ok := signals[name]; ok {
		p.signalGroups(sig)
	}
}

func (p *shellProcess) resize(cols, rows uint32) {
	p.control(func(fd int) {
		_ = unix.IoctlSetWinsize(fd, unix.TIOCSWINSZ, &unix.Winsize{Col: uint16(cols), Row: uint16(rows)})
	})
}

// kill ends the shell and its foreground job, and hangs up the terminal.
// Background jobs get only the hangup, so nohup works as it does under sshd.
func (p *shellProcess) kill() {
	p.signalGroups(syscall.SIGKILL)
	_ = p.master.Close()
}
