import http.client
import json
import os
import socket
import subprocess
import sys
import tempfile
from pathlib import Path


def test_activation():
    with tempfile.TemporaryDirectory() as d, socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen()
        port = listener.getsockname()[1]
        script = """import bridge,os,sys
os.dup2(int(sys.argv[2]),3)
os.environ.update(LISTEN_PID=str(os.getpid()),LISTEN_FDS='1')
bridge.HOST=bridge.PHONE='127.0.0.1'
bridge.PORT=int(sys.argv[1])
bridge.read_text=lambda:b'desktop sample'
bridge.run()"""
        state = Path(d) / ".local/state/clipbridge"
        state.mkdir(parents=True)
        token = "x" * 32
        (state / "key").write_text(token)
        p = subprocess.Popen(
            [sys.executable, "-c", script, str(port), str(listener.fileno())],
            pass_fds=(listener.fileno(),),
            env=dict(os.environ, HOME=d),
        )
        try:
            c = http.client.HTTPConnection("127.0.0.1", port, timeout=4)
            c.request(
                "POST",
                "/sync/" + token,
                json.dumps(dict(text="", mode="sync")),
                {"Content-Type": "application/json"},
            )
            assert json.load(c.getresponse()) == {"status": "copy", "text": "desktop sample"}
            print("Inherited listener and sync response passed")
        finally:
            p.terminate()
            p.wait()


if __name__ == "__main__":
    test_activation()
