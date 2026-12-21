# Switchboard: spec

> A copy of the specification this repository implements (the original lives in a shared document). The three diagrams are redrawn as Mermaid so GitHub renders them. Requirement IDs such as P3 or S5 are cited throughout the code, tests and docs.

Dated 2026-12-20.

## Summary and goal

Switchboard lets AI agents phone the user through their own Android app instead of the cell network. The phone rings with the user’s real ringtone; the user answers, declines, or replies with a canned text message. An answered call is a live voice conversation: the agent’s text is spoken aloud, the user’s speech is transcribed back to text, and the agent only ever handles text.

Switchboard has three parts:

1. **Call gateway** (Python, runs next to the agents): the MCP server agents call, the speech engine (TTS and speech-to-text), and the agent-side end of the peer-to-peer call.
2. **Switchboard server** (Go, public internet): only links the two sides. It keeps the device registry and availability windows, sends wake-up pushes, and relays signaling. It never carries call audio.
3. **Switchboard app** (Android, Kotlin): the phone side with the ringing screen, the in-call screen and settings.

**Where this spec lives:** this document, https://claude.ai/artifact/2qpJoCS7dkQJ3CGpVoFTBc. **Design mockups of every app screen:** https://claude.ai/artifact/FaCULyMUHp58fTV7qpG3Lx. The implementer must treat both as part of the spec.

## Background and scope

The owner runs several AI agents (for example Claude Code and opencode sessions) that sometimes need a quick human decision. Chat messages are easy to miss; a phone call that rings is hard to miss, and a spoken exchange is faster than typing. The owner wants the call to come from an app they control, not from a phone number or the cell provider.

**In scope for v1**

- One owner, any number of Android phones and tablets paired to one server.
- One gateway or several; each gateway serves any number of agents.
- Voice calls initiated by an agent: ring, answer, decline, reply with a canned message.
- In-call controls: hangup, hold, speaker, mute.
- Barge-in, availability windows, editable canned replies, server address in app settings.
- Messages left by agents after a declined call: a popup notification and an in-app inbox.
- End-to-end encrypted voice and messages.

**Non-goals**

- iOS, desktop or web clients.
- Real phone numbers, SIP or PSTN.
- User-initiated calls to agents, video, or group calls.
- Multiple user accounts. The server serves exactly one owner.
- Recording or storing audio or call transcripts on the server.
- Free-text or voice voicemail. “Leave a message” means choosing one of the saved text replies.
- Any language model on the server. The agents are the only intelligence.

## Decisions made

These are settled. The implementer builds them as written and does not reopen them.

| Topic | Decision | Reason |
|---|---|---|
| Name | Switchboard. Android application ID `xenonisawesome.switchboard`; repository and binaries use `switchboard`. | Chosen by the owner. |
| Server location | Public internet, behind HTTPS. | Phones on mobile data must reach it from anywhere. |
| Wake-up | Firebase Cloud Messaging (FCM), high-priority data message, carrying only a call ID. A WebSocket to the server opens only while a call is ringing or active. | No always-on connection, so almost no idle battery cost. |
| Wake-up fallback | A setting, “Connection mode: Push (default) or Persistent”. Persistent keeps a foreground-service WebSocket for phones without Google Play Services. | Works on de-Googled phones; costs more battery, so it is off by default. |
| Where TTS runs | On the gateway. | Gateway can use a GPU, voice quality is better, phones stay light. |
| Where speech-to-text runs | On the gateway, with NVIDIA Parakeet. | Same reason. The agent receives text only. |
| Call transport | WebRTC peer to peer between phone and gateway: Opus audio (DTLS-SRTP) plus one data channel for control and transcripts. | Standard, encrypted, handles NAT. |
| NAT traversal | STUN and TURN from a self-hosted coturn next to the server. | Direct path when possible, relay when not. |
| Server role | Signaling, device registry, availability, push, TURN credentials. No audio, no media. | The owner wants the server to only link the two sides. |
| Agent interface | An MCP server (streamable HTTP) hosted by the gateway. Tools block until the human acts, so agents never poll. | Generic, works with any MCP client. |
| Agent identity on a call | Agent sends `model` (display name), `harness` (ID, for example `claude-code`, `opencode`) and `session` (name). The app shows the model as the name, a bundled harness logo as the picture, the session name as small text. Unknown harness: generic icon. | Matches the owner’s design. |
| Barge-in | On by default; a setting turns it off. | Owner’s decision. |
| Multiple devices | An agent may name one device, or ring all; the first to answer wins, the rest get a cancel push. | Owner’s requirement. |
| Availability | Windows are edited in the app and stored on the server, which declines instantly outside them. | Declines must not wake a phone. |
| Encryption | Voice: DTLS-SRTP, with the call’s DTLS fingerprints authenticated by pinned device keys. Messages and signaling payloads: sealed end to end between phone and gateway. | Server compromise must not expose voice or messages. |
| Languages | App: Kotlin and Jetpack Compose. Server: Go, SQLite. Gateway: Python 3.12. | See Architecture. |

## Architecture and stack

Switchboard has three parts that talk over TLS for control and signaling, with call audio going directly between the gateway and the phone.

```mermaid
flowchart LR
    agents["AI agents<br/><i>any MCP client</i>"]
    subgraph GW["Call gateway (Python)"]
        direction TB
        n_mcp["MCP server<br/><i>blocking tools</i>"]
        n_speech["Speech engine<br/><i>TTS and Parakeet STT</i>"]
        n_gwrtc["WebRTC peer<br/><i>audio and data channel</i>"]
        n_gwkeys["Key store<br/><i>pinned phone keys</i>"]
    end
    subgraph SRV["Your server (Go)"]
        direction TB
        n_sig["Signaling relay<br/><i>sealed payloads only</i>"]
        n_reg["Device registry<br/><i>devices and schedule</i>"]
        n_push["Push sender<br/><i>FCM ring and cancel</i>"]
    end
    fcm["Google FCM<br/><i>wake-up with a call ID only</i>"]
    turn["coturn<br/><i>STUN and TURN relay</i>"]
    subgraph PH["Android phones, 1 to N"]
        direction TB
        n_pr["Push receiver<br/><i>no polling</i>"]
        n_ring["Ringing UI<br/><i>your ringtone</i>"]
        n_set["Settings<br/><i>server, hours, replies</i>"]
        n_call["Call session<br/><i>mic, speaker, hold</i>"]
        n_phkeys["Key store<br/><i>device keypair</i>"]
    end
    agents --> n_mcp
    GW <-->|"control and signaling (TLS)"| SRV
    SRV <-->|"control and signaling (TLS)"| PH
    n_push -.->|"wake-up push"| fcm
    fcm -.->|"wake-up push"| n_pr
    n_gwrtc <==>|"direct peer to peer: WebRTC audio and data channel, encrypted end to end"| n_call
    n_gwrtc -.->|"fallback relay"| turn
    turn -.->|"fallback relay"| n_call
```

*Switchboard architecture · 3 zones, control links, wake-up push and p2p media*

Agents speak MCP to the gateway; the gateway and phones both talk to the server for signaling; FCM only wakes the phone; audio flows peer to peer, through coturn only when a direct path fails.

| Component | Runs on | Technology | Responsibility |
|---|---|---|---|
| Call gateway | Next to the agents; GPU optional | Python 3.12, `aiortc`, MCP Python SDK, Parakeet, open TTS | MCP tools, TTS and STT, turn-taking and barge-in, WebRTC peer, key pinning |
| Switchboard server | Public host (Docker) | Go, SQLite, FCM HTTP v1 | Device registry, availability, push, signaling relay, TURN credentials |
| coturn | Same host as the server | coturn, shared-secret auth | STUN and TURN relay |
| Android app | Owner’s phones and tablets | Kotlin, Jetpack Compose, libwebrtc, Firebase Messaging, libsodium or Tink | Ringing UI, call session, settings, availability editing, key store |
| Google FCM | Google | FCM | Wakes the app with a call ID; sees no content |

## Call flow

A call has two stages: setup, where the server decides whether to ring and the human chooses, and the conversation, where each turn converts text to speech and back.

### Call setup

```mermaid
sequenceDiagram
    autonumber
    participant A as AI agent
    participant G as Call gateway
    participant S as Server
    participant P as Your phones
    A->>G: call_user
    G->>S: call.request, sealed
    S->>S: Inside your hours?
    alt Outside hours
        S-->>G: unavailable + next time
        G-->>A: unavailable + next time
    else Inside hours
        S-->>P: FCM: ring, call ID only
        P->>S: WebSocket, sealed details
        S->>P: ring details (sealed)
        Note over P: Ringtone and call screen
        P->>S: answer, decline, message
        S->>G: first reply wins
        G-->>A: status in the result
        opt If answered
            G<<->>P: WebRTC, audio goes direct
        end
    end
```

*Call setup · availability check, ringing and outcomes*

Outside the availability windows the agent gets an answer at once and no phone is woken. Inside them every targeted phone rings, the first reply wins, and the agent’s `call_user` returns exactly one status. Only an answer opens the direct WebRTC connection.

### One conversation turn

```mermaid
sequenceDiagram
    participant A as AI agent
    participant G as Call gateway
    participant P as Your phone
    participant U as You
    loop Repeats each turn until you or the agent hangs up
        A->>G: say(text), waits
        Note over G: Text to speech: text becomes voice
        G->>P: Encrypted audio
        P->>U: Speaker plays
        U->>P: You speak
        P->>G: Encrypted audio
        Note over G: Speech to text: silence, then Parakeet
        G-->>A: Reply text
    end
    Note over A,U: Barge-in (on by default)<br/>You speak for 250 ms while the agent talks: TTS stops and the phone buffer is flushed.<br/>The reply then returns interrupted: true and spoken_text, the part you actually heard.<br/>Hold and mute stop your microphone audio.<br/>The agent is not told and its say call keeps waiting.
```

*One conversation turn · text to speech and back, with barge-in*

The agent only ever handles text. Voice exists only on the encrypted link between the gateway and the phone. Barge-in, hold and mute behave as described in requirements S5, C3 and C4.

## Requirements

Each requirement is testable. IDs are stable so the verification step can cite them.

### Pairing and trust

1. **P1.** `switchboard-server init` creates the data directory, a gateway token and prints it once. Tokens are stored hashed.
2. **P2.** `switchboard-gateway pair` asks the server for a one-time enrollment token and prints a QR code and a text code containing the server URL, the token, the gateway ID and the gateway’s public key.
3. **P3.** The app scans the QR (or accepts the text code), pins the gateway’s public key, registers with the server (device name, FCM token, device public key) and sends its public key to the gateway sealed to the gateway’s key. The gateway pins it. Neither side ever has to trust a key supplied only by the server.
4. **P4.** A phone can be paired with several gateways. A gateway can have several phones. Devices can be renamed and removed from the app and from `switchboard-gateway devices`.
5. **P5.** Removing a device makes the server reject its token at once and the gateway drop its pinned key.
6. **P6.** An agent can start pairing with the MCP tool `start_pairing`. It does the same as `switchboard-gateway pair` and returns a pairing link `switchboard://pair?...` plus the text code. The link carries the same data as the QR: server URL, one-time token, gateway ID and the gateway’s public key. The agent shows it to the user in its chat, including in the Claude mobile app.
7. **P7.** The app registers the `switchboard://pair` scheme and an HTTPS app link to the server. Tapping the link in any app, the Claude mobile app included, opens Switchboard on a confirmation screen showing the gateway ID and a key fingerprint. Pairing only continues after the user taps Confirm, then follows P3. The token is single-use and expires after 10 minutes. Pairing links are never written to server logs, and the gateway may limit `start_pairing` to once a minute.

### Ringing

1. **R1.** With the app fully closed and the screen off, an incoming call rings within 5 seconds on a normal connection.
2. **R2.** The app is a self-managed calling app (`TelecomManager`, `ConnectionService`, `MANAGE_OWN_CALLS`) and shows its call screen over the lock screen with a full-screen intent. It plays the ringtone chosen in settings (default: the phone’s own ringtone) with vibration, and honors Do Not Disturb and the ringer mode the way a normal call does.
3. **R3.** The FCM message contains only a call ID and a type. Caller name, harness and session arrive over TLS from the server as a payload sealed end to end to the device.
4. **R4.** The ringing screen shows the model as the name, the harness logo as the picture, the session name as small text, and an optional topic line (all from the agent). It also shows “Also ringing on N other devices” when relevant. Layout as in the design canvas.
5. **R5.** An unanswered call stops ringing after 30 seconds (the agent may set 10 to 60) and the agent receives `no_answer`.
6. **R6.** When another device answers, or the agent hangs up while ringing, every other ringing device stops within 2 seconds.
7. **R7.** The ringing notification is a call-style notification so that a connected smartwatch or other wearable can recognize it as a real call. It uses `Notification.CallStyle` for an incoming call (Android 12 and later) with category `call`, high importance, a full-screen intent, and Answer and Decline actions, in addition to the self-managed call in R2. It shows the same model, harness logo and session as the ringing screen. On Android 11 and earlier it falls back to the same notification built with the `call` category and the same actions.
8. **R8.** Answering and declining on a wearable are best effort. When the wearable shows a call screen, Answer or Decline there acts on the call exactly like the phone buttons, and the call audio stays on the phone. When it shows only an ordinary notification, its Answer and Decline actions still work. Voice is never routed to the wearable, and the app asks the user once to allow notification access for the wearable’s companion app and explains this in the first-run setup.
9. **R9.** Wearable behavior varies by watch model and phone brand and cannot be fully tested in CI. Verify it on a real watch early in the build and record the result in the manual device checklist: ring, answer, decline, decline with a message, and ring-stop when another device answers. Report which of the two behaviors in R8 was observed. If call recognition does not work, keep the ordinary notification behavior and do not add workarounds.

### Answering and the call

1. **C1.** Answer starts the WebRTC session with the gateway. Audio is two-way within 5 seconds of tapping Answer on a normal connection.
2. **C2.** The in-call screen has exactly these controls: **hangup**, **hold** (toggle), **speaker** (toggle) and **mute** (toggle), plus the call timer, an “Encrypted, direct” indicator and the live transcript.
3. **C3.** Hold stops sending microphone audio and pauses the agent’s speech. The agent is not told: its `say` call stays pending and any queued speech plays after resume. A call on hold longer than 60 minutes (gateway setting) ends with `hold_timeout`.
4. **C4.** Mute stops sending microphone audio; the agent is not told. Speaker switches between the earpiece and the loudspeaker (or the connected headset route). A setting “Start calls on speaker” is off by default.
5. **C5.** Hangup from the phone ends the call within 1 second on both sides. The agent’s pending tool call returns `ended` with reason `user_hung_up`. Hangup from the agent returns the phone to the idle state with a brief “Call ended”.
6. **C6.** If the connection drops for more than 10 seconds, the call ends on both sides with reason `connection_lost`. Switching between Wi-Fi and mobile data triggers an ICE restart first and does not end the call if it recovers within 10 seconds.

### Speech

1. **S1.** The gateway turns each `say` text into speech and streams Opus audio to the phone. Playback begins after the first sentence is synthesized, not after the whole text.
2. **S2.** The gateway detects the end of the user’s turn after 900 ms of silence (configurable), transcribes it with Parakeet and returns the text as the result of the pending `say`.
3. **S3.** If the user stays silent for 30 seconds (configurable per `say`) the result is `status: "silence"` with empty text; the call stays up.
4. **S4.** TTS and STT run on the GPU when one is available and fall back to the CPU. The engines sit behind small interfaces so a different STT (for another language) or TTS voice is a configuration change.
5. **S5.** Barge-in (setting, on by default): while the agent is speaking, speech from the user longer than 250 ms stops playback within 300 ms and flushes audio already buffered on the phone. The user’s turn is then transcribed as normal. The result carries `interrupted: true` and `spoken_text`, the part of the agent’s text played before the cut (sentence granularity or better). Queued `say` calls are dropped and reported. With barge-in off, the microphone is ignored while the agent speaks.
6. **S6.** The phone uses the system’s acoustic echo cancellation and noise suppression so that the agent’s voice on speaker does not trigger barge-in.

### Decline and message

1. **D1.** Decline ends ringing on all devices and the agent receives `declined` with the text “User declined call”.
2. **D2.** Message opens the list of saved replies. Tapping one sends its text and the agent receives `replied_with_message` and that text. Ringing stops on all devices.
3. **D3.** Saved replies can be added, edited, deleted and reordered in Settings. Five defaults are provided on first run. Each device keeps its own list.
4. **D4.** After `declined` (the user pressed Decline) or `replied_with_message`, the agent may leave one message for that call with `leave_message`: the `call_id` and a `text` of up to 1000 plain characters, within 10 minutes of the decline. The `declined` and `replied_with_message` results carry `can_leave_message: true` so the agent knows. Calls that ended any other way (`unavailable`, `no_answer`, `answered`) cannot take a message.
5. **D5.** The gateway seals the message, with the agent’s `model`, `harness`, `session` and the text, to every paired device and sends it to the server in a `call.leave_message` message on its control channel. The server stores only ciphertext until each device has fetched and acknowledged it, and deletes it after 30 days if a device never does.
6. **D6.** The server wakes each device with an FCM high-priority data message carrying only a message ID. The app fetches the ciphertext from `GET /v1/inbox`, decrypts it and confirms with `POST /v1/inbox/ack`. No polling and no standing connection are needed.
7. **D7.** Each device shows a heads-up popup notification on its own “Agent messages” channel, separate from the ringtone channel and with no ringtone. The title is the model, the subtext is the session, the large icon is the harness logo, and the expanded body is the full message. Tapping it opens that message in the inbox. A message that arrives outside the availability windows is delivered silently, with no popup sound or heads-up, and still lands in the inbox.
8. **D8.** Every message is saved in a Messages inbox on the device, reachable from the main screen with an unread badge. It is listed newest first with the harness logo, model, session, time and full text. Dismissing the notification never removes the message. A message stays unread until opened. The user can delete one message or all of them. Messages are kept until deleted, stored encrypted with the Android Keystore key. Read state and deletions are per device.
9. **D9.** Limits: one message per declined call, and a gateway may leave at most 10 messages per hour. `leave_message` returns at once with `sent`, `not_allowed`, `already_left`, `expired`, `rate_limited` or `error`.

### Availability

1. **A1.** The owner defines weekly windows (set of weekdays, start time, end time) in one time zone. Windows may cross midnight. A master switch turns enforcement on and off.
2. **A2.** The schedule is edited in the app, stored on the server and shared by all devices.
3. **A3.** Outside every window the server answers an agent’s call at once, without waking any phone, with `status: "unavailable"`, `reason: "outside_available_hours"`, `next_available_at` (ISO 8601 with offset), `available_for_minutes` and the current time. With no future window `next_available_at` is null.
4. **A4.** The `get_availability` tool returns the same information without calling.

### Multiple devices

1. **M1.** `call_user` accepts `device: "all"` (default), a device name or a device ID. With `all`, every paired device rings at once; the first to answer, decline or reply wins.
2. **M2.** If two devices answer within the same moment, the server accepts one and the other shows “Answered on another device” and closes.
3. **M3.** Devices that are offline or have push disabled are skipped. If none can be reached the agent receives `unreachable`.

### Security

1. **X1.** All server connections use TLS 1.2 or newer. The server refuses plain HTTP except for a redirect.
2. **X2.** Voice uses DTLS-SRTP. Each side signs its DTLS certificate fingerprint with its Ed25519 key; the other side verifies the signature against the pinned key and rejects the call on mismatch. A server that swaps keys cannot listen.
3. **X3.** Caller details, saved-reply texts and all signaling payloads are sealed end to end (X25519 sealed boxes via libsodium or Tink). The server stores and sees only IDs, timestamps, device names, availability windows and call outcomes.
4. **X4.** Private keys are generated on device or gateway. On Android they are wrapped by the Android Keystore. The server never has them.
5. **X5.** Agents authenticate to the gateway’s MCP endpoint with a bearer token set in its config. The endpoint listens on localhost by default.
6. **X6.** Server logs never contain message text, caller names or transcripts.

### App settings and battery

1. **B1.** Settings contain: server address (URL or IP and port, editable, with live connection status), device name, ringtone, Start calls on speaker, Barge-in, Connection mode (Push or Persistent), Availability, Saved replies and Devices. Layout as in the design canvas.
2. **B2.** In Push mode the app holds no network connection while idle and does no polling. A WebSocket to the server opens only when a call rings or is active.
3. **B3.** In Persistent mode a foreground service holds one WebSocket with a low-frequency keepalive, and shows a persistent notification.
4. **B4.** On first run, the app walks the user through notification permission, full-screen intent permission, microphone permission and battery optimization exemption, with extra steps for manufacturers’ battery managers (for example Xiaomi autostart) and a self-test button that sends a test ring.

## Interfaces

### Agent interface: MCP tools on the gateway

The gateway serves MCP over streamable HTTP at `/mcp` (default `127.0.0.1:8765`, bearer token required). Agents never poll: each tool call returns only when the human has acted. While waiting, the gateway sends MCP progress notifications every 10 seconds when the client supplied a progress token. If the MCP session closes or a call is cancelled, ringing or speech stops; an active call ends with `agent_disconnected` when its session closes. The docs must tell users to raise their MCP client’s tool timeout to at least 180 seconds.

| Tool | Arguments | Returns when | Result `status` values |
|---|---|---|---|
| `list_devices` | none | at once | list of `{id, name, reachable}` |
| `get_availability` | none | at once | `{available_now, now, next_available_at, available_for_minutes}` |
| `call_user` | `model` (display name), `harness` (ID), `session` (name), `topic` (optional one line), `device` (default `all`), `ring_timeout_seconds` (10 to 60, default 30) | the human answers, declines or replies, or ringing ends | `answered` (with `call_id`, `device`), `declined` (message “User declined call”, and can_leave_message true), `replied_with_message` (with `message`), `unavailable` (with reason and next time), `no_answer`, `unreachable`, `error` |
| `say` | `call_id`, `text`, `listen` (default true), `listen_timeout_seconds` (default 30) | the user finishes a turn, stays silent, or the call ends | `reply` (with `text`, `interrupted`, `spoken_text`), `silence`, `spoken` (when `listen` is false), `ended` (with `reason`) |
| `hangup` | `call_id` | at once | `ended` |
| leave_message | call_id (of a declined call), text (up to 1000 characters) | at once | sent, not_allowed, already_left, expired, rate_limited, error |
| start_pairing | none | at once | pairing_link (with link, text code, expires_at), rate_limited, error |

Call end reasons: `user_hung_up`, `agent_hung_up`, `connection_lost`, `hold_timeout`, `agent_disconnected`.

The `call_user` tool description must instruct the agent to fill `model` with its own model name, `harness` with its tool’s ID (`claude-code`, `opencode`) and `session` with the current session’s name, and to keep spoken text short and conversational.

### Switchboard server API

All endpoints are HTTPS under `/v1`. JSON bodies. Two WebSocket endpoints carry live events.

| Endpoint | Used by | Purpose |
|---|---|---|
| `POST /v1/enroll` | gateway, app | exchange a one-time enrollment token for a long-lived token and register a device or gateway |
| `WSS /v1/gateway` | gateway | the gateway’s outbound control channel; carries call requests, cancels, signaling and left messages |
| `WSS /v1/device` | app | opened on ring or call (or kept open in Persistent mode); carries ring, accept, decline, message, cancel and signaling |
| `GET` and `PUT /v1/availability` | app (edit), gateway (read) | the weekly windows and time zone |
| `PUT /v1/devices/me` | app | update name and FCM token |
| `GET /v1/devices` and `DELETE /v1/devices/{id}` | gateway, app | list and remove devices |
| `GET /v1/turn` | gateway, app | short-lived (10 minute) TURN credentials, HMAC-derived from coturn’s shared secret |
| `GET /healthz` | anyone | liveness |
| GET /v1/inbox | app | fetch the sealed agent messages not yet acknowledged by this device |
| POST /v1/inbox/ack | app | confirm receipt so the server deletes its copy for this device |

Signaling flow for one call: the gateway sends `call.request` (call ID, target devices, ring timeout, one sealed caller-details blob per device). The server checks availability, then pushes FCM `{call_id, type: ring}` to each target. Each phone opens its WebSocket and receives `ring` with its sealed blob. The first `call.accept`, `call.decline` or `call.message` wins and the server tells the gateway and cancels the others. On accept the gateway sends a sealed, signed SDP offer, the phone answers the same way, ICE candidates trickle both ways, and media flows peer to peer.

### Call data channel (WebRTC, reliable, JSON)

| Message | Direction | Meaning |
|---|---|---|
| `hello` | both | protocol version and capabilities |
| `transcript` | gateway to phone | `{role: agent or user, text, final}` for the live transcript |
| `speaking` | gateway to phone | `{state: start or stop}` agent speech state |
| `tts.flush` | gateway to phone | drop buffered agent audio now (barge-in) |
| `hold` and `resume` | phone to gateway | pause or resume listening and speaking |
| `mute` | phone to gateway | informational; audio already stops on the phone |
| `bye` | both | hangup with a reason |

### Configuration

- **Gateway** (`gateway.toml`, secrets also by environment variable): server URL, gateway token, MCP listen address and bearer tokens, STT engine, model, language and device (default Parakeet, English, GPU if present), TTS engine and voice, silence timeout (900 ms), barge-in threshold (250 ms), hold timeout (60 min).
- **Server** (`server.toml`): listen address, public URL, data directory (SQLite), FCM service-account file, coturn host and shared secret.
- **App**: server address and all settings listed in requirement B1, stored in app preferences; secrets in the Android Keystore.
- **CLI**: `switchboard-server init | run`, `switchboard-gateway pair | run | devices list | devices remove`.

## App design

The visual target for every app screen is the design canvas: https://claude.ai/artifact/FaCULyMUHp58fTV7qpG3Lx. Build the screens to match it. Where this spec and a mockup disagree on behavior, this spec wins; where they disagree on appearance, the mockup wins.

| Screen | Mockup | Notes |
|---|---|---|
| Incoming call | “Incoming call” and “Incoming call, opencode” | Model as the name, harness logo as the picture, session name as small text, optional topic card. Decline, Message and Answer buttons. |
| Reply with a message | “Reply with a message” | Saved replies as one-tap buttons. Tapping sends and ends the call. Link to Settings. |
| Active call | “Active call” | Hangup, hold, speaker toggle and mute toggle. Live transcript, an “Agent speaking. Talk to interrupt.” hint while the agent is speaking and barge-in is on, timer, encrypted indicator. |
| Settings | “Settings” | Server address and status, device name, ringtone, barge-in, availability, saved replies, devices. Add the rows for Start calls on speaker and Connection mode. |
| Availability | “Availability” | Weekly windows, master switch, and a preview of what an agent hears right now. |
| Messages | not in the canvas yet | Inbox of messages left by declined agents, newest first, unread dot, tap to expand, swipe to delete. Each row has the harness logo, model, session, time and message. Build it and the popup notification in the same style as the canvas screens. |

Additional screens that the canvas does not show, to be designed in the same style: pairing (QR scan and text code), first-run permission walkthrough, saved-replies editor, devices list, window editor.

**Look.** Dark theme, Inter or the system sans font. Colors: background `#0F1517`, surface `#182126`, raised surface `#1F2B31`, border `#2A383F`, text `#F2F6F5`, muted text `#9FB1B0`, accent teal `#2DD4A7`, answer green `#2FBF71`, decline red `#E5484D`. Touch targets at least 44 dp. Text contrast at least 4.5:1.

**Harness logos.** The app bundles one logo per known harness, keyed by the `harness` ID: Claude Code (the Claude logo) and opencode (the opencode logo). The owner supplies these image files; the implementer adds them under a clearly named resources folder and does not draw them. An unknown harness ID shows a generic agent icon. The mockups show an empty circle where the logo goes.

## Platforms, testing, build and release

### Platforms and environment

- **App:** Android 10 (API 29) and newer, targeting the latest stable API level. Kotlin, Jetpack Compose, a maintained libwebrtc Android build, Firebase Messaging, libsodium or Tink for sealed boxes and signatures. Installed by sideloading the APK; no Play Store account is involved.
- **Server:** a single Go binary with SQLite storage, shipped as a Docker image. Needs a public DNS name and open ports: 443 (TCP) and coturn’s 3478 (UDP and TCP) plus a relay port range of 100 ports (for example UDP 49152 to 49251).
- **coturn:** runs next to the server with shared-secret (time-limited credential) authentication.
- **Gateway:** Linux x86_64, Python 3.12 (`aiortc` for WebRTC, the official MCP Python SDK, `sherpa-onnx` or NeMo for Parakeet, an open TTS model such as Kokoro). Uses an NVIDIA GPU through CUDA when present and runs on CPU otherwise. Needs only outbound HTTPS to the server and outbound UDP to the server’s coturn and to the phones. Model weights download at install time.
- **Firebase (one-time manual step for the owner):** create a free Firebase project, register the Android app `xenonisawesome.switchboard`, give the build `google-services.json`, and give the server a service-account key. The README documents each click. The implementer cannot do this for the owner and must make the app and server run without it in development (see Testing).

### Testing

1. **Server unit tests:** availability evaluation (weekday sets, overnight windows, time zones and daylight-saving changes, next window and its length), first-answer-wins arbitration, token handling, TURN credential derivation.
2. **Gateway unit tests:** turn-taking, silence timeout and barge-in logic against recorded audio fixtures; MCP tool contract tests (every `status` value) against a fake server and fake phone. TTS and STT engines are mocked in CI; an optional GPU job runs the real engines.
3. **End-to-end test in CI:** `docker compose` brings up the real server and coturn with `FCM_MODE=fake` (pushes are logged, not sent). A headless fake phone (Python, `aiortc`) pairs, rings, answers, completes a turn, barge-ins, holds, and hangs up. It also covers decline, message, unavailable, no answer and two devices racing.
4. **Security tests:** a test server that swaps keys or fingerprints must cause the call to fail on both sides (X2, X3); the real server never receives plaintext message text.
5. **Android tests:** ViewModel unit tests; emulator tests for the ringing screen using a debug-only push injector (FCM bypassed), the call controls, and screenshot tests of every screen against the design canvas.
6. **Manual device checklist (in the README):** ring on a locked screen in Doze, after the app is swiped away, on an OEM battery manager (for example Xiaomi), across a Wi-Fi to mobile switch, with speaker barge-in, with a Bluetooth headset.
7. **Full emulator session (build time):** before the work is called done, run the real server, coturn and gateway with the app on an Android emulator, using the debug push injector. A Claude sub-agent plays the agent side through the gateway’s MCP tools and runs a complete session: ring, answer, several spoken turns, barge-in, hold, mute, speaker and hangup, then a decline with a left message and a reply with a saved message. Take screenshots, compare them with the design canvas, and record the result in `docs/`.

### Build, repository and release

- **Repository:** one monorepo named `switchboard` with `app/`, `server/`, `gateway/`, `deploy/` and `docs/`.
- **CI:** the repository’s host CI (GitHub Actions) builds and tests all three parts, builds the Docker images, and builds a debug APK on every push. A tag `vX.Y.Z` builds the signed release APK `switchboard-X.Y.Z.apk` (signing key supplied through GitHub Actions secrets), the images and the gateway package.
- **Deployment files:** `deploy/docker-compose.yml` for server, coturn and a Caddy reverse proxy with automatic HTTPS; `deploy/gateway/` with a Dockerfile (CPU and CUDA variants) and a systemd unit.
- **Docs:** README with quick start, the Firebase steps, pairing, and MCP client setup snippets for Claude Code and opencode.

## Implementer instructions, acceptance and assumptions

### How to work

- Work autonomously from an empty repository. Do not ask the owner questions that this spec answers. Record any decision you had to make in `docs/DECISIONS.md` with one line of reasoning.
- You may stop and ask the owner only for things you cannot create: the Firebase files, the APK signing key, and the harness logo image files. Until then use the debug fakes described under Testing and keep going.
- Build in this order, committing at each step with the tests passing: (1) server and gateway with MCP tools and the fake phone, end to end; (2) Android pairing, push and the ringing screen; (3) WebRTC call with TTS, STT, hold, mute, speaker and hangup; (4) barge-in; (5) availability and multi-device; (6) settings, first-run walkthrough, hardening and docs.
- After every UI change, run the app on an emulator, take screenshots of the affected screens and compare them with the design canvas. Fix visible differences before moving on.
- No approval is needed between steps.

### Acceptance criteria

The work is accepted when all of the following hold:

1. Every requirement in the Requirements section (P, R, C, S, D, A, M, X, B) is implemented and covered by an automated test, or by an entry in the manual device checklist where hardware is required.
2. The end-to-end CI test passes: pair, ring, answer, a full spoken turn, barge-in, hold, hangup, decline, message, unavailable, no answer, and a two-device race.
3. The key-swap security test passes.
4. A declined agent can leave one message: it arrives as a popup on every device, stays in the inbox after the popup is dismissed, shows harness, model, session and text, and a second message for the same call is refused.
5. Every `status` value of every MCP tool is reachable and documented.
6. Screenshots of all five canvas screens (and the opencode variant) match the design canvas.
7. A fresh machine can follow the README from zero to a working call using only the documented manual steps.

### Assumptions

- One owner, one server. A phone may be paired with several gateways, and each gateway keeps its own device list.
- Saved replies live on each device; the availability schedule is shared by all devices through the server.
- STT is English by default. Parakeet does not cover every language, so other languages need a different engine behind the STT interface; none is built in v1.
- The gateway host has outbound internet access to the server and its coturn. A host with no outbound path cannot use Switchboard.
- The optional topic line is supplied by the agent; the live transcript on the call screen is shown by default.
- Agents are trusted to fill `model`, `harness` and `session` honestly; they are display text, not authentication.
- The owner supplies the Firebase project, the signing key and the two harness logos.

## Completion and verification

This section is addressed to the implementer (Claude Code). When you believe the work is done, do all of the following in order.

1. **Open an MR.** If the project is a git repository, push your branch and open a merge request on the host the repository uses (a pull request on GitHub). If it is not a git repository, skip this step.
2. **Turn on autofix for that MR** if your environment supports it (for example Claude Code’s autofix for pull requests), so that a failing CI run or a comment from the owner on the MR notifies you and you can act on it. If it cannot be enabled, say so in your final report; that is not a failure.
3. **Start a verification sub-agent with minimal context.** Give it only: (a) at most 3 sentences about the project, for example “Switchboard lets AI agents phone the owner through an Android app. It has a Go server, a Python call gateway with an MCP interface, and a Kotlin app. Check the repository against the spec.”, and (b) the spec’s location: https://claude.ai/artifact/2qpJoCS7dkQJ3CGpVoFTBc. Do not give it the conversation, a summary of what you built, your reasoning, or hints about where things are.
4. **What the sub-agent does.** It reads the whole spec and the linked design canvas, then checks that every feature and requirement is really implemented, by reading the code and the tests and by running the system where it can. It reports back to you a table of only the important findings: requirements that are **missing**, and requirements **implemented differently** from the spec. Columns: requirement (with its ID or section), status (missing or different), and what it found instead. It leaves out any gap or difference that is justified in the documentation (this spec, the README, code comments or `docs/DECISIONS.md`) and that it considers acceptable, and it leaves out trivia. If nothing important is wrong, the table is empty and it says so.
5. **Act on the table.** Do whatever is needed so that the spec is met 100%, then push the fixes to the same MR.
6. **Loop.** After fixing, start a new sub-agent, again with only the minimal context above, and repeat until the table comes back empty. If a gap truly cannot be closed, or a difference turns out to be the better choice, write the justification into the documentation so the next check can accept it, and list it in the final report. If the same item comes back after three rounds, stop looping and report it to the owner.
7. **Final report.** Tell the owner the MR link, whether autofix is on, how many verification rounds ran, any justified deviations, and the manual steps still needed from them (Firebase files, signing key, harness logos).
