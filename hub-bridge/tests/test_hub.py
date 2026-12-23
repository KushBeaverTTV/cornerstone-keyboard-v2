"""Run: python3 hub-bridge/tests/test_hub.py   (uses stand-in clipboard tools, never the real clipboard)"""
import json, os, stat, sys, tempfile, threading, unittest, urllib.error, urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import keyboard_hub as hub


class ClipTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        d = Path(self.dir.name)
        self.clip, self.types = d / "clip", d / "types"
        self.types.write_text("text/plain\n")
        (d / "wl-copy").write_text(f'#!/bin/sh\ncat > "{self.clip}"\n')
        (d / "wl-paste").write_text(
            f'#!/bin/sh\n[ "$1" = --list-types ] && {{ cat "{self.types}"; exit 0; }}\ncat "{self.clip}"\n')
        for n in ("wl-copy", "wl-paste"):
            (d / n).chmod(0o755)
        self.old_path = os.environ["PATH"]
        os.environ["PATH"] = f"{d}:{self.old_path}"
        self.srv = ThreadingHTTPServer(("127.0.0.1", 0), hub.make_handler(hub.HubState("tok", 0, [])))
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    def tearDown(self):
        self.srv.shutdown(); self.srv.server_close()
        os.environ["PATH"] = self.old_path
        self.dir.cleanup()

    def call(self, body=None, token="tok"):
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.srv.server_address[1]}/clip",
            data=None if body is None else json.dumps(body).encode(),
            headers={"Authorization": f"Bearer {token}"})
        try:
            with urllib.request.urlopen(req, timeout=5) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    def test_round_trip(self):
        text = "https://example.com/?a=1&b=é 🙂\nline two"
        self.assertEqual(self.call({"text": text})[0], 200)
        self.assertEqual(self.call(), (200, {"answer": text}))

    def test_needs_the_token(self):
        self.clip.write_text("private")
        self.assertEqual(self.call(token="nope")[0], 401)
        self.assertEqual(self.call({"text": "x"}, token="nope")[0], 401)
        self.assertEqual(self.clip.read_text(), "private")

    def test_password_manager_text_is_refused(self):
        self.clip.write_text("hunter2")
        self.types.write_text("text/plain\nx-kde-passwordManagerHint\n")
        self.assertEqual(self.call()[0], 404)

    def test_pictures_empty_and_huge_are_refused(self):
        self.clip.write_text("x")
        self.types.write_text("image/png\n")
        self.assertEqual(self.call()[0], 404)
        self.types.write_text("text/plain\n")
        self.clip.write_text("  \n")
        self.assertEqual(self.call()[0], 404)
        self.assertEqual(self.call({"text": ""})[0], 400)
        self.assertEqual(self.call({"text": "x" * 100_001})[0], 400)

    def test_wayland_env_recovers_socket_when_unset(self):
        import socket as sock
        old_wd = os.environ.pop("WAYLAND_DISPLAY", None)
        old_xdg = os.environ.get("XDG_RUNTIME_DIR")
        d = Path(self.dir.name)
        sock_path = d / "wayland-9"
        s = sock.socket(sock.AF_UNIX, sock.SOCK_STREAM)
        try:
            s.bind(str(sock_path))
            (d / "wayland-9.lock").write_text("")
            os.environ["XDG_RUNTIME_DIR"] = str(d)
            # Shadow systemctl so the test exercises the runtime-dir socket fallback deterministically.
            fake_sc = d / "systemctl"
            fake_sc.write_text("#!/bin/sh\nexit 1\n")
            fake_sc.chmod(0o755)
            env = hub._wayland_env()
            self.assertEqual(env.get("WAYLAND_DISPLAY"), "wayland-9")
        finally:
            s.close()
            if old_wd is not None:
                os.environ["WAYLAND_DISPLAY"] = old_wd
            else:
                os.environ.pop("WAYLAND_DISPLAY", None)
            if old_xdg is not None:
                os.environ["XDG_RUNTIME_DIR"] = old_xdg
            else:
                os.environ.pop("XDG_RUNTIME_DIR", None)


if __name__ == "__main__":
    unittest.main()
