import http.client
from threading import Thread
from unittest.mock import patch

import bridge


def test():
    bridge.HOST = bridge.PHONE = "127.0.0.1"
    with bridge.Bridge((bridge.HOST, 0), bridge.Handler) as server:
        server.token = "dummy"
        Thread(target=server.serve_forever, daemon=True).start()

        def call(method="GET", path="/text", body=None, **headers):
            client = http.client.HTTPConnection(*server.server_address, timeout=3)
            client.request(method, path, body, headers)
            response = client.getresponse()
            return response.status, response.read()

        auth = {"X-Key": "dummy"}
        sample = "Hello 🪷\nनमस्ते\n".encode()
        with (
            patch.object(bridge, "write_text") as write,
            patch.object(bridge, "read_text", return_value=sample),
        ):
            assert call(path="/")[0] == 403
            assert call(**auth)[0] == 403
            assert call("POST", path="/sync/invalid", body=sample)[0] == 403
            assert call("POST", path="/sync/dummy", Origin="https://example.org")[0] == 403
            assert call(
                "POST",
                path="/sync/dummy",
                **{
                    "Content-Length": str(bridge.images.IMAGE_LIMIT * 3),
                    "Content-Type": "application/json",
                },
            ) == (200, b'{"status": "error"}')
            assert (
                call(
                    "POST",
                    path="/sync/dum%0Amy%20",
                    body=b"{}",
                    **{"Content-Type": "application/json"},
                )[0]
                == 200
            )
            write.assert_not_called()
            assert not server.verify_request(__import__("unittest").mock.Mock(), ("127.0.0.2", 123))
        server.shutdown()


if __name__ == "__main__":
    test()
