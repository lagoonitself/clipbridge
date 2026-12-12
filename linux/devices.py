"""Load a per-user pair. Never fall back to a wildcard listener."""

import ipaddress
import json
import secrets
import time
from pathlib import Path

STATE = Path.home() / ".local/state/clipbridge"
CONFIG = STATE / "devices.json"
PAIRING = STATE / "pairing.json"
TAILNET = ipaddress.ip_network("100.64.0.0/10")


def address(value):
    ip = ipaddress.ip_address(value)
    if ip not in TAILNET:
        raise ValueError("Expected a Tailscale IPv4 address")
    return str(ip)


def load():
    config = json.loads(CONFIG.read_text())
    host, phone = address(config["host"]), address(config["phone"])
    if host == phone:
        raise ValueError("Choose a different device for the phone")
    return host, phone


def write_private(path, data):
    import tempfile

    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, delete=False) as f:
        json.dump(data, f)
    Path(f.name).replace(path)


def discover(state):
    if state.get("BackendState") != "Running":
        raise ValueError("Connect Tailscale first.")
    host = address(next((ip for ip in state["Self"]["TailscaleIPs"] if ":" not in ip), ""))
    peers = [
        (address(ip), peer)
        for peer in state.get("Peer", {}).values()
        if peer.get("OS", "").lower() in ("ios", "android")
        for ip in peer["TailscaleIPs"]
        if ":" not in ip
    ]
    if not peers:
        raise ValueError(
            "No iPhone or Android peers found. Connect your phone to the same tailnet."
        )
    return host, peers


def choose(state, selected):
    host, peers = discover(state)
    if not selected:
        for i, (ip, peer) in enumerate(peers, 1):
            print(
                i,
                ascii(peer.get("DNSName") or peer.get("HostName")),
                ip,
                "online" if peer.get("Online") else "offline",
            )
        number = int(input("Enter the number of your phone: "))
        if not 1 <= number <= len(peers):
            raise ValueError("Invalid selection")
        selected = peers[number - 1][0]
    if selected == host or selected not in [ip for ip, _ in peers]:
        raise ValueError("Select an iPhone or Android peer from your tailnet.")
    return host, selected


def ticket(host):
    nonce = secrets.token_urlsafe(24)
    url = f"http://{host}:8732/pair/{nonce}"
    write_private(PAIRING, dict(nonce=nonce, expires=time.time() + 900))
    return url
