"""Persistent gateway state: identity key, server credential, pinned device keys, pending pairings."""
from __future__ import annotations

import json
import os
import tempfile
import time
from pathlib import Path

from .crypto import Identity, new_secret, b64u
import hashlib

PAIRING_TTL = 15 * 60  # the server token lives 10 minutes; keep the secret a little longer


class State:
    def __init__(self, directory: str):
        self.dir = Path(directory).expanduser()
        self.dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.path = self.dir / "state.json"
        self.data: dict = {"gateway_id": "", "gateway_token": "", "seed": "", "devices": {}, "pending": {}}
        if self.path.exists():
            self.data.update(json.loads(self.path.read_text()))
        if not self.data["seed"]:
            self.data["seed"] = Identity.generate().seed
            self.data["gateway_id"] = "gw_" + b64u(hashlib.sha256(Identity.from_seed(self.data["seed"]).public.encode()).digest()[:8])
            self.save()
        self.identity = Identity.from_seed(self.data["seed"])
        self._mtime = self.path.stat().st_mtime_ns

    def _sync(self) -> None:
        """`switchboard-gateway pair` and `devices remove` run in their own process while `run` is serving, so
        always pick up what another process wrote before reading or changing anything."""
        try:
            m = self.path.stat().st_mtime_ns
        except FileNotFoundError:
            return
        if m != self._mtime:
            self.data.update(json.loads(self.path.read_text()))
            self._mtime = m

    def save(self) -> None:
        fd, tmp = tempfile.mkstemp(dir=self.dir)
        with os.fdopen(fd, "w") as f:
            json.dump(self.data, f, indent=1)
        os.chmod(tmp, 0o600)
        os.replace(tmp, self.path)
        self._mtime = self.path.stat().st_mtime_ns

    @property
    def gateway_id(self) -> str:
        return self.data["gateway_id"]

    @property
    def gateway_token(self) -> str:
        self._sync()
        return self.data["gateway_token"]

    @gateway_token.setter
    def gateway_token(self, v: str) -> None:
        self.data["gateway_token"] = v
        self.save()

    # --- pinned devices (P3, P5) ---------------------------------------------------------
    def pin_device(self, device_id: str, name: str, pubkey: str) -> None:
        self._sync()
        self.data["devices"][device_id] = {"name": name, "pubkey": pubkey}
        self.save()

    def drop_device(self, device_id: str) -> None:
        self._sync()
        if self.data["devices"].pop(device_id, None) is not None:
            self.save()

    def device_key(self, device_id: str) -> str | None:
        self._sync()
        d = self.data["devices"].get(device_id)
        return d["pubkey"] if d else None

    def pinned(self) -> dict[str, dict]:
        self._sync()
        return dict(self.data["devices"])

    # --- pending pairings: a secret that only the QR/link carries --------------------------
    def new_pairing_secret(self) -> str:
        self._sync()
        now = time.time()
        self.data["pending"] = {h: e for h, e in self.data["pending"].items() if e > now}
        s = new_secret()
        self.data["pending"][hashlib.sha256(s.encode()).hexdigest()] = now + PAIRING_TTL
        self.save()
        return s

    def consume_pairing_secret(self, s: str) -> bool:
        self._sync()
        h = hashlib.sha256(s.encode()).hexdigest()
        exp = self.data["pending"].pop(h, 0)
        self.save()
        return exp > time.time()
