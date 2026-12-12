"""Two independent clipboards, one real loopback listener, no personal data."""

import io
import time
from pathlib import Path
from threading import Thread
from unittest.mock import patch

from PIL import Image

import bridge
import mirror


class Memory:
    def __init__(self, data):
        self.data = data
        self.writes = 0

    def read(self):
        return ("image" if self.data.startswith(bridge.images.PNG) else "text", self.data)

    def write(self, data):
        self.writes += 1
        self.data = data
        return data


def test_mirror():
    host = bridge.HOST = "127.0.0.1"
    bridge.PHONE = "100.64.0.9"
    primary = bridge.clipboard = Memory(b"primary")
    peer = Memory(b"secondary")
    with bridge.Bridge((host, 0), bridge.Handler) as server:
        server.token = "p" * 32
        server.sync = bridge.Sync(server.token, Path("/nonexistent/test/last"))
        server.desktops = {host: "d" * 32}
        server.invites = {host: time.monotonic() + 120}
        Thread(target=server.serve_forever, daemon=True).start()
        with patch.object(mirror, "PORT", server.server_port):
            key = mirror.request(host, "/join", "join")
            assert key == server.desktops[host]
            for path, op in [
                ("/join", "join"),
                ("/sync/" + server.token, "watch"),
                ("/pair/test", "watch"),
            ]:
                try:
                    mirror.request(host, path, op)
                except OSError:
                    continue
                raise AssertionError("Unexpected access")
            client = mirror.Mirror(host, key, peer)
            client.step()
            assert peer.data == b"secondary" and primary.data == b"primary"
            primary.data = "नमस्ते".encode()
            client.step()
            assert peer.data == primary.data
            peer.data = b"other direction"
            client.step()
            assert primary.data == peer.data
            client.step()
            assert primary.writes == peer.writes == 1
            primary.data, peer.data = b"a", b"b"
            assert "Both changed" in client.step()
            assert primary.data == b"a" and peer.data == b"b"
            picture = io.BytesIO()
            Image.new("RGBA", (3, 2), (1, 2, 3, 128)).save(picture, "PNG")
            peer.data = picture.getvalue()
            client.step()
            assert primary.data == picture.getvalue()
            primary.data = b"new text"
            client.step()
            primary.data = picture.getvalue()
            client.step()
            assert peer.data == picture.getvalue()
        server.shutdown()
    print("Desktop mirroring, conflict handling and isolation passed")


if __name__ == "__main__":
    test_mirror()
