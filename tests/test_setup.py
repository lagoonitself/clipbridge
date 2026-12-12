"""Exercise setup with a fake tailnet and a temporary user home."""

import http.client
import json
import os
import subprocess
import time
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread
from unittest.mock import patch

import bridge
import devices


def test_setup():
    cli = Path(__file__).resolve().parents[1] / "clipbridge"
    with TemporaryDirectory() as tmp:
        home = Path(tmp)
        env = dict(
            os.environ, HOME=tmp, WAYLAND_DISPLAY="test", PATH=tmp + ":" + os.environ["PATH"]
        )
        for name, body in {
            "systemctl": 'echo "$@" >> "$HOME/systemctl.log"',
            "tailscale": """echo '{"BackendState":"Running","Self":{"TailscaleIPs":["100.64.0.1"],"Online":true},"Peer":{"a":{"OS":"iOS","TailscaleIPs":["100.64.0.2"],"Online":true},"c":{"OS":"Android","TailscaleIPs":["100.64.0.4"],"Online":true},"b":{"OS":"linux","TailscaleIPs":["100.64.0.3"]}}}' """,
        }.items():
            path = home / name
            path.write_text("#!/bin/sh\n" + body + "\n")
            path.chmod(0o700)

        def call(*args, success=True):
            r = subprocess.run([cli, *args], env=env, capture_output=True, input=b"1\n", timeout=10)
            assert (r.returncode == 0) == success, r.stderr
            return r.stdout

        call("install", "--phone", "100.64.0.3", success=False)
        call("install", "--phone", "0.0.0.0", success=False)
        call("install")
        state = home / ".local/state/clipbridge"
        ticket = state / "pairing.json"
        first = ticket.read_bytes()
        assert ticket.stat().st_mode & 0o077 == 0
        unit = home / ".config/systemd/user/clipbridge.socket"
        assert "ListenStream=100.64.0.1:8732" in unit.read_text()
        assert "Ready" in call("status").decode()
        app = home / ".local/share/clipbridge"
        assert (app / "ClipbridgeFast.shortcut").read_bytes().startswith(b"AEA1")
        with patch.object(Path, "home", return_value=home):
            token = bridge.key()
        call("install")
        assert ticket.read_bytes() == first and (state / "key").read_text() == token
        call("pair")
        assert ticket.read_bytes() != first
        nonce = json.loads(ticket.read_bytes())["nonce"]
        bridge.HOST = bridge.PHONE = "127.0.0.1"
        with (
            patch.object(devices, "PAIRING", ticket),
            bridge.Bridge((bridge.HOST, 0), bridge.Handler) as server,
        ):
            server.token = token
            Thread(target=server.serve_forever, daemon=True).start()
            from contextlib import closing

            with closing(http.client.HTTPConnection(*server.server_address, timeout=3)) as c:

                def get(path):
                    c.request("GET", path)
                    r = c.getresponse()
                    return r.status, r.read()

                assert get("/pair/wrong")[0] == 403
                code, body = get("/pair/" + nonce)
                assert code == 200 and ("/sync/" + token).encode() in body and b"/fast" in body
                assert b"clipbridge://" in body
                assert ("/transfer#" + token).encode() in body
                assert token.encode() not in get("/transfer")[1]
                ticket.write_text(json.dumps(dict(nonce=nonce, expires=time.time() - 1)))
                assert get("/pair/" + nonce)[0] == 403
            server.shutdown()
        call("uninstall", "--purge")
        assert not unit.exists() and not (state / "key").exists() and not ticket.exists()
        call("install", "--phone", "100.64.0.4")
        assert json.loads((state / "devices.json").read_text())["phone"] == "100.64.0.4"
        assert (app / "transfer.html").exists()
        call("uninstall", "--purge")
        print("Setup, expiry, upgrade and removal passed")


if __name__ == "__main__":
    test_setup()
