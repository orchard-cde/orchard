package agent

import (
	"fmt"
	"io"
	"net"
	"strconv"
	"sync"
	"time"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

// tcpStream connects to a direct-tcpip target and forwards a protocol stream.
type tcpStream struct {
	*streamIO
	conn net.Conn
}

func newTcpStream(streamID uint32, req *protocol.OpenTcp, sendFrame func(protocol.Frame) error) (*tcpStream, error) {
	if req.Host == "" {
		return nil, fmt.Errorf("tcp: host is empty")
	}
	if req.Port < 1 || req.Port > 65535 {
		return nil, fmt.Errorf("tcp: port %d outside 1..65535", req.Port)
	}
	address := net.JoinHostPort(req.Host, strconv.Itoa(int(req.Port)))
	conn, err := net.DialTimeout("tcp", address, 10*time.Second)
	if err != nil {
		return nil, fmt.Errorf("tcp: dial %s: %w", address, err)
	}
	return &tcpStream{streamIO: newStreamIO(streamID, sendFrame), conn: conn}, nil
}

func (s *tcpStream) StreamID() uint32 { return s.streamID }

func (s *tcpStream) start() {
	defer s.Close()
	defer s.conn.Close()

	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		buf := make([]byte, 32*1024)
		_, _ = io.CopyBuffer(s.streamIO, s.conn, buf)
		_ = s.sendFrame(protocol.NewFrame(protocol.TypeCloseWrite, s.streamID, nil))
	}()
	go func() {
		defer wg.Done()
		buf := make([]byte, 32*1024)
		_, _ = io.CopyBuffer(s.conn, s.streamIO, buf)
		if tcp, ok := s.conn.(*net.TCPConn); ok {
			_ = tcp.CloseWrite()
		}
	}()
	wg.Wait()
}
