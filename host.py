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
        for candidate in (
            "/Applications/Tailscale.app/Contents/MacOS/Tailscale",
            str(Path.home() / "Applications/Tailscale.app/Contents/MacOS/Tailscale"),
            "/opt/homebrew/bin/tailscale",
            "/usr/local/bin/tailscale",
        ):
            if Path(candidate).is_file():
                cli = candidate
                break
    if not cli and sys.platform == "win32":
        cli = str(
            Path(os.environ.get("ProgramFiles", "C:/Program Files")) / "Tailscale/tailscale.exe"
        )
    if not cli or not Path(cli).is_file():
        raise ValueError("Install Tailscale, sign in and reopen Clipbridge.")
    # The macOS app bundle binary only acts as the CLI when it detects a shell
    # (TERM or SHLVL). Launched from Finder neither is set, so it tries to start
    # a second GUI instead and prints a non-JSON message. Force CLI mode.
    output = subprocess.check_output(
        [cli, "status", "--json"],
        timeout=10,
        stdin=subprocess.DEVNULL,
        env=dict(os.environ, TAILSCALE_BE_CLI="1"),
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    try:
        return json.loads(output)
    except json.JSONDecodeError:
        detail = output.decode(errors="replace").strip() or "no output"
        raise ValueError(f"Tailscale status was unreadable: {detail[:200]}") from None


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
            raise ValueError(
                "Saved pair unavailable. Check Tailscale or choose Forget all devices at startup."
            )
        return old
    labels = [f"{ip}   {peer.get('HostName', '')} ({peer['OS']})" for ip, peer in peers]
    choice, ok = QInputDialog.getItem(
        None, "Clipbridge", "Allow clipboard access from this phone", labels, 0, False
    )
    if ok:
        return host, peers[labels.index(choice)][0]


class Status(QLabel):
    changed = Signal(str)


def forget_all(parent=None):
    if (
        QMessageBox.question(parent, "Clipbridge", "Forget all devices and delete their keys?")
        != QMessageBox.StandardButton.Yes
    ):
        return False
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
    return True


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
    reset_btn = QPushButton("Forget all devices")
    reset_btn.clicked.connect(lambda: dialog.close() if forget_all(dialog) else None)
    layout.addWidget(reset_btn)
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
            dialog,
            "Clipbridge",
            f"Choose Join a computer in Clipbridge on {ip} and enter {host} within two minutes.",
        )


def window(host, phone, first_run, server=None):
    dialog = QDialog()
    dialog.setWindowTitle("Clipbridge")
    layout = QVBoxLayout(dialog)
    layout.addWidget(
        QLabel(f"Listening for {phone} over Tailscale.\nMinimize to keep sharing. Close to stop.")
    )
    status = Status(
        "Waiting for phone to connect…" if phone else "Ready for invited computers."
    )
    status.changed.connect(status.setText)
    layout.addWidget(status)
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
        seen = {"connected": False}

        def on_activity(event, peer_ip):
            stamp = time.strftime("%H:%M:%S")
            if event == "sent":
                seen["connected"] = True
                status.changed.emit(f"Connected · Sent copy to {peer_ip} at {stamp}")
            elif event == "received":
                seen["connected"] = True
                status.changed.emit(f"Connected · Received copy from {peer_ip} at {stamp}")
            elif event == "connected" and not seen["connected"]:
                seen["connected"] = True
                status.changed.emit(f"Connected to {peer_ip} · Automatic sync ready")

        server.on_activity = on_activity

        add = QPushButton("Invite a computer for automatic sync")

        def add_peer():
            try:
                invite(dialog, server, host, phone)
            except (OSError, ValueError, subprocess.SubprocessError):
                QMessageBox.warning(dialog, "Clipbridge", "Check Tailscale and try again.")

        add.clicked.connect(add_peer)
        layout.addWidget(add)

        reset_btn = QPushButton("Forget all devices")
        reset_btn.clicked.connect(lambda: dialog.close() if forget_all(dialog) else None)
        layout.addWidget(reset_btn)
    return dialog


def packaged_test():
    for name in ("setup.html", "transfer.html", "ClipbridgeFast.shortcut"):
        if not Path(bridge.__file__).with_name(name).read_bytes():
            raise ValueError("Missing bundled resource")
    import tempfile

    with tempfile.TemporaryDirectory() as folder:
        devices.PAIRING = Path(folder) / "pairing.json"
        dialog = window("100.64.0.1", "100.64.0.2", True)
        if not devices.PAIRING.exists():
            raise ValueError("Pairing failed")
        dialog.show()
        QApplication.processEvents()
        dialog.close()
    return 0


def main():
    os.umask(0o077)
    app = QApplication([sys.argv[0]])
    app.setApplicationName("Clipbridge")
    if sys.argv[1:] == ["--smoke-test"]:
        return packaged_test()
    try:
        return run(app)
    except (OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        if not getattr(sys, "frozen", False):
            raise
        QMessageBox.critical(
            None, "Clipbridge", f"Check Tailscale and your desktop session.\n{error}"
        )
        return 1


def run(app):
    if sys.platform not in ("darwin", "win32"):
        raise ValueError("On Linux use ./clipbridge install instead.")
    devices.STATE.mkdir(mode=0o700, parents=True, exist_ok=True)
    lock = QLockFile(str(devices.STATE / "host.lock"))
    lock.setStaleLockTime(0)
    if not lock.tryLock(0):
        raise ValueError("Close the running Clipbridge host first.")
    if getattr(sys, "frozen", False) and not sys.argv[1:]:
        if devices.CONFIG.exists():
            sys.argv[1:] = []
        elif (devices.STATE / "join.json").exists():
            sys.argv[1:] = ["--join"]
        else:
            options = {
                "Connect a phone": [],
                "Host computers only": ["--desktop-only"],
                "Join a computer": ["--join"],
                "Forget all devices": ["--reset"],
            }
            choice, ok = QInputDialog.getItem(
                None, "Clipbridge", "Choose how to connect", list(options), 0, False
            )
            if not ok:
                return 0
            sys.argv[1:] = options[choice]
    if sys.argv[1:] == ["--join"]:
        return join(app)
    if sys.argv[1:] == ["--reset"]:
        forget_all()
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
