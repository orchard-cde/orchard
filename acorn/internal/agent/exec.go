package agent

import (
	"context"
	"os"
	"os/exec"
	"sync"
	"syscall"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

// execProcess is a command in its own process group, on pipes of our own so
// that waiting for it cannot close them under their readers.
type execProcess struct {
	cmd                   *exec.Cmd
	stdin, stdout, stderr *os.File
}

// startExec starts the command. It is running when startExec returns.
func startExec(req *protocol.OpenExec) (*execProcess, error) {
	var pipes [6]*os.File // stdin, stdout, stderr: read end then write end
	closeAll := func() {
		for _, f := range pipes {
			if f != nil {
				_ = f.Close()
			}
		}
	}
	for i := 0; i < len(pipes); i += 2 {
		var err error
		if pipes[i], pipes[i+1], err = os.Pipe(); err != nil {
			closeAll()
			return nil, err
		}
	}
	cmd := exec.Command("/bin/sh", "-c", req.Command)
	cmd.Dir = processDir(req.Cwd)
	cmd.Env = environ(cmd.Dir, req.Env)
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Stdin, cmd.Stdout, cmd.Stderr = pipes[0], pipes[3], pipes[5]
	if err := cmd.Start(); err != nil {
		closeAll()
		return nil, err
	}
	_ = pipes[0].Close()
	_ = pipes[3].Close()
	_ = pipes[5].Close()
	return &execProcess{cmd: cmd, stdin: pipes[1], stdout: pipes[2], stderr: pipes[4]}, nil
}

func (p *execProcess) run(st *stream) result {
	stdinCtx, stopStdin := context.WithCancel(st.ctx)
	var stdin sync.WaitGroup
	stdin.Add(1)
	go func() {
		defer stdin.Done()
		// CLOSE_WRITE, or a command that stopped reading: either way it is done.
		_ = st.consume(stdinCtx, p.stdin)
		_ = p.stdin.Close()
	}()

	var output sync.WaitGroup
	output.Add(2)
	go func() {
		defer output.Done()
		_ = st.produce(p.stdout, protocol.TypeData)
	}()
	go func() {
		defer output.Done()
		_ = st.produce(p.stderr, protocol.TypeStderr)
	}()
	// Drain before reaping. Until then the leader holds its pid, so the group
	// id stays ours to signal.
	output.Wait()
	_ = p.cmd.Wait()

	stopStdin()
	_ = p.stdin.Close() // unblocks a write nobody is reading
	stdin.Wait()
	_ = p.stdout.Close()
	_ = p.stderr.Close()

	status := exitStatus(p.cmd.ProcessState)
	return result{exit: &status}
}

func (p *execProcess) signal(name string) {
	if sig, ok := signals[name]; ok {
		signalGroup(p.cmd.Process.Pid, sig)
	}
}

// kill ends the group and stops waiting on pipes that a process which left the
// group may still hold.
func (p *execProcess) kill() {
	signalGroup(p.cmd.Process.Pid, syscall.SIGKILL)
	_ = p.stdin.Close()
	_ = p.stdout.Close()
	_ = p.stderr.Close()
}
