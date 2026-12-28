package agent

import (
	"bytes"
	"path/filepath"
	"testing"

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
