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


if __name__ == "__main__":
    unittest.main()
