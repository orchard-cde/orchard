package agent

import (
	"github.com/pkg/sftp"
	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

// sftpStream serves an SFTP subsystem over a protocol stream.
type sftpStream struct {
	*streamIO
	server *sftp.Server
}

func newSftpStream(streamID uint32, sendFrame func(protocol.Frame) error) *sftpStream {
	io := newStreamIO(streamID, sendFrame)
	s := &sftpStream{streamIO: io}
	s.server, _ = sftp.NewServer(io)
	return s
}

func (s *sftpStream) StreamID() uint32 { return s.streamID }

func (s *sftpStream) start() {
	defer s.Close()
	_ = s.server.Serve()
}
