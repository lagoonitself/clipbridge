import http.client
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread
from unittest.mock import patch

import bridge


@patch.object(bridge, "notify")
def test(notify):
    bridge.HOST = bridge.PHONE = "127.0.0.1"
    with TemporaryDirectory() as d, bridge.Bridge((bridge.HOST, 0), bridge.Handler) as server:
        path = Path(d) / "last"
        server.token = "a" * 32
        server.sync = bridge.Sync(server.token, path)
        Thread(target=server.serve_forever, daemon=True).start()

        def call(text, mode="sync", revision=None):
            client = http.client.HTTPConnection(*server.server_address, timeout=3)
            client.request(
                "POST",
                "/sync/" + server.token,
                json.dumps(dict(text=text, mode=mode, revision=revision)),
                {"Content-Type": "application/json"},
            )
            return json.load(client.getresponse())

        with (
            patch.object(bridge, "write_text") as write,
            patch.object(bridge, "read_text", return_value=b"first") as read,
        ):
            assert call("http://test/sync/" + server.token) == dict(status="copy", text="first")
            assert call("first") == dict(status="done")
            write.assert_not_called()
            assert call("नमस्ते\n") == dict(status="done")
            write.assert_called_once_with("नमस्ते\n".encode())
            server.sync = bridge.Sync(server.token, path)
            read.return_value = b"second"
            assert call("नमस्ते\n") == dict(status="copy", text="second")
            read.return_value = b"third"
            choice = call("phone")
            assert choice["status"] == "choose"
            notify.assert_called_once()
            read.return_value = b"fourth"
            assert call("phone", "push", choice["revision"])["status"] == "error"
            assert call("phone", "pull", call("phone")["revision"]) == dict(
                status="copy", text="fourth"
            )
            read.return_value = b"fifth"
            assert call("phone", "push", call("phone")["revision"])["status"] == "done"
            write.assert_called_with(b"phone")
            assert len(path.read_text()) == 64
            assert call("")["text"] == "fifth"
            read.side_effect = OSError("read failed")
            write.reset_mock()
            assert call("phone")["status"] == "error"
            write.assert_not_called()
        server.shutdown()


if __name__ == "__main__":
    test()
