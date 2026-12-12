"""Pure-Python multi-MIME Wayland clipboard owner via ext/wlr data-control protocols."""

import array
import os
import select
import socket
import struct
import threading
from pathlib import Path
from urllib.parse import unquote, urlparse

_OWNER_LOCK = threading.Lock()
_ACTIVE_OWNER = None

_WL_DISPLAY_ID = 1
_WL_DISPLAY_SYNC = 0
_WL_DISPLAY_GET_REGISTRY = 1
_WL_REGISTRY_BIND = 0
_WL_REGISTRY_GLOBAL = 0
_WL_CALLBACK_DONE = 0

_DC_MGR_CREATE_SOURCE = 0
_DC_MGR_GET_DEVICE = 1
_DC_MGR_DESTROY = 2

_DC_DEV_SET_SELECTION = 0
_DC_DEV_DESTROY = 1
_DC_DEV_EVENT_DATA_OFFER = 0
_DC_DEV_EVENT_SELECTION = 1
_DC_DEV_EVENT_FINISHED = 2
_DC_DEV_EVENT_PRIMARY = 3

_DC_SRC_OFFER = 0
_DC_SRC_DESTROY = 1
_DC_SRC_EVENT_SEND = 0
_DC_SRC_EVENT_CANCELLED = 1

_DC_OFFER_DESTROY = 1


def _pack_string(text):
    raw = text.encode("utf-8") + b"\x00"
    pad = (-len(raw)) % 4
    return struct.pack("<I", len(raw)) + raw + (b"\x00" * pad)


def _unpack_string(body, offset=0):
    (length,) = struct.unpack_from("<I", body, offset)
    start = offset + 4
    raw = body[start : start + max(0, length - 1)]
    pad = (-length) % 4
    return raw.decode("utf-8", errors="replace"), start + length + pad


def _send_msg(sock, obj_id, opcode, payload=b""):
    size = 8 + len(payload)
    sock.sendall(struct.pack("<II", obj_id, (size << 16) | opcode) + payload)


def _wayland_socket_path():
    disp = os.environ.get("WAYLAND_DISPLAY")
    if not disp:
        raise OSError("WAYLAND_DISPLAY not set")
    if os.path.isabs(disp):
        return disp
    runtime = os.environ.get("XDG_RUNTIME_DIR")
    if not runtime:
        raise OSError("XDG_RUNTIME_DIR not set")
    return os.path.join(runtime, disp)


def _write_fd(fd, payload):
    try:
        if isinstance(payload, Path):
            with payload.open("rb") as src:
                while True:
                    chunk = src.read(65536)
                    if not chunk:
                        break
                    view = memoryview(chunk)
                    while view:
                        written = os.write(fd, view)
                        view = view[written:]
        else:
            view = memoryview(payload)
            while view:
                written = os.write(fd, view)
                view = view[written:]
    except OSError:
        pass
    finally:
        try:
            os.close(fd)
        except OSError:
            pass


class _WaylandOwner:
    def __init__(self, offers):
        self.offers = dict(offers)
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(5.0)
        self.sock.connect(_wayland_socket_path())
        self._buf = bytearray()
        self._fds = []
        self._stop_r, self._stop_w = os.pipe()
        self._closed = False
        self._next_id = 2
        self._source_id = 0
        self._device_id = 0
        self._manager_id = 0
        self._offers_live = set()

    def _alloc_id(self):
        oid = self._next_id
        self._next_id += 1
        return oid

    def _recv_chunk(self):
        cmsg_space = socket.CMSG_SPACE(16 * array.array("i").itemsize)
        data, ancdata, _, _ = self.sock.recvmsg(4096, cmsg_space)
        for cmsg_level, cmsg_type, cmsg_data in ancdata:
            if cmsg_level == socket.SOL_SOCKET and cmsg_type == socket.SCM_RIGHTS:
                fds = array.array("i")
                fds.frombytes(cmsg_data[: len(cmsg_data) - (len(cmsg_data) % fds.itemsize)])
                self._fds.extend(fds)
        if not data:
            return False
        self._buf.extend(data)
        return True

    def _pop_msg(self):
        if len(self._buf) < 8:
            return None
        obj_id, word = struct.unpack_from("<II", self._buf, 0)
        size = word >> 16
        opcode = word & 0xFFFF
        if size < 8 or len(self._buf) < size:
            return None
        body = bytes(self._buf[8:size])
        del self._buf[:size]
        return obj_id, opcode, body

    def _roundtrip(self, on_event=None):
        cb_id = self._alloc_id()
        _send_msg(self.sock, _WL_DISPLAY_ID, _WL_DISPLAY_SYNC, struct.pack("<I", cb_id))
        while True:
            msg = self._pop_msg()
            if msg is None:
                if not self._recv_chunk():
                    raise OSError("Wayland display disconnected")
                continue
            obj_id, opcode, body = msg
            if obj_id == cb_id and opcode == _WL_CALLBACK_DONE:
                return
            if obj_id == _WL_DISPLAY_ID and opcode == 0:
                err_obj, code = struct.unpack_from("<II", body, 0)
                text, _ = _unpack_string(body, 8)
                raise OSError(f"Wayland protocol error {code} on {err_obj}: {text}")
            if on_event is not None:
                on_event(obj_id, opcode, body)

    def start(self):
        registry_id = self._alloc_id()
        _send_msg(
            self.sock, _WL_DISPLAY_ID, _WL_DISPLAY_GET_REGISTRY, struct.pack("<I", registry_id)
        )
        globals_map = {}

        def on_global(obj_id, opcode, body):
            if obj_id == registry_id and opcode == _WL_REGISTRY_GLOBAL:
                name = struct.unpack_from("<I", body, 0)[0]
                iface, pos = _unpack_string(body, 4)
                ver = struct.unpack_from("<I", body, pos)[0]
                if iface in (
                    "wl_seat",
                    "ext_data_control_manager_v1",
                    "zwlr_data_control_manager_v1",
                ):
                    globals_map.setdefault(iface, (name, ver))

        self._roundtrip(on_global)
        if "wl_seat" not in globals_map:
            raise OSError("No wl_seat available")
        mgr_iface = (
            "ext_data_control_manager_v1"
            if "ext_data_control_manager_v1" in globals_map
            else "zwlr_data_control_manager_v1"
            if "zwlr_data_control_manager_v1" in globals_map
            else None
        )
        if mgr_iface is None:
            raise OSError("No Wayland data-control protocol available")

        seat_id = self._alloc_id()
        seat_name, _ = globals_map["wl_seat"]
        _send_msg(
            self.sock,
            registry_id,
            _WL_REGISTRY_BIND,
            struct.pack("<I", seat_name) + _pack_string("wl_seat") + struct.pack("<II", 1, seat_id),
        )

        self._manager_id = self._alloc_id()
        mgr_name, _ = globals_map[mgr_iface]
        _send_msg(
            self.sock,
            registry_id,
            _WL_REGISTRY_BIND,
            struct.pack("<I", mgr_name)
            + _pack_string(mgr_iface)
            + struct.pack("<II", 1, self._manager_id),
        )

        self._device_id = self._alloc_id()
        _send_msg(
            self.sock,
            self._manager_id,
            _DC_MGR_GET_DEVICE,
            struct.pack("<II", self._device_id, seat_id),
        )

        self._source_id = self._alloc_id()
        _send_msg(
            self.sock, self._manager_id, _DC_MGR_CREATE_SOURCE, struct.pack("<I", self._source_id)
        )

        for mime in self.offers:
            _send_msg(self.sock, self._source_id, _DC_SRC_OFFER, _pack_string(mime))

        _send_msg(
            self.sock,
            self._device_id,
            _DC_DEV_SET_SELECTION,
            struct.pack("<I", self._source_id),
        )

        self._roundtrip(self._handle_event)
        self.sock.settimeout(None)
        thread = threading.Thread(target=self._loop, name="clipbridge-wl-owner", daemon=True)
        thread.start()

    def _destroy_offer(self, offer_id):
        if offer_id and offer_id in self._offers_live:
            self._offers_live.discard(offer_id)
            try:
                _send_msg(self.sock, offer_id, _DC_OFFER_DESTROY)
            except OSError:
                pass

    def _handle_event(self, obj_id, opcode, body):
        if obj_id == self._source_id:
            if opcode == _DC_SRC_EVENT_SEND:
                mime, _ = _unpack_string(body, 0)
                fd = self._fds.pop(0) if self._fds else -1
                if fd >= 0:
                    payload = self.offers.get(mime, b"")
                    threading.Thread(
                        target=_write_fd, args=(fd, payload), daemon=True
                    ).start()
            elif opcode == _DC_SRC_EVENT_CANCELLED:
                return False
        elif obj_id == self._device_id:
            if opcode == _DC_DEV_EVENT_DATA_OFFER and len(body) >= 4:
                offer_id = struct.unpack_from("<I", body, 0)[0]
                self._offers_live.add(offer_id)
            elif opcode in (_DC_DEV_EVENT_SELECTION, _DC_DEV_EVENT_PRIMARY):
                offer_id = struct.unpack_from("<I", body, 0)[0] if len(body) >= 4 else 0
                if offer_id:
                    self._destroy_offer(offer_id)
            elif opcode == _DC_DEV_EVENT_FINISHED:
                return False
        return True

    def _loop(self):
        try:
            while not self._closed:
                readable, _, _ = select.select([self.sock, self._stop_r], [], [])
                if self._stop_r in readable:
                    break
                if self.sock in readable:
                    if not self._recv_chunk():
                        break
                    keep_going = True
                    while True:
                        msg = self._pop_msg()
                        if msg is None:
                            break
                        if self._handle_event(*msg) is False:
                            keep_going = False
                            break
                    if not keep_going:
                        break
        except OSError:
            pass
        finally:
            self._cleanup()

    def stop(self):
        if not self._closed:
            self._closed = True
            try:
                os.write(self._stop_w, b"x")
            except OSError:
                pass

    def _cleanup(self):
        self._closed = True
        for fd in self._fds:
            try:
                os.close(fd)
            except OSError:
                pass
        self._fds.clear()
        for oid, op in (
            (self._source_id, _DC_SRC_DESTROY),
            (self._device_id, _DC_DEV_DESTROY),
            (self._manager_id, _DC_MGR_DESTROY),
        ):
            if oid:
                try:
                    _send_msg(self.sock, oid, op)
                except OSError:
                    pass
        try:
            self.sock.close()
        except OSError:
            pass
        for fd in (self._stop_r, self._stop_w):
            try:
                os.close(fd)
            except OSError:
                pass


def set_offers(offers):
    """Take ownership of the Wayland clipboard with multiple MIME representations."""
    global _ACTIVE_OWNER
    owner = _WaylandOwner(offers)
    try:
        owner.start()
    except Exception:
        owner._cleanup()
        raise
    with _OWNER_LOCK:
        previous = _ACTIVE_OWNER
        _ACTIVE_OWNER = owner
    if previous is not None:
        previous.stop()


def clear_owner():
    global _ACTIVE_OWNER
    with _OWNER_LOCK:
        previous = _ACTIVE_OWNER
        _ACTIVE_OWNER = None
    if previous is not None:
        previous.stop()


def file_offers(path, mime):
    """Build multi-MIME clipboard representations for a local file on Linux Wayland."""
    resolved = Path(path).resolve()
    uri = resolved.as_uri()
    plain = str(resolved).encode("utf-8")
    offers = {
        "text/uri-list": (uri + "\r\n").encode("utf-8"),
        "x-special/gnome-copied-files": f"copy\n{uri}".encode("utf-8"),
        "application/x-kde-cutselection": b"0",
    }
    if mime and mime != "application/octet-stream" and not mime.startswith("text/"):
        offers[mime] = resolved
    offers["text/plain;charset=utf-8"] = plain
    offers["text/plain"] = plain
    return offers


def parse_uri_list(raw, gnome_format=False):
    """Return the first existing local regular file Path from a URI-list payload, or None."""
    text = raw.decode("utf-8", errors="replace")
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    if gnome_format and lines and lines[0].lower() in ("copy", "cut"):
        lines = lines[1:]
    for line in lines:
        if line.startswith("#"):
            continue
        parsed = urlparse(line)
        if parsed.scheme != "file" or parsed.netloc not in ("", "localhost"):
            continue
        candidate = Path(unquote(parsed.path))
        try:
            if candidate.is_file():
                return candidate
        except OSError:
            continue
    return None
