package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/coder/websocket"
)

type Server struct {
	cfg   *Config
	store *Store
	hub   *Hub
	fake  *fakePusher // non-nil in FCM_MODE=fake
	now   func() time.Time
}

func newServer(cfg *Config, st *Store, p Pusher) *Server {
	s := &Server{cfg: cfg, store: st, hub: newHub(st, p), now: time.Now}
	if f, ok := p.(*fakePusher); ok {
		s.fake = f
	}
	return s
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	json.NewEncoder(w).Encode(v)
}

func writeErr(w http.ResponseWriter, code int, msg string) {
	writeJSON(w, code, map[string]string{"error": msg})
}

func readJSON(w http.ResponseWriter, r *http.Request, v any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, 256<<10)
	if err := json.NewDecoder(r.Body).Decode(v); err != nil {
		writeErr(w, 400, "bad json")
		return false
	}
	return true
}

func (s *Server) auth(r *http.Request) (kind, owner string, ok bool) {
	h := r.Header.Get("Authorization")
	tok, found := strings.CutPrefix(h, "Bearer ")
	if !found || tok == "" {
		return "", "", false
	}
	k, o, err := s.store.Lookup(tok)
	return k, o, err == nil
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) { writeJSON(w, 200, map[string]string{"status": "ok"}) })
	mux.HandleFunc("POST /v1/enroll", s.handleEnroll)
	mux.HandleFunc("POST /v1/enroll-tokens", s.handleEnrollToken)
	mux.HandleFunc("GET /v1/devices", s.handleDevices)
	mux.HandleFunc("PUT /v1/devices/me", s.handleDeviceUpdate)
	mux.HandleFunc("PUT /v1/devices/{id}", s.handleDeviceRename)
	mux.HandleFunc("DELETE /v1/devices/{id}", s.handleDeviceDelete)
	mux.HandleFunc("GET /v1/availability", s.handleAvailabilityGet)
	mux.HandleFunc("PUT /v1/availability", s.handleAvailabilityPut)
	mux.HandleFunc("GET /v1/turn", s.handleTurn)
	mux.HandleFunc("GET /v1/inbox", s.handleInbox)
	mux.HandleFunc("POST /v1/inbox/ack", s.handleInboxAck)
	mux.HandleFunc("GET /v1/gateway", s.serveWS("gateway"))
	mux.HandleFunc("GET /v1/device", s.serveWS("device"))
	mux.HandleFunc("GET /v1/debug/pushes", s.handleDebugPushes)
	mux.HandleFunc("GET /pair", s.handlePairPage)
	mux.HandleFunc("GET /.well-known/assetlinks.json", s.handleAssetLinks)
	return s.logging(mux)
}

// logging records method, path and status only. Query strings, headers and bodies are never logged,
// and /pair is not logged at all because its URL carries a pairing token (X6, P7).
func (s *Server) logging(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/pair" || r.URL.Path == "/healthz" {
			next.ServeHTTP(w, r)
			return
		}
		sw := &statusWriter{ResponseWriter: w, code: 200}
		next.ServeHTTP(sw, r)
		log.Printf("%s %s %d", r.Method, r.URL.Path, sw.code)
	})
}

type statusWriter struct {
	http.ResponseWriter
	code int
}

func (w *statusWriter) WriteHeader(c int)           { w.code = c; w.ResponseWriter.WriteHeader(c) }
func (w *statusWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

func validKey(k string) bool {
	b, err := base64.RawURLEncoding.DecodeString(k)
	return err == nil && len(b) == 32
}

func cleanName(n string) string {
	n = strings.TrimSpace(n)
	if len(n) > 64 {
		n = n[:64]
	}
	return n
}

type enrollReq struct {
	Kind      string `json:"kind"`
	Token     string `json:"token"`
	GatewayID string `json:"gateway_id"`
	Name      string `json:"name"`
	PubKey    string `json:"pubkey"`
	FCMToken  string `json:"fcm_token"`
	PairBlob  string `json:"pair_blob"`
}

// POST /v1/enroll exchanges a one-time enrollment token for a long-lived credential (P1, P2, P3).
func (s *Server) handleEnroll(w http.ResponseWriter, r *http.Request) {
	var q enrollReq
	if !readJSON(w, r, &q) {
		return
	}
	if !validKey(q.PubKey) || len(q.PairBlob) > 16*1024 {
		writeErr(w, 400, "bad request")
		return
	}
	name := cleanName(q.Name)
	switch q.Kind {
	case "gateway":
		if _, err := s.store.ConsumeEnrollToken(q.Token, "gateway", s.now()); err != nil {
			writeErr(w, 401, "invalid or used token")
			return
		}
		if q.GatewayID == "" || len(q.GatewayID) > 64 {
			writeErr(w, 400, "bad gateway id")
			return
		}
		tok := newToken("sbg_")
		if err := s.store.AddGateway(Gateway{ID: q.GatewayID, Name: name, PubKey: q.PubKey}, tok); err != nil {
			writeErr(w, 409, "gateway already registered")
			return
		}
		writeJSON(w, 200, map[string]string{"gateway_id": q.GatewayID, "gateway_token": tok})
	case "device":
		gw, err := s.store.ConsumeEnrollToken(q.Token, "device", s.now())
		if err != nil {
			writeErr(w, 401, "invalid, used or expired token")
			return
		}
		if name == "" || q.PairBlob == "" {
			writeErr(w, 400, "name and pair_blob required")
			return
		}
		d := Device{ID: newID("dev_", 8), Name: name, PubKey: q.PubKey, FCMToken: q.FCMToken}
		tok := newToken("sbd_")
		if err := s.store.AddDevice(d, tok, gw); err != nil {
			writeErr(w, 500, "could not register device")
			return
		}
		s.hub.NotifyGateway(gw, "device.enrolled", map[string]any{"device_id": d.ID, "name": d.Name, "blob": q.PairBlob})
		writeJSON(w, 200, map[string]string{"device_id": d.ID, "device_token": tok, "gateway_id": gw})
	default:
		writeErr(w, 400, "kind must be gateway or device")
	}
}

// POST /v1/enroll-tokens (gateway) mints a single-use device enrollment token valid for 10 minutes (P7).
func (s *Server) handleEnrollToken(w http.ResponseWriter, r *http.Request) {
	kind, gw, ok := s.auth(r)
	if !ok || kind != "gateway" {
		writeErr(w, 401, "unauthorized")
		return
	}
	s.store.PurgeExpiredEnrollTokens(s.now())
	tok := newToken("sbe_")
	ttl := 10 * time.Minute
	if err := s.store.AddEnrollToken(tok, "device", gw, ttl, s.now()); err != nil {
		writeErr(w, 500, "error")
		return
	}
	writeJSON(w, 200, map[string]any{"token": tok, "expires_at": s.now().Add(ttl).UTC().Format(time.RFC3339)})
}

type deviceView struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	Reachable bool   `json:"reachable"`
	Self      bool   `json:"self,omitempty"`
	Created   int64  `json:"created"`
}

func (s *Server) handleDevices(w http.ResponseWriter, r *http.Request) {
	kind, owner, ok := s.auth(r)
	if !ok {
		writeErr(w, 401, "unauthorized")
		return
	}
	var ds []Device
	var err error
	if kind == "gateway" {
		ds, err = s.store.DevicesForGateway(owner)
	} else {
		ds, err = s.store.SiblingDevices(owner)
	}
	if err != nil {
		writeErr(w, 500, "error")
		return
	}
	out := []deviceView{}
	for _, d := range ds {
		v := deviceView{ID: d.ID, Name: d.Name, Reachable: s.hub.Reachable(d), Self: kind == "device" && d.ID == owner, Created: d.Created}
		out = append(out, v)
	}
	writeJSON(w, 200, map[string]any{"devices": out})
}

func (s *Server) handleDeviceUpdate(w http.ResponseWriter, r *http.Request) {
	kind, owner, ok := s.auth(r)
	if !ok || kind != "device" {
		writeErr(w, 401, "unauthorized")
		return
	}
	var q struct {
		Name     *string `json:"name"`
		FCMToken *string `json:"fcm_token"`
	}
	if !readJSON(w, r, &q) {
		return
	}
	if q.Name != nil {
		n := cleanName(*q.Name)
		if n == "" {
			writeErr(w, 400, "empty name")
			return
		}
		q.Name = &n
	}
	if err := s.store.UpdateDevice(owner, q.Name, q.FCMToken); err != nil {
		writeErr(w, 500, "error")
		return
	}
	writeJSON(w, 200, map[string]string{"status": "ok"})
}

// allowedFor reports whether the caller (a gateway or a device) may manage device id: a gateway its own pairings, a device itself and
// the devices that share a gateway with it.
func (s *Server) allowedFor(kind, owner, id string) bool {
	if kind == "gateway" {
		return s.store.Paired(id, owner)
	}
	ds, _ := s.store.SiblingDevices(owner)
	for _, d := range ds {
		if d.ID == id {
			return true
		}
	}
	return false
}

// PUT /v1/devices/{id} renames a device (P4).
func (s *Server) handleDeviceRename(w http.ResponseWriter, r *http.Request) {
	kind, owner, ok := s.auth(r)
	if !ok || r.PathValue("id") == "me" {
		writeErr(w, 401, "unauthorized")
		return
	}
	var q struct {
		Name string `json:"name"`
	}
	if !readJSON(w, r, &q) {
		return
	}
	n := cleanName(q.Name)
	id := r.PathValue("id")
	if n == "" || !s.allowedFor(kind, owner, id) {
		writeErr(w, 404, "not found")
		return
	}
	if err := s.store.UpdateDevice(id, &n, nil); err != nil {
		writeErr(w, 500, "error")
		return
	}
	writeJSON(w, 200, map[string]string{"status": "ok"})
}

// DELETE /v1/devices/{id}: the credential stops working at once and the gateway is told to drop the pinned key (P5).
func (s *Server) handleDeviceDelete(w http.ResponseWriter, r *http.Request) {
	kind, owner, ok := s.auth(r)
	if !ok {
		writeErr(w, 401, "unauthorized")
		return
	}
	id := r.PathValue("id")
	allowed := s.allowedFor(kind, owner, id)
	if !allowed {
		writeErr(w, 404, "not found")
		return
	}
	gws, err := s.store.RemoveDevice(id)
	if err != nil {
		writeErr(w, 500, "error")
		return
	}
	s.hub.disconnectDevice(id)
	for _, gw := range gws {
		s.hub.NotifyGateway(gw, "device.removed", map[string]any{"device_id": id})
	}
	writeJSON(w, 200, map[string]string{"status": "removed"})
}

func (s *Server) availabilityBody() map[string]any {
	a := s.store.Availability()
	return map[string]any{"enabled": a.Enabled, "timezone": a.Timezone, "windows": a.Windows, "status": a.Evaluate(s.now())}
}

func (s *Server) handleAvailabilityGet(w http.ResponseWriter, r *http.Request) {
	if _, _, ok := s.auth(r); !ok {
		writeErr(w, 401, "unauthorized")
		return
	}
	writeJSON(w, 200, s.availabilityBody())
}

func (s *Server) handleAvailabilityPut(w http.ResponseWriter, r *http.Request) {
	if kind, _, ok := s.auth(r); !ok || kind != "device" {
		writeErr(w, 401, "unauthorized")
		return
	}
	var a Availability
	if !readJSON(w, r, &a) {
		return
	}
	if err := s.store.SetAvailability(a); err != nil {
		writeErr(w, 400, err.Error())
		return
	}
	writeJSON(w, 200, s.availabilityBody())
}

func (s *Server) handleTurn(w http.ResponseWriter, r *http.Request) {
	_, owner, ok := s.auth(r)
	if !ok {
		writeErr(w, 401, "unauthorized")
		return
	}
	if s.cfg.CoturnHost == "" || s.cfg.CoturnSecret == "" {
		writeJSON(w, 200, map[string]any{"ttl": 600, "urls": []string{}, "username": "", "credential": ""})
		return
	}
	ttl := 10 * time.Minute
	u, c, _ := turnCredentials(s.cfg.CoturnSecret, owner, s.now(), ttl)
	hp := s.cfg.CoturnHost + ":" + strconv.Itoa(s.cfg.CoturnPort)
	writeJSON(w, 200, map[string]any{"ttl": int(ttl.Seconds()), "username": u, "credential": c,
		"urls": []string{"stun:" + hp, "turn:" + hp + "?transport=udp", "turn:" + hp + "?transport=tcp"}})
}

func (s *Server) handleInbox(w http.ResponseWriter, r *http.Request) {
	kind, owner, ok := s.auth(r)
	if !ok || kind != "device" {
		writeErr(w, 401, "unauthorized")
		return
	}
	items, err := s.store.Inbox(owner)
	if err != nil {
		writeErr(w, 500, "error")
		return
	}
	writeJSON(w, 200, map[string]any{"messages": items})
}

func (s *Server) handleInboxAck(w http.ResponseWriter, r *http.Request) {
	kind, owner, ok := s.auth(r)
	if !ok || kind != "device" {
		writeErr(w, 401, "unauthorized")
		return
	}
	var q struct {
		IDs []string `json:"ids"`
	}
	if !readJSON(w, r, &q) {
		return
	}
	s.store.AckInbox(owner, q.IDs)
	writeJSON(w, 200, map[string]string{"status": "ok"})
}

// handleDebugPushes lets the fake phone in CI read the pushes FCM_MODE=fake captured for its own device.
func (s *Server) handleDebugPushes(w http.ResponseWriter, r *http.Request) {
	kind, owner, ok := s.auth(r)
	if s.fake == nil || !ok || kind != "device" {
		writeErr(w, 404, "not found")
		return
	}
	d, err := s.store.Device(owner)
	if err != nil {
		writeErr(w, 404, "not found")
		return
	}
	after, _ := strconv.ParseInt(r.URL.Query().Get("after"), 10, 64)
	writeJSON(w, 200, map[string]any{"pushes": s.fake.Since(d.FCMToken, after)})
}

// The /pair page forwards an HTTPS app link to the switchboard:// scheme for browsers that opened it
// without the app installed or without app-link verification. The offer is in the URL fragment, which the browser never sends,
// so this handler (and the server's logs) cannot see the token or the pairing secret. The page itself stores nothing.
func (s *Server) handlePairPage(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Referrer-Policy", "no-referrer")
	fmt.Fprint(w, `<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1"><title>Switchboard</title>
<body style="font-family:sans-serif;background:#0F1517;color:#F2F6F5;padding:2rem"><h1>Open Switchboard</h1>
<p>If the app did not open, install Switchboard on this phone first, then tap the button.</p>
<p><a id=a style="display:inline-block;padding:1rem 1.5rem;background:#2DD4A7;color:#0F1517;border-radius:12px;font-weight:600;text-decoration:none" href="#">Open in Switchboard</a></p>
<script>var u='switchboard://pair?'+location.hash.replace(/^#/,'');document.getElementById('a').href=u;location.href=u;</script>`)
}

func (s *Server) handleAssetLinks(w http.ResponseWriter, r *http.Request) {
	if s.cfg.AppLinkSHA256 == "" {
		writeErr(w, 404, "not found")
		return
	}
	writeJSON(w, 200, []any{map[string]any{"relation": []string{"delegate_permission/common.handle_all_urls"},
		"target": map[string]any{"namespace": "android_app", "package_name": "xenonisawesome.switchboard", "sha256_cert_fingerprints": []string{s.cfg.AppLinkSHA256}}}})
}

// --- WebSockets -----------------------------------------------------------------------------

func (s *Server) serveWS(want string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		kind, owner, ok := s.auth(r)
		if !ok || kind != want {
			writeErr(w, 401, "unauthorized")
			return
		}
		ws, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		ws.SetReadLimit(256 << 10)
		c := newConn(owner)
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		if want == "gateway" {
			s.hub.attachGateway(owner, c)
			defer s.hub.detachGateway(owner, c)
		} else {
			s.hub.attachDevice(owner, c)
			defer s.hub.detachDevice(owner, c)
		}
		defer ws.CloseNow()
		go func() {
			defer cancel()
			t := time.NewTicker(25 * time.Second)
			defer t.Stop()
			for {
				select {
				case b := <-c.out:
					wctx, wc := context.WithTimeout(ctx, 10*time.Second)
					err := ws.Write(wctx, websocket.MessageText, b)
					wc()
					if err != nil {
						return
					}
				case <-t.C:
					pctx, pc := context.WithTimeout(ctx, 10*time.Second)
					err := ws.Ping(pctx)
					pc()
					if err != nil {
						return
					}
				case <-c.done:
					ws.Close(websocket.StatusNormalClosure, "replaced")
					return
				case <-ctx.Done():
					return
				}
			}
		}()
		for {
			_, data, err := ws.Read(ctx)
			if err != nil {
				c.close()
				return
			}
			var m Msg
			if json.Unmarshal(data, &m) != nil {
				continue
			}
			if want == "gateway" {
				s.hub.onGatewayMsg(owner, c, m)
			} else {
				s.hub.onDeviceMsg(owner, c, m)
			}
		}
	}
}
