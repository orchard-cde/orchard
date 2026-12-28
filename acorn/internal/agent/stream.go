// Package agent runs the acorn side of a gateway session over a byte stream.
package agent

import (
	"fmt"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

// stream is the interface for a single multiplexed stream (exec, shell, sftp, TCP).
type stream interface {
	start()
	StreamID() uint32
	Data(p []byte) error
	CloseWrite() error
	Close() error
	Control(f protocol.Frame) error
	Abort()
}

// streamEntry holds a stream along with its flow control and done channel.
type streamEntry struct {
	s    stream
	f    *flow // outbound flow control
	done chan struct{}
}

// streamErr sends a STREAM_ERR frame on a stream.
func (s *session) streamErr(sid uint32, code uint32, format string, args ...any) {
	_ = s.out.send(sid, &protocol.StreamErr{
		Code:    code,
		Message: fmt.Sprintf(format, args...),
	})
}

// exitFrame sends an EXIT frame with the given status.
func (s *session) exitFrame(sid uint32, status uint32) {
	_ = s.out.send(sid, &protocol.Exit{Status: status})
}

// closeStream sends a CLOSE frame on the given stream and unregisters it.
func (s *session) closeStream(sid uint32) {
	_ = s.out.writeFrame(protocol.NewFrame(protocol.TypeClose, sid, nil))
	s.unregister(sid)
}
