import json
import subprocess
import sys

import devices


def check(*args):
    return subprocess.run(args, capture_output=True, timeout=4)


def status():
    HOST, PHONE = devices.load()
    if check("systemctl", "--user", "is-active", "clipbridge.socket").returncode:
        return 1
    if check("systemctl", "--user", "is-enabled", "clipbridge.socket").returncode:
        return 1
    state = json.loads(check("tailscale", "status", "--json").stdout)
    if (
        state.get("BackendState") != "Running"
        or not state["Self"]["Online"]
        or HOST not in state["Self"]["TailscaleIPs"]
    ):
        return 2
    if not any(PHONE in p["TailscaleIPs"] and p["Online"] for p in state["Peer"].values()):
        return 3
    return 0


if __name__ == "__main__":
    try:
        sys.exit(status())
    except (KeyError, ValueError, OSError, subprocess.SubprocessError):
        sys.exit(4)
