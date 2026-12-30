package protocol_test

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

type goldenHeader struct {
	Magic      string `json:"magic"`
	Version    uint8  `json:"version"`
	Type       string `json:"type"`
	TypeCode   uint8  `json:"type_code"`
	Flags      uint8  `json:"flags"`
	Reserved   uint8  `json:"reserved"`
	StreamID   uint32 `json:"stream_id"`
	PayloadLen uint32 `json:"payload_len"`
}

type goldenVector struct {
	Name        string        `json:"name"`
	Description string        `json:"description"`
	Header      *goldenHeader `json:"header"`
	PayloadHex  string        `json:"payload_hex"`
	FullWireHex string        `json:"full_wire_hex"`
	Valid       bool          `json:"valid"`
	Error       string        `json:"error"`
}

type goldenFile struct {
	Format    string           `json:"format"`
	TypeCodes map[string]uint8 `json:"type_codes"`
	Vectors   []goldenVector   `json:"vectors"`
}

var goldenErrors = map[string]error{
	"bad_magic":           protocol.ErrBadMagic,
	"unsupported_version": protocol.ErrUnsupportedVersion,
	"unknown_type":        protocol.ErrUnknownType,
	"nonzero_reserved":    protocol.ErrNonzeroReserved,
	"payload_too_large":   protocol.ErrPayloadTooLarge,
	"truncated_header":    protocol.ErrTruncatedHeader,
	"truncated_payload":   protocol.ErrTruncatedPayload,
	"trailing_bytes":      protocol.ErrTrailingBytes,
}

func TestFrameRoundTrip(t *testing.T) {
	maxPayload := bytes.Repeat([]byte{0x5a}, protocol.MaxFramePayload)
	cases := []struct {
		name  string
		frame protocol.Frame
	}{
		{
			name:  "data",
			frame: protocol.NewFrame(protocol.TypeData, 3, []byte("hello world")),
		},
		{
			name:  "zero_payload_close_write",
			frame: protocol.NewFrame(protocol.TypeCloseWrite, 5, nil),
		},
		{
			name:  "control_stream_hello",
			frame: protocol.NewFrame(protocol.TypeHello, 0, []byte{0, 0, 0, 1}),
		},
		{
			name: "flags_preserved",
			frame: func() protocol.Frame {
				f := protocol.NewFrame(protocol.TypeData, 0xffffffff, []byte("xy"))
				f.Header.Flags = 0x03
				return f
			}(),
		},
		{
			name:  "max_payload",
			frame: protocol.NewFrame(protocol.TypeData, 7, maxPayload),
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			wire, err := protocol.EncodeFrame(tc.frame)
			if err != nil {
				t.Fatalf("EncodeFrame: %v", err)
			}
			if len(wire) != 16+len(tc.frame.Payload) {
				t.Fatalf("wire length = %d, want %d", len(wire), 16+len(tc.frame.Payload))
			}
			if !bytes.Equal(wire[:4], []byte(protocol.Magic)) {
				t.Fatalf("magic = %q, want %q", wire[:4], protocol.Magic)
			}

			var buf bytes.Buffer
			if err := protocol.WriteFrame(&buf, tc.frame); err != nil {
				t.Fatalf("WriteFrame: %v", err)
			}
			if !bytes.Equal(buf.Bytes(), wire) {
				t.Fatal("WriteFrame bytes differ from EncodeFrame")
			}

			got, err := protocol.ReadFrame(bytes.NewReader(wire))
			if err != nil {
				t.Fatalf("ReadFrame: %v", err)
			}
			assertFrameEqual(t, got, tc.frame)

			strict, err := protocol.DecodeFrame(wire)
			if err != nil {
				t.Fatalf("DecodeFrame: %v", err)
			}
			assertFrameEqual(t, strict, tc.frame)
		})
	}
}

func TestReadFrameSequentialStream(t *testing.T) {
	first := protocol.NewFrame(protocol.TypeOpenShell, 1, []byte("open"))
	second := protocol.NewFrame(protocol.TypeClose, 1, nil)
	var stream bytes.Buffer
	for _, f := range []protocol.Frame{first, second} {
		if err := protocol.WriteFrame(&stream, f); err != nil {
			t.Fatalf("WriteFrame: %v", err)
		}
	}

	r := bytes.NewReader(stream.Bytes())
	for _, want := range []protocol.Frame{first, second} {
		got, err := protocol.ReadFrame(r)
		if err != nil {
			t.Fatalf("ReadFrame: %v", err)
		}
		assertFrameEqual(t, got, want)
	}
	if _, err := protocol.ReadFrame(r); !errors.Is(err, io.EOF) {
		t.Fatalf("ReadFrame at end = %v, want io.EOF", err)
	}
}

func TestRejectInvalidFrames(t *testing.T) {
	valid := protocol.NewFrame(protocol.TypeData, 1, []byte("hello"))
	goodWire, err := protocol.EncodeFrame(valid)
	if err != nil {
		t.Fatalf("EncodeFrame: %v", err)
	}

	badMagic := bytes.Clone(goodWire)
	copy(badMagic[:4], "ORC2")

	unknownVer := bytes.Clone(goodWire)
	unknownVer[4] = 2

	zeroVer := bytes.Clone(goodWire)
	zeroVer[4] = 0

	unknownType := bytes.Clone(goodWire)
	unknownType[5] = 0

	highType := bytes.Clone(goodWire)
	highType[5] = 255

	nonzeroReserved := bytes.Clone(goodWire)
	nonzeroReserved[7] = 1

	overLimitHeader := make([]byte, 16)
	copy(overLimitHeader[:4], protocol.Magic)
	overLimitHeader[4] = protocol.Version
	overLimitHeader[5] = uint8(protocol.TypeData)
	overLimitHeader[12], overLimitHeader[13], overLimitHeader[14], overLimitHeader[15] = 0x00, 0x10, 0x00, 0x01 // 1 MiB + 1

	trailing := append(bytes.Clone(goodWire), 0xff)

	cases := []struct {
		name      string
		wire      []byte
		wantError error
	}{
		{"bad_magic", badMagic, protocol.ErrBadMagic},
		{"unknown_version_2", unknownVer, protocol.ErrUnsupportedVersion},
		{"unknown_version_0", zeroVer, protocol.ErrUnsupportedVersion},
		{"unknown_type_0", unknownType, protocol.ErrUnknownType},
		{"unknown_type_255", highType, protocol.ErrUnknownType},
		{"nonzero_reserved", nonzeroReserved, protocol.ErrNonzeroReserved},
		{"oversized_declared_payload", overLimitHeader, protocol.ErrPayloadTooLarge},
		{"truncated_header_partial", goodWire[:15], protocol.ErrTruncatedHeader},
		{"truncated_payload", goodWire[:len(goodWire)-2], protocol.ErrTruncatedPayload},
		{"trailing_bytes", trailing, protocol.ErrTrailingBytes},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			_, err := protocol.DecodeFrame(tc.wire)
			if !errors.Is(err, tc.wantError) {
				t.Fatalf("DecodeFrame error = %v, want %v", err, tc.wantError)
			}
			if tc.name == "trailing_bytes" {
				// ReadFrame leaves subsequent stream bytes for the next frame.
				got, err := protocol.ReadFrame(bytes.NewReader(tc.wire))
				if err != nil {
					t.Fatalf("ReadFrame with trailing stream bytes: %v", err)
				}
				assertFrameEqual(t, got, valid)
				return
			}
			_, err = protocol.ReadFrame(bytes.NewReader(tc.wire))
			if !errors.Is(err, tc.wantError) {
				t.Fatalf("ReadFrame error = %v, want %v", err, tc.wantError)
			}
		})
	}

	// A frame declaring the maximum allowed payload length but carrying no bytes
	// is a truncation error, not an over-limit error.
	atLimitHeader := bytes.Clone(overLimitHeader)
	atLimitHeader[12], atLimitHeader[13], atLimitHeader[14], atLimitHeader[15] = 0x00, 0x10, 0x00, 0x00
	if _, err := protocol.ReadFrame(bytes.NewReader(atLimitHeader)); !errors.Is(err, protocol.ErrTruncatedPayload) {
		t.Fatalf("at-limit truncated payload error = %v, want %v", err, protocol.ErrTruncatedPayload)
	}
}

func TestWriteFrameRejectsInvalidHeader(t *testing.T) {
	cases := []struct {
		name  string
		frame protocol.Frame
		want  error
	}{
		{"bad_magic", protocol.Frame{Header: protocol.Header{Magic: "ORC2", Version: protocol.Version, Type: protocol.TypeData}}, protocol.ErrBadMagic},
		{"unsupported_version", protocol.Frame{Header: protocol.Header{Magic: protocol.Magic, Version: 2, Type: protocol.TypeData}}, protocol.ErrUnsupportedVersion},
		{"unknown_type", protocol.Frame{Header: protocol.Header{Magic: protocol.Magic, Version: protocol.Version, Type: 200}}, protocol.ErrUnknownType},
		{"nonzero_reserved", protocol.Frame{Header: protocol.Header{Magic: protocol.Magic, Version: protocol.Version, Type: protocol.TypeData, Reserved: 1}}, protocol.ErrNonzeroReserved},
		{"oversized_payload", protocol.NewFrame(protocol.TypeData, 1, make([]byte, protocol.MaxFramePayload+1)), protocol.ErrPayloadTooLarge},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := protocol.EncodeFrame(tc.frame); !errors.Is(err, tc.want) {
				t.Fatalf("EncodeFrame error = %v, want %v", err, tc.want)
			}
			if err := protocol.WriteFrame(io.Discard, tc.frame); !errors.Is(err, tc.want) {
				t.Fatalf("WriteFrame error = %v, want %v", err, tc.want)
			}
		})
	}
}

func TestGoldenVectors(t *testing.T) {
	path := filepath.Join("..", "..", "protocol", "testdata", "frames_v1.golden.json")
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read golden vectors: %v", err)
	}
	var gf goldenFile
	if err := json.Unmarshal(data, &gf); err != nil {
		t.Fatalf("parse golden vectors: %v", err)
	}
	if gf.Format != "acorn-frames-v1" {
		t.Fatalf("format = %q, want acorn-frames-v1", gf.Format)
	}

	for name, code := range gf.TypeCodes {
		ft := protocol.FrameType(code)
		if !ft.Valid() || ft.String() != name {
			t.Fatalf("type_codes %q=%d does not match codec (%v)", name, code, ft)
		}
	}
	if len(gf.TypeCodes) != 19 {
		t.Fatalf("type_codes has %d entries, want 19", len(gf.TypeCodes))
	}

	if len(gf.Vectors) == 0 {
		t.Fatal("no golden vectors")
	}
	seen := map[string]bool{}
	for _, vec := range gf.Vectors {
		if seen[vec.Name] {
			t.Fatalf("duplicate vector name %q", vec.Name)
		}
		seen[vec.Name] = true
		t.Run(vec.Name, func(t *testing.T) {
			wire, err := hex.DecodeString(vec.FullWireHex)
			if err != nil {
				t.Fatalf("full_wire_hex: %v", err)
			}
			payload, err := hex.DecodeString(vec.PayloadHex)
			if err != nil {
				t.Fatalf("payload_hex: %v", err)
			}

			if !vec.Valid {
				wantErr, ok := goldenErrors[vec.Error]
				if !ok {
					t.Fatalf("unknown expected error %q", vec.Error)
				}
				if _, err := protocol.DecodeFrame(wire); !errors.Is(err, wantErr) {
					t.Fatalf("DecodeFrame error = %v, want %v", err, wantErr)
				}
				if vec.Error != "trailing_bytes" {
					if _, err := protocol.ReadFrame(bytes.NewReader(wire)); !errors.Is(err, wantErr) {
						t.Fatalf("ReadFrame error = %v, want %v", err, wantErr)
					}
				}
				return
			}

			gh := vec.Header
			if gh == nil {
				t.Fatal("valid vector missing header")
			}
			if gh.Magic != protocol.Magic || gh.Version != protocol.Version || gh.Reserved != 0 {
				t.Fatalf("unexpected valid header constants: %+v", gh)
			}
			if gh.TypeCode != gf.TypeCodes[gh.Type] {
				t.Fatalf("header type %q code %d disagrees with type_codes", gh.Type, gh.TypeCode)
			}
			if int(gh.PayloadLen) != len(payload) {
				t.Fatalf("header payload_len = %d, payload_hex length = %d", gh.PayloadLen, len(payload))
			}
			if len(wire) != 16+len(payload) {
				t.Fatalf("wire length = %d, want %d", len(wire), 16+len(payload))
			}
			if !strings.EqualFold(hex.EncodeToString(wire[16:]), vec.PayloadHex) {
				t.Fatal("full_wire_hex payload differs from payload_hex")
			}

			got, err := protocol.DecodeFrame(wire)
			if err != nil {
				t.Fatalf("DecodeFrame: %v", err)
			}
			want := protocol.Frame{
				Header: protocol.Header{
					Magic:      gh.Magic,
					Version:    gh.Version,
					Type:       protocol.FrameType(gh.TypeCode),
					Flags:      gh.Flags,
					Reserved:   gh.Reserved,
					StreamID:   gh.StreamID,
					PayloadLen: gh.PayloadLen,
				},
				Payload: payload,
			}
			assertFrameEqual(t, got, want)
			if strings.ToUpper(gh.Type) != got.Header.Type.String() {
				t.Fatalf("type name %q != %s", gh.Type, got.Header.Type.String())
			}

			encoded, err := protocol.EncodeFrame(want)
			if err != nil {
				t.Fatalf("EncodeFrame: %v", err)
			}
			if !bytes.Equal(encoded, wire) {
				t.Fatalf("re-encoded wire = %x, want %x", encoded, wire)
			}
		})
	}
}

func assertFrameEqual(t *testing.T, got, want protocol.Frame) {
	t.Helper()
	if got.Header != want.Header {
		t.Fatalf("header = %+v, want %+v", got.Header, want.Header)
	}
	if !bytes.Equal(got.Payload, want.Payload) {
		t.Fatalf("payload = %x, want %x", got.Payload, want.Payload)
	}
}

func TestTypeConstantsStable(t *testing.T) {
	want := map[string]uint8{
		"HELLO":       1,
		"HELLO_OK":    2,
		"ERROR":       3,
		"OPEN_SHELL":  4,
		"OPEN_EXEC":   5,
		"OPEN_SFTP":   6,
		"OPEN_TCP":    7,
		"OPEN_OK":     8,
		"OPEN_ERR":    9,
		"DATA":        10,
		"STDERR":      11,
		"WINCH":       12,
		"SIGNAL":      13,
		"EXIT":        14,
		"CLOSE_WRITE": 15,
		"CLOSE_READ":  16,
		"CLOSE":       17,
		"STREAM_ERR":  18,
		"WINDOW":      19,
	}
	for name, code := range want {
		ft := protocol.FrameType(code)
		if fmt.Sprint(ft) != name {
			t.Errorf("type %d = %s, want %s", code, ft, name)
		}
	}
}
