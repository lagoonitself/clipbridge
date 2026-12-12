"""Exercise both phone protocols against Qt on an isolated test desktop."""

import hashlib
import http.client
import io
import json
import sys
import tempfile
import threading
from pathlib import Path
from unittest.mock import patch

from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import host
from host import bridge, devices


def exercise(server):
    def request(op, data=None, mime="text/plain", token=server.token, **headers):
        conn = http.client.HTTPConnection(*server.server_address, timeout=8)
        try:
            conn.request(
                "GET" if data is None else "POST",
                "/sync/" + token,
                data,
                {"X-Op": op, "Content-Type": mime, **headers},
            )
            response = conn.getresponse()
            return response.status, response.read()
        finally:
            conn.close()

    def check(**obj):
        code, body = request("check", json.dumps(obj), "application/json")
        assert code == 200
        return json.loads(body)

    sample = "Hello 🌱\nनमस्ते".encode()
    assert request("send", sample, token="wrong")[0] == 403
    assert request("send", sample)[0] == 204
    assert request("send", b"bad\x00text")[0] == 400
    assert request("send", server.token.encode())[0] == 400
    assert request("send", b"bad", "image/png")[0] == 422
    assert request("send", b"bad", "application/pdf")[0] == 415
    assert request("receive") == (200, sample)
    assert check(text="") == {"action": "copy", "text": sample.decode()}
    assert check(text="from iPhone") == {"action": "done"}
    assert request("receive") == (200, b"from iPhone")
    photo = io.BytesIO()
    Image.new("RGB", (12, 8), "red").save(photo, "JPEG")
    assert request("send", photo.getvalue(), "image/jpeg")[0] == 204
    code, data = request("receive")
    assert code == 200 and Image.open(io.BytesIO(data)).size == (12, 8)
    staged = check(text="")
    assert staged["action"] == "download"
    assert request("pull", **{"X-Id": staged["id"]}) == (200, data)
    photo = io.BytesIO()
    Image.new("RGBA", (17, 9), (1, 2, 3, 128)).save(photo, "PNG")
    digest = hashlib.sha256(photo.getvalue()).hexdigest()
    upload = check(kind="image", hash=digest)
    assert upload["action"] == "upload"
    code, body = request(
        "push",
        photo.getvalue(),
        "image/png",
        **{"X-Hash": digest, "X-Revision": upload["revision"]},
    )
    assert code == 200 and json.loads(body)["action"] == "done"
    assert check(kind="image", hash=digest)["action"] == "done"
    assert Image.open(io.BytesIO(request("receive")[1])).size == (17, 9)


def main():
    app = host.QApplication([])
    bridge.clipboard = host.Clipboard()
    bridge.HOST = bridge.PHONE = "127.0.0.1"
    with (
        tempfile.TemporaryDirectory() as tmp,
        bridge.Bridge((bridge.HOST, 0), bridge.Handler) as server,
    ):
        server.token = "a" * 32
        server.sync = bridge.Sync(server.token, Path(tmp) / "last")
        with patch.object(devices, "PAIRING", Path(tmp) / "pairing.json"):
            dialog = host.window("100.64.0.1", "100.64.0.2", True)
            assert devices.PAIRING.exists()
            dialog.findChild(host.QPushButton).click()
            assert not devices.PAIRING.exists()
        threading.Thread(target=server.serve_forever, daemon=True).start()
        from concurrent.futures import ThreadPoolExecutor

        with ThreadPoolExecutor(1) as pool:
            task = pool.submit(exercise, server)
            timer = host.QTimer()
            timer.timeout.connect(lambda: app.quit() if task.done() else None)
            timer.start(20)
            app.exec()
            server.shutdown()
            task.result()
    print("Qt clipboard and phone protocols passed")


if __name__ == "__main__":
    main()
