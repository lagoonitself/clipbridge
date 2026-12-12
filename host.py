"""Run Clipbridge in a Windows or macOS desktop session."""

import json
import os
import shutil
import subprocess
import sys
import threading
import secrets
import time
from pathlib import Path

import qrcode
from PySide6.QtCore import QLockFile, Qt, QTimer, Signal
from PySide6.QtGui import QPixmap
from PySide6.QtWidgets import (
    QApplication,
    QDialog,
    QInputDialog,
    QLabel,
    QMessageBox,
    QPushButton,
    QVBoxLayout,
)

sys.path.insert(0, str(Path(__file__).resolve().parent / "linux"))
import bridge
import devices
import mirror
from qt_clipboard import Clipboard


def tailnet():
    cli = shutil.which("tailscale")
    if not cli and sys.platform == "darwin":
        cli = "/Applications/Tailscale.app/Contents/MacOS/Tailscale"
    if not cli:
        raise ValueError("Install Tailscale and put its CLI on PATH.")
    return json.loads(subprocess.check_output([cli, "status", "--json"], timeout=10))


def select_pair():
    state = tailnet()
    if sys.argv[1:] == ["--desktop-only"]:
        return devices.address(
            next(ip for ip in state["Self"]["TailscaleIPs"] if ":" not in ip)
        ), None
    host, peers = devices.discover(state)
    if devices.CONFIG.exists():
        old = devices.load()
        if old[0] != host or old[1] not in dict(peers):
            raise ValueError("Saved pair unavailable. Check Tailscale or run host.py --reset.")
        return old
    labels = [f"{ip}   {peer.get('HostName', '')} ({peer['OS']})" for ip, peer in peers]
    choice, ok = QInputDialog.getItem(
        None, "Clipbridge", "Allow clipboard access from this phone", labels, 0, False
    )
    if ok:
        return host, peers[labels.index(choice)][0]


class Status(QLabel):
    changed = Signal(str)


def join(app):
    path = devices.STATE / "join.json"
    if path.exists():
        config = json.loads(path.read_text())
        host, token = devices.address(config["host"]), config["token"]
    else:
        value, ok = QInputDialog.getText(
            None, "Clipbridge", "Host Tailscale IPv4 after inviting this computer"
        )
        if not ok:
            return 0
        host = devices.address(value.strip())
        token = mirror.request(host, "/join", "join")
        devices.write_private(path, dict(host=host, token=token))
    client = mirror.Mirror(host, token, Clipboard())
    dialog = QDialog()
    dialog.setWindowTitle("Clipbridge")
    layout = QVBoxLayout(dialog)
    layout.addWidget(QLabel(f"Sharing with {host} and its paired devices. Close to stop."))
    status = Status("Connecting…")
    status.changed.connect(status.setText)
    layout.addWidget(status)
    dialog.show()
    threading.Thread(target=client.run, args=(status.changed.emit,), daemon=True).start()
    try:
        return app.exec()
    finally:
        client.stop.set()


def invite(dialog, server, host, phone):
    peers = [
        ip
        for peer in tailnet().get("Peer", {}).values()
        if peer.get("OS", "").lower() in ("windows", "macos", "darwin")
        for ip in peer["TailscaleIPs"]
        if ":" not in ip and ip not in (host, phone)
    ]
    if not peers:
        QMessageBox.information(
            dialog, "Clipbridge", "No other Windows or Mac computers in Tailscale."
        )
        return
    ip, ok = QInputDialog.getItem(
        dialog, "Clipbridge", "Share all new clipboard items with this computer", peers, 0, False
    )
    if ok:
        ip = devices.address(ip)
        with bridge.lock:
            server.desktops[ip] = secrets.token_urlsafe(24)
            devices.write_private(devices.STATE / "desktops.json", server.desktops)
            server.invites[ip] = time.monotonic() + 120
        QMessageBox.information(
            dialog, "Clipbridge", f"Run host.py --join on {ip} and enter {host} within two minutes."
        )


def window(host, phone, first_run, server=None):
    dialog = QDialog()
    dialog.setWindowTitle("Clipbridge")
    layout = QVBoxLayout(dialog)
    layout.addWidget(
        QLabel(f"Listening for {phone} over Tailscale.\nMinimize to keep sharing. Close to stop.")
    )
    qr = QLabel()
    qr.setAlignment(Qt.AlignmentFlag.AlignCenter)
    layout.addWidget(qr)
    button = QPushButton("Show setup QR")
    layout.addWidget(button)
    timer = QTimer(dialog)
    timer.setSingleShot(True)

    def hide():
        devices.PAIRING.unlink(missing_ok=True)
        qr.clear()
        button.setText("Show setup QR")

    def toggle():
        if timer.isActive():
            timer.stop()
            hide()
            return
        code = qrcode.make(devices.ticket(host), box_size=7)
        qr.setPixmap(QPixmap.fromImage(code.get_image().convert("RGB").toqimage()))
        button.setText("Hide and expire QR (valid for 15 minutes)")
        timer.start(900_000)

    timer.timeout.connect(hide)
    button.clicked.connect(toggle)
    if not phone:
        layout.itemAt(0).widget().setText(f"Desktop host on {host}. Close to stop sharing.")
        button.hide()
    elif first_run:
        toggle()
    if server:
        add = QPushButton("Invite a computer for automatic sync")

        def add_peer():
            try:
                invite(dialog, server, host, phone)
            except (OSError, ValueError, subprocess.SubprocessError):
                QMessageBox.warning(dialog, "Clipbridge", "Check Tailscale and try again.")

        add.clicked.connect(add_peer)
        layout.addWidget(add)
    return dialog


def main():
    os.umask(0o077)
    app = QApplication([sys.argv[0]])
    if sys.platform not in ("darwin", "win32"):
        raise ValueError("On Linux use ./clipbridge install instead.")
    devices.STATE.mkdir(mode=0o700, parents=True, exist_ok=True)
    lock = QLockFile(str(devices.STATE / "host.lock"))
    lock.setStaleLockTime(0)
    if not lock.tryLock(0):
        raise ValueError("Close the running Clipbridge host first.")
    if sys.argv[1:] == ["--join"]:
        return join(app)
    if sys.argv[1:] == ["--reset"]:
        if (
            QMessageBox.question(None, "Clipbridge", "Forget all devices and delete their keys?")
            == QMessageBox.StandardButton.Yes
        ):
            for name in (
                "desktops.json",
                "join.json",
                "key",
                "last",
                "last.phone",
                "devices.json",
                "pairing.json",
            ):
                (devices.STATE / name).unlink(missing_ok=True)
        return 0
    pair = select_pair()
    if not pair:
        return 0
    bridge.HOST, bridge.PHONE = host, phone = pair
    bridge.clipboard = Clipboard()
    with bridge.Bridge((host, bridge.PORT), bridge.Handler) as server:
        server.token = bridge.key()
        server.sync = bridge.Sync(server.token)
        first_run = not devices.CONFIG.exists()
        if phone:
            devices.write_private(devices.CONFIG, dict(host=host, phone=phone))
        peers = devices.STATE / "desktops.json"
        server.desktops = json.loads(peers.read_text()) if peers.exists() else {}
        server.invites = {}
        devices.PAIRING.unlink(missing_ok=True)
        dialog = window(host, phone, first_run, server)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        dialog.show()
        try:
            return app.exec()
        finally:
            server.shutdown()
            devices.PAIRING.unlink(missing_ok=True)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        sys.exit(f"Clipbridge could not start. Check Tailscale and your desktop session. {error}")
