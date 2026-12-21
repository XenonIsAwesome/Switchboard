# Switchboard protocol reference

The spec's own tables are the source of truth for behavior; this file records the exact wire formats the three parts share.

## Identity and sealed messages (X2, X3, X4)

Every gateway and phone has one Ed25519 key. It signs, and converted to X25519 it receives. Public keys travel as base64url without padding (32 bytes).

```
blob = base64url( crypto_box_seal( signature || plaintext, recipient_x25519_public ) )
signature = Ed25519( DOMAIN || len(ctx) as 2 bytes big endian || ctx || plaintext )      DOMAIN = "switchboard/v1" 0x00
```

The receiver decrypts, then verifies the signature against the sender's **pinned** key. `ctx` ties a blob to its purpose:

| ctx | direction | plaintext (JSON unless noted) |
|---|---|---|
| `pair:<gateway id>` | phone to gateway | `{v, name, pubkey, secret}`; self-signed, so the gateway also checks `secret` (see below) |
| `ring:<call id>` | gateway to phone | `{call_id, model, harness, session, topic, ring_timeout, ts}` |
| `sig:<call id>` | both ways | signaling: `{kind, call_id, ...}` with kind `offer`, `answer`, `ice`, `reconnect` |
| `reply:<call id>` | phone to gateway | UTF-8 text of the saved reply |
| `msg` | gateway to phone | `{call_id, model, harness, session, text, ts}`, stored sealed in the server inbox |

Libsodium on Android (lazysodium) and PyNaCl on the gateway interoperate; `gateway/tests/test_crypto.py` and `app/.../CryptoTest.kt` prove it in both directions with shared vectors in `gateway/tests/vectors/`.

**The pairing secret.** The server relays the phone's sealed key to the gateway, so a key that only the server supplied must never be trusted (P3). The pairing link therefore carries one extra value, `s`, a random secret the gateway generated and the server never sees. The phone puts it inside the sealed pairing blob; the gateway pins the key only if `s` is one it issued, unused and under 15 minutes old. A server that enrolls its own device cannot get a key pinned.

**Voice authentication (X2).** The WebRTC offer and answer travel as `sig:` blobs, so the DTLS fingerprints inside the SDP are covered by the sender's Ed25519 signature, checked against the pinned key. A server that swaps keys or fingerprints produces a signature that does not verify, and the call is dropped on both sides.

## Pairing

`switchboard-gateway pair` (or the MCP tool `start_pairing`) asks the server for a one-time enrollment token (`POST /v1/enroll-tokens`, 10 minutes, single use) and prints:

* `switchboard://pair?server=…&token=…&gateway=…&key=…&s=…&name=…`
* the same fields in the **fragment** of the server's HTTPS app link, `https://<server>/pair#…` (a browser never sends a fragment to the server, so an unverified app link that opens in a browser still keeps the token and secret from it)
* a text code `SBP1-` + base64url(JSON of the same fields)
* a QR code of the `switchboard://` link

## Server HTTP API (`/v1`, JSON, bearer tokens)

| Endpoint | Caller | Notes |
|---|---|---|
| `POST /v1/enroll` | gateway or phone | `{kind:"gateway", token, gateway_id, name, pubkey}` exchanges the bootstrap token from `switchboard-server init` for `gateway_token`. `{kind:"device", token, name, pubkey, fcm_token, pair_blob}` registers a phone and queues `device.enrolled` for the gateway. |
| `POST /v1/enroll-tokens` | gateway | one-time device enrollment token, 10 minutes |
| `GET /v1/devices` | gateway, phone | gateway: its devices. phone: devices sharing a gateway with it. `reachable` = push token or open socket |
| `PUT /v1/devices/me` | phone | `{name?, fcm_token?}` |
| `PUT /v1/devices/{id}` | gateway, phone | rename (P4) |
| `DELETE /v1/devices/{id}` | gateway, phone | the device's token stops working at once; the gateway is told to drop the key (P5) |
| `GET /v1/availability`, `PUT /v1/availability` | read: both. write: phone | `{enabled, timezone, windows:[{days:[1..7], start:"HH:MM", end}]}` plus a computed `status` `{available_now, now, next_available_at, available_for_minutes}` |
| `GET /v1/turn` | both | `{urls, username, credential, ttl}` coturn time-limited credentials (HMAC-SHA1 of `"<expiry>:<id>"`) |
| `GET /v1/inbox`, `POST /v1/inbox/ack` | phone | sealed agent messages not yet acknowledged by this device |
| `GET /healthz` | anyone | liveness |
| `GET /pair` | anyone | forwards the HTTPS link to `switchboard://`; never logged |
| `GET /v1/debug/pushes` | phone | **FCM_MODE=fake only**: the pushes captured for this device (used by the CI fake phone) |

## WebSocket frames (`/v1/gateway`, `/v1/device`)

Text frames, JSON, field `type`.

Gateway to server: `call.request {call_id, ring_timeout, targets:[{device_id, blob}]}`, `call.cancel`, `call.end`, `signal {call_id, device_id, blob}`, `call.leave_message {msg_id, items:[{device_id, blob}]}`, `event.ack {event_id}`.

Server to gateway: `call.result {call_id, status: unavailable|unreachable|no_answer|error, …}`, `call.accepted`, `call.declined`, `call.message {blob}`, `call.ended`, `signal`, `message.stored`, `device.enrolled {device_id, name, blob}`, `device.removed`. Device events survive an offline gateway and repeat until acknowledged.

Phone to server: `call.accept`, `call.decline`, `call.message {blob}`, `call.end`, `signal {call_id, blob}`.

Server to phone: `ring {call_id, blob, expires_at, others}`, `cancel {call_id, reason}` (reasons: `answered_elsewhere`, `declined_elsewhere`, `timeout`, `gateway_cancelled`, `ended`), `accept.ok`, `accept.lost` (another device won), `signal`, `inbox.new`.

The first `call.accept`, `call.decline` or `call.message` for a call wins; every other target is cancelled over its socket and by push.

## FCM data messages (R3, D6)

Only IDs and a type: `{type:"ring", call_id}`, `{type:"cancel", call_id}`, `{type:"message", msg_id}`, `{type:"message_silent", msg_id}` (sent when a message arrives outside the availability windows, so the phone shows no popup sound).

## Call data channel (label `sb`, reliable, JSON)

| Message | Direction | Meaning |
|---|---|---|
| `hello {version, caps}` / `hello {version, barge_in}` | both | gateway announces capabilities; the phone reports its Barge-in setting |
| `transcript {role, text, final}` | gateway to phone | live transcript |
| `speaking {state}` | gateway to phone | `start` or `stop` |
| `tts.flush` | gateway to phone | drop buffered agent audio now (barge-in) |
| `hold` / `resume` | phone to gateway | pause or resume listening and speaking |
| `mute {on}` | phone to gateway | informational |
| `ping {t}` / `pong {t}` | gateway / phone | liveness every 3 s; 10 s of silence ends the call as `connection_lost` |
| `bye {reason}` | both | hangup with a reason |
| `test.script {texts}` | phone to gateway | **mock speech-to-text only**: tells the CI fake phone's expected words |

## Gateway MCP tools

See the README. Status values are listed in the tool descriptions the gateway publishes, and every one is reachable in `gateway/tests/test_mcp.py` and `test_e2e.py`.
