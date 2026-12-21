"""switchboard-gateway pair | run | devices list | devices remove"""
from __future__ import annotations

import argparse
import asyncio
import logging
import sys

from . import __version__
from .config import load_config
from .engines import make_stt, make_tts
from .manager import Gateway
from .pairing import qr_ascii
from .state import State


def _gateway(args, with_engines: bool) -> Gateway:
    cfg = load_config(args.config)
    state = State(cfg.state_dir)
    tts = make_tts(cfg) if with_engines else None
    stt = make_stt(cfg) if with_engines else None
    return Gateway(cfg, state, tts, stt)


async def _pair(args) -> int:
    gw = _gateway(args, False)
    try:
        p = await gw.new_pairing()
        print(qr_ascii(p["link"]))
        print("Scan this QR code with the Switchboard app, or open the link on the phone, or type the code.\n")
        print("Link:      ", p["link"])
        print("Text code: ", p["text_code"])
        print("Expires:   ", p["expires_at"], "(single use)")
    finally:
        await gw.link.stop()
    return 0


async def _devices(args) -> int:
    gw = _gateway(args, False)
    try:
        await gw.ensure_enrolled()
        if args.devcmd == "list":
            ds = await gw.devices()
            if not ds:
                print("no devices paired")
            for d in ds:
                print(f"{d['id']}  {d['name']:<24} {'reachable' if d['reachable'] else 'offline':<10} {'key pinned' if d['paired'] else 'NOT PAIRED (no pinned key)'}")
        elif args.devcmd == "rename":
            await gw.rename_device(args.device_id, args.name)
            print("renamed", args.device_id, "to", args.name)
        else:
            await gw.remove_device(args.device_id)
            print("removed", args.device_id)
    finally:
        await gw.link.stop()
    return 0


async def _run(args) -> int:
    from .mcp_server import serve_mcp
    gw = _gateway(args, True)
    await gw.start()
    print(f"switchboard-gateway {__version__}: MCP at http://{gw.cfg.mcp_host}:{gw.cfg.mcp_port}/mcp, gateway id {gw.state.gateway_id}")
    try:
        await serve_mcp(gw, gw.cfg.mcp_host, gw.cfg.mcp_port, gw.cfg.mcp_tokens)
    finally:
        await gw.stop()
    return 0


def main(argv: list[str] | None = None) -> None:
    ap = argparse.ArgumentParser(prog="switchboard-gateway")
    ap.add_argument("-c", "--config", default="gateway.toml")
    ap.add_argument("-v", "--verbose", action="store_true")
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("pair", help="print a QR code, link and text code to pair a phone")
    sub.add_parser("run", help="run the gateway and its MCP server")
    d = sub.add_parser("devices", help="list or remove paired devices")
    ds = d.add_subparsers(dest="devcmd", required=True)
    ds.add_parser("list")
    r = ds.add_parser("remove")
    r.add_argument("device_id")
    rn = ds.add_parser("rename")
    rn.add_argument("device_id")
    rn.add_argument("name")
    args = ap.parse_args(argv)
    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.INFO, format="%(asctime)s %(name)s %(message)s")
    fn = {"pair": _pair, "run": _run, "devices": _devices}[args.cmd]
    try:
        sys.exit(asyncio.run(fn(args)))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
