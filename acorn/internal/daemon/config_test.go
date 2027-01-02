package daemon

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestConfigValidate(t *testing.T) {
	valid := Config{
		URL:     "wss://gateway.example:8443/acorn/v1/connect",
		GroveID: "grove-1",
		Secret:  "top-secret-value",
	}
	if err := valid.Validate(); err != nil {
		t.Fatalf("Validate valid: %v", err)
	}
	cases := []struct {
		name string
		cfg  Config
	}{
		{"ws rejected", Config{URL: "ws://gateway.example:8443/acorn/v1/connect", GroveID: "g", Secret: "top-secret-value"}},
		{"https rejected", Config{URL: "https://gateway.example:8443", GroveID: "g", Secret: "top-secret-value"}},
		{"empty host", Config{URL: "wss:///acorn/v1/connect", GroveID: "g", Secret: "top-secret-value"}},
		{"missing grove", Config{URL: valid.URL, Secret: "top-secret-value"}},
		{"missing secret", Config{URL: valid.URL, GroveID: "g"}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			err := tc.cfg.Validate()
			if err == nil {
				t.Fatal("Validate = nil, want error")
			}
			if strings.Contains(err.Error(), tc.cfg.Secret) && tc.cfg.Secret != "" {
				t.Fatalf("error leaked secret: %v", err)
			}
		})
	}
}

func TestLoadConfig(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "config.json")
	content := `{"url":"wss://gateway.example:8443/acorn/v1/connect","groveId":"grove-1","secret":"s3cr3t","caFile":"/tmp/ca.pem"}`
	if err := os.WriteFile(path, []byte(content), 0600); err != nil {
		t.Fatal(err)
	}
	cfg, err := Load(path)
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.GroveID != "grove-1" || cfg.Secret != "s3cr3t" || cfg.CAFile != "/tmp/ca.pem" {
		t.Fatalf("Load = %+v", cfg)
	}
	if _, err := Load(filepath.Join(dir, "missing.json")); err == nil {
		t.Fatal("Load missing = nil, want error")
	}
}
