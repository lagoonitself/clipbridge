"""Freeze Clipbridge on a native Windows or macOS runner."""

import subprocess
import sys
from pathlib import Path

from PIL import Image
from PySide6.QtGui import QImage, QPainter
from PySide6.QtSvg import QSvgRenderer

out = Path("build")
out.mkdir(exist_ok=True)
canvas = QImage(1024, 1024, QImage.Format.Format_ARGB32)
canvas.fill(0)
painter = QPainter(canvas)
QSvgRenderer("desktop/share/clipbridge.svg").render(painter)
painter.end()
canvas.save(str(out / "icon.png"))
icon = out / ("Clipbridge.ico" if sys.platform == "win32" else "Clipbridge.icns")
Image.open(out / "icon.png").save(icon)
args = [
    sys.executable,
    "-m",
    "PyInstaller",
    "--noconfirm",
    "--windowed",
    "--onedir",
    "--name",
    "Clipbridge",
    "--icon",
    str(icon),
    "--paths",
    "linux",
    "--osx-bundle-identifier",
    "io.clipbridge.desktop",
]
for name in ("setup.html", "transfer.html", "ClipbridgeFast.shortcut"):
    args.extend(["--add-data", f"linux/{name}:."])
subprocess.run([*args, "host.py"], check=True)
