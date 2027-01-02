package agent

import (
	"bytes"
	"encoding/binary"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
	"github.com/pkg/sftp"
)

func TestSftpWriteReadStatReaddir(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	const sid = 1
	s.send(sid, &protocol.OpenSftp{})
	s.expect(t, protocol.TypeOpenOK, sid)

	c := &clientIO{s: s, streamID: sid}
	client, err := sftp.NewClientPipe(c, c)
	if err != nil {
		t.Fatalf("sftp.NewClient: %v", err)
	}
	defer client.Close()

	dir := t.TempDir()
	path := filepath.Join(dir, "hello.txt")
	content := []byte("hello from sftp\n")
	f, err := client.Create(path)
	if err != nil {
		t.Fatalf("Create: %v", err)
	}
	if _, err := f.Write(content); err != nil {
		t.Fatalf("Write: %v", err)
	}
	if err := f.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	st, err := client.Stat(path)
	if err != nil {
		t.Fatalf("Stat: %v", err)
	}
	if st.Size() != int64(len(content)) {
		t.Fatalf("Stat size = %d, want %d", st.Size(), len(content))
	}

	r, err := client.Open(path)
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	var buf bytes.Buffer
	if _, err := buf.ReadFrom(r); err != nil {
		t.Fatalf("sftp read: %v", err)
	}
	if !bytes.Equal(buf.Bytes(), content) {
		t.Fatalf("sftp read = %q, want %q", buf.Bytes(), content)
	}
	_ = r.Close()

	entries, err := client.ReadDir(dir)
	if err != nil {
		t.Fatalf("ReadDir: %v", err)
	}
	if len(entries) != 1 || entries[0].Name() != "hello.txt" {
		t.Fatalf("ReadDir = %+v, want hello.txt", entries)
	}
}

func TestSftpCompletes(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.send(1, &protocol.OpenSftp{})
	s.closeWrite(1)
	if r := s.finish(t, 1); r.exit != 0 || r.last() != protocol.TypeClose {
		t.Fatalf("exit %d, frames %v; want EXIT 0 then CLOSE", r.exit, r.types)
	}
	// A packet the server cannot parse ends it with status 1.
	s.send(3, &protocol.OpenSftp{})
	s.data(3, []byte{0, 0, 0, 1, 0xff})
	if r := s.finish(t, 3); r.exit != 1 || r.last() != protocol.TypeClose {
		t.Fatalf("exit %d, frames %v; want EXIT 1 then CLOSE", r.exit, r.types)
	}
}

func TestSftpResolvesRelativePathsAgainstHome(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	s := startTestSession(t)
	defer s.stop()
	s.send(1, &protocol.OpenSftp{})
	s.expect(t, protocol.TypeOpenOK, 1)
	c := &clientIO{s: s, streamID: 1}
	client, err := sftp.NewClientPipe(c, c)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	wd, err := client.Getwd()
	if err != nil || wd != home {
		t.Fatalf("Getwd = %q, %v; want %q", wd, err, home)
	}
}

// sftpPacket frames an SFTP packet: length, type, then the body. A uint32 in
// the body is four bytes and a string is a uint32 length and its bytes.
func sftpPacket(typ byte, fields ...any) []byte {
	body := []byte{typ}
	for _, field := range fields {
		switch v := field.(type) {
		case uint32:
			body = binary.BigEndian.AppendUint32(body, v)
		case uint64:
			body = binary.BigEndian.AppendUint64(body, v)
		case string:
			body = binary.BigEndian.AppendUint32(body, uint32(len(v)))
			body = append(body, v...)
		}
	}
	return append(binary.BigEndian.AppendUint32(nil, uint32(len(body))), body...)
}

// The SFTP server takes its input through its own reader, which must give back
// each frame's charge, overhead included.
func TestSftpWindowReturnsEveryInputFramesCharge(t *testing.T) {
	s := startTestSession(t)
	defer s.stop()
	s.send(1, &protocol.OpenSftp{})
	s.expect(t, protocol.TypeOpenOK, 1)
	charged := 0
	for _, b := range sftpPacket(1, uint32(3)) { // SSH_FXP_INIT, one byte a frame
		s.data(1, []byte{b})
		charged += 1 + overhead
	}
	returned := 0
	for returned < charged {
		f, err := s.next()
		if err != nil {
			t.Fatalf("returned %d of %d: %v", returned, charged, err)
		}
		if f.Header.Type == protocol.TypeWindow {
			var w protocol.Window
			decode(t, f, &w)
			returned += int(w.Budget)
		}
	}
	if returned != charged {
		t.Fatalf("returned %d, charged %d", returned, charged)
	}
}

// With no WINDOW from the gateway, SFTP replies stop at the window, each frame
// counted with its overhead.
func TestSftpOutputStopsAtTheWindow(t *testing.T) {
	path := filepath.Join(t.TempDir(), "big")
	if err := os.WriteFile(path, make([]byte, 2*protocol.InitialWindow), 0o600); err != nil {
		t.Fatal(err)
	}
	s := startTestSession(t)
	defer s.stop()
	s.send(1, &protocol.OpenSftp{})
	s.expect(t, protocol.TypeOpenOK, 1)

	charged := 0
	var replies []byte
	take := func(f protocol.Frame) {
		if f.Header.Type == protocol.TypeData {
			charged += len(f.Payload) + overhead
			replies = append(replies, f.Payload...)
		}
	}
	// reply returns the next whole SFTP packet, without its length.
	reply := func() []byte {
		for {
			if len(replies) >= 4 {
				if end := 4 + int(binary.BigEndian.Uint32(replies)); len(replies) >= end {
					p := replies[4:end]
					replies = replies[end:]
					return p
				}
			}
			f, err := s.next()
			if err != nil {
				t.Fatalf("reading an SFTP reply: %v", err)
			}
			take(f)
		}
	}
	s.data(1, sftpPacket(1, uint32(3))) // INIT
	reply()
	s.data(1, sftpPacket(3, uint32(1), path, uint32(1), uint32(0))) // OPEN for reading
	opened := reply()
	if opened[0] != 102 { // SSH_FXP_HANDLE
		t.Fatalf("open reply type %d, want a handle", opened[0])
	}
	handle := string(opened[9:])
	const size = 32 * 1024
	for i := range uint32(2 * protocol.InitialWindow / size) {
		s.data(1, sftpPacket(5, i+2, handle, uint64(i)*size, uint32(size))) // READ
	}

	// A sender stops once no more than a frame's overhead is left.
	for charged < protocol.InitialWindow-overhead {
		f, err := s.next()
		if err != nil {
			t.Fatalf("stalled after charging %d: %v", charged, err)
		}
		take(f)
	}
	for quiet := false; !quiet; {
		select {
		case f := <-s.frames:
			take(f)
		case <-time.After(200 * time.Millisecond):
			quiet = true
		}
	}
	if charged > protocol.InitialWindow {
		t.Fatalf("charged %d without a WINDOW, window is %d", charged, protocol.InitialWindow)
	}
}
