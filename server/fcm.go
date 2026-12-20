package main

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"time"
)

// Pusher sends FCM data messages. Messages carry only IDs and a type, never content (R3, D6).
type Pusher interface {
	Push(ctx context.Context, token string, data map[string]string) error
}

var errUnregistered = errors.New("fcm token unregistered")

// FakePush is one captured push in FCM_MODE=fake.
type FakePush struct {
	Token string            `json:"token"`
	Data  map[string]string `json:"data"`
	At    int64             `json:"at"`
}

// fakePusher logs pushes instead of sending them (development and CI) and keeps them for /v1/debug/pushes.
type fakePusher struct {
	mu   sync.Mutex
	list []FakePush
}

func (f *fakePusher) Push(_ context.Context, token string, data map[string]string) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.list = append(f.list, FakePush{token, data, time.Now().UnixMilli()})
	if len(f.list) > 1000 {
		f.list = f.list[len(f.list)-1000:]
	}
	log.Printf("fcm-fake: push type=%s id=%s", data["type"], firstNonEmpty(data["call_id"], data["msg_id"]))
	return nil
}

func (f *fakePusher) Since(token string, after int64) []FakePush {
	f.mu.Lock()
	defer f.mu.Unlock()
	var out []FakePush
	for _, p := range f.list {
		if p.Token == token && p.At > after {
			out = append(out, p)
		}
	}
	return out
}

func firstNonEmpty(a ...string) string {
	for _, s := range a {
		if s != "" {
			return s
		}
	}
	return ""
}

// fcmPusher speaks FCM HTTP v1 with a service-account JWT, using only the standard library.
type fcmPusher struct {
	project  string
	email    string
	key      *rsa.PrivateKey
	tokenURI string
	client   *http.Client
	sendURL  string

	mu     sync.Mutex
	access string
	expiry time.Time
}

func newFCMPusher(saFile string) (*fcmPusher, error) {
	raw, err := os.ReadFile(saFile)
	if err != nil {
		return nil, err
	}
	var sa struct {
		ProjectID   string `json:"project_id"`
		PrivateKey  string `json:"private_key"`
		ClientEmail string `json:"client_email"`
		TokenURI    string `json:"token_uri"`
	}
	if err := json.Unmarshal(raw, &sa); err != nil {
		return nil, err
	}
	blk, _ := pem.Decode([]byte(sa.PrivateKey))
	if blk == nil {
		return nil, errors.New("service account: no PEM private key")
	}
	k, err := x509.ParsePKCS8PrivateKey(blk.Bytes)
	if err != nil {
		return nil, err
	}
	rk, ok := k.(*rsa.PrivateKey)
	if !ok {
		return nil, errors.New("service account: key is not RSA")
	}
	if sa.TokenURI == "" {
		sa.TokenURI = "https://oauth2.googleapis.com/token"
	}
	return &fcmPusher{project: sa.ProjectID, email: sa.ClientEmail, key: rk, tokenURI: sa.TokenURI,
		client:  &http.Client{Timeout: 15 * time.Second},
		sendURL: fmt.Sprintf("https://fcm.googleapis.com/v1/projects/%s/messages:send", sa.ProjectID)}, nil
}

func b64(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

func (p *fcmPusher) accessToken(ctx context.Context) (string, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.access != "" && time.Now().Before(p.expiry.Add(-time.Minute)) {
		return p.access, nil
	}
	now := time.Now()
	hdr, _ := json.Marshal(map[string]string{"alg": "RS256", "typ": "JWT"})
	cl, _ := json.Marshal(map[string]any{"iss": p.email, "scope": "https://www.googleapis.com/auth/firebase.messaging",
		"aud": p.tokenURI, "iat": now.Unix(), "exp": now.Add(55 * time.Minute).Unix()})
	signing := b64(hdr) + "." + b64(cl)
	h := sha256.Sum256([]byte(signing))
	sig, err := rsa.SignPKCS1v15(rand.Reader, p.key, crypto.SHA256, h[:])
	if err != nil {
		return "", err
	}
	form := url.Values{"grant_type": {"urn:ietf:params:oauth:grant-type:jwt-bearer"}, "assertion": {signing + "." + b64(sig)}}
	req, _ := http.NewRequestWithContext(ctx, "POST", p.tokenURI, strings.NewReader(form.Encode()))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	resp, err := p.client.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<16))
	var tr struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int    `json:"expires_in"`
	}
	if resp.StatusCode != 200 || json.Unmarshal(body, &tr) != nil || tr.AccessToken == "" {
		return "", fmt.Errorf("fcm oauth: status %d", resp.StatusCode)
	}
	p.access, p.expiry = tr.AccessToken, now.Add(time.Duration(tr.ExpiresIn)*time.Second)
	return p.access, nil
}

func (p *fcmPusher) Push(ctx context.Context, token string, data map[string]string) error {
	at, err := p.accessToken(ctx)
	if err != nil {
		return err
	}
	body, _ := json.Marshal(map[string]any{"message": map[string]any{
		"token": token, "data": data, "android": map[string]any{"priority": "HIGH", "ttl": "60s"}}})
	req, _ := http.NewRequestWithContext(ctx, "POST", p.sendURL, bytes.NewReader(body))
	req.Header.Set("Authorization", "Bearer "+at)
	req.Header.Set("Content-Type", "application/json")
	resp, err := p.client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	rb, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<16))
	if resp.StatusCode == 404 || strings.Contains(string(rb), "UNREGISTERED") {
		return errUnregistered
	}
	if resp.StatusCode/100 != 2 {
		return fmt.Errorf("fcm send: status %d", resp.StatusCode)
	}
	return nil
}
