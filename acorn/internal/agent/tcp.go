package agent

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"time"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

const (
	dialTimeout = 10 * time.Second
	// How long input ended by CLOSE_WRITE may take to reach the target once the
	// stream is being torn down.
	tcpFlushTimeout = time.Second
)

// tcpForward connects to a direct-tcpip target.
type tcpForward struct {
	address string
	ctx     context.Context
	cancel  context.CancelFunc
}

func newTcpForward(ctx context.Context, req *protocol.OpenTcp) (*tcpForward, error) {
	if req.Host == "" {
		return nil, fmt.Errorf("tcp: host is empty")
	}
	if req.Port < 1 || req.Port > 65535 {
		return nil, fmt.Errorf("tcp: port %d outside 1..65535", req.Port)
	}
	f := &tcpForward{address: net.JoinHostPort(req.Host, strconv.Itoa(int(req.Port)))}
	f.ctx, f.cancel = context.WithCancel(ctx)
	return f, nil
}

// kill cancels the dial; run closes the socket on seeing the stream end.
func (t *tcpForward) kill() { t.cancel() }

// run dials on the stream's goroutine and answers the open from there.
func (t *tcpForward) run(st *stream) result {
	defer t.cancel()
	dialer := net.Dialer{Timeout: dialTimeout}
	conn, err := dialer.DialContext(t.ctx, "tcp", t.address)
	if err != nil {
		return result{err: &openError{fmt.Errorf("tcp: dial %s: %w", t.address, err)}}
	}
	defer conn.Close()
	if st.ctx.Err() != nil {
		return result{err: &openError{st.ctx.Err()}}
	}
	st.sendMessage(&protocol.OpenOk{})

	inputCtx, stopInput := context.WithCancel(context.Background())
	defer stopInput()
	inputDone := make(chan struct{})
	outputDone := make(chan error, 1)

	go func() {
		defer close(inputDone)
		// A failed write means the target has gone; reading says whether that
		// was an error.
		if st.consume(inputCtx, conn) == nil {
			if tcp, ok := conn.(*net.TCPConn); ok {
				_ = tcp.CloseWrite()
			}
		}
	}()
	go func() {
		err := st.produce(conn, protocol.TypeData)
		if errors.Is(err, io.EOF) {
			_ = st.send(protocol.TypeCloseWrite, nil)
			err = nil
		}
		outputDone <- err
	}()

	// Both directions ended, the target failed, or the stream is torn down.
	var targetErr error
	input, output := inputDone, outputDone
	for targetErr == nil && (input != nil || output != nil) && t.ctx.Err() == nil {
		select {
		case <-input:
			input = nil
		case err := <-output:
			output, targetErr = nil, err
		case <-t.ctx.Done():
		}
	}
	if input != nil && targetErr == nil && st.in.ended() {
		_ = conn.SetWriteDeadline(time.Now().Add(tcpFlushTimeout))
		select {
		case <-inputDone:
		case <-time.After(tcpFlushTimeout):
		}
	}
	stopInput()
	_ = conn.Close()
	<-inputDone
	if output != nil {
		<-outputDone
	}
	return result{err: targetErr}
}
