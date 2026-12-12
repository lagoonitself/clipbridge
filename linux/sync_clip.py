"""Remember only keyed fingerprints of the last shared clipboard item."""

import hmac
import re
import secrets
import time
from pathlib import Path

import files
import images

_HEX64 = re.compile(r"^[0-9a-f]{64}$")
_LEGACY_IMG_NAME = re.compile(r"Clipboard \d{1,2} \w+ \d{4} at \d{1,2}[:.]\d{2}\s*(?:AM|PM)?", re.I)
_PULL_TTL = 120.0
_MAX_PULLS = 4
_MAX_PENDING_FILES = 8


def _unpack_desktop(result):
    if len(result) == 3:
        return result
    return result[0], result[1], None


class Sync:
    def __init__(self, token, path=None):
        self.key = token.encode()
        self.path = path or Path.home() / ".local/state/clipbridge/last"
        self.phone_path = self.path.with_name(self.path.name + ".phone")
        self.last_desktop = self.path.read_text().strip() if self.path.exists() else None
        self.last_phone = (
            self.phone_path.read_text().strip() if self.phone_path.exists() else self.last_desktop
        )
        self._wire_cache = None  # (desktop_id, wire_bytes, wire_mime)
        self._pulls = {}  # pull_id -> (wire_bytes, wire_mime, filename, desktop_id, expires)
        self._pending_files = {}  # revision -> (name, ext)

    @property
    def last(self):
        return self.last_desktop

    @last.setter
    def last(self, value):
        self.last_desktop = value
        self.last_phone = value

    def digest(self, data):
        return hmac.digest(self.key, data, "sha256").hex()

    def _save(self, desktop_id, phone_id):
        if desktop_id and self.last_desktop != desktop_id:
            temp = self.path.with_suffix(".tmp")
            temp.write_text(desktop_id)
            temp.replace(self.path)
            self.last_desktop = desktop_id
        if phone_id and self.last_phone != phone_id:
            temp = self.phone_path.with_suffix(".tmp")
            temp.write_text(phone_id)
            temp.replace(self.phone_path)
            self.last_phone = phone_id

    def _stage_pull(self, desktop_bytes, desktop_id, desktop_kind="image", desktop_meta=None):
        if desktop_kind == "file":
            meta = desktop_meta or {}
            filename = files.sanitize_filename(name=meta.get("name", ""), data=desktop_bytes)
            wire_bytes = desktop_bytes
            wire_mime = meta.get("mime") or files.detect_mime(desktop_bytes, filename)
        else:
            if self._wire_cache and self._wire_cache[0] == desktop_id:
                wire_bytes, wire_mime = self._wire_cache[1], self._wire_cache[2]
            else:
                wire_bytes, wire_mime = images.for_phone(desktop_bytes)
                self._wire_cache = (desktop_id, wire_bytes, wire_mime)
            ext = "jpg" if wire_mime == "image/jpeg" else "png"
            filename = f"clipboard.{ext}"
        now = time.monotonic()
        self._pulls = {k: v for k, v in self._pulls.items() if v[4] > now}
        while len(self._pulls) >= _MAX_PULLS:
            oldest = min(self._pulls, key=lambda k: self._pulls[k][4])
            self._pulls.pop(oldest, None)
        pull_id = secrets.token_urlsafe(12)
        self._pulls[pull_id] = (wire_bytes, wire_mime, filename, desktop_id, now + _PULL_TTL)
        return pull_id, filename

    def _desktop_id(self, kind, data):
        if kind == "file":
            return self.digest(b"file:" + data)
        return self.digest(data)

    def _phone_hash_id(self, phone_hash, kind="image"):
        h = str(phone_hash or "").strip().lower()
        if not _HEX64.match(h):
            raise ValueError(f"Invalid {kind} hash")
        prefix = b"file:" if kind == "file" else b"img:"
        return self.digest(prefix + h.encode())

    def _remember_file(self, revision, name, ext):
        if len(self._pending_files) >= _MAX_PENDING_FILES:
            self._pending_files.pop(next(iter(self._pending_files)), None)
        self._pending_files[revision] = (name, ext)

    def _revision(self, desktop_id, phone_id):
        return self.digest(
            (desktop_id + phone_id + (self.last_desktop or "") + (self.last_phone or "")).encode()
        )

    def check_v2(self, request, read_desktop, write_desktop):
        kind = request.get("kind", "text")
        mode = request.get("mode", "sync")
        if kind not in ("text", "image", "file") or mode not in ("sync", "push", "pull"):
            raise ValueError("Invalid v2 request")
        desktop_kind, desktop_bytes, desktop_meta = _unpack_desktop(read_desktop())
        desktop_id = self._desktop_id(desktop_kind, desktop_bytes)
        phone_bytes = b""
        file_name = file_ext = ""
        if kind == "text":
            text = request.get("text", "")
            if not isinstance(text, str):
                raise ValueError("Invalid text")
            if _LEGACY_IMG_NAME.fullmatch(text.strip()):
                raise ValueError("Image filename from text-only shortcut")
            phone_bytes = text.encode()
            if len(phone_bytes) > 1024 * 1024 or b"\0" in phone_bytes:
                raise ValueError("NUL in text")
            if self.key in phone_bytes:
                # The pairing URL may still be on the phone after import.
                phone_bytes = b""
            phone_id = self.digest(phone_bytes)
            has_phone = bool(phone_bytes)
        else:
            phone_id = self._phone_hash_id(request.get("hash"), kind=kind)
            has_phone = True
            if kind == "file":
                raw_name = request.get("name", "")
                raw_ext = request.get("ext", "")
                if not isinstance(raw_name, str) or not isinstance(raw_ext, str):
                    raise ValueError("Invalid file metadata")
                file_name = raw_name[:512]
                file_ext = raw_ext[:32]

        if not desktop_bytes and not has_phone:
            raise ValueError("Both clipboards empty")

        revision = self._revision(desktop_id, phone_id)
        if mode != "sync" and request.get("revision") != revision:
            raise ValueError("Stale revision")

        if mode == "sync":
            if kind == "text" and desktop_kind == "text" and phone_bytes == desktop_bytes:
                mode = "equal"
            elif (
                kind in ("image", "file")
                and phone_id == self.last_phone
                and desktop_id == self.last_desktop
            ):
                mode = "equal"
            elif not has_phone or (desktop_bytes and phone_id == self.last_phone):
                mode = "pull"
            elif not desktop_bytes or desktop_id == self.last_desktop:
                mode = "push"
            else:
                if kind == "file":
                    self._remember_file(revision, file_name, file_ext)
                return dict(action="choose", revision=revision)

        if mode == "equal":
            self._save(desktop_id, phone_id)
            print("Already identical", flush=True)
            return dict(action="done")

        if mode == "push":
            if kind == "text":
                if not phone_bytes:
                    raise ValueError("Empty push")
                write_desktop(phone_bytes)
                self._save(phone_id, phone_id)
                print("iPhone to desktop", flush=True)
                return dict(action="done")
            if kind == "file":
                self._remember_file(revision, file_name, file_ext)
            return dict(action="upload", revision=revision)

        if not desktop_bytes:
            raise ValueError("Empty desktop pull")
        if desktop_kind == "text":
            self._save(desktop_id, desktop_id)
            print("desktop to iPhone", flush=True)
            return dict(action="copy", text=desktop_bytes.decode())
        pull_id, filename = self._stage_pull(desktop_bytes, desktop_id, desktop_kind, desktop_meta)
        if desktop_kind == "file":
            print("desktop to iPhone (file staged)", flush=True)
            return dict(action="download_file", id=pull_id, name=filename)
        print("desktop to iPhone (staged)", flush=True)
        return dict(action="download", id=pull_id)

    def push_v2(
        self,
        raw_bytes,
        phone_hash,
        revision,
        read_desktop,
        write_desktop,
        kind="image",
        filename="",
        ext="",
        write_file=None,
    ):
        if kind not in ("image", "file"):
            raise ValueError("Invalid push kind")
        phone_id = self._phone_hash_id(phone_hash, kind=kind)
        if not revision:
            raise ValueError("Missing upload revision")
        desktop_kind, desktop_bytes, _ = _unpack_desktop(read_desktop())
        desktop_id = self._desktop_id(desktop_kind, desktop_bytes)
        if revision != self._revision(desktop_id, phone_id):
            raise ValueError("Stale revision")
        if kind == "file":
            if not raw_bytes or len(raw_bytes) > files.FILE_LIMIT:
                raise ValueError("Invalid file size")
            pending_name, pending_ext = self._pending_files.pop(revision, ("", ""))
            use_name = filename or pending_name
            use_ext = ext or pending_ext
            if write_file is not None:
                write_file(raw_bytes, use_name, use_ext)
            else:
                write_desktop(raw_bytes)
            new_desktop_id = self._desktop_id("file", raw_bytes)
            self._save(new_desktop_id, phone_id)
            print("iPhone to desktop (file)", flush=True)
            return dict(action="done")
        png_bytes = images.to_wayland_png(raw_bytes)
        stored = write_desktop(png_bytes)
        new_desktop_id = self.digest(stored if isinstance(stored, bytes) else png_bytes)
        self._save(new_desktop_id, phone_id)
        print("iPhone to desktop (image)", flush=True)
        return dict(action="done")

    def pull_v2(self, pull_id):
        now = time.monotonic()
        entry = self._pulls.get(pull_id)
        if not entry or entry[4] <= now:
            raise ValueError("Unknown or expired pull id")
        wire_bytes, wire_mime, filename, desktop_id, _ = entry
        self._save(desktop_id, self.last_phone or desktop_id)
        label = "image" if wire_mime.startswith("image/") else "file"
        print(f"desktop to iPhone ({label})", flush=True)
        return wire_bytes, wire_mime, filename

    def ack_v2(self, phone_hash, kind="image"):
        if kind not in ("image", "file"):
            raise ValueError("Invalid ack kind")
        phone_id = self._phone_hash_id(phone_hash, kind=kind)
        self._save(self.last_desktop or phone_id, phone_id)
        return dict(action="done")

    def exchange(self, request, read, write):
        fmt = request.get("format", "text")
        if fmt not in ("text", "png"):
            raise ValueError
        text = request["text"]
        if fmt == "text" and _LEGACY_IMG_NAME.fullmatch(text.strip()):
            raise ValueError("Image filename from text-only shortcut")
        phone = images.from_phone(text) if fmt == "png" else text.encode()
        mode = request.get("mode")
        if mode not in ("sync", "push", "pull") or (fmt == "text" and b"\0" in phone):
            raise ValueError
        desktop = read()
        if desktop.startswith(images.PNG) and "format" not in request:
            raise ValueError("Update the shortcut to handle images")
        if fmt == "text" and self.key in phone:
            # The pairing URL may still be on the phone after import.
            phone = b""
        if not desktop and not phone:
            raise ValueError
        pc_id = self.digest(desktop)
        phone_id = self.digest(phone)
        revision = self.digest((pc_id + phone_id + (self.last_desktop or "")).encode())
        if mode != "sync" and request.get("revision") != revision:
            raise ValueError
        if mode == "sync":
            if phone == desktop:
                mode = "equal"
            elif not phone or (desktop and phone_id == self.last_phone):
                mode = "pull"
            elif not desktop or pc_id == self.last_desktop:
                mode = "push"
            else:
                return dict(status="choose", revision=revision)
        if mode == "push":
            if not phone:
                raise ValueError
            write(phone)
            pc_id = phone_id
        elif mode == "pull" and not desktop:
            raise ValueError
        self._save(pc_id, pc_id)
        print(
            {
                "equal": "Already identical",
                "push": "iPhone to desktop",
                "pull": "desktop to iPhone",
            }[mode],
            flush=True,
        )
        if mode != "pull":
            return dict(status="done")
        if desktop.startswith(images.PNG):
            return images.to_phone(desktop)
        return dict(status="copy", text=desktop.decode())
