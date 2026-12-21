package main

import (
	"fmt"
	"net"
	"os"
	"strconv"

	"github.com/BurntSushi/toml"
)

// Config is server.toml. Every key can be overridden by an SB_<UPPER_KEY> environment variable;
// FCM_MODE is also read directly (real or fake).
type Config struct {
	Listen            string `toml:"listen"`
	PublicURL         string `toml:"public_url"`
	DataDir           string `toml:"data_dir"`
	FCMServiceAccount string `toml:"fcm_service_account"`
	FCMMode           string `toml:"fcm_mode"` // "real" (default) or "fake"
	CoturnHost        string `toml:"coturn_host"`
	CoturnPort        int    `toml:"coturn_port"`
	CoturnSecret      string `toml:"coturn_secret"`
	AppLinkSHA256     string `toml:"app_link_sha256"` // signing cert fingerprint for the HTTPS app link
	TLSCert           string `toml:"tls_cert"`        // optional: terminate TLS here instead of behind a proxy
	TLSKey            string `toml:"tls_key"`
	RedirectListen    string `toml:"redirect_listen"` // optional plain-HTTP listener that only redirects to HTTPS
	BehindProxy       bool   `toml:"behind_proxy"`    // a TLS-terminating proxy (Caddy) is in front, so plain HTTP on a non-loopback address is fine
}

func loadConfig(path string) (*Config, error) {
	c := &Config{Listen: "127.0.0.1:8080", DataDir: "./data", CoturnPort: 3478, FCMMode: "real"}
	if path != "" {
		if _, err := os.Stat(path); err == nil {
			if _, err := toml.DecodeFile(path, c); err != nil {
				return nil, fmt.Errorf("read %s: %w", path, err)
			}
		} else if !os.IsNotExist(err) {
			return nil, err
		}
	}
	env := func(k string, dst *string) {
		if v := os.Getenv(k); v != "" {
			*dst = v
		}
	}
	env("SB_LISTEN", &c.Listen)
	env("SB_PUBLIC_URL", &c.PublicURL)
	env("SB_DATA_DIR", &c.DataDir)
	env("SB_FCM_SERVICE_ACCOUNT", &c.FCMServiceAccount)
	env("FCM_MODE", &c.FCMMode)
	env("SB_COTURN_HOST", &c.CoturnHost)
	env("SB_COTURN_SECRET", &c.CoturnSecret)
	env("SB_APP_LINK_SHA256", &c.AppLinkSHA256)
	env("SB_TLS_CERT", &c.TLSCert)
	env("SB_TLS_KEY", &c.TLSKey)
	env("SB_REDIRECT_LISTEN", &c.RedirectListen)
	if v := os.Getenv("SB_BEHIND_PROXY"); v == "1" || v == "true" {
		c.BehindProxy = true
	}
	if v := os.Getenv("SB_COTURN_PORT"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil {
			return nil, fmt.Errorf("SB_COTURN_PORT: %w", err)
		}
		c.CoturnPort = n
	}
	if c.FCMMode != "real" && c.FCMMode != "fake" {
		return nil, fmt.Errorf("fcm_mode must be real or fake, got %q", c.FCMMode)
	}
	return c, nil
}

// checkTransport enforces X1: all server connections use TLS 1.2 or newer, and plain HTTP is only ever spoken to a TLS proxy on the same
// machine or network. It refuses to start in plain HTTP on a public address unless behind_proxy is set.
func checkTransport(c *Config) error {
	if c.TLSCert != "" || c.BehindProxy {
		return nil
	}
	host, _, err := net.SplitHostPort(c.Listen)
	if err != nil {
		return fmt.Errorf("listen %q: %w", c.Listen, err)
	}
	if ip := net.ParseIP(host); host == "localhost" || (ip != nil && ip.IsLoopback()) {
		return nil
	}
	return fmt.Errorf("refusing to serve plain HTTP on %s: set tls_cert and tls_key, or put a TLS proxy in front and set behind_proxy = true (X1)", c.Listen)
}
