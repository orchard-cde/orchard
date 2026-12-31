package agent

import (
	"context"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
	"github.com/pkg/sftp"
)

// sftpServer runs an SFTP server over the stream itself.
type sftpServer struct {
	ctx    context.Context
	cancel context.CancelFunc
}

func newSftpServer(ctx context.Context) *sftpServer {
	s := &sftpServer{}
	s.ctx, s.cancel = context.WithCancel(ctx)
	return s
}

func (s *sftpServer) kill() { s.cancel() }

func (s *sftpServer) run(st *stream) result {
	defer s.cancel()
	server, err := sftp.NewServer(&sftpIO{ctx: s.ctx, cancel: s.cancel, st: st}, sftp.WithServerWorkingDirectory(homeDir()))
	status := uint32(0)
	if err != nil || server.Serve() != nil {
		status = 1
	}
	if server != nil {
		_ = server.Close()
	}
	st.in.discard()
	return result{exit: &status}
}

// sftpIO reads the stream's input and writes DATA under the send window.
type sftpIO struct {
	ctx     context.Context
	cancel  context.CancelFunc
	st      *stream
	charge  int // charge of the input being read, returned once it is all taken
	pending []byte
}

// Read is called by one goroutine at a time.
func (s *sftpIO) Read(p []byte) (int, error) {
	if len(s.pending) == 0 {
		chunk, charge, err := s.st.in.take(s.ctx)
		if err != nil {
			return 0, err
		}
		s.pending, s.charge = chunk, charge
	}
	n := copy(p, s.pending)
	s.pending = s.pending[n:]
	if len(s.pending) == 0 {
		s.st.taken(s.charge)
	}
	return n, nil
}

func (s *sftpIO) Write(p []byte) (int, error) {
	err := s.st.flow.Send(s.ctx, p, func(chunk []byte) error { return s.st.send(protocol.TypeData, chunk) })
	if err != nil {
		return 0, err
	}
	return len(p), nil
}

// Close is how the server stops its own receive loop after a worker fails. The
// stream itself stays with its owner.
func (s *sftpIO) Close() error {
	s.cancel()
	return nil
}
