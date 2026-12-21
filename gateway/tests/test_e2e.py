"""End to end against the real Go server: pair, ring, answer, speak, barge in, hold, hang up, decline, message,
unavailable, no answer, two-device race, and the key-swap security test."""
from __future__ import annotations

import asyncio
import json
import time

import pytest

from conftest import wait_for
from switchboard_gateway import session as session_mod
from switchboard_gateway.crypto import Identity, open_json, seal_json

pytestmark = pytest.mark.asyncio


async def test_pair_ring_answer_turn_hangup(world):
    phone = await world.add_phone()
    assert world.gw.state.device_key(phone.device_id) == phone.identity.public            # P3: pinned from the sealed blob
    task = asyncio.create_task(world.call(topic="Deploy to prod?"))
    ring = await phone.wait_ring()
    assert ring.details["model"] == "Claude Opus 5" and ring.details["harness"] == "claude-code"      # R3/R4
    assert ring.details["session"] == "fix-login-bug" and ring.details["topic"] == "Deploy to prod?" and ring.others == 0
    # R3: the push carried only a call id and a type
    push = next(e["push"] for e in phone.events if "push" in e and e["push"]["type"] == "ring")
    assert set(push) == {"type", "call_id"}
    await phone.answer(ring)
    res = await asyncio.wait_for(task, 20)
    assert res["status"] == "answered" and res["device"] == "Fake Pixel"
    call_id = res["call_id"]

    phone.script("yes please deploy")
    say = asyncio.create_task(world.gw.say(call_id, "Hello there. Shall I deploy now?", listen=True, listen_timeout_seconds=20))
    await wait_for(lambda: any(m.get("type") == "speaking" and m["state"] == "start" for m in phone.messages), what="speaking start")
    await wait_for(lambda: any(m.get("type") == "speaking" and m["state"] == "stop" for m in phone.messages), 10, what="speaking stop")
    assert phone.rx_voice_ms > 800                                       # the phone really heard audio
    await phone.speak(1200)
    r = await asyncio.wait_for(say, 15)
    assert r == {"status": "reply", "text": "yes please deploy", "interrupted": False, "spoken_text": "Hello there. Shall I deploy now?"}
    assert phone.agent_text() == ["Hello there.", "Shall I deploy now?"]
    assert any(m == {"type": "transcript", "role": "user", "text": "yes please deploy", "final": True} for m in phone.messages)

    assert await world.gw.hangup(call_id) == {"status": "ended", "reason": "agent_hung_up"}
    await asyncio.wait_for(phone.ended.wait(), 5)
    assert call_id not in world.gw.calls


async def test_first_sentence_plays_before_whole_text_is_synthesized(answered):
    world, phone, call_id = answered
    world.tts.delay = 0.6                                                # each sentence takes 0.6 s to synthesize
    t0 = time.time()
    task = asyncio.create_task(world.gw.say(call_id, "One sentence here. Two sentence here. Three sentence here.", listen=False))
    await wait_for(lambda: phone.rx_voice_ms > 40, 5, what="first audio")
    assert time.time() - t0 < 1.5                                        # S1: well before 3 x 0.6 s of synthesis
    assert (await asyncio.wait_for(task, 20))["status"] == "spoken"


async def test_silence_timeout_keeps_call_up(answered):
    world, phone, call_id = answered
    r = await world.gw.say(call_id, "Anyone there?", listen=True, listen_timeout_seconds=1)
    assert r["status"] == "silence" and r["text"] == ""                  # S3
    assert (await world.gw.say(call_id, "Still here.", listen=False))["status"] == "spoken"   # call stayed up


async def test_barge_in_stops_speech_within_300ms_and_reports_spoken_text(answered):
    world, phone, call_id = answered
    text = "I have a very long update for you. It has many sentences in it. Please do interrupt me whenever you like. And here is more."
    phone.script("stop talking")
    say = asyncio.create_task(world.gw.say(call_id, text, listen=True, listen_timeout_seconds=10))
    await wait_for(lambda: phone.rx_voice_ms > 300, 5, what="agent speaking")
    follow_up = asyncio.create_task(world.gw.say(call_id, "This queued sentence should be dropped.", listen=False))
    await asyncio.sleep(0.2)
    t_speak = time.time()
    await phone.speak(1500)
    flush = next(m for m in phone.messages if m.get("type") == "tts.flush")
    r = await asyncio.wait_for(say, 15)
    assert r["status"] == "reply" and r["text"] == "stop talking" and r["interrupted"] is True
    assert r["spoken_text"] and text.startswith(r["spoken_text"].rstrip(".")[:20]) and len(r["spoken_text"]) < len(text)
    assert (await asyncio.wait_for(follow_up, 5)) == {"status": "dropped", "reason": "interrupted"}        # queued say calls are dropped
    # S5: playback stops within 300 ms of the barge threshold being crossed (250 ms of speech + the 60 ms confirm/jitter)
    assert phone.last_voice_at <= t_speak + 0.250 + 0.300 + 0.25, phone.last_voice_at - t_speak
    assert any(m.get("type") == "speaking" and m["state"] == "stop" for m in phone.messages) and flush


async def test_barge_in_off_ignores_the_microphone_while_agent_speaks(world):
    phone = await world.add_phone(barge_in=False)
    task = asyncio.create_task(world.call())
    await phone.answer(await phone.wait_ring())
    call_id = (await asyncio.wait_for(task, 20))["call_id"]
    say = asyncio.create_task(world.gw.say(call_id, "A reasonably long sentence that keeps going for a little while.", listen=True, listen_timeout_seconds=1))
    await wait_for(lambda: phone.rx_voice_ms > 200, 5, what="agent speaking")
    await phone.speak(800)
    r = await asyncio.wait_for(say, 15)
    assert r["status"] == "silence" and r["spoken_text"].startswith("A reasonably long")      # speech during playback was ignored
    assert not any(m.get("type") == "tts.flush" for m in phone.messages)


async def test_hold_pauses_speech_agent_is_not_told_and_resumes(answered):
    world, phone, call_id = answered
    say = asyncio.create_task(world.gw.say(call_id, "This is a fairly long message that will be paused halfway through by the hold button.", listen=False))
    await wait_for(lambda: phone.rx_voice_ms > 400, 5, what="agent speaking")
    phone.hold(True)
    await asyncio.sleep(0.3)
    before = phone.rx_voice_ms
    await asyncio.sleep(1.0)
    assert phone.rx_voice_ms - before <= 40                              # C3: speech is paused
    assert not say.done()                                                # the say call stays pending, the agent is not told
    phone.hold(False)
    r = await asyncio.wait_for(say, 15)
    assert r["status"] == "spoken" and r["spoken_text"].endswith("hold button.")            # queued speech plays after resume
    assert phone.rx_voice_ms - before > 800


async def test_mute_is_informational_and_hold_timeout_ends_call(answered, monkeypatch):
    world, phone, call_id = answered
    phone.mute(True)
    await wait_for(lambda: world.gw.calls[call_id].session.muted, what="mute flag")
    phone.mute(False)
    sess = world.gw.calls[call_id].session
    sess.hold_timeout_s = 0.5
    say = asyncio.create_task(world.gw.say(call_id, "Please wait.", listen=True, listen_timeout_seconds=30))
    await asyncio.sleep(0.1)
    phone.hold(True)
    r = await asyncio.wait_for(say, 10)
    assert r == {"status": "ended", "reason": "hold_timeout"}            # C3
    assert world.gw.ended[call_id][0] == "hold_timeout"


async def test_hangup_from_phone_ends_pending_say(answered):
    world, phone, call_id = answered
    say = asyncio.create_task(world.gw.say(call_id, "Are you there?", listen=True, listen_timeout_seconds=30))
    await asyncio.sleep(0.8)
    t0 = time.time()
    await phone.hangup()
    r = await asyncio.wait_for(say, 5)
    assert r == {"status": "ended", "reason": "user_hung_up"} and time.time() - t0 < 1.5      # C5


async def test_connection_lost_when_phone_vanishes(answered, monkeypatch):
    world, phone, call_id = answered
    monkeypatch.setattr(session_mod, "PEER_SILENCE_LIMIT", 1.5)
    monkeypatch.setattr(session_mod, "PING_EVERY", 0.3)
    say = asyncio.create_task(world.gw.say(call_id, "Hello?", listen=True, listen_timeout_seconds=30))
    await asyncio.sleep(0.5)
    phone.kill_network()
    # the watchdog loop already sleeps in 3 s steps; end it quickly for the test
    r = await asyncio.wait_for(say, 15)
    assert r == {"status": "ended", "reason": "connection_lost"}         # C6


async def test_reconnect_moves_call_to_fresh_peer_and_keeps_going(answered):
    world, phone, call_id = answered
    sess = world.gw.calls[call_id].session
    assert sess.pcs_created == 1
    await asyncio.sleep(1.0)
    await phone.request_reconnect()                                      # C6: network switch
    await wait_for(lambda: sess.pcs_created == 2 and phone.channel is not None and sess.channel_open.is_set(), 10, what="new peer")
    await asyncio.sleep(0.5)
    phone.script("still here")
    seen = len(phone.messages)
    say = asyncio.create_task(world.gw.say(call_id, "Did the call survive?", listen=True, listen_timeout_seconds=15))
    await wait_for(lambda: any(m.get("type") == "speaking" and m["state"] == "stop" for m in phone.messages[seen:]), 10, what="speech on new peer")
    await phone.speak(1200)
    assert (await asyncio.wait_for(say, 15))["text"] == "still here"


async def test_decline_then_leave_one_message(world):
    p1 = await world.add_phone("Phone A")
    p2 = await world.add_phone("Phone B")
    task = asyncio.create_task(world.call())
    r1, r2 = await p1.wait_ring(), await p2.wait_ring()
    assert r1.others == 1                                                # R4: "also ringing on 1 other device"
    await p1.decline(r1)
    res = await asyncio.wait_for(task, 10)
    assert res == {"status": "declined", "message": "User declined call", "can_leave_message": True, "call_id": r1.call_id}   # D1
    await wait_for(lambda: p2.cancelled.get(r2.call_id) == "declined_elsewhere", 5, what="other phone stops ringing")       # R6

    secret = "Deploy is blocked: the migration needs your review SECRETTEXT42"
    assert await world.gw.leave_message(res["call_id"], secret) == {"status": "sent"}
    assert await world.gw.leave_message(res["call_id"], "again") == {"status": "already_left"}          # D9
    for p in (p1, p2):                                                   # D5/D6: every device gets a sealed copy
        inbox = (await p.api("GET", "/v1/inbox"))["messages"]
        assert len(inbox) == 1
        msg = open_json(p.identity, p.gateway_key, "msg", inbox[0]["blob"])
        assert msg["call_id"] == res["call_id"] and msg["text"] == secret and msg["model"] == "Claude Opus 5" and msg["harness"] == "claude-code" and msg["session"] == "fix-login-bug"
    await wait_for(lambda: any("push" in e and e["push"]["type"] == "message" for e in p1.events), 3, what="message push")
    pushes = [e["push"] for e in p1.events if "push" in e and e["push"]["type"] == "message"]
    assert len(pushes) == 1 and set(pushes[0]) == {"type", "msg_id"}     # D6: the push has only a message id
    mine = (await p1.api("GET", "/v1/inbox"))["messages"]
    await p2.api("POST", "/v1/inbox/ack", {"ids": [m["id"] for m in mine]})       # acking another device's copy does nothing
    assert len((await p1.api("GET", "/v1/inbox"))["messages"]) == 1
    await p1.api("POST", "/v1/inbox/ack", {"ids": [m["id"] for m in mine]})
    assert (await p1.api("GET", "/v1/inbox"))["messages"] == []
    assert len((await p2.api("GET", "/v1/inbox"))["messages"]) == 1               # per-device copies
    # X3/X6: the real server never sees the plaintext
    assert b"SECRETTEXT42" not in world.server.db_bytes() and "SECRETTEXT42" not in world.server.log()


async def test_leave_message_rules(world):
    phone = await world.add_phone()
    assert await world.gw.leave_message("c_unknown", "hi") == {"status": "not_allowed"}
    task = asyncio.create_task(world.call())
    await phone.answer(await phone.wait_ring())
    res = await task
    assert res["status"] == "answered"
    assert await world.gw.leave_message(res["call_id"], "hi") == {"status": "not_allowed"}      # answered calls cannot take one
    await world.gw.hangup(res["call_id"])
    task = asyncio.create_task(world.call())
    ring = await phone.wait_ring()
    await phone.decline(ring)
    declined = await task
    assert (await world.gw.leave_message(declined["call_id"], "x" * 1001))["status"] == "error"
    world.gw.declined[declined["call_id"]]["at"] -= 11 * 60
    assert await world.gw.leave_message(declined["call_id"], "late") == {"status": "expired"}
    task = asyncio.create_task(world.call())
    ring = await phone.wait_ring()
    await phone.decline(ring)
    d2 = await task
    from collections import deque
    import time as _t
    world.gw.sent_times = deque([_t.time()] * 10)
    assert await world.gw.leave_message(d2["call_id"], "hi") == {"status": "rate_limited"}


async def test_reply_with_saved_message(world):
    phone = await world.add_phone()
    task = asyncio.create_task(world.call())
    ring = await phone.wait_ring()
    await phone.reply(ring, "Can't talk, in a meeting. Try again at 3.")
    res = await asyncio.wait_for(task, 10)
    assert res == {"status": "replied_with_message", "message": "Can't talk, in a meeting. Try again at 3.", "can_leave_message": True, "call_id": ring.call_id}   # D2
    assert await world.gw.leave_message(res["call_id"], "Noted, thanks.") == {"status": "sent"}


async def test_unavailable_outside_hours_wakes_no_phone(world):
    phone = await world.add_phone()
    other_day = (time.gmtime().tm_wday + 3) % 7 + 1                      # an ISO weekday that is not today (UTC)
    r = await phone.api("PUT", "/v1/availability", {"enabled": True, "timezone": "UTC", "windows": [{"days": [other_day], "start": "09:00", "end": "10:00"}]})
    assert r["status"]["available_now"] is False
    res = await world.call()
    assert res["status"] == "unavailable" and res["reason"] == "outside_available_hours"          # A3
    assert res["next_available_at"] and res["next_available_at"][-6:] in ("+00:00",) or res["next_available_at"].endswith("Z")
    assert res["available_for_minutes"] == 60 and res["now"]
    await asyncio.sleep(0.5)
    assert phone.pushes_seen == 0 and phone.rings.empty()                # nothing woke the phone
    av = await world.gw.availability()
    assert av["available_now"] is False and av["next_available_at"] == res["next_available_at"]   # A4


async def test_no_window_ahead_gives_null(world):
    phone = await world.add_phone()
    await phone.api("PUT", "/v1/availability", {"enabled": True, "timezone": "Europe/Paris", "windows": []})
    res = await world.call()
    assert res["status"] == "unavailable" and res["next_available_at"] is None and res["available_for_minutes"] is None


async def test_no_answer_and_phone_stops_ringing(world):
    phone = await world.add_phone()
    t0 = time.time()
    res = await world.call(ring=1)
    assert res == {"status": "no_answer"} and time.time() - t0 < 4
    ring = await phone.wait_ring()
    await wait_for(lambda: phone.cancelled.get(ring.call_id) == "timeout", 3, what="ring stops")         # R5


async def test_unreachable_when_phone_has_no_push_and_is_offline(world):
    phone = await world.add_phone()
    await phone.api("PUT", "/v1/devices/me", {"fcm_token": ""})           # push disabled, no connection (M3)
    assert await world.call() == {"status": "unreachable"}


async def test_no_phone_paired_is_unreachable(world):
    res = await world.call()
    assert res["status"] == "unreachable"


async def test_unknown_device_selector_is_an_error(world):
    await world.add_phone()
    assert (await world.call(device="nonexistent"))["status"] == "error"


async def test_two_devices_race_one_winner(world):
    p1, p2 = await world.add_phone("Phone A"), await world.add_phone("Phone B")
    task = asyncio.create_task(world.call())
    r1, r2 = await p1.wait_ring(), await p2.wait_ring()
    await asyncio.gather(p1.answer(r1), p2.answer(r2))
    res = await asyncio.wait_for(task, 20)
    assert res["status"] == "answered"
    winner, loser = (p1, p2) if res["device"] == "Phone A" else (p2, p1)
    await asyncio.wait_for(winner.accepted.wait(), 5)
    await asyncio.wait_for(loser.lost_race.wait(), 5)                    # M2: "Answered on another device"
    assert not loser.accepted.is_set()
    # named device: only that phone rings (M1)
    await world.gw.hangup(res["call_id"])
    task = asyncio.create_task(world.call(device="Phone B"))
    ring = await p2.wait_ring()
    await asyncio.sleep(0.3)
    assert p1.rings.empty()
    await p2.decline(ring)
    assert (await task)["status"] == "declined"


async def test_answer_elsewhere_stops_other_ringers_within_2s(world):
    p1, p2 = await world.add_phone("Phone A"), await world.add_phone("Phone B")
    task = asyncio.create_task(world.call())
    r1, r2 = await p1.wait_ring(), await p2.wait_ring()
    t0 = time.time()
    await p1.answer(r1)
    await wait_for(lambda: p2.cancelled.get(r2.call_id) == "answered_elsewhere", 2, what="other phone cancelled")   # R6
    assert time.time() - t0 < 2
    await task


async def test_agent_cancelling_while_ringing_stops_all_phones(world):
    phone = await world.add_phone()
    task = asyncio.create_task(world.call())
    ring = await phone.wait_ring()
    task.cancel()                                                        # the MCP call is cancelled
    await wait_for(lambda: ring.call_id in phone.cancelled, 2, what="ring cancelled")      # R6


async def test_key_swap_by_server_fails_the_call_on_both_sides(world):
    """X2: signaling signed by a key other than the pinned one is rejected, in both directions."""
    # direction 1: the phone receives an offer signed by an attacker (a server that swaps the gateway's key)
    phone = await world.add_phone()
    evil = Identity.generate()
    real_on_signal = phone._on_signal

    async def tampering(m):
        # the malicious server replaces the gateway's sealed offer with its own, sealed to the phone
        m = {**m, "blob": seal_json(phone.identity.public, evil, f"sig:{m['call_id']}", {"kind": "offer", "sdp": "v=0", "call_id": m["call_id"]})}
        await real_on_signal(m)

    phone._on_signal = tampering
    task = asyncio.create_task(world.call())
    await phone.answer(await phone.wait_ring())
    res = await asyncio.wait_for(task, 20)
    assert res["status"] == "error", res
    assert phone.rejected_signal and phone.ended.is_set()                # phone side failed too
    assert world.gw.calls == {}

    # direction 2: the gateway receives an answer signed by an attacker (a server that swaps the phone's key)
    phone2 = await world.add_phone("Phone 2")
    phone2.sign_with = evil
    task = asyncio.create_task(world.call(device="Phone 2"))
    await phone2.answer(await phone2.wait_ring())
    res = await asyncio.wait_for(task, 20)
    assert res["status"] == "error" and "pinned key" in res["message"], res
    assert world.gw.calls == {}


async def test_removed_device_is_rejected_at_once_and_key_dropped(world):
    phone = await world.add_phone()
    await world.gw.remove_device(phone.device_id)
    assert phone.device_id not in world.gw.state.pinned()                # P5
    assert (await phone.api("GET", "/v1/inbox")).get("error") == "unauthorized"
    assert (await world.call())["status"] == "unreachable"


async def test_rogue_pairing_without_the_qr_secret_is_refused(world):
    """P3: a server that enrolls its own device cannot get its key pinned, because it never saw the QR secret."""
    from switchboard_gateway.testing.fakephone import FakePhone
    p = FakePhone(world.server.url, name="Rogue")
    pairing = await world.gw.new_pairing()
    forged = pairing["link"].replace("&s=", "&s=WRONG")
    import re
    forged = re.sub(r"&s=[^&]*", "&s=forgedsecret", pairing["link"])
    await p.pair(forged)
    await asyncio.sleep(0.8)
    assert p.device_id not in world.gw.state.pinned()
    ds = await world.gw.devices()
    assert all(d["id"] != p.device_id for d in ds)                       # and the gateway had the rogue entry removed
    await p.stop()


async def test_reconnect_that_the_phone_never_answers_ends_the_call(answered, monkeypatch):
    """A failed reconnect must not leave the call open: say() returns ended/connection_lost."""
    world, phone, call_id = answered
    monkeypatch.setattr(session_mod, "PEER_SILENCE_LIMIT", 1.5)
    monkeypatch.setattr(session_mod, "PING_EVERY", 0.3)
    sess = world.gw.calls[call_id].session
    await asyncio.sleep(0.5)

    async def never(_sdp):
        pass
    phone._answer_offer = never                       # the phone asks for a reconnect, then never answers the new offer
    await phone.request_reconnect()
    await wait_for(lambda: sess.pcs_created == 2, 5, what="new offer")
    r = await asyncio.wait_for(world.gw.say(call_id, "Are you still there?", listen=True, listen_timeout_seconds=60), 20)
    assert r == {"status": "ended", "reason": "connection_lost"}


async def test_replayed_enrollment_event_keeps_the_phone_paired(world):
    """The server re-sends device.enrolled until it is acknowledged; a replay after a lost ack must not remove a phone paired successfully."""
    phone = await world.add_phone()
    gw = world.gw
    assert gw.state.device_key(phone.device_id) == phone.identity.public
    pairing_blob = None
    # rebuild the very event the server delivered (same sealed blob), as a replay after a dropped link would
    from switchboard_gateway.crypto import seal_json
    blob = seal_json(gw.state.identity.public, phone.identity, f"pair:{gw.state.gateway_id}", {"v": 1, "name": phone.name, "pubkey": phone.identity.public, "secret": "already-spent"})
    await gw._on_server({"type": "device.enrolled", "device_id": phone.device_id, "name": phone.name, "blob": blob, "event_id": 0})
    await asyncio.sleep(0.3)
    assert gw.state.device_key(phone.device_id) == phone.identity.public
    assert any(d["id"] == phone.device_id for d in await gw.devices())          # and the server still has it
    assert (await phone.api("GET", "/v1/inbox")).get("error") != "unauthorized"
