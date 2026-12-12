"""Exercise v2 hash-first binary clipboard sync and benchmark real-world speed on headless Sway."""

import hashlib
import http.client
import json
import os
import subprocess
import tempfile
import time
from io import BytesIO
from pathlib import Path
from threading import Thread

import bridge
import images
from PIL import Image


def make_image(fmt, size, color=None, alpha=False):
    if color is not None:
        im = Image.new("RGBA" if alpha else "RGB", size, color)
    else:
        small = Image.frombytes(
            "RGB",
            (max(8, size[0] // 8), max(8, size[1] // 8)),
            os.urandom(max(8, size[0] // 8) * max(8, size[1] // 8) * 3),
        )
        im = small.resize(size, Image.Resampling.BICUBIC)
        if alpha:
            im = im.convert("RGBA")
            im.putpixel((0, 0), (10, 20, 30, 128))
    buf = BytesIO()
    if fmt == "JPEG":
        im.convert("RGB").save(buf, "JPEG", quality=85)
    else:
        im.save(buf, "PNG", compress_level=1)
    return buf.getvalue()


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def run(root):
    bridge.HOST = bridge.PHONE = "127.0.0.1"
    with bridge.Bridge((bridge.HOST, 0), bridge.Handler) as server:
        server.token = "t" * 32
        server.sync = bridge.Sync(server.token, root / "last")
        Thread(target=server.serve_forever, daemon=True).start()

        # Reuse one HTTP/1.1 keep-alive connection just like iOS NSURLSession!
        conn = http.client.HTTPConnection(*server.server_address, timeout=20)
        sync_path = "/sync/" + server.token

        def post_json(op, payload):
            body = json.dumps(payload).encode()
            conn.request("POST", sync_path, body, {"Content-Type": "application/json", "X-Op": op})
            resp = conn.getresponse()
            assert resp.status == 200
            return json.loads(resp.read())

        def push_bin(raw_bytes, img_hash, rev="", chunked=False):
            hdrs = {"Content-Type": "application/octet-stream", "X-Op": "push", "X-Hash": img_hash}
            if rev:
                hdrs["X-Revision"] = rev
            if chunked:
                hdrs["Transfer-Encoding"] = "chunked"
                body = f"{len(raw_bytes):x}\r\n".encode() + raw_bytes + b"\r\n0\r\n\r\n"
                conn.request("POST", sync_path, body, hdrs)
            else:
                conn.request("POST", sync_path, raw_bytes, hdrs)
            resp = conn.getresponse()
            assert resp.status == 200
            return json.loads(resp.read())

        def pull_bin(pull_id):
            conn.request("GET", sync_path, headers={"X-Op": "pull", "X-Id": pull_id})
            resp = conn.getresponse()
            return resp.status, resp.getheader("Content-Type"), resp.read()

        def put(data, mime):
            subprocess.run(["wl-copy", "-t", mime], input=data, check=True)

        # 0. Download /fast shortcut
        conn.request("GET", "/fast")
        r_fast = conn.getresponse()
        assert r_fast.status == 200
        assert r_fast.read() == Path("ClipbridgeFast.shortcut").read_bytes()

        # 1. Text sync (single round trip)
        put(b"hello omarchy", "text/plain")
        t0 = time.perf_counter()
        res = post_json("check", {"kind": "text", "text": "", "mode": "sync"})
        t_txt = (time.perf_counter() - t0) * 1000
        assert res == {"action": "copy", "text": "hello omarchy"}

        # 2. Text push (iPhone -> Omarchy)
        res = post_json("check", {"kind": "text", "text": "hello iphone", "mode": "sync"})
        assert res == {"action": "done"}
        assert bridge.read_text() == b"hello iphone"

        # 3. iPhone PNG screenshot -> Omarchy (zero conversion!)
        screenshot = make_image("PNG", (1206, 2622), (30, 40, 55, 200), alpha=True)
        h_shot = sha256(screenshot)
        t0 = time.perf_counter()
        chk = post_json("check", {"kind": "image", "hash": h_shot, "mode": "sync"})
        assert chk["action"] == "upload"
        up = push_bin(screenshot, h_shot, chk["revision"])
        t_shot_push = (time.perf_counter() - t0) * 1000
        assert up == {"action": "done"}
        assert bridge.read_text() == screenshot  # exact lossless PNG passthrough!

        # 4. Unchanged image re-tap -> ZERO bytes uploaded!
        t0 = time.perf_counter()
        chk2 = post_json("check", {"kind": "image", "hash": h_shot, "mode": "sync"})
        t_noop = (time.perf_counter() - t0) * 1000
        assert chk2 == {"action": "done"}

        # 5. iPhone 12MP JPEG photo -> Omarchy (binary push + vips fast conversion!)
        photo_jpg = make_image("JPEG", (4032, 3024))
        h_photo = sha256(photo_jpg)
        t0 = time.perf_counter()
        chk3 = post_json("check", {"kind": "image", "hash": h_photo, "mode": "sync"})
        assert chk3["action"] == "upload"
        up3 = push_bin(photo_jpg, h_photo, chk3["revision"])
        t_12mp_push = (time.perf_counter() - t0) * 1000
        assert up3 == {"action": "done"}
        assert b"image/png" in subprocess.check_output(["wl-paste", "-l"])

        # 6. Omarchy copies new text while iPhone still has 12MP photo -> ZERO upload from iPhone!
        put(b"new desktop note", "text/plain")
        t0 = time.perf_counter()
        chk4 = post_json("check", {"kind": "image", "hash": h_photo, "mode": "sync"})
        t_pull_txt = (time.perf_counter() - t0) * 1000
        assert chk4 == {"action": "copy", "text": "new desktop note"}

        # 7. Omarchy copies huge opaque PNG (>1.5MB) -> auto JPEG q=88 binary download + readback ACK!
        big_png = make_image("PNG", (2560, 1440))
        assert len(big_png) > images.WIRE_PNG_THRESHOLD
        put(big_png, "image/png")
        t0 = time.perf_counter()
        chk5 = post_json("check", {"kind": "text", "text": "new desktop note", "mode": "sync"})
        assert chk5["action"] == "download"
        st, mime, dl_bytes = pull_bin(chk5["id"])
        assert st == 200 and mime == "image/jpeg" and dl_bytes.startswith(images.JPEG)
        assert len(dl_bytes) < len(big_png) / 3  # huge wire savings!
        # Simulate iOS UIPasteboard producing a different internal byte hash after setClipboard
        ios_readback_hash = sha256(b"ios-pasteboard-rewrapped-" + dl_bytes[:64])
        ack = post_json("ack", {"hash": ios_readback_hash})
        t_big_pull = (time.perf_counter() - t0) * 1000
        assert ack == {"action": "done"}

        # 8. Next press with unchanged iOS pasteboard hash -> instant done, NO conflict!
        assert post_json("check", {"kind": "image", "hash": ios_readback_hash, "mode": "sync"}) == {
            "action": "done"
        }

        # 9. Omarchy copies large transparent PNG (>1.5MB) -> preserves PNG alpha!
        big_alpha_png = make_image("PNG", (1800, 1200), alpha=True)
        assert len(big_alpha_png) > images.WIRE_PNG_THRESHOLD
        put(big_alpha_png, "image/png")
        chk6 = post_json("check", {"kind": "image", "hash": ios_readback_hash, "mode": "sync"})
        assert chk6["action"] == "download"
        st, mime, dl_alpha = pull_bin(chk6["id"])
        assert st == 200 and mime == "image/png" and dl_alpha == big_alpha_png
        ios_alpha_hash = sha256(b"ios-alpha")
        assert post_json("ack", {"hash": ios_alpha_hash}) == {"action": "done"}

        # 10. Both changed (conflict) -> instant menu with ZERO upload, Use Omarchy never uploads!
        put(b"conflict desktop", "text/plain")
        new_phone_hash = sha256(b"brand-new-phone-photo")
        chk7 = post_json("check", {"kind": "image", "hash": new_phone_hash, "mode": "sync"})
        assert chk7["action"] == "choose"
        # Stale revision rejected
        put(b"changed again", "text/plain")
        assert post_json(
            "check",
            {"kind": "image", "hash": new_phone_hash, "mode": "pull", "revision": chk7["revision"]},
        ) == {"action": "error"}
        # Fresh choose -> Use Omarchy
        chk8 = post_json("check", {"kind": "image", "hash": new_phone_hash, "mode": "sync"})
        assert chk8["action"] == "choose"
        chosen = post_json(
            "check",
            {"kind": "image", "hash": new_phone_hash, "mode": "pull", "revision": chk8["revision"]},
        )
        assert chosen == {"action": "copy", "text": "changed again"}

        # 11. Chunked binary upload works + corrupt bytes rejected
        small_jpg = make_image("JPEG", (200, 150))
        h_small = sha256(small_jpg)
        chk9 = post_json("check", {"kind": "image", "hash": h_small, "mode": "sync"})
        assert chk9["action"] == "upload"
        assert push_bin(small_jpg, h_small, chk9["revision"], chunked=True) == {"action": "done"}

        # Corrupt / invalid inputs rejected
        bad = sha256(b"not an image")
        check = post_json("check", {"kind": "image", "hash": bad})
        assert push_bin(b"not an image", bad, check["revision"]) == {"action": "error"}
        assert push_bin(screenshot, h_shot) == {"action": "error"}
        put(b"newer", "text/plain")
        assert push_bin(screenshot, bad, check["revision"]) == {"action": "error"}
        assert bridge.read_text() == b"newer"
        st_bad, _, _ = pull_bin("nonexistent")
        assert st_bad == 404

        conn.close()
        server.shutdown()
        print("All v2 fast binary + Wayland tests passed!")
        print(f"  Text pull (1 req):              {t_txt:6.1f} ms")
        print(
            f"  PNG screenshot push (raw bin):  {t_shot_push:6.1f} ms ({len(screenshot) / 1024:.0f} KB)"
        )
        print(f"  Unchanged image re-tap:         {t_noop:6.1f} ms (0 B uploaded)")
        print(
            f"  12MP JPEG push (vips->Wayland): {t_12mp_push:6.1f} ms ({len(photo_jpg) / 1e6:.2f} MB JPEG)"
        )
        print(f"  Pull text while phone has img:  {t_pull_txt:6.1f} ms (0 B uploaded)")
        print(
            f"  2K desktop PNG -> phone JPEG:   {t_big_pull:6.1f} ms ({len(big_png) / 1e6:.2f} MB -> {len(dl_bytes) / 1e6:.2f} MB)"
        )


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        os.environ.update(
            XDG_RUNTIME_DIR=directory,
            WLR_BACKENDS="headless",
            WLR_RENDERER="pixman",
            WLR_LIBINPUT_NO_DEVICES="1",
        )
        for k in ("DISPLAY", "WAYLAND_DISPLAY", "SWAYSOCK", "WAYLAND_SOCKET"):
            os.environ.pop(k, None)
        config = root / "config"
        config.write_text("xwayland disable\nseat seat0 fallback true\n")
        sway = subprocess.Popen(["sway", "-c", str(config)], stderr=subprocess.DEVNULL)
        try:
            sockets = []
            for _ in range(50):
                sockets = [p for p in root.glob("wayland-*") if p.is_socket()]
                if sockets:
                    break
                time.sleep(0.1)
            assert sockets
            os.environ["WAYLAND_DISPLAY"] = str(sockets[0])
            run(root)
        finally:
            sway.terminate()
            sway.wait(timeout=5)
