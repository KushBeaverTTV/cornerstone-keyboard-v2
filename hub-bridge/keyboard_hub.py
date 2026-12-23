#!/usr/bin/env python3
"""Cornerstone Keyboard Hub Bridge (Linux / Omarchy).

Connects Cornerstone Keyboard v2 on Android over Tailscale (or USB adb reverse)
directly to the live agent fleet on this PC:
  - kaori   : Hermes Agent (personal presence, persistent keyboard session)
  - jarvis  : Cornerstone PC assistant (live PC vitals from jarvis.sock)
  - claude  : Claude CLI (fast rewrites, summaries, replies)
  - codex   : Codex CLI (code & technical prompts)
  - polish  : Local Qwen 4 (:8090) when loaded, falling back to fast Claude Haiku

HTTP Contract:
  GET  /health          -> {"ok": true, "service": "cornerstone-keyboard-hub", "hosts": [...], "streaming": true}
  GET  /agents          -> {"agents": {id: {"name", "role", "online"}}}
  GET  /pairing         -> (Bearer) {"hosts": [...], "pc_dictation_hosts": [...]}
  POST /agentkey        -> (Bearer) {"text": str, "agent": str} -> {"answer": str}
  POST /agentkey/stream -> (Bearer) {"text": str, "agent": str} -> text/event-stream SSE deltas + done
  POST /fix             -> (Bearer) {"text": str} -> {"answer": str}
  GET  /clip            -> (Bearer) {"answer": str}   text on the PC clipboard
  POST /clip            -> (Bearer) {"text": str}     put text on the PC clipboard

Secrets stay in ~/.config/cornerstone-keyboard-hub/config.json (mode 0600) and are
never logged or committed.
"""

from __future__ import annotations

import argparse
import json
import logging
import os
import re
import secrets
import shutil
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Iterator

SERVICE_NAME = "cornerstone-keyboard-hub"
HOME = Path.home()
CONFIG_DIR = HOME / ".config" / SERVICE_NAME
CONFIG_FILE = CONFIG_DIR / "config.json"
ANDROID_BRIDGE_CONFIG = HOME / ".config" / "cornerstone-android-bridge" / "config.json"
JARVIS_SOCK = HOME / ".local" / "state" / "cornerstone-jarvis" / "jarvis.sock"

HERMES_BIN = HOME / ".local" / "bin" / "hermes"
CLAUDE_BIN = HOME / ".local" / "state" / "omarchy" / "agent-accounts" / "bin" / "claude"
CODEX_BIN = HOME / ".local" / "state" / "omarchy" / "agent-accounts" / "bin" / "codex"
QWEN4_URL = os.environ.get("QWEN4_URL", "http://127.0.0.1:8090").rstrip("/")

KEYBOARD_SYSTEM_PROMPT = (
    "You are answering from inside Cornerstone Keyboard on the owner's phone. "
    "Your reply will be inserted directly into the text field he is typing in. "
    "Reply with ONLY the text to insert: no preamble, no explanations, no markdown code fences, "
    "no sign-off. Match his direct voice, keep profanity if he used it, and stay concise."
)

FIX_SYSTEM_PROMPT = (
    "Fix spelling, punctuation, and grammar in this phone keyboard text. "
    "Preserve the exact meaning, tone, negations, digits/numbers, and any profanity. "
    "Use exact product spellings when context matches: Cornerstone Keyboard, Cornerstone, "
    "Wispr Flow, Razr, Motorola, Omarchy, Hyprland, Hermes, Kaori, Jarvis, Qwen, Parakeet, "
    "Classified, Tailscale, NVIDIA, ROCm, GGUF. "
    "Return ONLY the corrected text, nothing else."
)

ANSI_ESCAPE_RE = re.compile(r"\x1B(?:[@-Z\\-_]|\[[0-?]*[ -/]*[@-~])")

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
)
log = logging.getLogger(SERVICE_NAME)


def detect_tailscale_ip() -> str | None:
    ts = shutil.which("tailscale")
    if not ts:
        return None
    try:
        out = subprocess.check_output([ts, "ip", "-4"], text=True, timeout=3).strip()
        for line in out.splitlines():
            ip = line.strip()
            if ip:
                return ip
    except Exception:
        return None
    return None


def ensure_config() -> dict[str, Any]:
    CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    os.chmod(CONFIG_DIR, 0o700)
    if CONFIG_FILE.is_file():
        cfg = json.loads(CONFIG_FILE.read_text(encoding="utf-8"))
        if cfg.get("token"):
            return cfg
    cfg = {
        "token": f"ckh_{secrets.token_urlsafe(24)}",
        "port": 8899,
        "created_at": int(time.time()),
    }
    CONFIG_FILE.write_text(json.dumps(cfg, indent=2) + "\n", encoding="utf-8")
    os.chmod(CONFIG_FILE, 0o600)
    return cfg


def qwen4_online() -> bool:
    try:
        req = urllib.request.Request(f"{QWEN4_URL}/health", method="GET")
        with urllib.request.urlopen(req, timeout=1.2) as r:
            return r.status == 200
    except Exception:
        return False


def jarvis_vitals_summary() -> str | None:
    if not JARVIS_SOCK.exists():
        return None
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
            s.settimeout(2.0)
            s.connect(str(JARVIS_SOCK))
            s.sendall(b'{"cmd":"vitals"}\n')
            data = s.recv(16384).decode("utf-8", errors="replace").strip()
        obj = json.loads(data)
        vitals = obj.get("vitals") or obj
        return json.dumps(vitals)[:900]
    except Exception:
        return None


def clean_cli_output(raw: str) -> str:
    text = ANSI_ESCAPE_RE.sub("", raw).strip()
    # Strip leading/trailing markdown code fences if a model accidentally wraps output
    if text.startswith("```") and text.endswith("```"):
        lines = text.splitlines()
        if len(lines) >= 3:
            text = "\n".join(lines[1:-1]).strip()
    return text


def run_qwen4_local(system_prompt: str, user_text: str, timeout: int = 25) -> str | None:
    if not qwen4_online():
        return None
    payload = json.dumps({
        "model": "qwen4",
        "messages": [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": user_text},
        ],
        "temperature": 0.2,
        "max_tokens": 512,
        "stream": False,
    }).encode("utf-8")
    req = urllib.request.Request(
        f"{QWEN4_URL}/v1/chat/completions",
        data=payload,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            body = json.loads(r.read().decode("utf-8"))
            choices = body.get("choices") or []
            if choices:
                content = (choices[0].get("message") or {}).get("content", "")
                cleaned = clean_cli_output(content)
                if cleaned:
                    return cleaned
    except Exception as e:
        log.warning("local qwen4 call failed: %s", e)
    return None


def run_claude(system_prompt: str, user_text: str, model: str | None = None, timeout: int = 90) -> str:
    exe = str(CLAUDE_BIN) if CLAUDE_BIN.is_file() else (shutil.which("claude") or "")
    if not exe:
        raise RuntimeError("Claude CLI not installed")
    cmd = [
        exe,
        "-p",
        "--output-format", "text",
        "--no-session-persistence",
        "--tools", "",
        "--system-prompt", system_prompt,
    ]
    if model:
        cmd.extend(["--model", model])
    proc = subprocess.run(
        cmd,
        input=user_text,
        capture_output=True,
        text=True,
        timeout=timeout,
        cwd=str(HOME),
    )
    out = clean_cli_output(proc.stdout)
    if proc.returncode != 0 or not out:
        err = clean_cli_output(proc.stderr)[:240]
        raise RuntimeError(f"Claude failed ({proc.returncode}): {err or 'empty response'}")
    return out


def run_hermes_kaori(user_text: str, timeout: int = 120) -> str:
    exe = str(HERMES_BIN) if HERMES_BIN.is_file() else (shutil.which("hermes") or "")
    if not exe:
        raise RuntimeError("Hermes CLI not installed")
    prompt = f"{KEYBOARD_SYSTEM_PROMPT}\n\nRequest:\n{user_text}"
    cmd = [
        exe,
        "chat",
        "--oneshot",
        "-Q",
        "--continue", "cornerstone-keyboard-kaori",
        "--create-if-missing",
        "--query-file", "-",
    ]
    proc = subprocess.run(
        cmd,
        input=prompt,
        capture_output=True,
        text=True,
        timeout=timeout,
        cwd=str(HOME),
    )
    out = clean_cli_output(proc.stdout)
    if proc.returncode != 0 or not out:
        err = clean_cli_output(proc.stderr)[:240]
        raise RuntimeError(f"Kaori (Hermes) failed ({proc.returncode}): {err or 'empty response'}")
    return out


def run_codex(user_text: str, timeout: int = 120) -> str:
    exe = str(CODEX_BIN) if CODEX_BIN.is_file() else (shutil.which("codex") or "")
    if not exe:
        raise RuntimeError("Codex CLI not installed")
    prompt = f"{KEYBOARD_SYSTEM_PROMPT}\n\n{user_text}"
    cmd = [exe, "exec", "--skip-git-repo-check", "-"]
    proc = subprocess.run(
        cmd,
        input=prompt,
        capture_output=True,
        text=True,
        timeout=timeout,
        cwd=str(HOME),
    )
    out = clean_cli_output(proc.stdout)
    if proc.returncode != 0 or not out:
        err = clean_cli_output(proc.stderr)[:240]
        raise RuntimeError(f"Codex failed ({proc.returncode}): {err or 'empty response'}")
    return out


def run_jarvis(user_text: str) -> str:
    vitals = jarvis_vitals_summary()
    sys_prompt = KEYBOARD_SYSTEM_PROMPT + (
        f"\nYou are Cornerstone Jarvis with live PC telemetry: {vitals}"
        if vitals
        else "\nYou are Cornerstone Jarvis, the owner's PC assistant."
    )
    # Try local Qwen 4 first if loaded; else use Claude Haiku (respects Gemini TIGHT quota).
    local = run_qwen4_local(sys_prompt, user_text)
    if local:
        return local
    return run_claude(sys_prompt, user_text, model="claude-haiku-4-5", timeout=60)


def run_polish_fix(text: str) -> str:
    local = run_qwen4_local(FIX_SYSTEM_PROMPT, text, timeout=15)
    if local:
        return local
    return run_claude(FIX_SYSTEM_PROMPT, text, model="claude-haiku-4-5", timeout=35)


def build_agent_roster() -> dict[str, dict[str, Any]]:
    hermes_ok = HERMES_BIN.is_file() or bool(shutil.which("hermes"))
    claude_ok = CLAUDE_BIN.is_file() or bool(shutil.which("claude"))
    codex_ok = CODEX_BIN.is_file() or bool(shutil.which("codex"))
    jarvis_ok = JARVIS_SOCK.exists() or claude_ok
    local_qwen = qwen4_online()
    return {
        "kaori": {
            "name": "Kaori",
            "role": "Personal Hermes agent (persistent memory on PC)",
            "online": hermes_ok,
        },
        "jarvis": {
            "name": "Jarvis",
            "role": "Cornerstone PC assistant (live PC vitals + fast replies)",
            "online": jarvis_ok,
        },
        "claude": {
            "name": "Claude",
            "role": "Sharp writing, rewrites, summaries, and replies",
            "online": claude_ok,
        },
        "codex": {
            "name": "Codex",
            "role": "Code & technical assistant",
            "online": codex_ok,
        },
        "polish": {
            "name": "Quick Polish",
            "role": "Local Qwen 4 (0 quota)" if local_qwen else "Fast Haiku polish & sentence fix",
            "online": local_qwen or claude_ok,
        },
    }


def dispatch_agent(agent_id: str, text: str) -> str:
    key = (agent_id or "kaori").strip().lower()
    if key in ("kaori", "hermes", "kimi"):
        return run_hermes_kaori(text)
    if key == "jarvis":
        return run_jarvis(text)
    if key == "claude":
        return run_claude(KEYBOARD_SYSTEM_PROMPT, text, timeout=90)
    if key == "codex":
        return run_codex(text)
    if key in ("polish", "fast", "fix"):
        return run_polish_fix(text)
    # Any custom alias routed through hub defaults cleanly to Kaori
    return run_hermes_kaori(text)


def _extract_claude_stream_delta(line: str) -> tuple[str | None, str | None, str | None]:
    """Parse one JSONL line from `claude -p --output-format stream-json --verbose --include-partial-messages`.
    Returns `(delta_text, final_result_text, error_text)`.
    """
    line = line.strip()
    if not line:
        return None, None, None
    try:
        obj = json.loads(line)
    except Exception:
        return None, None, None
    if not isinstance(obj, dict):
        return None, None, None
    ev_type = obj.get("type")
    if ev_type == "stream_event":
        ev = obj.get("event") or {}
        if ev.get("type") == "content_block_delta":
            delta = ev.get("delta") or {}
            if delta.get("type") == "text_delta":
                piece = delta.get("text")
                if isinstance(piece, str) and piece:
                    return piece, None, None
    elif ev_type == "result":
        if obj.get("is_error"):
            err = str(obj.get("result") or obj.get("error") or "Claude error")
            return None, None, err
        res = obj.get("result")
        if isinstance(res, str) and res.strip():
            return None, res, None
    return None, None, None


def _extract_hermes_stream_delta(line: str) -> tuple[str | None, str | None, str | None]:
    """Parse one JSONL line from `hermes chat --format stream-json`.
    Returns `(delta_text, final_result_text, error_text)`.
    """
    line = line.strip()
    if not line:
        return None, None, None
    try:
        obj = json.loads(line)
    except Exception:
        return None, None, None
    if not isinstance(obj, dict):
        return None, None, None
    ev_type = obj.get("type")
    if ev_type == "text":
        piece = obj.get("text")
        if isinstance(piece, str) and piece:
            return piece, None, None
    elif ev_type == "result":
        exit_code = obj.get("exit_code", 0)
        err = obj.get("error")
        if exit_code not in (0, None) or err:
            return None, None, str(err or f"Hermes failed ({exit_code})")
        res = obj.get("text")
        if isinstance(res, str) and res.strip():
            return None, res, None
    return None, None, None


def stream_qwen4_local(system_prompt: str, user_text: str, timeout: int = 35) -> Iterator[str] | None:
    if not qwen4_online():
        return None
    payload = json.dumps({
        "model": "qwen4",
        "messages": [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": user_text},
        ],
        "temperature": 0.2,
        "max_tokens": 512,
        "stream": True,
    }).encode("utf-8")
    req = urllib.request.Request(
        f"{QWEN4_URL}/v1/chat/completions",
        data=payload,
        headers={"Content-Type": "application/json", "Accept": "text/event-stream"},
        method="POST",
    )
    try:
        resp = urllib.request.urlopen(req, timeout=timeout)
    except Exception as e:
        log.warning("local qwen4 stream connect failed: %s", e)
        return None

    def _gen() -> Iterator[str]:
        try:
            with resp:
                for raw in resp:
                    line = raw.decode("utf-8", errors="replace").strip()
                    if not line.startswith("data:"):
                        continue
                    data = line[5:].strip()
                    if not data or data == "[DONE]":
                        continue
                    try:
                        obj = json.loads(data)
                        choices = obj.get("choices") or []
                        if choices:
                            delta = (choices[0].get("delta") or {}).get("content")
                            if isinstance(delta, str) and delta:
                                yield delta
                    except Exception:
                        continue
        except Exception as e:
            log.warning("local qwen4 stream interrupted: %s", e)

    return _gen()


def _stream_cli_jsonl(
    cmd: list[str],
    stdin_text: str,
    parser,
    label: str,
    timeout: int = 120,
) -> Iterator[str]:
    proc = subprocess.Popen(
        cmd,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        bufsize=1,
        cwd=str(HOME),
    )
    timed_out = threading.Event()

    def _kill_on_timeout() -> None:
        timed_out.set()
        try:
            proc.kill()
        except Exception:
            pass

    timer = threading.Timer(timeout, _kill_on_timeout)
    timer.daemon = True
    timer.start()

    try:
        if proc.stdin is not None:
            proc.stdin.write(stdin_text)
            proc.stdin.close()

        emitted_any = False
        final_result: str | None = None
        last_error: str | None = None
        assert proc.stdout is not None
        for line in proc.stdout:
            delta, final_text, err = parser(line)
            if delta:
                emitted_any = True
                yield delta
            if final_text is not None:
                final_result = final_text
            if err:
                last_error = err

        stderr_text = proc.stderr.read() if proc.stderr is not None else ""
        rc = proc.wait(timeout=5)
        if timed_out.is_set():
            raise subprocess.TimeoutExpired(cmd, timeout)
        if not emitted_any:
            if final_result:
                cleaned = clean_cli_output(final_result)
                if cleaned:
                    yield cleaned
                    return
            if last_error:
                raise RuntimeError(last_error[:240])
            err_msg = clean_cli_output(stderr_text)[:240]
            raise RuntimeError(f"{label} failed ({rc}): {err_msg or 'empty response'}")
    finally:
        timer.cancel()
        if proc.poll() is None:
            try:
                proc.kill()
            except Exception:
                pass


def stream_claude(system_prompt: str, user_text: str, model: str | None = None, timeout: int = 90) -> Iterator[str]:
    exe = str(CLAUDE_BIN) if CLAUDE_BIN.is_file() else (shutil.which("claude") or "")
    if not exe:
        raise RuntimeError("Claude CLI not installed")
    cmd = [
        exe,
        "-p",
        "--output-format", "stream-json",
        "--verbose",
        "--include-partial-messages",
        "--no-session-persistence",
        "--tools", "",
        "--system-prompt", system_prompt,
    ]
    if model:
        cmd.extend(["--model", model])
    return _stream_cli_jsonl(cmd, user_text, _extract_claude_stream_delta, "Claude", timeout=timeout)


def stream_hermes_kaori(user_text: str, timeout: int = 120) -> Iterator[str]:
    exe = str(HERMES_BIN) if HERMES_BIN.is_file() else (shutil.which("hermes") or "")
    if not exe:
        raise RuntimeError("Hermes CLI not installed")
    prompt = f"{KEYBOARD_SYSTEM_PROMPT}\n\nRequest:\n{user_text}"
    cmd = [
        exe,
        "chat",
        "--oneshot",
        "-Q",
        "--format", "stream-json",
        "--continue", "cornerstone-keyboard-kaori",
        "--create-if-missing",
        "--query-file", "-",
    ]
    return _stream_cli_jsonl(cmd, prompt, _extract_hermes_stream_delta, "Kaori (Hermes)", timeout=timeout)


def stream_codex(user_text: str, timeout: int = 120) -> Iterator[str]:
    exe = str(CODEX_BIN) if CODEX_BIN.is_file() else (shutil.which("codex") or "")
    if not exe:
        raise RuntimeError("Codex CLI not installed")
    prompt = f"{KEYBOARD_SYSTEM_PROMPT}\n\n{user_text}"
    proc = subprocess.Popen(
        [exe, "exec", "--skip-git-repo-check", "-"],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        bufsize=1,
        cwd=str(HOME),
    )
    timed_out = threading.Event()
    timer = threading.Timer(timeout, lambda: (timed_out.set(), proc.kill()))
    timer.daemon = True
    timer.start()
    try:
        if proc.stdin is not None:
            proc.stdin.write(prompt)
            proc.stdin.close()
        emitted = False
        assert proc.stdout is not None
        for line in proc.stdout:
            clean_piece = ANSI_ESCAPE_RE.sub("", line)
            if clean_piece:
                emitted = True
                yield clean_piece
        stderr_text = proc.stderr.read() if proc.stderr is not None else ""
        rc = proc.wait(timeout=5)
        if timed_out.is_set():
            raise subprocess.TimeoutExpired([exe], timeout)
        if rc != 0 and not emitted:
            err = clean_cli_output(stderr_text)[:240]
            raise RuntimeError(f"Codex failed ({rc}): {err or 'empty response'}")
    finally:
        timer.cancel()
        if proc.poll() is None:
            try:
                proc.kill()
            except Exception:
                pass


def stream_jarvis(user_text: str) -> Iterator[str]:
    vitals = jarvis_vitals_summary()
    sys_prompt = KEYBOARD_SYSTEM_PROMPT + (
        f"\nYou are Cornerstone Jarvis with live PC telemetry: {vitals}"
        if vitals
        else "\nYou are Cornerstone Jarvis, the owner's PC assistant."
    )
    local_stream = stream_qwen4_local(sys_prompt, user_text)
    if local_stream is not None:
        return local_stream
    return stream_claude(sys_prompt, user_text, model="claude-haiku-4-5", timeout=60)


def stream_polish(user_text: str) -> Iterator[str]:
    local_stream = stream_qwen4_local(FIX_SYSTEM_PROMPT, user_text, timeout=15)
    if local_stream is not None:
        return local_stream
    return stream_claude(FIX_SYSTEM_PROMPT, user_text, model="claude-haiku-4-5", timeout=35)


def dispatch_agent_stream(agent_id: str, text: str) -> Iterator[str]:
    key = (agent_id or "kaori").strip().lower()
    if key in ("kaori", "hermes", "kimi"):
        return stream_hermes_kaori(text)
    if key == "jarvis":
        return stream_jarvis(text)
    if key == "claude":
        return stream_claude(KEYBOARD_SYSTEM_PROMPT, text, timeout=90)
    if key == "codex":
        return stream_codex(text)
    if key in ("polish", "fast", "fix"):
        return stream_polish(text)
    return stream_hermes_kaori(text)


CLIP_MAX_BYTES = 100_000


def _wayland_env() -> dict[str, str]:
    """Build an env with WAYLAND_DISPLAY even when started at login before Hyprland."""
    env = os.environ.copy()
    if env.get("WAYLAND_DISPLAY"):
        return env
    runtime_dir = env.get("XDG_RUNTIME_DIR") or f"/run/user/{os.getuid()}"
    env["XDG_RUNTIME_DIR"] = runtime_dir
    # Ask systemd user session first (Hyprland imports WAYLAND_DISPLAY here once running).
    try:
        out = subprocess.check_output(
            ["systemctl", "--user", "show-environment"],
            text=True,
            stderr=subprocess.DEVNULL,
            timeout=1.5,
        )
        for line in out.splitlines():
            if line.startswith("WAYLAND_DISPLAY=") and line.split("=", 1)[1].strip():
                env["WAYLAND_DISPLAY"] = line.split("=", 1)[1].strip()
                return env
    except Exception:
        pass
    # Fallback: scan XDG_RUNTIME_DIR for an active Wayland socket (preferring one with a .lock).
    try:
        rdir = Path(runtime_dir)
        sockets = sorted(
            p for p in rdir.glob("wayland-*")
            if not p.name.endswith(".lock") and p.is_socket()
        )
        locked = [p for p in sockets if (rdir / f"{p.name}.lock").exists()]
        chosen = (locked or sockets)[:1]
        if chosen:
            env["WAYLAND_DISPLAY"] = chosen[0].name
    except Exception:
        pass
    return env


def read_clipboard() -> str | None:
    """Text on the PC clipboard, or None. Never returns what a password manager marked secret."""
    env = _wayland_env()
    types = subprocess.run(["wl-paste", "--list-types"], capture_output=True, text=True, timeout=3, env=env)
    offered = types.stdout.split()
    if types.returncode != 0 or "x-kde-passwordManagerHint" in offered:
        return None
    if not any(t.startswith("text/") or t in ("UTF8_STRING", "STRING", "TEXT") for t in offered):
        return None
    out = subprocess.run(["wl-paste", "--no-newline", "--type", "text"], capture_output=True, timeout=3, env=env)
    if out.returncode != 0 or not out.stdout or len(out.stdout) > CLIP_MAX_BYTES:
        return None
    return out.stdout.decode("utf-8", errors="replace")


def write_clipboard(text: str) -> bool:
    # wl-copy keeps a child alive to serve the clipboard, so its output must not be a pipe.
    env = _wayland_env()
    done = subprocess.run(
        ["wl-copy", "--type", "text/plain;charset=utf-8"],
        input=text.encode("utf-8"),
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        timeout=3,
        env=env,
    )
    return done.returncode == 0


class HubState:
    def __init__(self, token: str, port: int, hosts: list[str]):
        self.token = token
        self.port = port
        self.hosts = hosts


def make_handler(state: HubState):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, fmt: str, *args: Any) -> None:
            log.info("%s - " + fmt, self.address_string(), *args)

        def _send_json(self, code: int, payload: dict[str, Any]) -> None:
            raw = json.dumps(payload).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _check_bearer(self) -> bool:
            auth = self.headers.get("Authorization", "").strip()
            if not auth.startswith("Bearer "):
                return False
            supplied = auth[len("Bearer "):].strip()
            return secrets.compare_digest(supplied, state.token)

        def _read_json(self) -> dict[str, Any] | None:
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if length <= 0 or length > 256 * 1024:
                    return None
                raw = self.rfile.read(length).decode("utf-8")
                obj = json.loads(raw)
                return obj if isinstance(obj, dict) else None
            except Exception:
                return None

        def _send_sse_event(self, payload: dict[str, Any]) -> None:
            chunk = f"data: {json.dumps(payload, ensure_ascii=False)}\n\n".encode("utf-8")
            self.wfile.write(chunk)
            self.wfile.flush()

        def do_GET(self) -> None:
            path = self.path.split("?", 1)[0].rstrip("/") or "/"
            if path == "/health":
                self._send_json(200, {
                    "ok": True,
                    "service": SERVICE_NAME,
                    "hosts": state.hosts,
                    "streaming": True,
                })
                return
            if path == "/agents":
                self._send_json(200, {"agents": build_agent_roster()})
                return
            if path == "/pairing":
                if not self._check_bearer():
                    self._send_json(401, {"error": "unauthorized"})
                    return
                ts_ip = detect_tailscale_ip()
                pc_dict_hosts = [f"http://{ts_ip}:8787"] if ts_ip else []
                pc_dict_hosts.append("http://127.0.0.1:8787")
                self._send_json(200, {
                    "hosts": state.hosts,
                    "pc_dictation_hosts": pc_dict_hosts,
                })
                return
            if path == "/clip":
                if not self._check_bearer():
                    self._send_json(401, {"error": "unauthorized"})
                    return
                try:
                    text = read_clipboard()
                except (OSError, subprocess.SubprocessError) as e:
                    log.warning("clipboard read failed: %s", type(e).__name__)
                    self._send_json(502, {"error": "clipboard unavailable"})
                    return
                if not text or not text.strip():
                    self._send_json(404, {"error": "no text on the clipboard"})
                    return
                self._send_json(200, {"answer": text})
                return
            self._send_json(404, {"error": "not found"})

        def do_POST(self) -> None:
            path = self.path.split("?", 1)[0].rstrip("/")
            if not self._check_bearer():
                self._send_json(401, {"error": "unauthorized"})
                return
            body = self._read_json()
            if body is None:
                self._send_json(400, {"error": "invalid json body"})
                return

            if path == "/agentkey":
                text = str(body.get("text") or "").strip()
                agent = str(body.get("agent") or "kaori").strip()
                if not text:
                    self._send_json(400, {"error": "empty text"})
                    return
                try:
                    answer = dispatch_agent(agent, text)
                    self._send_json(200, {"answer": answer, "agent": agent})
                except subprocess.TimeoutExpired:
                    self._send_json(504, {"error": f"{agent} timed out"})
                except Exception as e:
                    log.warning("agentkey(%s) failed: %s", agent, e)
                    self._send_json(502, {"error": str(e)})
                return

            if path == "/agentkey/stream":
                text = str(body.get("text") or "").strip()
                agent = str(body.get("agent") or "kaori").strip()
                if not text:
                    self._send_json(400, {"error": "empty text"})
                    return
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Cache-Control", "no-cache")
                self.send_header("X-Accel-Buffering", "no")
                self.send_header("Connection", "close")
                self.end_headers()
                self.close_connection = True
                chunks: list[str] = []
                try:
                    for delta in dispatch_agent_stream(agent, text):
                        if not delta:
                            continue
                        chunks.append(delta)
                        self._send_sse_event({"delta": delta})
                    final_answer = clean_cli_output("".join(chunks))
                    if not final_answer:
                        self._send_sse_event({"error": f"{agent} returned an empty response"})
                    else:
                        self._send_sse_event({"done": True, "answer": final_answer, "agent": agent})
                except (BrokenPipeError, ConnectionResetError):
                    return
                except subprocess.TimeoutExpired:
                    try:
                        self._send_sse_event({"error": f"{agent} timed out"})
                    except Exception:
                        pass
                except Exception as e:
                    log.warning("agentkey/stream(%s) failed: %s", agent, e)
                    try:
                        self._send_sse_event({"error": str(e)})
                    except Exception:
                        pass
                return

            if path == "/clip":
                text = str(body.get("text") or "")
                if not text or len(text.encode("utf-8")) > CLIP_MAX_BYTES:
                    self._send_json(400, {"error": "empty or too long"})
                    return
                try:
                    ok = write_clipboard(text)
                except (OSError, subprocess.SubprocessError) as e:
                    log.warning("clipboard write failed: %s", type(e).__name__)
                    ok = False
                self._send_json(200 if ok else 502, {"answer": "ok"} if ok else {"error": "clipboard unavailable"})
                return

            if path == "/fix":
                text = str(body.get("text") or "").strip()
                if not text:
                    self._send_json(400, {"error": "empty text"})
                    return
                try:
                    answer = run_polish_fix(text)
                    self._send_json(200, {"answer": answer})
                except subprocess.TimeoutExpired:
                    self._send_json(504, {"error": "polish timed out"})
                except Exception as e:
                    log.warning("fix failed: %s", e)
                    self._send_json(502, {"error": str(e)})
                return

            if path == "/crash":
                self.send_response(204)
                self.end_headers()
                return

            self._send_json(404, {"error": "not found"})

    return Handler


def main() -> None:
    parser = argparse.ArgumentParser(description="Cornerstone Keyboard Hub Bridge")
    parser.add_argument("--port", type=int, default=8899)
    parser.add_argument("--bind", default="")
    args = parser.parse_args()

    cfg = ensure_config()
    port = args.port or int(cfg.get("port", 8899))
    token = str(cfg["token"])

    state = HubState(token=token, port=port, hosts=[])
    handler_cls = make_handler(state)
    servers: dict[str, ThreadingHTTPServer] = {}

    def listen_on(addr: str) -> bool:
        if addr in servers:
            return True
        try:
            srv = ThreadingHTTPServer((addr, port), handler_cls)
        except OSError as e:
            log.warning("Cannot listen on %s:%d yet: %s", addr, port, e)
            return False
        servers[addr] = srv
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        # Tailscale first: it is the address that works without the cable.
        state.hosts = [f"http://{ip}:{port}/agentkey" for ip in sorted(servers, key=lambda ip: ip == "127.0.0.1")]
        log.info("Listening on http://%s:%d", addr, port)
        return True

    if not listen_on(args.bind or "127.0.0.1"):
        raise SystemExit(f"port {port} is taken")

    # At login this starts before Tailscale has an address. Looking only once meant the phone could
    # reach the PC over USB but never over the air, until someone restarted the service by hand.
    delay = 3
    try:
        while True:
            if not args.bind:
                ts_ip = detect_tailscale_ip()
                if ts_ip and listen_on(ts_ip):
                    delay = 60
            time.sleep(delay)
    except KeyboardInterrupt:
        for srv in servers.values():
            srv.shutdown()


if __name__ == "__main__":
    main()
