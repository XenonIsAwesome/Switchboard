"""End-to-end crypto shared by the gateway and the fake phone (requirements X2, X3, X4).

Identity is one Ed25519 key pair per gateway or device. The same key signs and, converted to
X25519, receives sealed boxes, so a pinned public key is a single 32-byte value.

Every message is  crypto_box_seal( signature || plaintext )  where the detached Ed25519 signature
covers  DOMAIN || len(ctx) || ctx || plaintext.  The sealed box hides the content from the server;
the signature, checked against a *pinned* key, stops the server from forging or swapping content, and
the context string (for example "sig:<call_id>") stops a valid message being replayed elsewhere.
The Android app implements the same format with libsodium.
"""
from __future__ import annotations

import base64
import hashlib
import json
import secrets
from dataclasses import dataclass

from nacl.exceptions import BadSignatureError, CryptoError
from nacl.public import PrivateKey, PublicKey, SealedBox
from nacl.signing import SigningKey, VerifyKey

DOMAIN = b"switchboard/v1\x00"
SIG_LEN = 64


class CryptoFailure(Exception):
    """Decryption failed or a signature did not verify against the pinned key."""


def b64u(b: bytes) -> str:
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def unb64u(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


@dataclass
class Identity:
    signing: SigningKey

    @classmethod
    def generate(cls) -> "Identity":
        return cls(SigningKey.generate())

    @classmethod
    def from_seed(cls, seed_b64u: str) -> "Identity":
        return cls(SigningKey(unb64u(seed_b64u)))

    @property
    def seed(self) -> str:
        return b64u(bytes(self.signing))

    @property
    def public(self) -> str:
        return b64u(bytes(self.signing.verify_key))

    def _box_private(self) -> PrivateKey:
        return self.signing.to_curve25519_private_key()


def fingerprint(public_b64u: str) -> str:
    """Short human-comparable fingerprint of a public key, e.g. 'A1B2 C3D4 E5F6 0718 293A'."""
    h = hashlib.sha256(unb64u(public_b64u)).hexdigest().upper()[:20]
    return " ".join(h[i : i + 4] for i in range(0, 20, 4))


def _signed_bytes(ctx: str, plaintext: bytes) -> bytes:
    c = ctx.encode()
    return DOMAIN + len(c).to_bytes(2, "big") + c + plaintext


def seal(recipient_public: str, sender: Identity, ctx: str, plaintext: bytes) -> str:
    """Sign with the sender's key and seal to the recipient's public key. Returns base64url."""
    sig = sender.signing.sign(_signed_bytes(ctx, plaintext)).signature
    recipient = VerifyKey(unb64u(recipient_public)).to_curve25519_public_key()
    return b64u(SealedBox(recipient).encrypt(sig + plaintext))


def seal_json(recipient_public: str, sender: Identity, ctx: str, obj: dict) -> str:
    return seal(recipient_public, sender, ctx, json.dumps(obj, separators=(",", ":")).encode())


def _decrypt(me: Identity, blob: str) -> tuple[bytes, bytes]:
    try:
        raw = SealedBox(me._box_private()).decrypt(unb64u(blob))
    except (CryptoError, ValueError) as e:
        raise CryptoFailure("cannot decrypt") from e
    if len(raw) < SIG_LEN:
        raise CryptoFailure("truncated")
    return raw[:SIG_LEN], raw[SIG_LEN:]


def open_sealed(me: Identity, sender_public: str, ctx: str, blob: str) -> bytes:
    """Decrypt and verify against the sender's *pinned* public key."""
    sig, pt = _decrypt(me, blob)
    try:
        VerifyKey(unb64u(sender_public)).verify(_signed_bytes(ctx, pt), sig)
    except (BadSignatureError, ValueError) as e:
        raise CryptoFailure("signature does not match the pinned key") from e
    return pt


def open_json(me: Identity, sender_public: str, ctx: str, blob: str) -> dict:
    try:
        return json.loads(open_sealed(me, sender_public, ctx, blob))
    except json.JSONDecodeError as e:
        raise CryptoFailure("bad payload") from e


def open_self_signed(me: Identity, ctx: str, blob: str) -> tuple[str, dict]:
    """For pairing only: the blob carries the sender's own public key ("pubkey"). The caller must
    additionally check a pairing secret that only the QR/link carried, because a self-signed blob
    proves possession of a key, not identity."""
    sig, pt = _decrypt(me, blob)
    try:
        obj = json.loads(pt)
        pub = obj["pubkey"]
        VerifyKey(unb64u(pub)).verify(_signed_bytes(ctx, pt), sig)
    except (BadSignatureError, ValueError, KeyError, TypeError) as e:
        raise CryptoFailure("bad pairing blob") from e
    return pub, obj


def new_secret(n: int = 16) -> str:
    return b64u(secrets.token_bytes(n))
