"""Pairing links, text codes and QR codes (P2, P6, P7)."""
from __future__ import annotations

import io
import json
from urllib.parse import urlencode

from .crypto import b64u


def build(server: str, token: str, gateway_id: str, gateway_key: str, secret: str, name: str) -> dict:
    """The pairing payload. `s` is a secret that only this link carries: the server relays the phone's key
    to the gateway, so the gateway needs a value the server never saw to know the phone really scanned it."""
    q = {"server": server.rstrip("/"), "token": token, "gateway": gateway_id, "key": gateway_key, "s": secret, "name": name}
    data = {"v": 1, **q}
    return {
        "link": "switchboard://pair?" + urlencode(q),
        # The offer rides in the URL fragment: a browser never sends a fragment to the server, so the server cannot see the token or the
        # secret even when the link opens in a browser instead of the app (an unverified app link).
        "app_link": server.rstrip("/") + "/pair#" + urlencode(q),
        "text_code": "SBP1-" + b64u(json.dumps(data, separators=(",", ":")).encode()),
    }


def qr_ascii(text: str) -> str:
    import qrcode
    qr = qrcode.QRCode(border=1)
    qr.add_data(text)
    qr.make(fit=True)
    buf = io.StringIO()
    qr.print_ascii(out=buf, invert=True)
    return buf.getvalue()
