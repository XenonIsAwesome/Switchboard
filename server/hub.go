package main

import (
	"context"
	"encoding/json"
	"log"
	"sync"
	"time"
)

// conn is one live WebSocket, abstracted to a channel so the hub can be tested without sockets.
type conn struct {
	id   string
	out  chan []byte
	done chan struct{}
	once sync.Once
}

func newConn(id string) *conn {
	return &conn{id: id, out: make(chan []byte, 256), done: make(chan struct{})}
}

func (c *conn) close() { c.once.Do(func() { close(c.done) }) }

func (c *conn) send(v any) {
	b, _ := json.Marshal(v)
	select {
	case c.out <- b:
	default:
		c.close() // a peer that cannot keep up is dropped; it reconnects
	}
}

// Msg is every inbound WebSocket frame, gateway or device.
type Msg struct {
	Type        string   `json:"type"`
	CallID      string   `json:"call_id"`
	DeviceID    string   `json:"device_id"`
	Blob        string   `json:"blob"`
	RingTimeout int      `json:"ring_timeout"`
	Targets     []Target `json:"targets"`
	MsgID       string   `json:"msg_id"`
	Items       []Target `json:"items"`
	EventID     int64    `json:"event_id"`
}

type Target struct {
	DeviceID string `json:"device_id"`
	Blob     string `json:"blob"`
}

type callState int

const (
	ringing callState = iota
	active
	over
)

type call struct {
	id      string
	gw      string
	state   callState
	targets map[string]string // device id -> sealed caller details
	winner  string
	timer   *time.Timer
	expires time.Time
	created time.Time
}

type Hub struct {
	store *Store
	push  Pusher
	now   func() time.Time

	mu    sync.Mutex
	gws   map[string]*conn
	devs  map[string]*conn
	calls map[string]*call
}

func newHub(s *Store, p Pusher) *Hub {
	return &Hub{store: s, push: p, now: time.Now, gws: map[string]*conn{}, devs: map[string]*conn{}, calls: map[string]*call{}}
}

// Reachable reports whether a device could be rung now: connected, or it has a push token (M3).
func (h *Hub) Reachable(d Device) bool {
	h.mu.Lock()
	_, on := h.devs[d.ID]
	h.mu.Unlock()
	return on || d.FCMToken != ""
}

// --- connection lifecycle -------------------------------------------------------------------

func (h *Hub) attachGateway(id string, c *conn) {
	h.mu.Lock()
	if old := h.gws[id]; old != nil {
		old.close()
	}
	h.gws[id] = c
	h.mu.Unlock()
	evs, _ := h.store.PendingEvents(id)
	for _, e := range evs {
		h.sendEvent(c, e)
	}
}

func (h *Hub) sendEvent(c *conn, e Event) {
	var payload map[string]any
	json.Unmarshal(e.Payload, &payload)
	payload["type"] = e.Type
	payload["event_id"] = e.ID
	c.send(payload)
}

func (h *Hub) detachGateway(id string, c *conn) {
	h.mu.Lock()
	if h.gws[id] == c {
		delete(h.gws, id)
	}
	h.mu.Unlock()
}

func (h *Hub) attachDevice(id string, c *conn) {
	h.mu.Lock()
	if old := h.devs[id]; old != nil {
		old.close()
	}
	h.devs[id] = c
	var pending []*call
	for _, cl := range h.calls {
		if _, ok := cl.targets[id]; ok && cl.state == ringing {
			pending = append(pending, cl)
		}
	}
	h.mu.Unlock()
	for _, cl := range pending {
		c.send(h.ringMsg(cl, id))
	}
}

func (h *Hub) detachDevice(id string, c *conn) {
	h.mu.Lock()
	if h.devs[id] == c {
		delete(h.devs, id)
	}
	h.mu.Unlock()
}

func (h *Hub) disconnectDevice(id string) {
	h.mu.Lock()
	c := h.devs[id]
	h.mu.Unlock()
	if c != nil {
		c.close()
	}
}

// NotifyGateway queues an event for the gateway (delivered now if it is online, else on connect).
func (h *Hub) NotifyGateway(gw, typ string, payload map[string]any) {
	id, err := h.store.AddEvent(gw, typ, payload)
	if err != nil {
		log.Printf("event queue: %v", err)
		return
	}
	h.mu.Lock()
	c := h.gws[gw]
	h.mu.Unlock()
	if c != nil {
		h.sendEvent(c, Event{ID: id, Type: typ, Payload: mustJSON(payload)})
	}
}

func mustJSON(v any) json.RawMessage { b, _ := json.Marshal(v); return b }

// --- gateway -> server -----------------------------------------------------------------------

func (h *Hub) onGatewayMsg(gw string, c *conn, m Msg) {
	switch m.Type {
	case "call.request":
		h.callRequest(gw, c, m)
	case "call.cancel":
		h.cancelCall(gw, m.CallID, "gateway_cancelled")
	case "call.end":
		h.endCall(gw, m.CallID)
	case "signal":
		h.relaySignalToDevice(gw, m)
	case "call.leave_message":
		h.leaveMessage(gw, c, m)
	case "event.ack":
		h.store.AckEvent(gw, m.EventID)
	}
}

// minRingSeconds is 10 as the spec says; CI sets SB_MIN_RING_SECONDS=1 so the no_answer test is quick.
var minRingSeconds = 10

func clampTimeout(s int) time.Duration {
	if s < minRingSeconds {
		s = minRingSeconds
	}
	if s > 60 {
		s = 60
	}
	return time.Duration(s) * time.Second
}

func (h *Hub) callRequest(gw string, c *conn, m Msg) {
	if m.CallID == "" || len(m.Targets) == 0 {
		c.send(map[string]any{"type": "call.result", "call_id": m.CallID, "status": "error", "reason": "bad_request"})
		return
	}
	now := h.now()
	if s := h.store.Availability().Evaluate(now); !s.AvailableNow {
		c.send(map[string]any{"type": "call.result", "call_id": m.CallID, "status": "unavailable", "reason": "outside_available_hours",
			"next_available_at": s.NextAvailableAt, "available_for_minutes": s.AvailableForMinutes, "now": s.Now})
		return
	}
	cl := &call{id: m.CallID, gw: gw, targets: map[string]string{}, created: now}
	var pushTo []Device
	h.mu.Lock()
	if _, dup := h.calls[m.CallID]; dup {
		h.mu.Unlock()
		c.send(map[string]any{"type": "call.result", "call_id": m.CallID, "status": "error", "reason": "duplicate_call_id"})
		return
	}
	h.mu.Unlock()
	for _, t := range m.Targets {
		if !h.store.Paired(t.DeviceID, gw) {
			continue
		}
		d, err := h.store.Device(t.DeviceID)
		if err != nil || !h.Reachable(d) {
			continue
		}
		cl.targets[d.ID] = t.Blob
		pushTo = append(pushTo, d)
	}
	if len(cl.targets) == 0 {
		c.send(map[string]any{"type": "call.result", "call_id": m.CallID, "status": "unreachable"})
		return
	}
	to := clampTimeout(m.RingTimeout)
	cl.expires = now.Add(to)
	h.mu.Lock()
	h.calls[cl.id] = cl
	cl.timer = time.AfterFunc(to, func() { h.ringTimeout(cl.id) })
	h.mu.Unlock()
	for _, d := range pushTo {
		h.mu.Lock()
		dc := h.devs[d.ID]
		h.mu.Unlock()
		if dc != nil {
			dc.send(h.ringMsg(cl, d.ID))
		}
		if d.FCMToken != "" {
			h.pushDevice(d, map[string]string{"type": "ring", "call_id": cl.id})
		}
	}
}

func (h *Hub) ringMsg(cl *call, dev string) map[string]any {
	return map[string]any{"type": "ring", "call_id": cl.id, "blob": cl.targets[dev], "expires_at": cl.expires.Unix(), "others": len(cl.targets) - 1}
}

func (h *Hub) pushDevice(d Device, data map[string]string) {
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		if err := h.push.Push(ctx, d.FCMToken, data); err == errUnregistered {
			empty := ""
			h.store.UpdateDevice(d.ID, nil, &empty)
		} else if err != nil {
			log.Printf("push failed: %v", err)
		}
	}()
}

// cancelTargets tells every ringing target except `except` to stop (R6), over WebSocket and push.
func (h *Hub) cancelTargets(cl *call, except, reason string) {
	for id := range cl.targets {
		if id == except {
			continue
		}
		h.mu.Lock()
		dc := h.devs[id]
		h.mu.Unlock()
		if dc != nil {
			dc.send(map[string]any{"type": "cancel", "call_id": cl.id, "reason": reason})
		}
		if d, err := h.store.Device(id); err == nil && d.FCMToken != "" {
			h.pushDevice(d, map[string]string{"type": "cancel", "call_id": cl.id})
		}
	}
}

func (h *Hub) toGateway(gw string, v any) {
	h.mu.Lock()
	c := h.gws[gw]
	h.mu.Unlock()
	if c != nil {
		c.send(v)
	}
}

func (h *Hub) ringTimeout(id string) {
	h.mu.Lock()
	cl := h.calls[id]
	if cl == nil || cl.state != ringing {
		h.mu.Unlock()
		return
	}
	cl.state = over
	h.mu.Unlock()
	h.toGateway(cl.gw, map[string]any{"type": "call.result", "call_id": id, "status": "no_answer"})
	h.cancelTargets(cl, "", "timeout")
}

func (h *Hub) cancelCall(gw, id, reason string) {
	h.mu.Lock()
	cl := h.calls[id]
	if cl == nil || cl.gw != gw {
		h.mu.Unlock()
		return
	}
	was := cl.state
	cl.state = over
	if cl.timer != nil {
		cl.timer.Stop()
	}
	winner := cl.winner
	h.mu.Unlock()
	if was == ringing {
		h.cancelTargets(cl, "", reason)
	} else if winner != "" {
		h.mu.Lock()
		dc := h.devs[winner]
		h.mu.Unlock()
		if dc != nil {
			dc.send(map[string]any{"type": "cancel", "call_id": id, "reason": reason})
		}
	}
}

func (h *Hub) endCall(gw, id string) {
	h.cancelCall(gw, id, "ended")
	h.mu.Lock()
	if cl := h.calls[id]; cl != nil && cl.gw == gw {
		delete(h.calls, id)
	}
	h.mu.Unlock()
}

func (h *Hub) relaySignalToDevice(gw string, m Msg) {
	h.mu.Lock()
	cl := h.calls[m.CallID]
	var dc *conn
	if cl != nil && cl.gw == gw && cl.state == active && cl.winner == m.DeviceID {
		dc = h.devs[m.DeviceID]
	}
	h.mu.Unlock()
	if dc != nil {
		dc.send(map[string]any{"type": "signal", "call_id": m.CallID, "blob": m.Blob})
	}
}

func (h *Hub) leaveMessage(gw string, c *conn, m Msg) {
	silent := !h.store.Availability().Evaluate(h.now()).AvailableNow
	stored := 0
	for _, it := range m.Items {
		if !h.store.Paired(it.DeviceID, gw) || len(it.Blob) > 64*1024 {
			continue
		}
		id, err := h.store.AddInbox(it.DeviceID, it.Blob, silent)
		if err != nil {
			continue
		}
		stored++
		typ := "message"
		if silent {
			typ = "message_silent"
		}
		if d, err := h.store.Device(it.DeviceID); err == nil {
			h.mu.Lock()
			dc := h.devs[d.ID]
			h.mu.Unlock()
			if dc != nil {
				dc.send(map[string]any{"type": "inbox.new", "msg_id": id, "silent": silent})
			}
			if d.FCMToken != "" {
				h.pushDevice(d, map[string]string{"type": typ, "msg_id": id})
			}
		}
	}
	c.send(map[string]any{"type": "message.stored", "msg_id": m.MsgID, "stored": stored})
}

// --- device -> server ----------------------------------------------------------------------

func (h *Hub) onDeviceMsg(dev string, c *conn, m Msg) {
	switch m.Type {
	case "call.accept", "call.decline", "call.message":
		h.decide(dev, c, m)
	case "signal":
		h.mu.Lock()
		cl := h.calls[m.CallID]
		ok := cl != nil && cl.state == active && cl.winner == dev
		var gw string
		if ok {
			gw = cl.gw
		}
		h.mu.Unlock()
		if ok {
			h.toGateway(gw, map[string]any{"type": "signal", "call_id": m.CallID, "device_id": dev, "blob": m.Blob})
		}
	case "call.end":
		// the phone hung up or lost the call: free it, tell the gateway
		h.mu.Lock()
		cl := h.calls[m.CallID]
		ok := cl != nil && cl.winner == dev
		var gw string
		if ok {
			gw = cl.gw
			cl.state = over
		}
		h.mu.Unlock()
		if ok {
			h.toGateway(gw, map[string]any{"type": "call.ended", "call_id": m.CallID, "device_id": dev})
		}
	}
}

// decide is the first-answer-wins arbitration (R6, M1, M2): the first accept, decline or message on a
// ringing call settles it; every other device is cancelled and a racing accept is told it lost.
func (h *Hub) decide(dev string, c *conn, m Msg) {
	h.mu.Lock()
	cl := h.calls[m.CallID]
	if cl == nil {
		h.mu.Unlock()
		return
	}
	if _, isTarget := cl.targets[dev]; !isTarget {
		h.mu.Unlock()
		return
	}
	if cl.state != ringing {
		h.mu.Unlock()
		if m.Type == "call.accept" {
			c.send(map[string]any{"type": "accept.lost", "call_id": m.CallID})
		}
		return
	}
	if cl.timer != nil {
		cl.timer.Stop()
	}
	cl.winner = dev
	gw := cl.gw
	switch m.Type {
	case "call.accept":
		cl.state = active
	default:
		cl.state = over
	}
	h.mu.Unlock()

	switch m.Type {
	case "call.accept":
		c.send(map[string]any{"type": "accept.ok", "call_id": cl.id})
		h.toGateway(gw, map[string]any{"type": "call.accepted", "call_id": cl.id, "device_id": dev})
		h.cancelTargets(cl, dev, "answered_elsewhere")
	case "call.decline":
		h.toGateway(gw, map[string]any{"type": "call.declined", "call_id": cl.id, "device_id": dev})
		h.cancelTargets(cl, dev, "declined_elsewhere")
	case "call.message":
		h.toGateway(gw, map[string]any{"type": "call.message", "call_id": cl.id, "device_id": dev, "blob": m.Blob})
		h.cancelTargets(cl, dev, "declined_elsewhere")
	}
}

// Janitor drops calls the gateway never ended.
func (h *Hub) sweep() {
	h.mu.Lock()
	defer h.mu.Unlock()
	for id, cl := range h.calls {
		if h.now().Sub(cl.created) > 3*time.Hour {
			if cl.timer != nil {
				cl.timer.Stop()
			}
			delete(h.calls, id)
		}
	}
}
