package protocol_test

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"reflect"
	"strconv"
	"strings"
	"testing"

	"github.com/orchard-cde/orchard/acorn/internal/protocol"
)

func newMessage(t protocol.FrameType) protocol.Message {
	switch t {
	case protocol.TypeHello:
		return &protocol.Hello{}
	case protocol.TypeHelloOK:
		return &protocol.HelloOk{}
	case protocol.TypeError:
		return &protocol.SessionError{}
	case protocol.TypeOpenShell:
		return &protocol.OpenShell{}
	case protocol.TypeOpenExec:
		return &protocol.OpenExec{}
	case protocol.TypeOpenSftp:
		return &protocol.OpenSftp{}
	case protocol.TypeOpenTcp:
		return &protocol.OpenTcp{}
	case protocol.TypeOpenOK:
		return &protocol.OpenOk{}
	case protocol.TypeOpenErr:
		return &protocol.OpenErr{}
	case protocol.TypeWinch:
		return &protocol.Winch{}
	case protocol.TypeSignal:
		return &protocol.Signal{}
	case protocol.TypeExit:
		return &protocol.Exit{}
	case protocol.TypeStreamErr:
		return &protocol.StreamErr{}
	case protocol.TypeWindow:
		return &protocol.Window{}
	}
	return nil
}

func TestMessageRoundTrip(t *testing.T) {
	bigEnv := map[string]string{}
	for i := 0; i < protocol.MaxMapEntries; i++ {
		bigEnv["K"+strconv.Itoa(i)] = "v"
	}
	messages := []protocol.Message{
		&protocol.Hello{Version: 1, GatewayBuild: "gw"},
		&protocol.HelloOk{Version: 1, AgentVersion: "0.1.0", OS: "linux", Arch: "amd64", Capabilities: 0xffffffff},
		&protocol.SessionError{Code: protocol.CodeProtocol, Message: "nope"},
		&protocol.OpenShell{
			Cols: 80, Rows: 24, Term: "xterm",
			Env: map[string]string{"A": "1", "B": ""}, Cwd: "/w", UserHint: "dev",
			PtyModes: []byte{0x35, 0, 0, 0, 1, 0},
			Command:  "tty",
		},
		&protocol.OpenExec{Command: strings.Repeat("x", protocol.MaxString), Env: bigEnv, Cwd: "/w"},
		&protocol.OpenSftp{},
		&protocol.OpenTcp{Host: "::1", Port: 8080},
		&protocol.OpenOk{},
		&protocol.OpenErr{Code: protocol.CodeUnsupported, Message: "no"},
		&protocol.Exit{Status: 255},
		&protocol.Winch{Cols: 1, Rows: 2},
		&protocol.Signal{Name: "TERM"},
		&protocol.StreamErr{Code: 2, Message: "boom"},
		&protocol.Window{Budget: 0xffffffff},
	}
	for _, want := range messages {
		t.Run(want.Type().String(), func(t *testing.T) {
			payload, err := protocol.Marshal(want)
			if err != nil {
				t.Fatalf("Marshal: %v", err)
			}
			again, err := protocol.Marshal(want)
			if err != nil || !bytes.Equal(payload, again) {
				t.Fatalf("Marshal is not deterministic (err %v)", err)
			}
			got := newMessage(want.Type())
			if err := protocol.Unmarshal(payload, got); err != nil {
				t.Fatalf("Unmarshal: %v", err)
			}
			if !reflect.DeepEqual(got, want) {
				t.Fatalf("got %+v, want %+v", got, want)
			}
		})
	}
}

func TestMarshalRejectsOverLimit(t *testing.T) {
	long := strings.Repeat("x", protocol.MaxString+1)
	tooMany := map[string]string{}
	for i := 0; i <= protocol.MaxMapEntries; i++ {
		tooMany[strconv.Itoa(i)] = ""
	}
	huge := map[string]string{}
	for i := 0; i < 17; i++ {
		huge[strconv.Itoa(i)] = strings.Repeat("x", protocol.MaxString)
	}
	cases := []struct {
		name string
		msg  protocol.Message
		want error
	}{
		{"string", &protocol.Signal{Name: long}, protocol.ErrFieldTooLarge},
		{"bytes", &protocol.OpenShell{PtyModes: []byte(long)}, protocol.ErrFieldTooLarge},
		{"command", &protocol.OpenShell{Command: long}, protocol.ErrFieldTooLarge},
		{"map_key", &protocol.OpenExec{Env: map[string]string{long: ""}}, protocol.ErrFieldTooLarge},
		{"map_entries", &protocol.OpenExec{Env: tooMany}, protocol.ErrTooManyEntries},
		{"payload", &protocol.OpenExec{Env: huge}, protocol.ErrPayloadTooLarge},
		{"utf8", &protocol.Signal{Name: "\xff"}, protocol.ErrInvalidUTF8},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := protocol.Marshal(tc.msg); !errors.Is(err, tc.want) {
				t.Fatalf("Marshal error = %v, want %v", err, tc.want)
			}
		})
	}
}

func TestUnmarshalRejectsOversizedPayload(t *testing.T) {
	err := protocol.Unmarshal(make([]byte, protocol.MaxFramePayload+1), &protocol.OpenSftp{})
	if !errors.Is(err, protocol.ErrPayloadTooLarge) {
		t.Fatalf("Unmarshal error = %v, want %v", err, protocol.ErrPayloadTooLarge)
	}
}

var messageErrors = map[string]error{
	"truncated_message": protocol.ErrTruncatedMessage,
	"trailing_data":     protocol.ErrTrailingData,
	"field_too_large":   protocol.ErrFieldTooLarge,
	"too_many_entries":  protocol.ErrTooManyEntries,
	"unsorted_map":      protocol.ErrUnsortedMap,
	"invalid_utf8":      protocol.ErrInvalidUTF8,
}

func TestMessageGoldenVectors(t *testing.T) {
	data, err := os.ReadFile(filepath.Join("..", "..", "protocol", "testdata", "messages_v1.golden.json"))
	if err != nil {
		t.Fatalf("read golden vectors: %v", err)
	}
	var gf struct {
		Format     string            `json:"format"`
		ErrorCodes map[string]uint32 `json:"error_codes"`
		Vectors    []struct {
			Name       string          `json:"name"`
			TypeCode   uint8           `json:"type_code"`
			Type       string          `json:"type"`
			PayloadHex string          `json:"payload_hex"`
			Fields     json.RawMessage `json:"fields"`
			Valid      bool            `json:"valid"`
			Error      string          `json:"error"`
		} `json:"vectors"`
	}
	if err := json.Unmarshal(data, &gf); err != nil {
		t.Fatalf("parse golden vectors: %v", err)
	}
	if gf.Format != "acorn-messages-v1" || len(gf.Vectors) == 0 {
		t.Fatalf("format = %q with %d vectors", gf.Format, len(gf.Vectors))
	}
	wantCodes := map[string]uint32{
		"UNSUPPORTED_VERSION": protocol.CodeUnsupportedVersion,
		"PROTOCOL":            protocol.CodeProtocol,
		"UNSUPPORTED":         protocol.CodeUnsupported,
	}
	if !reflect.DeepEqual(gf.ErrorCodes, wantCodes) {
		t.Fatalf("error_codes = %v, want %v", gf.ErrorCodes, wantCodes)
	}

	for _, vec := range gf.Vectors {
		t.Run(vec.Name, func(t *testing.T) {
			ft := protocol.FrameType(vec.TypeCode)
			got := newMessage(ft)
			if got == nil || ft.String() != vec.Type {
				t.Fatalf("type %q code %d does not match codec", vec.Type, vec.TypeCode)
			}
			payload, err := hex.DecodeString(vec.PayloadHex)
			if err != nil {
				t.Fatalf("payload_hex: %v", err)
			}
			err = protocol.Unmarshal(payload, got)
			if !vec.Valid {
				want, ok := messageErrors[vec.Error]
				if !ok || !errors.Is(err, want) {
					t.Fatalf("Unmarshal error = %v, want %q", err, vec.Error)
				}
				return
			}
			if err != nil {
				t.Fatalf("Unmarshal: %v", err)
			}

			want := newMessage(ft)
			if err := json.Unmarshal(vec.Fields, want); err != nil {
				t.Fatalf("fields: %v", err)
			}
			if shell, ok := want.(*protocol.OpenShell); ok {
				var f struct {
					PtyModesHex string `json:"pty_modes_hex"`
				}
				if err := json.Unmarshal(vec.Fields, &f); err != nil {
					t.Fatalf("fields: %v", err)
				}
				if f.PtyModesHex != "" {
					if shell.PtyModes, err = hex.DecodeString(f.PtyModesHex); err != nil {
						t.Fatalf("pty_modes_hex: %v", err)
					}
				}
				if len(shell.Env) == 0 {
					shell.Env = nil
				}
			}
			if !reflect.DeepEqual(got, want) {
				t.Fatalf("decoded %+v, want %+v", got, want)
			}
			encoded, err := protocol.Marshal(want)
			if err != nil {
				t.Fatalf("Marshal: %v", err)
			}
			if !bytes.Equal(encoded, payload) {
				t.Fatalf("encoded = %x, want %x", encoded, payload)
			}
		})
	}
}
