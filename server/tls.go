package main

import (
	"crypto/tls"
	"net/http"
	"strings"
)

// tlsConfig enforces TLS 1.2 or newer (X1).
func tlsConfig() *tls.Config { return &tls.Config{MinVersion: tls.VersionTLS12} }

// redirectHandler answers plain HTTP with a redirect to HTTPS and nothing else (X1).
func redirectHandler(publicURL string) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		target := strings.TrimRight(publicURL, "/") + r.URL.Path
		http.Redirect(w, r, target, http.StatusMovedPermanently)
	})
}
