"""On-demand clipboard exchange between a desktop and one Tailscale phone."""

import json
import os
import secrets
import socket
import subprocess
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import quote, unquote_to_bytes

import devices
import files
import images
import wayland_clip
from sync_clip import Sync

lock = threading.Lock()
clipboard = None  # Windows and macOS supply a GUI-thread adapter.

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


def _wl_list_types():
    listing = subprocess.run(["wl-paste", "--list-types"], capture_output=True, timeout=3)
    if listing.returncode:
        if b"Nothing is copied" in listing.stderr:
            return None
        raise OSError("Could not query clipboard")
    return listing.stdout.decode(errors="replace").splitlines()


def _wl_paste_mime(mime, limit):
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
            return data
        finally:
            timer.cancel()


def read_desktop():
    if clipboard is not None:
        return clipboard.read()
    types = _wl_list_types()
    if types is None:
        return "text", b""
    mime = next((m for m in IMAGE_MIMES if m in types), "text")
    if mime == "text":
        limit = LIMIT
    elif mime == "image/png":
        limit = images.WAYLAND_PNG_LIMIT
    else:
        limit = images.IMAGE_LIMIT
    data = _wl_paste_mime(mime, limit)
    if mime != "text":
        return "image", data
    data.decode()
    return "text", data


def read_desktop_item():
    if clipboard is not None:
        kind, data = clipboard.read()
        return kind, data, None
    types = _wl_list_types()
    if types is None:
        return "text", b"", None
    img_mime = next((m for m in IMAGE_MIMES if m in types), None)
    if img_mime is not None:
        limit = images.WAYLAND_PNG_LIMIT if img_mime == "image/png" else images.IMAGE_LIMIT
        return "image", _wl_paste_mime(img_mime, limit), None
    for uri_mime, gnome_fmt in (
        ("text/uri-list", False),
        ("x-special/gnome-copied-files", True),
    ):
        if uri_mime in types:
            try:
                uri_raw = _wl_paste_mime(uri_mime, 64 * 1024)
            except (OSError, OverflowError):
                continue
            path = wayland_clip.parse_uri_list(uri_raw, gnome_format=gnome_fmt)
            if path is not None:
                size = path.stat().st_size
                if size > files.FILE_LIMIT:
                    raise OverflowError("File too large")
                if size > 0:
                    data = path.read_bytes()
                    mime = files.detect_mime(data, path.name)
                    return "file", data, {"name": path.name, "mime": mime}
    if "application/pdf" in types:
        data = _wl_paste_mime("application/pdf", files.FILE_LIMIT)
        if data:
            return "file", data, {"name": "clipboard.pdf", "mime": "application/pdf"}
    data = _wl_paste_mime("text", LIMIT)
    data.decode()
    return "text", data, None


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
    if clipboard is not None:
        return clipboard.write(data)
    mime = "image/png" if is_image else "text/plain;charset=utf-8"
    subprocess.run(
        ["wl-copy", "--type", mime],
        input=data,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        check=True,
        timeout=15,
    )
    wayland_clip.clear_owner()


def write_file(data, name="", ext=""):
    if not data or len(data) > files.FILE_LIMIT:
        raise ValueError("Invalid file size")
    path, _, mime = files.save_received_file(data, name=name, ext=ext)
    if clipboard is not None:
        clipboard.write(str(path).encode("utf-8"))
        return path
    try:
        wayland_clip.set_offers(wayland_clip.file_offers(path, mime))
    except OSError:
        uri = (path.resolve().as_uri() + "\r\n").encode("utf-8")
        subprocess.run(
            ["wl-copy", "--type", "text/uri-list"],
            input=uri,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=True,
            timeout=15,
        )
    return path


def notify(message):
    if clipboard is not None:
        return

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
    timer = threading.Timer(4, notify, args=("Receiving from phone…",))
    timer.start()
    try:
        data = stream.read(size)
        if len(data) != size:
            raise ConnectionError("Incomplete upload")
        return data
    finally:
        timer.cancel()


def read_chunked(stream, max_size):
    timer = threading.Timer(4, notify, args=("Receiving from phone…",))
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

    def __init__(self, *args, **kwargs):
        self.stop_event = threading.Event()
        super().__init__(*args, **kwargs)

    def shutdown(self):
        self.stop_event.set()
        super().shutdown()

    def verify_request(self, request, address):
        request.settimeout(30)
        try:
            request.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass
        return address[0] == PHONE or address[0] in getattr(self, "desktops", {})

    def handle_error(self, request, client_address):
        print("Transfer interrupted.", flush=True)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def _content_disposition(self, filename, inline=False):
        disp = "inline" if inline else "attachment"
        safe = files.sanitize_filename(filename)
        ascii_name = safe.encode("ascii", "ignore").decode("ascii").strip() or "clipboard.bin"
        header = f'{disp}; filename="{ascii_name}"'
        if ascii_name != safe:
            header += f"; filename*=UTF-8''{quote(safe)}"
        return header

    def reply(self, code, data=b"", kind="text/plain", filename=None, inline=False, revision=None):
        self.send_response(code)
        if kind == "application/octet-stream":
            name = filename or "Clipbridge Fast.shortcut"
            self.send_header("Content-Disposition", self._content_disposition(name, inline=inline))
            self.send_header("Content-Type", kind)
        elif kind.startswith("text/") or kind == "application/json":
            if filename:
                self.send_header(
                    "Content-Disposition", self._content_disposition(filename, inline=inline)
                )
            self.send_header("Content-Type", kind + "; charset=utf-8")
        else:
            if filename:
                self.send_header(
                    "Content-Disposition", self._content_disposition(filename, inline=inline)
                )
            self.send_header("Content-Type", kind)
        if revision:
            self.send_header("X-Revision", revision)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header(
            "Content-Security-Policy",
            "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src blob:; frame-ancestors 'none'; base-uri 'none'",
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
        token = (
            self.server.token
            if self.client_address[0] == PHONE
            else self.server.desktops.get(self.client_address[0])
        )
        return bool(token) and secrets.compare_digest(path, ("/sync/" + token).encode())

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
                    wire_bytes, wire_mime, filename = self.server.sync.pull_v2(pull_id)
                ms = (time.perf_counter() - t0) * 1000
                print(
                    f"Sync v2 pull {wire_mime} {len(wire_bytes) / 1024:.0f}KB {ms:.0f}ms",
                    flush=True,
                )
                return self.reply(
                    200,
                    wire_bytes,
                    wire_mime,
                    filename=filename,
                    inline=wire_mime.startswith("image/"),
                )

            if self.command != "POST":
                raise ValueError("v2 op requires POST")
            size = int(self.headers.get("Content-Length", "0"))

            if op == "push":
                push_kind = (self.headers.get("X-Kind") or "image").strip().lower()
                if push_kind not in ("image", "file"):
                    raise ValueError("Invalid push kind")
                max_size = files.FILE_LIMIT if push_kind == "file" else images.IMAGE_LIMIT
                encoding = (self.headers.get("Transfer-Encoding") or "").lower()
                if encoding and (encoding != "chunked" or "Content-Length" in self.headers):
                    raise ValueError("Ambiguous body")
                chunked = encoding == "chunked"
                if not chunked and not 0 < size <= max_size:
                    self.close_connection = True
                    raise ValueError("Invalid upload size")
                phone_hash = (self.headers.get("X-Hash") or "").strip()
                revision = (self.headers.get("X-Revision") or "").strip()
                raw_fname = (self.headers.get("X-Filename") or "").strip()
                filename = (
                    unquote_to_bytes(raw_fname).decode("utf-8", errors="replace")
                    if raw_fname
                    else ""
                )
                raw_ext = (self.headers.get("X-Ext") or "").strip()
                ext = (
                    unquote_to_bytes(raw_ext).decode("utf-8", errors="replace") if raw_ext else ""
                )
                stage = "request body"
                raw = (
                    read_chunked(self.rfile, max_size)
                    if chunked
                    else read_upload(self.rfile, size)
                )
                if not raw:
                    raise ValueError("Empty upload body")
                stage = "clipboard push"
                with lock:
                    result = self.server.sync.push_v2(
                        raw,
                        phone_hash,
                        revision,
                        read_desktop_item,
                        write_text,
                        kind=push_kind,
                        filename=filename,
                        ext=ext,
                        write_file=write_file,
                    )
                ms = (time.perf_counter() - t0) * 1000
                print(
                    f"Sync v2 push {push_kind} {len(raw) / 1024:.0f}KB -> {result['action']} {ms:.0f}ms",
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
                        result = self.server.sync.check_v2(obj, read_desktop_item, write_text)
                    else:
                        result = self.server.sync.ack_v2(
                            obj.get("hash"), kind=obj.get("kind", "image")
                        )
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

    def _note_activity(self, event):
        callback = getattr(self.server, "on_activity", None)
        if callback is not None:
            try:
                callback(event, self.client_address[0])
            except Exception:
                pass

    def _transfer(self, op):
        # Start a watch with a baseline. Only transfer subsequent changes.
        self.close_connection = True
        try:
            expected = self.headers.get("X-Revision")
            if op in ("receive", "watch") and self.command == "GET":
                wait_s = 0.0
                if op == "watch" and expected and self.headers.get("X-Wait"):
                    try:
                        wait_s = min(max(float(self.headers.get("X-Wait")), 0.0), 20.0)
                    except ValueError:
                        wait_s = 0.0
                deadline = time.monotonic() + wait_s
                stop = getattr(self.server, "stop_event", None)
                self._note_activity("connected")
                while True:
                    with lock:
                        kind, data = read_desktop()
                        revision = self.server.sync.digest(data) if op == "watch" else None
                        # Avoid echoing a phone send back over a newer, unsent phone copy.
                        if op == "watch" and self.client_address[0] == PHONE:
                            sent = getattr(self.server, "phone_send", None)
                            if sent == revision:
                                if not wait_s or time.monotonic() >= deadline:
                                    return self.reply(204, revision=revision)
                                expected = revision
                                changed = False
                            else:
                                if sent is not None:
                                    self.server.phone_send = None
                                changed = bool(data) and bool(expected) and expected != revision
                        else:
                            changed = bool(data) and (
                                op != "watch" or (bool(expected) and expected != revision)
                            )
                    if changed:
                        if kind == "image":
                            data, mime = images.for_phone(data)
                        else:
                            mime = "text/plain"
                        self._note_activity("sent")
                        return self.reply(200, data, mime, revision=revision)
                    remaining = deadline - time.monotonic()
                    if not wait_s or remaining <= 0 or (stop is not None and stop.is_set()):
                        return self.reply(204, revision=revision)
                    if stop is not None:
                        if stop.wait(min(0.25, remaining)):
                            return self.reply(204, revision=revision)
                    else:
                        time.sleep(min(0.25, remaining))
            if op != "send" or self.command != "POST" or "Transfer-Encoding" in self.headers:
                return self.reply(400)
            mime = self.headers.get_content_type()
            size = int(self.headers.get("Content-Length", "0"))
            if mime != "text/plain" and mime not in IMAGE_MIMES:
                return self.reply(415)
            if not 0 < size <= (LIMIT if mime == "text/plain" else images.IMAGE_LIMIT):
                return self.reply(413)
            data = read_upload(self.rfile, size)
            if mime == "text/plain":
                data.decode()
                if self.server.token.encode() in data or b"\0" in data:
                    return self.reply(400)
            else:
                data = images.to_wayland_png(data)
            with lock:
                if expected and self.server.sync.digest(read_desktop()[1]) != expected:
                    return self.reply(409)
                stored = write_text(data)
                revision = self.server.sync.digest(stored or data)
                if self.client_address[0] == PHONE:
                    self.server.phone_send = revision
            self._note_activity("received")
            return self.reply(204, revision=revision)
        except (ValueError, OverflowError, OSError, subprocess.SubprocessError):
            return self.reply(422)

    def do_GET(self):
        if not self._check_host():
            return
        if self.client_address[0] != PHONE:
            # Separate desktop credentials never grant access to phone setup or sync state.
            if (
                self.command == "GET"
                and self.path == "/join"
                and self.headers.get("X-Op") == "join"
            ):
                with lock:
                    expiry = self.server.invites.pop(self.client_address[0], 0)
                    if expiry > time.monotonic():
                        return self.reply(
                            200, self.server.desktops[self.client_address[0]].encode()
                        )
            op = self.headers.get("X-Op")
            if op in ("watch", "send") and self._authed_sync_path():
                return self._transfer(op)
            self.close_connection = True
            return self.reply(403)
        if self.command == "GET" and self.path == "/transfer":
            return self.reply(
                200, Path(__file__).with_name("transfer.html").read_bytes(), "text/html"
            )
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
                    base = f"http://{HOST}:{self.server.server_port}"
                    html = (
                        Path(__file__)
                        .with_name("setup.html")
                        .read_text(encoding="utf-8")
                        .replace("TOKEN", self.server.token)
                    )
                    html = (
                        html.replace("ADDRESS", base + "/sync/" + self.server.token)
                        .replace(
                            "APP_LINK",
                            f"clipbridge://{HOST}:{self.server.server_port}/sync/{self.server.token}",
                        )
                        .replace("FAST_URL", base + "/fast")
                    )
                    return self.reply(200, html.encode(), "text/html")
            except (OSError, ValueError, KeyError, TypeError):
                pass
            return self.reply(403)
        op = (self.headers.get("X-Op") or "").strip().lower()
        if self._authed_sync_path():
            if op in ("send", "receive", "watch"):
                return self._transfer(op)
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
