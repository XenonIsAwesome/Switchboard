package main

import (
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestTokensStoredHashed(t *testing.T) {
	st, _ := openStore(filepath.Join(t.TempDir(), "d"))
	defer st.Close()
	tok := newToken("sbg_")
	st.AddCredential(tok, "gateway", "g1")
	var stored string
	st.db.QueryRow(`SELECT hash FROM credentials`).Scan(&stored)
	if stored == tok || strings.Contains(stored, tok) || len(stored) != 64 {
		t.Fatalf("token must be stored hashed, got %q", stored)
	}
	if k, o, err := st.Lookup(tok); err != nil || k != "gateway" || o != "g1" {
		t.Fatal(k, o, err)
	}
	if _, _, err := st.Lookup(tok + "x"); err == nil {
		t.Fatal("wrong token accepted")
	}
	if a, b := newToken("x"), newToken("x"); a == b {
		t.Fatal("tokens must be random")
	}
}

func TestEnrollTokenSingleUseAndExpiry(t *testing.T) {
	st, _ := openStore(filepath.Join(t.TempDir(), "d"))
	defer st.Close()
	now := time.Now()
	st.AddEnrollToken("t1", "device", "gw1", 10*time.Minute, now)
	if _, err := st.ConsumeEnrollToken("t1", "gateway", now); err == nil {
		t.Fatal("wrong kind accepted")
	}
	st.AddEnrollToken("t2", "device", "gw1", 10*time.Minute, now)
	if gw, err := st.ConsumeEnrollToken("t2", "device", now.Add(9*time.Minute)); err != nil || gw != "gw1" {
		t.Fatal(gw, err)
	}
	if _, err := st.ConsumeEnrollToken("t2", "device", now); err == nil {
		t.Fatal("single use violated")
	}
	st.AddEnrollToken("t3", "device", "gw1", 10*time.Minute, now)
	if _, err := st.ConsumeEnrollToken("t3", "device", now.Add(11*time.Minute)); err == nil {
		t.Fatal("expired token accepted (P7: 10 minutes)")
	}
}

func TestRemoveDeviceRevokesToken(t *testing.T) {
	e := newEnv(t)
	e.device("a", "")
	if _, _, err := e.st.Lookup("tok-a"); err != nil {
		t.Fatal(err)
	}
	gws, err := e.st.RemoveDevice("a")
	if err != nil || len(gws) != 1 || gws[0] != "gw1" {
		t.Fatal(gws, err)
	}
	if _, _, err := e.st.Lookup("tok-a"); err == nil {
		t.Fatal("removed device's token still works (P5)")
	}
}
