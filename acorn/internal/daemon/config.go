package daemon

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"os"
)

// Config is the JSON file passed to `orchard-acorn daemon --config <path>`.
type Config struct {
	URL     string `json:"url"`
	GroveID string `json:"groveId"`
	Secret  string `json:"secret"`
	CAFile  string `json:"caFile,omitempty"`
}

// Load reads and validates a daemon config file.
func Load(path string) (Config, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return Config{}, fmt.Errorf("daemon: read config: %w", err)
	}
	var cfg Config
	if err := json.Unmarshal(data, &cfg); err != nil {
		return Config{}, fmt.Errorf("daemon: parse config: %w", err)
	}
	if err := cfg.Validate(); err != nil {
		return Config{}, err
	}
	return cfg, nil
}

// Validate enforces wss, a grove id and a secret. Never include the secret in
// an error message.
func (c Config) Validate() error {
	u, err := url.Parse(c.URL)
	if err != nil {
		return fmt.Errorf("daemon: invalid url: %w", err)
	}
	if u.Scheme != "wss" {
		return errors.New("daemon: url must use wss")
	}
	if u.Host == "" {
		return errors.New("daemon: url has no host")
	}
	if c.GroveID == "" {
		return errors.New("daemon: groveId is required")
	}
	if c.Secret == "" {
		return errors.New("daemon: secret is required")
	}
	return nil
}
