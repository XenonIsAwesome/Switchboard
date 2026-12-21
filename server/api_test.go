package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
)

type apiEnv struct {
	t   *testing.T
	ts  *httptest.Server
	srv *Server
}

func newAPIEnv(t *testing.T) *apiEnv {
	st, err := openStore(filepath.Join(t.TempDir(), "d"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	srv := newServer(&Config{CoturnHost: "turn.example.org", CoturnPort: 3478, CoturnSecret: "sec"}, st, &fakePusher{})
	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(ts.Close)
	return &apiEnv{t, ts, srv}
}

func (e *apiEnv) do(method, path, tok string, body any) (int, map[string]any) {
	var rd io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, e.ts.URL+path, rd)
	if tok != "" {
		req.Header.Set("Authorization", "Bearer "+tok)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	defer resp.Body.Close()
	var m map[string]any
	json.NewDecoder(resp.Body).Decode(&m)
	return resp.StatusCode, m
}

func key() string { return base64.RawURLEncoding.EncodeToString(make([]byte, 32)) }

func (e *apiEnv) ws(path, tok string) *websocket.Conn {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	c, _, err := websocket.Dial(ctx, "ws"+strings.TrimPrefix(e.ts.URL, "http")+path, &websocket.DialOptions{HTTPHeader: http.Header{"Authorization": {"Bearer " + tok}}})
	if err != nil {
		e.t.Fatal(err)
	}
	e.t.Cleanup(func() { c.CloseNow() })
	return c
}

func wsRead(t *testing.T, c *websocket.Conn) map[string]any {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	_, b, err := c.Read(ctx)
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]any
	json.Unmarshal(b, &m)
	return m
}

func wsWrite(t *testing.T, c *websocket.Conn, v any) {
	b, _ := json.Marshal(v)
	if err := c.Write(context.Background(), websocket.MessageText, b); err != nil {
		t.Fatal(err)
	}
}

func TestPairingAndCallOverRealSockets(t *testing.T) {
	var logs bytes.Buffer
	log.SetOutput(&logs)
	defer log.SetOutput(io.Discard)
	e := newAPIEnv(t)

	// P1/P2: bootstrap token -> gateway credential; gateway mints a device enrollment token.
	boot := newToken("sbb_")
	e.srv.store.AddEnrollToken(boot, "gateway", "", time.Hour, time.Now())
	code, m := e.do("POST", "/v1/enroll", "", enrollReq{Kind: "gateway", Token: boot, GatewayID: "gw_test", Name: "gw", PubKey: key()})
	if code != 200 {
		t.Fatal(code, m)
	}
	gtok := m["gateway_token"].(string)
	if code, _ = e.do("POST", "/v1/enroll", "", enrollReq{Kind: "gateway", Token: boot, GatewayID: "gw2", PubKey: key()}); code != 401 {
		t.Fatalf("bootstrap token reused: %d", code)
	}
	code, m = e.do("POST", "/v1/enroll-tokens", gtok, nil)
	if code != 200 {
		t.Fatal(code, m)
	}
	etok := m["token"].(string)

	// P3: device enrolls with the sealed pairing blob; gateway is told.
	gw := e.ws("/v1/gateway", gtok)
	code, m = e.do("POST", "/v1/enroll", "", enrollReq{Kind: "device", Token: etok, Name: "Pixel", PubKey: key(), FCMToken: "fcm1", PairBlob: "sealed-pair"})
	if code != 200 {
		t.Fatal(code, m)
	}
	dtok, did := m["device_token"].(string), m["device_id"].(string)
	if ev := wsRead(t, gw); ev["type"] != "device.enrolled" || ev["device_id"] != did || ev["blob"] != "sealed-pair" {
		t.Fatalf("%v", ev)
	}
	if code, _ = e.do("POST", "/v1/enroll", "", enrollReq{Kind: "device", Token: etok, Name: "x", PubKey: key(), PairBlob: "b"}); code != 401 {
		t.Fatalf("enrollment token reused: %d", code)
	}

	// auth boundaries
	if code, _ = e.do("GET", "/v1/devices", "", nil); code != 401 {
		t.Fatal("anonymous list")
	}
	if code, _ = e.do("PUT", "/v1/availability", gtok, Availability{Timezone: "UTC"}); code != 401 {
		t.Fatal("gateways must not edit availability")
	}
	code, m = e.do("GET", "/v1/devices", gtok, nil)
	if code != 200 || len(m["devices"].([]any)) != 1 || !m["devices"].([]any)[0].(map[string]any)["reachable"].(bool) {
		t.Fatal(code, m)
	}
	if code, m = e.do("GET", "/v1/turn", dtok, nil); code != 200 || len(m["urls"].([]any)) != 3 || !strings.Contains(m["username"].(string), ":") {
		t.Fatal(code, m)
	}

	// a call: gateway -> push -> phone connects -> accept -> signaling
	wsWrite(t, gw, map[string]any{"type": "call.request", "call_id": "call1", "ring_timeout": 30, "targets": []Target{{DeviceID: did, Blob: "SEALED-CALLER-DETAILS"}}})
	time.Sleep(100 * time.Millisecond)
	_, pm := e.do("GET", "/v1/debug/pushes?after=0", dtok, nil)
	pushes := pm["pushes"].([]any)
	if len(pushes) != 1 || pushes[0].(map[string]any)["data"].(map[string]any)["type"] != "ring" {
		t.Fatalf("%v", pm)
	}
	ph := e.ws("/v1/device", dtok)
	if r := wsRead(t, ph); r["type"] != "ring" || r["blob"] != "SEALED-CALLER-DETAILS" {
		t.Fatalf("%v", r)
	}
	wsWrite(t, ph, map[string]any{"type": "call.accept", "call_id": "call1"})
	if r := wsRead(t, ph); r["type"] != "accept.ok" {
		t.Fatalf("%v", r)
	}
	if r := wsRead(t, gw); r["type"] != "call.accepted" || r["device_id"] != did {
		t.Fatalf("%v", r)
	}
	wsWrite(t, gw, map[string]any{"type": "signal", "call_id": "call1", "device_id": did, "blob": "SEALED-OFFER"})
	if r := wsRead(t, ph); r["type"] != "signal" || r["blob"] != "SEALED-OFFER" {
		t.Fatalf("%v", r)
	}

	// X6: nothing sensitive in the server log
	for _, secret := range []string{"SEALED-CALLER-DETAILS", "SEALED-OFFER", "sealed-pair", gtok, dtok, etok} {
		if strings.Contains(logs.String(), secret) {
			t.Fatalf("server log leaks %q", secret)
		}
	}

	// P5: removal revokes immediately and tells the gateway
	if code, _ = e.do("DELETE", "/v1/devices/"+did, gtok, nil); code != 200 {
		t.Fatal(code)
	}
	if code, _ = e.do("GET", "/v1/inbox", dtok, nil); code != 401 {
		t.Fatalf("removed device still authenticated: %d", code)
	}
	if ev := wsRead(t, gw); ev["type"] != "device.removed" || ev["device_id"] != did {
		t.Fatalf("%v", ev)
	}
}

func TestPairPageNotLoggedAndRedirectDropsQuery(t *testing.T) {
	var logs bytes.Buffer
	log.SetOutput(&logs)
	defer log.SetOutput(io.Discard)
	e := newAPIEnv(t)
	resp, err := http.Get(e.ts.URL + "/pair?token=SECRETTOKEN")
	if err != nil || resp.StatusCode != 200 {
		t.Fatal(err)
	}
	if strings.Contains(logs.String(), "SECRETTOKEN") || strings.Contains(logs.String(), "/pair") {
		t.Fatalf("pairing link logged: %q", logs.String())
	}
	rr := httptest.NewRecorder()
	redirectHandler("https://sb.example.org").ServeHTTP(rr, httptest.NewRequest("GET", "http://x/pair?token=SECRETTOKEN", nil))
	if rr.Code != 301 || strings.Contains(rr.Header().Get("Location"), "SECRETTOKEN") {
		t.Fatalf("%d %s", rr.Code, rr.Header().Get("Location"))
	}
}

func TestTLSMinVersion(t *testing.T) {
	if tlsConfig().MinVersion != tls.VersionTLS12 {
		t.Fatal("X1: TLS 1.2 minimum")
	}
}

func TestAvailabilityRoundTrip(t *testing.T) {
	e := newAPIEnv(t)
	e.srv.store.AddGateway(Gateway{ID: "g", PubKey: key()}, "gt")
	e.srv.store.AddEnrollToken("et", "device", "g", time.Hour, time.Now())
	_, m := e.do("POST", "/v1/enroll", "", enrollReq{Kind: "device", Token: "et", Name: "p", PubKey: key(), PairBlob: "b"})
	dtok := m["device_token"].(string)
	code, m := e.do("PUT", "/v1/availability", dtok, Availability{Enabled: true, Timezone: "Europe/Paris", Windows: []Window{{Days: []int{1, 2}, Start: "08:00", End: "09:00"}}})
	if code != 200 || m["status"] == nil {
		t.Fatal(code, m)
	}
	if code, _ = e.do("PUT", "/v1/availability", dtok, Availability{Enabled: true, Timezone: "Bad/Zone"}); code != 400 {
		t.Fatal("invalid zone accepted")
	}
	code, m = e.do("GET", "/v1/availability", "gt", nil)
	if code != 200 || m["timezone"] != "Europe/Paris" {
		t.Fatal(code, m)
	}
}

func TestRenameDevicesFromGatewayAndFromApp(t *testing.T) {
	e := newAPIEnv(t)
	e.srv.store.AddGateway(Gateway{ID: "g", PubKey: key()}, "gt")
	mk := func(name string) (id, tok string) {
		e.srv.store.AddEnrollToken("et-"+name, "device", "g", time.Hour, time.Now())
		_, m := e.do("POST", "/v1/enroll", "", enrollReq{Kind: "device", Token: "et-" + name, Name: name, PubKey: key(), PairBlob: "b"})
		return m["device_id"].(string), m["device_token"].(string)
	}
	id1, t1 := mk("one")
	id2, _ := mk("two")
	if code, _ := e.do("PUT", "/v1/devices/"+id1, "gt", map[string]string{"name": "Kitchen tablet"}); code != 200 {
		t.Fatal("gateway rename", code)
	}
	if code, _ := e.do("PUT", "/v1/devices/"+id2, t1, map[string]string{"name": "Pixel"}); code != 200 {
		t.Fatal("app renames a sibling", code)
	}
	if code, _ := e.do("PUT", "/v1/devices/"+id2, "nope", map[string]string{"name": "x"}); code != 401 {
		t.Fatal("anonymous rename")
	}
	e.srv.store.AddGateway(Gateway{ID: "g2", PubKey: key()}, "gt2")
	if code, _ := e.do("PUT", "/v1/devices/"+id1, "gt2", map[string]string{"name": "x"}); code != 404 {
		t.Fatal("another gateway must not rename it", code)
	}
	_, m := e.do("GET", "/v1/devices", "gt", nil)
	names := []string{}
	for _, d := range m["devices"].([]any) {
		names = append(names, d.(map[string]any)["name"].(string))
	}
	if len(names) != 2 || names[0] != "Kitchen tablet" || names[1] != "Pixel" {
		t.Fatal(names)
	}
}

func TestPlainHTTPOnlyOnLoopbackOrBehindAProxy(t *testing.T) {
	cases := []struct {
		c  Config
		ok bool
	}{
		{Config{Listen: "127.0.0.1:8080"}, true},
		{Config{Listen: "localhost:8080"}, true},
		{Config{Listen: "[::1]:8080"}, true},
		{Config{Listen: "0.0.0.0:8080"}, false},
		{Config{Listen: "203.0.113.5:8080"}, false},
		{Config{Listen: "0.0.0.0:8080", BehindProxy: true}, true},
		{Config{Listen: "0.0.0.0:443", TLSCert: "c.pem", TLSKey: "k.pem"}, true},
	}
	for _, c := range cases {
		if err := checkTransport(&c.c); (err == nil) != c.ok {
			t.Errorf("%+v: err=%v want ok=%v", c.c, err, c.ok)
		}
	}
}

func TestPairPageReadsTheFragmentNeverTheQuery(t *testing.T) {
	e := newAPIEnv(t)
	resp, err := http.Get(e.ts.URL + "/pair")
	if err != nil {
		t.Fatal(err)
	}
	b, _ := io.ReadAll(resp.Body)
	page := string(b)
	if !strings.Contains(page, "location.hash") || strings.Contains(page, "location.search") {
		t.Fatalf("the pairing page must take the offer from the fragment only: %s", page)
	}
}
