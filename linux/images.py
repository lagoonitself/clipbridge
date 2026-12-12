"""Fast clipboard image validation, Wayland PNG conversion, and wire encoding."""

import base64
import io
import os
import shutil
import subprocess
import tempfile
from pathlib import Path

from PIL import Image, ImageOps

IMAGE_LIMIT = 32 * 1024 * 1024
WAYLAND_PNG_LIMIT = 64 * 1024 * 1024
WIRE_PNG_THRESHOLD = 1_500_000
PIXEL_LIMIT = 50_000_000
PNG = b"\x89PNG\r\n\x1a\n"
JPEG = b"\xff\xd8\xff"
FORMATS = ("PNG", "JPEG", "WEBP", "BMP", "GIF", "TIFF")
_VIPS = shutil.which("vips")
_WS = b" \t\r\n\v\f"


def is_image_bytes(data):
    return data.startswith(PNG) or data.startswith(JPEG)


def _validate_header(data, formats=FORMATS, max_bytes=IMAGE_LIMIT):
    if not data or len(data) > max_bytes:
        raise ValueError("Invalid image size")
    try:
        with Image.open(io.BytesIO(data), formats=list(formats)) as im:
            w, h = im.size
            if w <= 0 or h <= 0 or w * h > PIXEL_LIMIT:
                raise ValueError("Too many pixels")
            fmt = im.format
    except (Image.DecompressionBombError, SyntaxError, EOFError, OSError) as exc:
        raise ValueError("Invalid image") from exc
    if fmt == "PNG" and b"IEND" not in data[-64:]:
        raise ValueError("Truncated PNG")
    if fmt == "JPEG" and b"\xff\xd9" not in data[-32:]:
        raise ValueError("Truncated JPEG")
    return fmt


def _vips_to_png(data):
    if not _VIPS:
        return None
    shm = "/dev/shm" if os.path.isdir("/dev/shm") else None
    with tempfile.TemporaryDirectory(prefix="cb_", dir=shm) as tmp:
        src = os.path.join(tmp, "in.jpg")
        dst = os.path.join(tmp, "out.png")
        with open(src, "wb") as f:
            f.write(data)
        env = dict(os.environ, VIPS_WARNING="0")
        proc = subprocess.run(
            [_VIPS, "autorot", src, f"{dst}[compression=0,filter=none]"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            env=env,
            timeout=15,
            check=False,
        )
        if proc.returncode != 0 or not os.path.exists(dst):
            return None
        out = Path(dst).read_bytes()
        if not out.startswith(PNG) or len(out) > WAYLAND_PNG_LIMIT:
            return None
        return out


def to_wayland_png(data, png_only=False):
    formats = ("PNG",) if png_only else FORMATS
    max_bytes = WAYLAND_PNG_LIMIT if not png_only and data.startswith(PNG) else IMAGE_LIMIT
    fmt = _validate_header(data, formats=formats, max_bytes=max_bytes)
    if fmt == "PNG":
        return data
    if fmt == "JPEG" and _VIPS:
        fast = _vips_to_png(data)
        if fast is not None:
            return fast
    try:
        with Image.open(io.BytesIO(data), formats=list(formats)) as im:
            ImageOps.exif_transpose(im, in_place=True)
            mode = "RGBA" if im.mode in ("RGBA", "LA", "PA") or "transparency" in im.info else "RGB"
            out_im = im if im.mode == mode else im.convert(mode)
            out_im.info.clear()
            buf = io.BytesIO()
            out_im.save(
                buf,
                format="PNG",
                compress_level=1
                if im.width * im.height * len(out_im.getbands()) >= WAYLAND_PNG_LIMIT
                else 0,
            )
            if buf.tell() > WAYLAND_PNG_LIMIT:
                raise ValueError("Converted PNG too large")
            return buf.getvalue()
    except (Image.DecompressionBombError, SyntaxError, EOFError, OSError) as exc:
        raise ValueError("Invalid image") from exc


def for_phone(data):
    max_bytes = WAYLAND_PNG_LIMIT if data.startswith(PNG) else IMAGE_LIMIT
    fmt = _validate_header(data, formats=FORMATS, max_bytes=max_bytes)
    if fmt == "JPEG" and len(data) <= IMAGE_LIMIT:
        return data, "image/jpeg"
    if fmt == "PNG" and len(data) <= WIRE_PNG_THRESHOLD:
        return data, "image/png"
    try:
        with Image.open(io.BytesIO(data), formats=list(FORMATS)) as im:
            orient = im.getexif().get(274, 1)
            transposed = ImageOps.exif_transpose(im) if orient != 1 else im
            has_alpha = transposed.mode in ("RGBA", "LA", "PA") or "transparency" in transposed.info
            transparent = False
            if has_alpha:
                alpha = transposed.convert("RGBA").getchannel("A")
                transparent = alpha.getextrema()[0] < 255
            if transparent:
                if fmt == "PNG" and transposed is im and len(data) <= IMAGE_LIMIT:
                    return data, "image/png"
                buf = io.BytesIO()
                transposed.convert("RGBA").save(buf, format="PNG", compress_level=1)
                if buf.tell() > IMAGE_LIMIT:
                    raise ValueError("Image too large for phone")
                return buf.getvalue(), "image/png"
            rgb = transposed if transposed.mode == "RGB" else transposed.convert("RGB")
            buf = io.BytesIO()
            rgb.save(buf, format="JPEG", quality=88)
            if buf.tell() > IMAGE_LIMIT:
                raise ValueError("Image too large for phone")
            return buf.getvalue(), "image/jpeg"
    except (Image.DecompressionBombError, SyntaxError, EOFError, OSError) as exc:
        raise ValueError("Invalid image") from exc


def normalize(data, png_only=False):
    return to_wayland_png(data, png_only=png_only)


def from_phone(text):
    raw = text.encode("ascii").translate(None, _WS)
    return to_wayland_png(base64.b64decode(raw, validate=True), png_only=True)


def to_phone(data):
    return dict(status="image", text=base64.b64encode(data).decode("ascii"))
