#!/usr/bin/env python3
"""Syncs local PC bridge addresses & tokens into gitignored local.properties so the
Cornerstone Keyboard v2 APK auto-connects out of the box (USB adb reverse + Tailscale)
with zero manual typing on the phone. Never prints tokens to stdout."""

from __future__ import annotations

import json
import os
import shutil
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOCAL_PROPS = ROOT / "local.properties"
HUB_CFG = Path.home() / ".config" / "cornerstone-keyboard-hub" / "config.json"
BRIDGE_CFG = Path.home() / ".config" / "cornerstone-android-bridge" / "config.json"


def detect_tailscale_ip() -> str:
    ts = shutil.which("tailscale")
    if not ts:
        return ""
    try:
        for line in subprocess.check_output([ts, "ip", "-4"], text=True, timeout=3).splitlines():
            ip = line.strip()
            if ip:
                return ip
    except Exception:
        pass
    return ""


def read_props(path: Path) -> dict[str, str]:
    out: dict[str, str] = {}
    if not path.is_file():
        return out
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.strip() or line.strip().startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        out[k.strip()] = v.strip()
    return out


def main() -> None:
    props = read_props(LOCAL_PROPS)
    props.setdefault("sdk.dir", str(Path.home() / "android-sdk"))
    ts_ip = detect_tailscale_ip()

    if HUB_CFG.is_file():
        hub = json.loads(HUB_CFG.read_text(encoding="utf-8"))
        port = int(hub.get("port", 8899))
        token = str(hub.get("token") or "").strip()
        hosts = []
        hosts.append(f"http://127.0.0.1:{port}/agentkey")
        if ts_ip:
            hosts.append(f"http://{ts_ip}:{port}/agentkey")
        primary = f"http://{ts_ip}:{port}/agentkey" if ts_ip else f"http://127.0.0.1:{port}/agentkey"
        props["AGENT_KEY_ENDPOINT"] = primary
        props["AGENT_KEY_HOSTS"] = ",".join(hosts)
        if token:
            props["AGENT_KEY_TOKEN"] = token
        props.setdefault("AGENT_KEY_AGENT", "kaori")

    if BRIDGE_CFG.is_file():
        bridge = json.loads(BRIDGE_CFG.read_text(encoding="utf-8"))
        token = str(bridge.get("token") or "").strip()
        primary = f"http://{ts_ip}:8787" if ts_ip else "http://127.0.0.1:8787"
        dict_hosts = ["http://127.0.0.1:8787"]
        if ts_ip:
            dict_hosts.append(f"http://{ts_ip}:8787")
        props["PC_DICTATION_ENDPOINT"] = primary
        props["PC_DICTATION_HOSTS"] = ",".join(dict_hosts)
        if token:
            props["PC_DICTATION_TOKEN"] = token

    lines = [f"{k}={v}" for k, v in props.items()]
    LOCAL_PROPS.write_text("\n".join(lines) + "\n", encoding="utf-8")
    os.chmod(LOCAL_PROPS, 0o600)
    print(f"Synced local.properties (tailscale={ts_ip or 'none'}, hub={'yes' if HUB_CFG.is_file() else 'no'}, pc_dictation={'yes' if BRIDGE_CFG.is_file() else 'no'})")


if __name__ == "__main__":
    main()
