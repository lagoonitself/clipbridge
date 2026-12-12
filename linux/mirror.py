"""Opt-in desktop mirroring over the existing tailnet listener."""

import hashlib
import http.client
import re
import threading

import images

PORT = 8732


def request(host, path, op, revision=None, item=None):
    conn = http.client.HTTPConnection(host, PORT, timeout=25)
    headers = {"X-Op": op}
    if revision:
        headers["X-Revision"] = revision
    body = None
    if item:
        kind, body = item
        headers["Content-Type"] = "text/plain"
        if kind == "image":
            body, headers["Content-Type"] = images.for_phone(body)
    try:
        conn.request("GET" if body is None else "POST", path, body, headers)
        response = conn.getresponse()
        if response.status == 409:
            return None, None
        if response.status not in (200, 204):
            raise OSError("Connection rejected")
        data = response.read(images.IMAGE_LIMIT + 1)
        if len(data) > images.IMAGE_LIMIT:
            raise ValueError("Response too large")
        if op == "join":
            if not re.fullmatch(rb"[\w-]{32}", data):
                raise ValueError("Invalid desktop key")
            return data.decode()
        revision = response.getheader("X-Revision", "")
        if not re.fullmatch("[0-9a-f]{64}", revision):
            raise ValueError("Update the computer running the host")
        if response.getheader("Content-Type", "").startswith("image/"):
            data = images.to_wayland_png(data)
        elif len(data) > 1024 * 1024 or b"\0" in data:
            raise ValueError("Invalid text")
        else:
            data.decode()
        return revision, data
    finally:
        conn.close()


def digest(data):
    return hashlib.sha256(data).digest()


class Mirror:
    def __init__(self, host, token, clipboard):
        self.host = host
        self.path = "/sync/" + token
        self.clipboard = clipboard
        self.remote = self.local = None
        self.stop = threading.Event()

    def step(self):
        item = self.clipboard.read()
        current = digest(item[1])
        if self.remote and current != self.local and item[1]:
            revision, _ = request(self.host, self.path, "send", self.remote, item)
            if revision:
                self.remote, self.local = revision, current
                return "Sharing new copies automatically"
            # Both changed. Preserve both until another copy on either computer.
            self.remote = None
            message = "Both changed. Copy the item you want again after copying a different item."
        else:
            message = "Sharing new copies automatically"
        revision, data = request(self.host, self.path, "watch", self.remote)
        if self.stop.is_set():
            return "Stopped"
        if data:
            if digest(self.clipboard.read()[1]) != current:
                return "Clipboard changed during transfer"
            current = digest(self.clipboard.write(data) or data)
        self.remote, self.local = revision, current
        return message

    def run(self, report):
        while not self.stop.is_set():
            try:
                report(self.step())
                self.stop.wait(1)
            except (OSError, ValueError, http.client.HTTPException):
                report("Disconnected or unsupported clipboard. Retrying…")
                self.stop.wait(4)
