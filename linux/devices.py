"""Load a per-user pair. Never fall back to a wildcard listener."""

import ipaddress
import json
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
