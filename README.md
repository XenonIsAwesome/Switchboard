# Switchboard

Switchboard lets AI agents phone you on your own Android app instead of the cell network. The phone rings with your real ringtone; you answer, decline, or reply with a canned text. An answered call is a live voice conversation: the agent's text is spoken aloud, your speech is transcribed back to text, and the agent only ever handles text.

```
 agents ──MCP──▶ call gateway (Python)  ◀── WebRTC, end to end encrypted ──▶  Switchboard app (Android)
                      │  signaling (sealed)                                           ▲
                      ▼                                                               │ wake-up (FCM, IDs only)
                Switchboard server (Go, public) ───────────────────────────────────────┘
                      └─ coturn: STUN/TURN, only when no direct path
```

* **Call gateway** (`gateway/`, Python 3.12): the MCP server agents call, text to speech and speech to text (Kokoro and NVIDIA Parakeet), and the agent end of the call.
* **Switchboard server** (`server/`, Go, SQLite): device registry, availability windows, wake-up pushes, signaling relay. It never carries audio and never sees content.
* **Switchboard app** (`app/`, Kotlin, Jetpack Compose): ringing screen, in-call screen, settings, availability, inbox.

Voice is DTLS-SRTP between phone and gateway; every payload the server relays (caller details, replies, messages, signaling) is sealed end to end and signed with pinned keys, so a compromised server can neither listen nor impersonate. Details: [docs/PROTOCOL.md](docs/PROTOCOL.md). Choices made while building: [docs/DECISIONS.md](docs/DECISIONS.md). Full emulator session with screenshots: [docs/emulator-session.md](docs/emulator-session.md).

## Quick start

You need: a host with a public DNS name (the server), a machine next to your agents (the gateway, a GPU is optional), an Android 10+ phone, and a Firebase project (below).

### 1. Server

```bash
cp .env.example .env                                  # optional for a first try; see the comments inside
cp ~/firebase-service-account.json secrets/           # see "Firebase" below (or set FCM_MODE=fake in .env to try without it)
docker compose up -d --build                          # the server, on 127.0.0.1:8080
docker compose logs server                            # the one-time gateway token is printed here on first start
```

That is the whole server: one container with its database in a Docker volume. Extras are switched on with profiles:

```bash
# in .env: SB_DOMAIN, SB_PUBLIC_IP, COTURN_SECRET (a long random string), SB_PUBLIC_URL=https://<domain>
docker compose --profile https --profile turn up -d --build     # + Caddy (automatic HTTPS) + coturn (STUN/TURN relay)
```

The server speaks plain HTTP inside its container, so phones outside your network need HTTPS in front of it (the `https` profile does that); open ports 80 and 443 (TCP), 3478 (UDP and TCP) and 49152 to 49251 (UDP, the relay range). By default the server only listens on this machine; set `SB_BIND=0.0.0.0` to reach it from other machines. Check `http://127.0.0.1:8080/healthz`. Update with `git pull && docker compose up -d --build`; your data stays in the volume. If you lose the gateway token, `docker compose exec server switchboard-server gateway-token` prints a new one.

Without Docker: `go build ./server`, copy `server/server.toml.example`, run `switchboard-server init` then `switchboard-server run -config server.toml`, and put TLS in front (or set `tls_cert` and `tls_key`).

### 2. Gateway

```bash
python3.12 -m venv .venv && . .venv/bin/activate
pip install './gateway[speech]'                 # on a GPU box also: pip install onnxruntime-gpu
scripts/fetch-models.sh models                  # Parakeet and Kokoro, about 1 GB
cp deploy/gateway/gateway.toml.example gateway.toml    # server url, the token from step 1, model dirs, an MCP bearer token
switchboard-gateway -c gateway.toml run
```

Docker images: `deploy/gateway/Dockerfile` (CPU) and `Dockerfile.cuda`; a systemd unit is in `deploy/gateway/`. The MCP endpoint listens on `127.0.0.1:8765` and requires the bearer token (X5).

### 3. App

Download `switchboard-X.Y.Z.apk` from the release (or build it, below) and sideload it. No Play Store account is involved. On first start it walks you through notification, full-screen, microphone and battery permissions (and your phone maker's battery manager) and has a **Send a test ring** button.

### 4. Pair

```bash
switchboard-gateway -c gateway.toml pair
```

prints a QR code, a `switchboard://pair?...` link and a text code. Scan the QR in the app (Home, **Pair a gateway**), or open the link on the phone (it also works when tapped in the Claude mobile app), or type the text code. The app shows the gateway's ID and key fingerprint; tap **Confirm**. An agent can start pairing too, with the MCP tool `start_pairing`. A phone can pair with several gateways and a gateway with several phones. List, rename and remove devices in the app (Settings, Devices) or with `switchboard-gateway devices list|rename|remove`.

### 5. Connect your agents

The tools block until you act (a ring can take a minute), so **raise the MCP client's tool timeout to at least 180 seconds**.

Claude Code:

```bash
claude mcp add --transport http switchboard http://127.0.0.1:8765/mcp --header "Authorization: Bearer <mcp token>"
export MCP_TOOL_TIMEOUT=180000        # milliseconds
```

opencode (`opencode.json`):

```json
{
  "mcp": { "switchboard": { "type": "remote", "url": "http://127.0.0.1:8765/mcp", "headers": { "Authorization": "Bearer <mcp token>" } } },
  "experimental": { "mcp_timeout": 180000 }
}
```

The agent calls `call_user` with its own model name, its harness (`claude-code`, `opencode`) and the session name, then `say` and `hangup`.

| Tool | Result status values |
|---|---|
| `list_devices` | `{devices: [{id, name, reachable}]}` |
| `get_availability` | `{available_now, now, next_available_at, available_for_minutes}` |
| `call_user(model, harness, session, topic?, device="all", ring_timeout_seconds=30)` | `answered` (call_id, device), `declined` ("User declined call", can_leave_message), `replied_with_message` (message, can_leave_message), `unavailable` (reason, next_available_at, available_for_minutes, now), `no_answer`, `unreachable`, `error` |
| `say(call_id, text, listen=true, listen_timeout_seconds=30)` | `reply` (text, interrupted, spoken_text), `silence`, `spoken`, `dropped` (an earlier barge-in discarded it), `ended` (reason: `user_hung_up`, `agent_hung_up`, `connection_lost`, `hold_timeout`, `agent_disconnected`) |
| `hangup(call_id)` | `ended` |
| `leave_message(call_id, text)` | `sent`, `not_allowed`, `already_left`, `expired`, `rate_limited`, `error` |
| `start_pairing` | `pairing_link {link, app_link, text_code, expires_at}` or `rate_limited` |

While waiting, the gateway sends MCP progress notifications every 10 seconds when the client supplies a progress token. If the MCP session closes or a call is cancelled, ringing stops and an active call ends with `agent_disconnected`.

## Firebase (one-time, manual)

FCM wakes the phone with a call ID; it sees no content.

1. Create a free project at <https://console.firebase.google.com>.
2. Add an Android app with the package name `xenonisawesome.switchboard`.
3. Download `google-services.json` and put it at `app/app/google-services.json` (see `google-services.example.json`). It is git-ignored.
4. Project settings, Service accounts, **Generate new private key**. Put the file where the server's `fcm_service_account` points (`deploy/secrets/firebase-service-account.json`). Rotate it if it ever leaks.
5. Build the app after step 3; the server reads the key at start.

Development works without any of this: set `FCM_MODE=fake` on the server (pushes are logged) and use the debug build's push injector (below). Phones without Google Play Services can use Settings, **Connection mode: Persistent**.

## Availability

Settings, Availability: weekly windows (days, start, end, one time zone, overnight allowed) and a master switch. The schedule lives on the server, shared by all your devices. Outside the windows the server answers an agent at once, without waking any phone: `{status: "unavailable", reason: "outside_available_hours", next_available_at, available_for_minutes, now}`.

## Build and test

| Part | Command |
|---|---|
| Server | `cd server && go vet ./... && go test ./...` |
| Gateway | `pip install './gateway[test]' pytest-timeout && cd gateway && python -m pytest tests` (starts the real server binary with `FCM_MODE=fake`; needs Go) |
| Real speech engines (optional) | `scripts/fetch-models.sh models && SB_MODELS_DIR=$PWD/models python -m pytest tests/test_real_engines.py tests/test_real_speech_e2e.py` |
| End to end in Docker | `scripts/e2e.sh` (real server and coturn in compose) |
| App | `cd app && ./gradlew testDebugUnitTest assembleDebug` (JVM tests include screenshot tests against the design canvas); `connectedDebugAndroidTest` on an emulator |

Set `SB_APP_LINK_HOST` to your server's host when building, so the HTTPS pairing link opens the app. Releases: tag `vX.Y.Z`; CI builds the signed APK (keystore and passwords as GitHub Actions secrets `SB_KEYSTORE_BASE64`, `SB_KEYSTORE_PASSWORD`, `SB_KEY_ALIAS`, `SB_KEY_PASSWORD`; the Firebase file as `GOOGLE_SERVICES_JSON`), the images and the gateway package.

Debug builds on an emulator: `DebugPushReceiver` injects pushes and drives the call controls, see [docs/emulator-session.md](docs/emulator-session.md).

## Manual device checklist

Needs real hardware; record what you see. Run it on a real phone before relying on Switchboard.

- [ ] Ring on a locked screen, in Doze (screen off 30 minutes, unplugged): rings within 5 seconds (R1).
- [ ] Ring after the app is swiped away from recents.
- [ ] Ring on a Xiaomi or other OEM battery-managed phone, after following the setup steps.
- [ ] Answer: audio both ways within 5 seconds (C1). Wi-Fi to mobile data during a call: it recovers, or ends with `connection_lost` after 10 seconds (C6).
- [ ] Speaker on: the agent's voice does not interrupt itself, and speaking over it does (S5, S6).
- [ ] Bluetooth headset: audio goes to the headset and Hold, Mute and Hangup still work.
- [ ] Do Not Disturb and silent mode: rings or stays quiet like a normal call (R2).
- [ ] **Smartwatch** (R8, R9): with the watch connected, check each of: it rings; Answer on the watch answers on the phone; Decline on the watch declines; decline with a message; the ring stops when another device answers. Write down which of the two behaviors you saw: (a) the watch shows a call screen and Answer or Decline there act on the call, or (b) it shows only an ordinary notification whose Answer and Decline actions work. Voice always stays on the phone. If call recognition does not work, keep (b); do not add workarounds.
- [ ] A message left after a decline arrives as a popup on every device and stays in Messages when the popup is dismissed.
- [ ] Pairing by tapping the link inside the Claude mobile app opens Switchboard's confirmation screen.

## Repository

`app/` Android app · `server/` Go server · `gateway/` Python gateway and the CI fake phone (`switchboard_gateway/testing`) · `deploy/` compose, Caddy, Dockerfiles, systemd · `docs/` protocol, decisions, design reference, screenshots · `scripts/` model download, end-to-end runner, agent session script.
