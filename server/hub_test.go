package main

import (
	"encoding/json"
	"path/filepath"
	"testing"
	"time"
)

type env struct {
	t    *testing.T
	st   *Store
	hub  *Hub
	push *fakePusher
	now  time.Time
}

func newEnv(t *testing.T) *env {
	t.Helper()
	st, err := openStore(filepath.Join(t.TempDir(), "d"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	e := &env{t: t, st: st, push: &fakePusher{}, now: time.Date(2026, 3, 4, 10, 0, 0, 0, time.UTC)}
	e.hub = newHub(st, e.push)
	e.hub.now = func() time.Time { return e.now }
	if err := st.AddGateway(Gateway{ID: "gw1", Name: "g", PubKey: "k"}, "gtok"); err != nil {
		t.Fatal(err)
	}
	return e
}

func (e *env) device(id string, fcm string) {
	e.t.Helper()
	if err := e.st.AddDevice(Device{ID: id, Name: id, PubKey: "k", FCMToken: fcm}, "tok-"+id, "gw1"); err != nil {
		e.t.Fatal(err)
	}
}

func next(t *testing.T, c *conn) map[string]any {
	t.Helper()
	select {
	case b := <-c.out:
		var m map[string]any
		json.Unmarshal(b, &m)
		return m
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for message")
	}
	return nil
}

func none(t *testing.T, c *conn) {
	t.Helper()
	select {
	case b := <-c.out:
		t.Fatalf("unexpected message %s", b)
	case <-time.After(150 * time.Millisecond):
	}
}

func request(h *Hub, gc *conn, id string, timeout int, devs ...string) {
	var ts []Target
	for _, d := range devs {
		ts = append(ts, Target{DeviceID: d, Blob: "blob-" + d})
	}
	h.onGatewayMsg("gw1", gc, Msg{Type: "call.request", CallID: id, RingTimeout: timeout, Targets: ts})
}

func TestFirstAnswerWins(t *testing.T) {
	e := newEnv(t)
	e.device("a", "fcm-a")
	e.device("b", "fcm-b")
	gc, a, b := newConn("gw1"), newConn("a"), newConn("b")
	e.hub.attachGateway("gw1", gc)
	e.hub.attachDevice("a", a)
	e.hub.attachDevice("b", b)
	request(e.hub, gc, "c1", 30, "a", "b")
	ra, rb := next(t, a), next(t, b)
	if ra["type"] != "ring" || ra["blob"] != "blob-a" || ra["others"].(float64) != 1 || rb["blob"] != "blob-b" {
		t.Fatalf("ring payloads: %v %v", ra, rb)
	}
	e.hub.onDeviceMsg("a", a, Msg{Type: "call.accept", CallID: "c1"})
	e.hub.onDeviceMsg("b", b, Msg{Type: "call.accept", CallID: "c1"}) // loses the race (M2)
	if m := next(t, a); m["type"] != "accept.ok" {
		t.Fatalf("%v", m)
	}
	if m := next(t, gc); m["type"] != "call.accepted" || m["device_id"] != "a" {
		t.Fatalf("%v", m)
	}
	if m := next(t, b); m["type"] != "cancel" || m["reason"] != "answered_elsewhere" {
		t.Fatalf("%v", m)
	}
	if m := next(t, b); m["type"] != "accept.lost" {
		t.Fatalf("%v", m)
	}
	none(t, gc)
}

func TestDeclineAndMessageSettleCall(t *testing.T) {
	e := newEnv(t)
	e.device("a", "")
	e.device("b", "")
	gc, a, b := newConn("gw1"), newConn("a"), newConn("b")
	e.hub.attachGateway("gw1", gc)
	e.hub.attachDevice("a", a)
	e.hub.attachDevice("b", b)
	request(e.hub, gc, "c1", 30, "a", "b")
	next(t, a)
	next(t, b)
	e.hub.onDeviceMsg("b", b, Msg{Type: "call.message", CallID: "c1", Blob: "sealed-text"})
	if m := next(t, gc); m["type"] != "call.message" || m["blob"] != "sealed-text" || m["device_id"] != "b" {
		t.Fatalf("%v", m)
	}
	if m := next(t, a); m["type"] != "cancel" {
		t.Fatalf("other device must stop ringing: %v", m)
	}
	// a late decline from the other device changes nothing
	e.hub.onDeviceMsg("a", a, Msg{Type: "call.decline", CallID: "c1"})
	none(t, gc)
}

func TestDeclineReported(t *testing.T) {
	e := newEnv(t)
	e.device("a", "")
	gc, a := newConn("gw1"), newConn("a")
	e.hub.attachGateway("gw1", gc)
	e.hub.attachDevice("a", a)
	request(e.hub, gc, "c1", 30, "a")
	next(t, a)
	e.hub.onDeviceMsg("a", a, Msg{Type: "call.decline", CallID: "c1"})
	if m := next(t, gc); m["type"] != "call.declined" {
		t.Fatalf("%v", m)
	}
}

func TestOutsideHoursDoesNotWakeAnyPhone(t *testing.T) {
	e := newEnv(t)
	e.device("a", "fcm-a")
	e.st.SetAvailability(Availability{Enabled: true, Timezone: "UTC", Windows: []Window{{Days: []int{1, 2, 3, 4, 5}, Start: "20:00", End: "22:00"}}})
	gc, a := newConn("gw1"), newConn("a")
	e.hub.attachGateway("gw1", gc)
	e.hub.attachDevice("a", a)
	request(e.hub, gc, "c1", 30, "a")
	m := next(t, gc)
	if m["type"] != "call.result" || m["status"] != "unavailable" || m["reason"] != "outside_available_hours" ||
		m["next_available_at"] != "2026-03-04T20:00:00Z" || m["available_for_minutes"].(float64) != 120 || m["now"] == nil {
		t.Fatalf("%v", m)
	}
	none(t, a)
	time.Sleep(50 * time.Millisecond)
	if len(e.push.Since("fcm-a", 0)) != 0 {
		t.Fatal("a push was sent while unavailable")
	}
}

func TestPushCarriesOnlyIDAndType(t *testing.T) {
	e := newEnv(t)
	e.device("a", "fcm-a")
	gc := newConn("gw1")
	e.hub.attachGateway("gw1", gc)
	request(e.hub, gc, "c-secret-free", 30, "a") // device offline, push-only
	deadline := time.Now().Add(time.Second)
	for len(e.push.Since("fcm-a", 0)) == 0 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	p := e.push.Since("fcm-a", 0)
	if len(p) != 1 || len(p[0].Data) != 2 || p[0].Data["type"] != "ring" || p[0].Data["call_id"] != "c-secret-free" {
		t.Fatalf("%+v", p)
	}
	// the phone wakes, connects, and still gets the ring with its sealed blob
	a := newConn("a")
	e.hub.attachDevice("a", a)
	if m := next(t, a); m["type"] != "ring" || m["blob"] != "blob-a" {
		t.Fatalf("%v", m)
	}
}

func TestUnreachableAndSkipOffline(t *testing.T) {
	e := newEnv(t)
	e.device("off", "") // no push token, not connected
	gc := newConn("gw1")
	e.hub.attachGateway("gw1", gc)
	request(e.hub, gc, "c1", 30, "off")
	if m := next(t, gc); m["status"] != "unreachable" {
		t.Fatalf("%v", m)
	}
}

func TestNoAnswerAndGatewayCancel(t *testing.T) {
	e := newEnv(t)
	e.device("a", "")
	gc, a := newConn("gw1"), newConn("a")
	e.hub.attachGateway("gw1", gc)
	e.hub.attachDevice("a", a)
	request(e.hub, gc, "c1", 10, "a")
	next(t, a)
	e.hub.ringTimeout("c1")
	if m := next(t, gc); m["status"] != "no_answer" {
		t.Fatalf("%v", m)
	}
	if m := next(t, a); m["type"] != "cancel" || m["reason"] != "timeout" {
		t.Fatalf("%v", m)
	}
	request(e.hub, gc, "c2", 30, "a")
	next(t, a)
	e.hub.onGatewayMsg("gw1", gc, Msg{Type: "call.cancel", CallID: "c2"})
	if m := next(t, a); m["type"] != "cancel" {
		t.Fatalf("%v", m)
	}
}

func TestSignalingRelayOnlyForWinner(t *testing.T) {
	e := newEnv(t)
	e.device("a", "")
	e.device("b", "")
	gc, a, b := newConn("gw1"), newConn("a"), newConn("b")
	e.hub.attachGateway("gw1", gc)
	e.hub.attachDevice("a", a)
	e.hub.attachDevice("b", b)
	request(e.hub, gc, "c1", 30, "a", "b")
	next(t, a)
	next(t, b)
	e.hub.onGatewayMsg("gw1", gc, Msg{Type: "signal", CallID: "c1", DeviceID: "a", Blob: "early"})
	none(t, a) // not accepted yet
	e.hub.onDeviceMsg("a", a, Msg{Type: "call.accept", CallID: "c1"})
	next(t, a)
	next(t, gc)
	next(t, b)
	e.hub.onGatewayMsg("gw1", gc, Msg{Type: "signal", CallID: "c1", DeviceID: "a", Blob: "offer"})
	if m := next(t, a); m["type"] != "signal" || m["blob"] != "offer" {
		t.Fatalf("%v", m)
	}
	e.hub.onDeviceMsg("a", a, Msg{Type: "signal", CallID: "c1", Blob: "answer"})
	if m := next(t, gc); m["type"] != "signal" || m["blob"] != "answer" || m["device_id"] != "a" {
		t.Fatalf("%v", m)
	}
	e.hub.onDeviceMsg("b", b, Msg{Type: "signal", CallID: "c1", Blob: "intruder"})
	none(t, gc)
}

func TestLeaveMessageStoresOnlyCiphertextAndSilence(t *testing.T) {
	e := newEnv(t)
	e.device("a", "fcm-a")
	gc := newConn("gw1")
	e.hub.attachGateway("gw1", gc)
	e.hub.onGatewayMsg("gw1", gc, Msg{Type: "call.leave_message", MsgID: "x", Items: []Target{{DeviceID: "a", Blob: "ciphertext"}, {DeviceID: "stranger", Blob: "no"}}})
	if m := next(t, gc); m["type"] != "message.stored" || m["stored"].(float64) != 1 {
		t.Fatalf("%v", m)
	}
	items, _ := e.st.Inbox("a")
	if len(items) != 1 || items[0].Blob != "ciphertext" || items[0].Silent {
		t.Fatalf("%+v", items)
	}
	time.Sleep(100 * time.Millisecond)
	if p := e.push.Since("fcm-a", 0); len(p) != 1 || p[0].Data["type"] != "message" || p[0].Data["msg_id"] != items[0].ID || len(p[0].Data) != 2 {
		t.Fatalf("%+v", p)
	}
	// outside the windows: silent
	e.st.SetAvailability(Availability{Enabled: true, Timezone: "UTC", Windows: []Window{{Days: []int{1}, Start: "01:00", End: "02:00"}}})
	e.hub.onGatewayMsg("gw1", gc, Msg{Type: "call.leave_message", MsgID: "y", Items: []Target{{DeviceID: "a", Blob: "c2"}}})
	next(t, gc)
	items, _ = e.st.Inbox("a")
	if len(items) != 2 || !items[1].Silent {
		t.Fatalf("%+v", items)
	}
	e.st.AckInbox("a", []string{items[0].ID})
	if items, _ = e.st.Inbox("a"); len(items) != 1 {
		t.Fatal("ack must delete the server copy")
	}
}

func TestEventsSurviveOfflineGateway(t *testing.T) {
	e := newEnv(t)
	e.hub.NotifyGateway("gw1", "device.enrolled", map[string]any{"device_id": "d1", "blob": "b"})
	gc := newConn("gw1")
	e.hub.attachGateway("gw1", gc)
	m := next(t, gc)
	if m["type"] != "device.enrolled" || m["device_id"] != "d1" {
		t.Fatalf("%v", m)
	}
	e.hub.onGatewayMsg("gw1", gc, Msg{Type: "event.ack", EventID: int64(m["event_id"].(float64))})
	if evs, _ := e.st.PendingEvents("gw1"); len(evs) != 0 {
		t.Fatal("acked event must be gone")
	}
}
