import json

import pytest

from switchboard_gateway.crypto import (CryptoFailure, Identity, b64u, fingerprint, open_json, open_self_signed, open_sealed, seal,
                                         seal_json, unb64u)


def test_roundtrip_and_authentication():
    gw, ph, evil = Identity.generate(), Identity.generate(), Identity.generate()
    blob = seal_json(ph.public, gw, "ring:c1", {"model": "Claude", "call_id": "c1"})
    assert "Claude" not in blob                                  # opaque to the server
    assert open_json(ph, gw.public, "ring:c1", blob)["model"] == "Claude"
    with pytest.raises(CryptoFailure):
        open_json(ph, evil.public, "ring:c1", blob)              # wrong pinned sender key (X2: swapped key)
    with pytest.raises(CryptoFailure):
        open_json(ph, gw.public, "ring:c2", blob)                # replay under another context
    with pytest.raises(CryptoFailure):
        open_json(evil, gw.public, "ring:c1", blob)              # not the recipient
    raw = bytearray(unb64u(blob)); raw[40] ^= 1
    with pytest.raises(CryptoFailure):
        open_json(ph, gw.public, "ring:c1", b64u(bytes(raw)))    # tampered


def test_attacker_cannot_forge_with_known_recipient_key():
    gw, ph, evil = Identity.generate(), Identity.generate(), Identity.generate()
    forged = seal_json(ph.public, evil, "sig:c1", {"kind": "offer", "sdp": "v=0"})   # sealed to the phone, signed by attacker
    with pytest.raises(CryptoFailure):
        open_json(ph, gw.public, "sig:c1", forged)


def test_self_signed_pairing_blob():
    gw, ph = Identity.generate(), Identity.generate()
    blob = seal_json(gw.public, ph, "pair:gw1", {"name": "Pixel", "pubkey": ph.public, "secret": "s"})
    pub, obj = open_self_signed(gw, "pair:gw1", blob)
    assert pub == ph.public and obj["secret"] == "s"
    other = Identity.generate()
    lying = seal_json(gw.public, other, "pair:gw1", {"name": "x", "pubkey": ph.public, "secret": "s"})   # claims ph's key, signed by other
    with pytest.raises(CryptoFailure):
        open_self_signed(gw, "pair:gw1", lying)


def test_fingerprint_is_stable_and_short():
    i = Identity.from_seed(b64u(bytes(range(32))))
    assert fingerprint(i.public) == fingerprint(i.public)
    assert len(fingerprint(i.public).split()) == 5


def test_android_interop_vectors_roundtrip(tmp_path):
    """Writes vectors the Kotlin tests decrypt, and checks any vectors the Kotlin tests produced."""
    from pathlib import Path
    gw, ph = Identity.from_seed(b64u(bytes([1] * 32))), Identity.from_seed(b64u(bytes([2] * 32)))
    vec = {"gateway_seed": gw.seed, "gateway_public": gw.public, "phone_seed": ph.seed, "phone_public": ph.public,
           "ctx": "ring:c_vec", "plaintext": json.dumps({"model": "Claude", "call_id": "c_vec"}, separators=(",", ":")),
           "to_phone_blob": seal(ph.public, gw, "ring:c_vec", json.dumps({"model": "Claude", "call_id": "c_vec"}, separators=(",", ":")).encode())}
    out = Path(__file__).parent / "vectors" / "python_to_android.json"
    out.parent.mkdir(exist_ok=True)
    out.write_text(json.dumps(vec, indent=1))
    k = Path(__file__).parent / "vectors" / "android_to_python.json"
    if k.exists():
        d = json.loads(k.read_text())
        assert open_sealed(gw, ph.public, d["ctx"], d["blob"]).decode() == d["plaintext"]
