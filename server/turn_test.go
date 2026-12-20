package main

import (
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"testing"
	"time"
)

func TestTurnCredentials(t *testing.T) {
	now := time.Unix(1_800_000_000, 0)
	u, c, exp := turnCredentials("s3cret", "dev_1", now, 10*time.Minute)
	if u != "1800000600:dev_1" || !exp.Equal(now.Add(10*time.Minute)) {
		t.Fatalf("username %q", u)
	}
	m := hmac.New(sha1.New, []byte("s3cret"))
	m.Write([]byte(u))
	if want := base64.StdEncoding.EncodeToString(m.Sum(nil)); c != want {
		t.Fatalf("credential %q want %q", c, want)
	}
	// different secret -> different credential
	if _, c2, _ := turnCredentials("other", "dev_1", now, 10*time.Minute); c2 == c {
		t.Fatal("secret not used")
	}
}
