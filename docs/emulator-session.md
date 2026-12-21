# Full emulator session

Run on an Android 15 emulator (API 35, x86_64, no hardware acceleration), with the real Go server (FCM_MODE=fake), the real gateway (mock speech engines) and the debug build of the app. The agent side was played through the gateway's MCP tools by `scripts/agent_session.py`; the push FCM would deliver and the finger taps were played by the debug broadcast receiver (`DebugPushReceiver`), because every tap on this emulator takes tens of seconds.

| Step | Result |
|---|---|
| First-run walkthrough | permissions, battery, watch note, test ring: `screenshots/01-onboarding.png` |
| Pair by tapping the link | confirmation with gateway name, ID and key fingerprint: `03-pair-confirm.png`; the gateway pinned the phone's key: `05-home-paired.png` |
| Ring (`call_user` over MCP) | the push carried only a call ID; the ring arrived 0.5 to 2 s later with the caller details sealed end to end: `06-ringing.png` |
| Answer | WebRTC connected (ICE, DTLS, data channel); the gateway got the phone's `hello` |
| Spoken turns | `say` returned `silence` (nobody can speak into this emulator) and then `spoken`; the transcript appeared live: `18-incall-clean.png` |
| Mute, Hold, Speaker | all three toggled and showed their active state |
| Hangup from the phone | the call ended on both sides |
| Decline, then `leave_message` | `declined`, `sent`, then `already_left`; the popup and the inbox: `19-shade.png`, `20-messages.png` |
| Message button | five saved replies: `21-reply.png` (behind the call-style notification, `R7`) |
| Reply with a saved message | `replied_with_message` reached the agent |
| Settings, Availability | `22-settings.png`, `23-availability.png` |

Side by side with the design canvas (canvas, Compose render from the CI screenshot test, emulator): `screenshots/compare-*.png`.

## What this emulator could not show

* **A user speaking.** The emulator has no microphone input, so no spoken user turn, barge-in or live user transcript was produced here. The CI fake phone covers all of that with real WebRTC audio (`gateway/tests/test_e2e.py`: turn, barge-in within 300 ms, hold, mute, silence), and `tests/test_real_speech_e2e.py` does a spoken turn with the real Kokoro and Parakeet models.
* **Timing.** Without hardware acceleration the emulator runs 10 to 30 times slower than a phone, so the 5 second ring and 5 second answer requirements (R1, C1) are on the manual device checklist in the README. Observed here: push to ring screen data in under 2 s; tapping Answer to media took 20 to 60 s, almost all of it libwebrtc loading under CPU emulation (it is now warmed up at app start).
* **Real FCM, a locked screen in Doze, OEM battery managers, a watch, a Bluetooth headset.** These need a real phone: README, "Manual device checklist".

To repeat the session: start the server and the gateway, start an emulator, install the debug APK, then drive it with

```
adb shell am broadcast -n xenonisawesome.switchboard/.DebugPushReceiver -a xenonisawesome.switchboard.DEBUG_PUSH --es type ring --es id <call id from the gateway log>
adb shell am broadcast -n ... -a xenonisawesome.switchboard.DEBUG_PUSH --es action answer      # also decline, reply, hold, resume, mute, speaker, hangup
adb shell am broadcast -n ... -a xenonisawesome.switchboard.DEBUG_PUSH --es action auto --es text answer   # answer the next ring by itself
adb shell am broadcast -n ... -a xenonisawesome.switchboard.DEBUG_PUSH --es action relax                   # stretch silence timers for a slow emulator
```
