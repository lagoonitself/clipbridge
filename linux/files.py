"""Safe filename sanitization, MIME detection, and private file staging for clipboard sync."""

import mimetypes
import os
import re
import secrets
import shutil
import time
from pathlib import Path

FILE_LIMIT = 64 * 1024 * 1024
MAX_STORED_FILES = 16
MAX_FILENAME_BYTES = 180

_EXT_MIMES = {
    ".pdf": "application/pdf",
    ".zip": "application/zip",
    ".gz": "application/gzip",
    ".tar": "application/x-tar",
    ".tgz": "application/gzip",
    ".bz2": "application/x-bzip2",
    ".xz": "application/x-xz",
    ".7z": "application/x-7z-compressed",
    ".rar": "application/vnd.rar",
    ".doc": "application/msword",
    ".docx": "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    ".xls": "application/vnd.ms-excel",
    ".xlsx": "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    ".ppt": "application/vnd.ms-powerpoint",
    ".pptx": "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    ".odt": "application/vnd.oasis.opendocument.text",
    ".ods": "application/vnd.oasis.opendocument.spreadsheet",
    ".odp": "application/vnd.oasis.opendocument.presentation",
    ".epub": "application/epub+zip",
    ".rtf": "application/rtf",
    ".csv": "text/csv",
    ".json": "application/json",
    ".xml": "application/xml",
    ".yaml": "application/yaml",
    ".yml": "application/yaml",
    ".toml": "application/toml",
    ".md": "text/markdown",
    ".txt": "text/plain",
    ".html": "text/html",
    ".htm": "text/html",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".webp": "image/webp",
    ".gif": "image/gif",
    ".bmp": "image/bmp",
    ".tif": "image/tiff",
    ".tiff": "image/tiff",
    ".heic": "image/heic",
    ".heif": "image/heif",
    ".avif": "image/avif",
    ".ico": "image/x-icon",
    ".mp4": "video/mp4",
    ".m4v": "video/mp4",
    ".mov": "video/quicktime",
    ".webm": "video/webm",
    ".mkv": "video/x-matroska",
    ".avi": "video/x-msvideo",
    ".mp3": "audio/mpeg",
    ".m4a": "audio/mp4",
    ".aac": "audio/aac",
    ".wav": "audio/wav",
    ".ogg": "audio/ogg",
    ".flac": "audio/flac",
    ".opus": "audio/opus",
    ".vcf": "text/vcard",
    ".ics": "text/calendar",
    ".pages": "application/vnd.apple.pages",
    ".numbers": "application/vnd.apple.numbers",
    ".key": "application/vnd.apple.keynote",
    ".apk": "application/vnd.android.package-archive",
    ".dmg": "application/x-apple-diskimage",
    ".sqlite": "application/vnd.sqlite3",
    ".db": "application/vnd.sqlite3",
}

_MIME_EXTS = {
    "application/pdf": "pdf",
    "application/zip": "zip",
    "application/gzip": "gz",
    "application/x-bzip2": "bz2",
    "application/x-xz": "xz",
    "application/x-7z-compressed": "7z",
    "application/vnd.rar": "rar",
    "image/png": "png",
    "image/jpeg": "jpg",
    "image/gif": "gif",
    "image/webp": "webp",
    "image/heic": "heic",
    "image/svg+xml": "svg",
    "video/mp4": "mp4",
    "video/quicktime": "mov",
    "audio/mpeg": "mp3",
    "audio/mp4": "m4a",
    "audio/ogg": "ogg",
    "audio/flac": "flac",
    "audio/wav": "wav",
    "application/rtf": "rtf",
    "application/vnd.sqlite3": "sqlite",
}

_SAFE_EXT = re.compile(r"^[A-Za-z0-9]{1,16}$")
_CONTROL = re.compile(r"[\x00-\x1f\x7f]+")


def cache_dir():
    base = Path(os.environ.get("XDG_CACHE_HOME") or (Path.home() / ".cache"))
    return base / "clipbridge" / "files"


def sniff_magic_mime(data):
    head = data[:32]
    if head.startswith(b"%PDF-"):
        return "application/pdf"
    if head.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if head.startswith(b"\xff\xd8\xff"):
        return "image/jpeg"
    if head.startswith((b"GIF87a", b"GIF89a")):
        return "image/gif"
    if len(head) >= 12 and head[:4] == b"RIFF":
        if head[8:12] == b"WEBP":
            return "image/webp"
        if head[8:12] == b"WAVE":
            return "audio/wav"
        if head[8:12] == b"AVI ":
            return "video/x-msvideo"
    if head.startswith(b"PK\x03\x04"):
        return "application/zip"
    if head.startswith(b"\x1f\x8b\x08"):
        return "application/gzip"
    if head.startswith(b"BZh"):
        return "application/x-bzip2"
    if head.startswith(b"\xfd7zXZ\x00"):
        return "application/x-xz"
    if head.startswith(b"7z\xbc\xaf\x27\x1c"):
        return "application/x-7z-compressed"
    if head.startswith(b"Rar!\x1a\x07"):
        return "application/vnd.rar"
    if head.startswith(b"{\\rtf"):
        return "application/rtf"
    if head.startswith(b"OggS"):
        return "audio/ogg"
    if head.startswith(b"fLaC"):
        return "audio/flac"
    if head.startswith(b"ID3") or (len(head) >= 2 and head[0] == 0xFF and (head[1] & 0xE0) == 0xE0):
        return "audio/mpeg"
    if head.startswith(b"SQLite format 3\x00"):
        return "application/vnd.sqlite3"
    if len(head) >= 12 and head[4:8] == b"ftyp":
        brand = head[8:12]
        if brand == b"qt  ":
            return "video/quicktime"
        if brand in (b"heic", b"heix", b"hevc", b"mif1"):
            return "image/heic"
        if brand == b"M4A ":
            return "audio/mp4"
        return "video/mp4"
    return ""


def detect_mime(data, filename=""):
    suffix = Path(filename).suffix.lower() if filename else ""
    if suffix in _EXT_MIMES:
        return _EXT_MIMES[suffix]
    guessed = mimetypes.guess_type(filename)[0] if filename else None
    if guessed:
        return guessed
    magic = sniff_magic_mime(data)
    if magic:
        return magic
    return "application/octet-stream"


def _truncate_utf8(text, max_bytes):
    encoded = text.encode("utf-8")
    if len(encoded) <= max_bytes:
        return text
    return encoded[:max_bytes].decode("utf-8", errors="ignore")


def sanitize_filename(name="", ext="", data=b""):
    raw = str(name or "").replace("\\", "/").split("/")[-1]
    raw = _CONTROL.sub("", raw).strip().strip(".")
    raw = raw.replace('"', "").replace("'", "").strip()
    if raw in ("", ".", ".."):
        raw = ""

    clean_ext = str(ext or "").strip().lstrip(".")
    if not _SAFE_EXT.match(clean_ext):
        clean_ext = ""

    if raw and clean_ext:
        if not raw.lower().endswith("." + clean_ext.lower()):
            raw = f"{raw}.{clean_ext}"
    elif not raw:
        if not clean_ext and data:
            clean_ext = _MIME_EXTS.get(sniff_magic_mime(data), "")
        raw = f"clipboard.{clean_ext}" if clean_ext else "clipboard.bin"
    elif "." not in raw and data:
        inferred = _MIME_EXTS.get(sniff_magic_mime(data), "")
        if inferred:
            raw = f"{raw}.{inferred}"

    p = Path(raw)
    suffix = p.suffix if len(p.suffix.encode("utf-8")) <= 24 else ""
    stem = raw[: len(raw) - len(suffix)] if suffix else raw
    stem = _truncate_utf8(stem, max(16, MAX_FILENAME_BYTES - len(suffix.encode("utf-8"))))
    stem = stem.strip().strip(".") or "clipboard"
    return stem + suffix


def _prune_old_slots(root, keep_name):
    try:
        entries = [p for p in root.iterdir() if p.is_dir() and p.name != keep_name]
    except OSError:
        return
    if len(entries) < MAX_STORED_FILES:
        return
    entries.sort(key=lambda p: p.stat().st_mtime, reverse=True)
    for stale in entries[MAX_STORED_FILES - 1 :]:
        shutil.rmtree(stale, ignore_errors=True)


def save_received_file(data, name="", ext="", base_dir=None):
    if not data or len(data) > FILE_LIMIT:
        raise ValueError("Invalid file size")
    root = Path(base_dir) if base_dir is not None else cache_dir()
    root.mkdir(parents=True, exist_ok=True, mode=0o700)
    try:
        os.chmod(root, 0o700)
    except OSError:
        pass
    safe_name = sanitize_filename(name=name, ext=ext, data=data)
    mime = detect_mime(data, safe_name)
    slot_name = f"{time.time_ns()}_{secrets.token_hex(4)}"
    slot = root / slot_name
    slot.mkdir(mode=0o700)
    target = slot / safe_name
    fd = os.open(target, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "wb") as f:
        f.write(data)
    _prune_old_slots(root, slot_name)
    return target, safe_name, mime
