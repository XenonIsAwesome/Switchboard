package main

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"time"

	_ "modernc.org/sqlite"
)

// Store is the SQLite device registry. It holds only IDs, timestamps, device names, public keys,
// FCM tokens, hashed credentials, availability windows, and end-to-end sealed ciphertext (inbox, events).
type Store struct{ db *sql.DB }

var errNotFound = errors.New("not found")

const schema = `
CREATE TABLE IF NOT EXISTS credentials (hash TEXT PRIMARY KEY, kind TEXT NOT NULL, owner_id TEXT NOT NULL DEFAULT '', created INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS enroll_tokens (hash TEXT PRIMARY KEY, kind TEXT NOT NULL, gateway_id TEXT NOT NULL DEFAULT '', expires INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS gateways (id TEXT PRIMARY KEY, name TEXT NOT NULL, pubkey TEXT NOT NULL, created INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS devices (id TEXT PRIMARY KEY, name TEXT NOT NULL, pubkey TEXT NOT NULL, fcm_token TEXT NOT NULL DEFAULT '', created INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS pairings (device_id TEXT NOT NULL, gateway_id TEXT NOT NULL, PRIMARY KEY (device_id, gateway_id));
CREATE TABLE IF NOT EXISTS gateway_events (id INTEGER PRIMARY KEY AUTOINCREMENT, gateway_id TEXT NOT NULL, type TEXT NOT NULL, payload TEXT NOT NULL, created INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS inbox (id TEXT PRIMARY KEY, device_id TEXT NOT NULL, blob TEXT NOT NULL, silent INTEGER NOT NULL DEFAULT 0, created INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);
`

func openStore(dir string) (*Store, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	db, err := sql.Open("sqlite", "file:"+filepath.Join(dir, "switchboard.db")+"?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_pragma=foreign_keys(1)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1)
	if _, err := db.Exec(schema); err != nil {
		return nil, err
	}
	return &Store{db}, nil
}

func (s *Store) Close() error { return s.db.Close() }

// --- credentials -------------------------------------------------------------------------

func (s *Store) AddCredential(token, kind, owner string) error {
	_, err := s.db.Exec(`INSERT INTO credentials(hash,kind,owner_id,created) VALUES(?,?,?,?)`, hashToken(token), kind, owner, time.Now().Unix())
	return err
}

// Lookup resolves a bearer token to (kind, owner id).
func (s *Store) Lookup(token string) (kind, owner string, err error) {
	err = s.db.QueryRow(`SELECT kind, owner_id FROM credentials WHERE hash=?`, hashToken(token)).Scan(&kind, &owner)
	if errors.Is(err, sql.ErrNoRows) {
		err = errNotFound
	}
	return
}

func (s *Store) AddEnrollToken(token, kind, gatewayID string, ttl time.Duration, now time.Time) error {
	_, err := s.db.Exec(`INSERT INTO enroll_tokens(hash,kind,gateway_id,expires) VALUES(?,?,?,?)`, hashToken(token), kind, gatewayID, now.Add(ttl).Unix())
	return err
}

// ConsumeEnrollToken atomically removes the token (single use) and reports what it was for.
func (s *Store) ConsumeEnrollToken(token, kind string, now time.Time) (gatewayID string, err error) {
	tx, err := s.db.Begin()
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	var exp int64
	var k string
	err = tx.QueryRow(`SELECT kind, gateway_id, expires FROM enroll_tokens WHERE hash=?`, hashToken(token)).Scan(&k, &gatewayID, &exp)
	if errors.Is(err, sql.ErrNoRows) {
		return "", errNotFound
	}
	if err != nil {
		return "", err
	}
	if _, err := tx.Exec(`DELETE FROM enroll_tokens WHERE hash=?`, hashToken(token)); err != nil {
		return "", err
	}
	if k != kind || now.Unix() > exp {
		return "", errNotFound
	}
	return gatewayID, tx.Commit()
}

func (s *Store) PurgeExpiredEnrollTokens(now time.Time) {
	s.db.Exec(`DELETE FROM enroll_tokens WHERE expires < ?`, now.Unix())
}

// --- gateways / devices ------------------------------------------------------------------

type Gateway struct{ ID, Name, PubKey string }

type Device struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	PubKey   string `json:"pubkey,omitempty"`
	FCMToken string `json:"-"`
	Created  int64  `json:"created"`
}

func (s *Store) AddGateway(g Gateway, token string) error {
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err := tx.Exec(`INSERT INTO gateways(id,name,pubkey,created) VALUES(?,?,?,?)`, g.ID, g.Name, g.PubKey, time.Now().Unix()); err != nil {
		return err
	}
	if _, err := tx.Exec(`INSERT INTO credentials(hash,kind,owner_id,created) VALUES(?,?,?,?)`, hashToken(token), "gateway", g.ID, time.Now().Unix()); err != nil {
		return err
	}
	return tx.Commit()
}

func (s *Store) Gateway(id string) (Gateway, error) {
	var g Gateway
	err := s.db.QueryRow(`SELECT id,name,pubkey FROM gateways WHERE id=?`, id).Scan(&g.ID, &g.Name, &g.PubKey)
	if errors.Is(err, sql.ErrNoRows) {
		err = errNotFound
	}
	return g, err
}

func (s *Store) AddDevice(d Device, token, gatewayID string) error {
	tx, err := s.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	now := time.Now().Unix()
	if _, err := tx.Exec(`INSERT INTO devices(id,name,pubkey,fcm_token,created) VALUES(?,?,?,?,?)`, d.ID, d.Name, d.PubKey, d.FCMToken, now); err != nil {
		return err
	}
	if _, err := tx.Exec(`INSERT INTO credentials(hash,kind,owner_id,created) VALUES(?,?,?,?)`, hashToken(token), "device", d.ID, now); err != nil {
		return err
	}
	if _, err := tx.Exec(`INSERT INTO pairings(device_id,gateway_id) VALUES(?,?)`, d.ID, gatewayID); err != nil {
		return err
	}
	return tx.Commit()
}

func (s *Store) Device(id string) (Device, error) {
	var d Device
	err := s.db.QueryRow(`SELECT id,name,pubkey,fcm_token,created FROM devices WHERE id=?`, id).Scan(&d.ID, &d.Name, &d.PubKey, &d.FCMToken, &d.Created)
	if errors.Is(err, sql.ErrNoRows) {
		err = errNotFound
	}
	return d, err
}

func (s *Store) UpdateDevice(id string, name, fcm *string) error {
	if name != nil {
		if _, err := s.db.Exec(`UPDATE devices SET name=? WHERE id=?`, *name, id); err != nil {
			return err
		}
	}
	if fcm != nil {
		if _, err := s.db.Exec(`UPDATE devices SET fcm_token=? WHERE id=?`, *fcm, id); err != nil {
			return err
		}
	}
	return nil
}

// DevicesForGateway lists devices paired with one gateway.
func (s *Store) DevicesForGateway(gw string) ([]Device, error) {
	return s.queryDevices(`SELECT d.id,d.name,d.pubkey,d.fcm_token,d.created FROM devices d JOIN pairings p ON p.device_id=d.id WHERE p.gateway_id=? ORDER BY d.created`, gw)
}

// SiblingDevices lists devices that share at least one gateway with the given device (including itself).
func (s *Store) SiblingDevices(dev string) ([]Device, error) {
	return s.queryDevices(`SELECT DISTINCT d.id,d.name,d.pubkey,d.fcm_token,d.created FROM devices d JOIN pairings p ON p.device_id=d.id
		WHERE p.gateway_id IN (SELECT gateway_id FROM pairings WHERE device_id=?) OR d.id=? ORDER BY d.created`, dev, dev)
}

func (s *Store) queryDevices(q string, args ...any) ([]Device, error) {
	rows, err := s.db.Query(q, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []Device{}
	for rows.Next() {
		var d Device
		if err := rows.Scan(&d.ID, &d.Name, &d.PubKey, &d.FCMToken, &d.Created); err != nil {
			return nil, err
		}
		out = append(out, d)
	}
	return out, rows.Err()
}

func (s *Store) GatewaysOfDevice(dev string) ([]string, error) {
	rows, err := s.db.Query(`SELECT gateway_id FROM pairings WHERE device_id=?`, dev)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []string
	for rows.Next() {
		var g string
		rows.Scan(&g)
		out = append(out, g)
	}
	return out, nil
}

func (s *Store) Paired(dev, gw string) bool {
	var n int
	s.db.QueryRow(`SELECT COUNT(*) FROM pairings WHERE device_id=? AND gateway_id=?`, dev, gw).Scan(&n)
	return n > 0
}

// RemoveDevice deletes the device, its credentials, pairings and inbox, and returns the gateways to tell (P5).
func (s *Store) RemoveDevice(id string) ([]string, error) {
	gws, _ := s.GatewaysOfDevice(id)
	tx, err := s.db.Begin()
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	for _, q := range []string{
		`DELETE FROM credentials WHERE kind='device' AND owner_id=?`,
		`DELETE FROM pairings WHERE device_id=?`,
		`DELETE FROM inbox WHERE device_id=?`,
		`DELETE FROM devices WHERE id=?`,
	} {
		if _, err := tx.Exec(q, id); err != nil {
			return nil, err
		}
	}
	return gws, tx.Commit()
}

// --- gateway event queue (device.enrolled / device.removed survive a gateway being offline) -----------

type Event struct {
	ID      int64           `json:"event_id"`
	Type    string          `json:"type"`
	Payload json.RawMessage `json:"-"`
}

func (s *Store) AddEvent(gw, typ string, payload any) (int64, error) {
	b, _ := json.Marshal(payload)
	r, err := s.db.Exec(`INSERT INTO gateway_events(gateway_id,type,payload,created) VALUES(?,?,?,?)`, gw, typ, string(b), time.Now().Unix())
	if err != nil {
		return 0, err
	}
	return r.LastInsertId()
}

func (s *Store) PendingEvents(gw string) ([]Event, error) {
	rows, err := s.db.Query(`SELECT id,type,payload FROM gateway_events WHERE gateway_id=? ORDER BY id`, gw)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Event
	for rows.Next() {
		var e Event
		var p string
		if err := rows.Scan(&e.ID, &e.Type, &p); err != nil {
			return nil, err
		}
		e.Payload = json.RawMessage(p)
		out = append(out, e)
	}
	return out, nil
}

func (s *Store) AckEvent(gw string, id int64) {
	s.db.Exec(`DELETE FROM gateway_events WHERE id=? AND gateway_id=?`, id, gw)
}

// --- inbox ---------------------------------------------------------------------------------

type InboxItem struct {
	ID      string `json:"id"`
	Blob    string `json:"blob"`
	Silent  bool   `json:"silent"`
	Created int64  `json:"created_at"`
}

func (s *Store) AddInbox(dev string, blob string, silent bool) (string, error) {
	id := newID("m_", 12)
	sv := 0
	if silent {
		sv = 1
	}
	_, err := s.db.Exec(`INSERT INTO inbox(id,device_id,blob,silent,created) VALUES(?,?,?,?,?)`, id, dev, blob, sv, time.Now().Unix())
	return id, err
}

func (s *Store) Inbox(dev string) ([]InboxItem, error) {
	rows, err := s.db.Query(`SELECT id,blob,silent,created FROM inbox WHERE device_id=? ORDER BY rowid`, dev)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []InboxItem{}
	for rows.Next() {
		var it InboxItem
		var sv int
		if err := rows.Scan(&it.ID, &it.Blob, &sv, &it.Created); err != nil {
			return nil, err
		}
		it.Silent = sv == 1
		out = append(out, it)
	}
	return out, nil
}

func (s *Store) AckInbox(dev string, ids []string) {
	for _, id := range ids {
		s.db.Exec(`DELETE FROM inbox WHERE id=? AND device_id=?`, id, dev)
	}
}

// PurgeInbox deletes ciphertext no device fetched within 30 days (D5).
func (s *Store) PurgeInbox(now time.Time) {
	s.db.Exec(`DELETE FROM inbox WHERE created < ?`, now.Add(-30*24*time.Hour).Unix())
}

// --- availability --------------------------------------------------------------------------

func (s *Store) Availability() Availability {
	var v string
	if err := s.db.QueryRow(`SELECT value FROM settings WHERE key='availability'`).Scan(&v); err != nil {
		return defaultAvailability()
	}
	a := defaultAvailability()
	if json.Unmarshal([]byte(v), &a) != nil {
		return defaultAvailability()
	}
	return a
}

func (s *Store) SetAvailability(a Availability) error {
	if err := a.Validate(); err != nil {
		return fmt.Errorf("invalid availability: %w", err)
	}
	if a.Windows == nil {
		a.Windows = []Window{}
	}
	b, _ := json.Marshal(a)
	_, err := s.db.Exec(`INSERT INTO settings(key,value) VALUES('availability',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value`, string(b))
	return err
}
