"""On-demand clipboard exchange between a Wayland session and one Tailscale phone."""

import json
import os
import secrets
import socket
import subprocess
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import unquote_to_bytes

import devices
import images
from sync_clip import Sync

lock = threading.Lock()

HOST = PHONE = None
PORT = 8732
LIMIT = 1024 * 1024
IMAGE_MIMES = (
    "image/png",
    "image/jpeg",
    "image/webp",
    "image/bmp",
    "image/gif",
    "image/tiff",
)


def key():
    folder = Path.home() / ".local/state/clipbridge"
    folder.mkdir(mode=0o700, parents=True, exist_ok=True)
    path = folder / "key"
    if not path.exists():
        with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as f:
            f.write(secrets.token_urlsafe(24))
    token = path.read_text().strip()
    if len(token) != 32:
        raise ValueError("Invalid pairing key")
    return token


def read_desktop():
    listing = subprocess.run(["wl-paste", "--list-types"], capture_output=True, timeout=3)
    if listing.returncode:
        if b"Nothing is copied" in listing.stderr:
            return "text", b""
        raise OSError("Could not query clipboard")
    types = listing.stdout.decode(errors="replace").splitlines()
    mime = next((m for m in IMAGE_MIMES if m in types), "text")
    if mime == "text":
        limit = LIMIT
    elif mime == "image/png":
        limit = images.WAYLAND_PNG_LIMIT
    else:
        limit = images.IMAGE_LIMIT
    with subprocess.Popen(
        ["wl-paste", "-n", "-t", mime],
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
    ) as proc:
        timer = threading.Timer(12, proc.kill)
        timer.start()
        try:
            data = proc.stdout.read(limit + 1)
            if len(data) > limit:
                proc.kill()
                raise OverflowError
            if proc.wait():
                raise OSError("Clipboard read failed")
            if mime != "text":
                return "image", data
            data.decode()
            return "text", data
        finally:
            timer.cancel()


def read_text():
    kind, data = read_desktop()
    if kind == "image":
        return images.to_wayland_png(data)
    return data


def write_text(data):
    is_image = data.startswith(images.PNG)
    if not data or (not is_image and b"\0" in data):
        raise ValueError
    if not is_image:
        data.decode()
    mime = "image/png" if is_image else "text/plain;charset=utf-8"
    subprocess.run(
        ["wl-copy", "--type", mime],
        input=data,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        check=True,
        timeout=15,
    )


def notify(message):
    # Notifications must not block the HTTP response or include clipboard data.
    def send():
        try:
            subprocess.run(
                ["/usr/bin/notify-send", "-a", "Clipbridge", "-t", "6500", "Clipbridge", message],
                timeout=3,
                check=False,
            )
        except (OSError, subprocess.SubprocessError):
            pass

    threading.Thread(target=send, daemon=True).start()


def read_upload(stream, size):
    timer = threading.Timer(4, notify, args=("Receiving from iPhone… Keep the shortcut running.",))
    timer.start()
    try:
        data = stream.read(size)
        if len(data) != size:
            raise ConnectionError("Incomplete upload")
        return data
    finally:
        timer.cancel()


def read_chunked(stream, max_size):
    timer = threading.Timer(4, notify, args=("Receiving from iPhone… Keep the shortcut running.",))
    timer.start()
    buf = bytearray()
    try:
        while True:
            line = stream.readline(128)
            if not line.endswith(b"\r\n"):
                raise ConnectionError("Incomplete chunked upload")
            chunk_size = int(line.split(b";", 1)[0].strip(), 16)
            if chunk_size < 0:
                raise ValueError("Invalid chunk")
            if chunk_size == 0:
                while True:
                    trailer = stream.readline(1024)
                    if trailer in (b"\r\n", b"\n", b""):
                        break
                return bytes(buf)
            if len(buf) + chunk_size > max_size:
                raise OverflowError("Chunked upload too large")
            chunk = stream.read(chunk_size)
            if len(chunk) != chunk_size:
                raise ConnectionError("Incomplete chunked upload")
            buf.extend(chunk)
            crlf = stream.read(2)
            if crlf != b"\r\n":
                raise ConnectionError("Malformed chunk")
    finally:
        timer.cancel()


class Bridge(ThreadingHTTPServer):
    daemon_threads = True

    def verify_request(self, request, address):
        request.settimeout(30)
        try:
            request.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass
        return address[0] == PHONE

    def handle_error(self, request, client_address):
        print("Transfer interrupted.", flush=True)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def reply(self, code, data=b"", kind="text/plain", filename=None, inline=False):
        self.send_response(code)
        if kind == "application/octet-stream":
            name = filename or "Clipbridge Fast.shortcut"
            self.send_header("Content-Disposition", f'attachment; filename="{name}"')
            self.send_header("Content-Type", kind)
        elif kind.startswith("image/"):
            if filename:
                disp = "inline" if inline else "attachment"
                self.send_header("Content-Disposition", f'{disp}; filename="{filename}"')
            self.send_header("Content-Type", kind)
        else:
            self.send_header("Content-Type", kind + "; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header(
            "Content-Security-Policy",
            "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'",
        )
        if self.close_connection:
            self.send_header("Connection", "close")
        self.end_headers()
        if data:
            self.wfile.write(data)

    def _check_host(self):
        host = f"{HOST}:{self.server.server_port}"
        if (
            self.headers.get("Host") != host
            or self.headers.get("Origin", "http://" + host) != "http://" + host
        ):
            print("Rejected origin or host", flush=True)
            self.close_connection = True
            self.reply(403)
            return False
        return True

    def _authed_sync_path(self):
        # Shortcuts may percent-encode whitespace copied with a wrapped URL.
        path = b"".join(unquote_to_bytes(self.path).split())
        return secrets.compare_digest(path, ("/sync/" + self.server.token).encode())

    def _handle_v2(self, op):
        t0 = time.perf_counter()
        stage = "request headers"
        try:
            if op == "pull":
                if self.command != "GET":
                    raise ValueError("pull requires GET")
                pull_id = (self.headers.get("X-Id") or "").strip()
                stage = "pull lookup"
                with lock:
                    wire_bytes, wire_mime = self.server.sync.pull_v2(pull_id)
                ext = "jpg" if wire_mime == "image/jpeg" else "png"
                ms = (time.perf_counter() - t0) * 1000
                print(
                    f"Sync v2 pull {wire_mime} {len(wire_bytes) / 1024:.0f}KB {ms:.0f}ms",
                    flush=True,
                )
                return self.reply(
                    200, wire_bytes, wire_mime, filename=f"clipboard.{ext}", inline=True
                )

            if self.command != "POST":
                raise ValueError("v2 op requires POST")
            size = int(self.headers.get("Content-Length", "0"))

            if op == "push":
                encoding = (self.headers.get("Transfer-Encoding") or "").lower()
                if encoding and (encoding != "chunked" or "Content-Length" in self.headers):
                    raise ValueError("Ambiguous body")
                chunked = encoding == "chunked"
                if not chunked and not 0 < size <= images.IMAGE_LIMIT:
                    self.close_connection = True
                    raise ValueError("Invalid image size")
                phone_hash = (self.headers.get("X-Hash") or "").strip()
                revision = (self.headers.get("X-Revision") or "").strip()
                stage = "request body"
                raw = (
                    read_chunked(self.rfile, images.IMAGE_LIMIT)
                    if chunked
                    else read_upload(self.rfile, size)
                )
                if not raw:
                    raise ValueError("Empty image body")
                stage = "clipboard push"
                with lock:
                    result = self.server.sync.push_v2(
                        raw, phone_hash, revision, read_desktop, write_text
                    )
                ms = (time.perf_counter() - t0) * 1000
                print(
                    f"Sync v2 push {len(raw) / 1024:.0f}KB -> {result['action']} {ms:.0f}ms",
                    flush=True,
                )
                return self.reply(200, json.dumps(result).encode(), "application/json")

            if op in ("check", "ack"):
                if (
                    not 0 < size <= LIMIT + 4096
                    or self.headers.get_content_type() != "application/json"
                ):
                    self.close_connection = True
                    raise ValueError("Invalid JSON request")
                stage = "request body"
                obj = json.loads(read_upload(self.rfile, size))
                if not isinstance(obj, dict):
                    raise ValueError("Expected JSON object")
                stage = f"v2 {op}"
                with lock:
                    if op == "check":
                        result = self.server.sync.check_v2(obj, read_desktop, write_text)
                    else:
                        result = self.server.sync.ack_v2(obj.get("hash"))
                if result.get("action") == "choose":
                    notify(
                        "Both clipboards changed. Tap the Dynamic Island and choose which device to copy from."
                    )
                ms = (time.perf_counter() - t0) * 1000
                print(f"Sync v2 {op} -> {result['action']} {ms:.0f}ms", flush=True)
                return self.reply(200, json.dumps(result).encode(), "application/json")

            raise ValueError("Unknown X-Op")
        except (
            ValueError,
            OverflowError,
            OSError,
            subprocess.SubprocessError,
            RecursionError,
        ) as exc:
            import traceback

            frame = traceback.extract_tb(exc.__traceback__)[-1]
            self.close_connection = True
            print("Failure v2", stage, type(exc).__name__, frame.name, frame.lineno, flush=True)
            if stage == "request body" and isinstance(exc, OSError):
                self.close_connection = True
                notify("Upload interrupted. Copy again and hold the Action Button once.")
            if op == "pull":
                return self.reply(404)
            return self.reply(200, json.dumps({"action": "error"}).encode(), "application/json")

    def do_GET(self):
        if not self._check_host():
            return
        if self.command == "GET" and self.path == "/fast":
            fast_path = Path(__file__).with_name("ClipbridgeFast.shortcut")
            if fast_path.exists():
                return self.reply(
                    200,
                    fast_path.read_bytes(),
                    "application/octet-stream",
                    filename="Clipbridge Fast.shortcut",
                )
        if self.command == "GET" and self.path.startswith("/pair/"):
            try:
                ticket = json.loads(devices.PAIRING.read_text())
                if time.time() < ticket["expires"] and secrets.compare_digest(
                    self.path.encode(), ("/pair/" + ticket["nonce"]).encode()
                ):
                    base = f"http://{HOST}:{PORT}"
                    html = Path(__file__).with_name("setup.html").read_text()
                    html = html.replace("ADDRESS", base + "/sync/" + self.server.token).replace(
                        "FAST_URL", base + "/fast"
                    )
                    return self.reply(200, html.encode(), "text/html")
            except (OSError, ValueError, KeyError, TypeError):
                pass
            return self.reply(403)
        op = (self.headers.get("X-Op") or "").strip().lower()
        if self._authed_sync_path():
            if op:
                return self._handle_v2(op)
            if self.command == "POST":
                t0 = time.perf_counter()
                try:
                    stage = "request headers"
                    size = int(self.headers.get("Content-Length", "0"))
                    if (
                        not 0 < size <= images.IMAGE_LIMIT * 2 + 1024
                        or self.headers.get_content_type() != "application/json"
                    ):
                        self.close_connection = True
                        raise ValueError
                    stage = "request body"
                    obj = json.loads(read_upload(self.rfile, size))
                    if (
                        not isinstance(obj, dict)
                        or not isinstance(obj.get("text"), str)
                        or (obj.get("format") != "png" and len(obj["text"].encode()) > LIMIT)
                    ):
                        raise ValueError
                    stage = "clipboard exchange"
                    with lock:
                        result = self.server.sync.exchange(obj, read_text, write_text)
                except (
                    ValueError,
                    OverflowError,
                    OSError,
                    subprocess.SubprocessError,
                    RecursionError,
                ) as exc:
                    import traceback

                    frame = traceback.extract_tb(exc.__traceback__)[-1]
                    print(
                        "Failure", stage, type(exc).__name__, frame.name, frame.lineno, flush=True
                    )
                    if stage == "request body" and isinstance(exc, OSError):
                        self.close_connection = True
                        notify("Upload interrupted. Copy again and hold the Action Button once.")
                    result = {"status": "error"}
                if result["status"] == "choose":
                    notify(
                        "Both clipboards changed. Tap the Dynamic Island and choose which device to copy from."
                    )
                ms = (time.perf_counter() - t0) * 1000
                print(f"Sync {result['status']} {ms:.0f}ms", flush=True)
                return self.reply(200, json.dumps(result).encode(), "application/json")
        if self.command == "POST":
            reason = (
                "key mismatch"
                if self.path.startswith("/sync/")
                else "download URL"
                if self.path in ("/plus", "/fast")
                else "wrong endpoint"
            )
            print("Pairing failed:", reason, flush=True)
        self.close_connection = True
        return self.reply(403)

    do_POST = do_GET


def run():
    global HOST, PHONE
    if HOST is None:
        HOST, PHONE = devices.load()
    if os.getenv("LISTEN_PID") != str(os.getpid()) or os.getenv("LISTEN_FDS") != "1":
        raise RuntimeError("Start clipbridge.socket in the user session")
    with Bridge((HOST, PORT), Handler, bind_and_activate=False) as server:
        server.socket.close()
        server.socket = socket.socket(fileno=3)
        server.server_address = server.socket.getsockname()
        if server.server_address != (HOST, PORT):
            raise RuntimeError("Unexpected listening address")
        server.server_port = PORT
        server.token = key()
        server.sync = Sync(server.token)
        server.serve_forever()


if __name__ == "__main__":
    run()
