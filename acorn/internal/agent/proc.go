package agent

import (
	"os"
	"os/user"
	"syscall"
)

// signals are the SSH signal names of RFC 4254 and the job control ones.
var signals = map[string]syscall.Signal{
	"ABRT": syscall.SIGABRT,
	"ALRM": syscall.SIGALRM,
	"CHLD": syscall.SIGCHLD,
	"CONT": syscall.SIGCONT,
	"FPE":  syscall.SIGFPE,
	"HUP":  syscall.SIGHUP,
	"ILL":  syscall.SIGILL,
	"INT":  syscall.SIGINT,
	"KILL": syscall.SIGKILL,
	"PIPE": syscall.SIGPIPE,
	"QUIT": syscall.SIGQUIT,
	"SEGV": syscall.SIGSEGV,
	"STOP": syscall.SIGSTOP,
	"TERM": syscall.SIGTERM,
	"TSTP": syscall.SIGTSTP,
	"USR1": syscall.SIGUSR1,
	"USR2": syscall.SIGUSR2,
}

// signalGroup signals a process group. A group that has gone is not an error.
func signalGroup(pgid int, sig syscall.Signal) {
	if pgid > 1 {
		_ = syscall.Kill(-pgid, sig)
	}
}

// homeDir is the daemon user's home.
func homeDir() string {
	if home := os.Getenv("HOME"); isDir(home) {
		return home
	}
	if u, err := user.Current(); err == nil && isDir(u.HomeDir) {
		return u.HomeDir
	}
	return "/"
}

func isDir(path string) bool {
	info, err := os.Stat(path)
	return path != "" && err == nil && info.IsDir()
}

// processDir is cwd if it is a directory, and the user's home otherwise: a
// missing workspace must not lock the user out.
func processDir(cwd string) string {
	if isDir(cwd) {
		return cwd
	}
	return homeDir()
}

// environ is the daemon's environment overlaid with the request's. Later
// entries win.
func environ(dir string, request map[string]string) []string {
	env := append(os.Environ(), "HOME="+homeDir(), "PWD="+dir)
	for k, v := range request {
		env = append(env, k+"="+v)
	}
	return env
}

func exitStatus(state *os.ProcessState) uint32 {
	if ws, ok := state.Sys().(syscall.WaitStatus); ok && ws.Signaled() {
		return 128 + uint32(ws.Signal())
	}
	return uint32(state.ExitCode())
}
