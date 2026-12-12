# Development

The executable at the repository root manages installation. The separate Qt binary is optional. Run the following from the repository root as a regular user.

```bash
# Arch, after installing the README dependencies
sudo pacman -S --needed sway
tests/run
desktop/bin/test
```

The Linux suite uses synthetic clipboard fixtures, an isolated headless Sway compositor and loopback HTTP. It also runs the installer with a temporary home, mocked Tailscale and mocked systemctl. The Qt suite runs offscreen. Local timings exclude iOS conversion and the real network.

## Windows and Mac installers

Run **Desktop packages** from GitHub Actions on the commit to release. The workflow builds a per-user Inno Setup installer for Windows x64 and separate disk images for Apple silicon and Intel. It runs the clipboard tests and launches each packaged app with `--smoke-test` to check QR setup and bundled files. The test uses a temporary pairing ticket and needs no Tailscale account.

Download the three workflow artifacts and extract them before publishing. Verify that the workflow commit matches the release tag and compare the public installer hashes to the original files. The current workflow produces unsigned Windows installers and ad hoc signed Mac apps without notarization.

## Android build

On Linux with a JDK 17 on PATH, `zip` and the Android SDK, set `ANDROID_HOME` and install SDK platform 35 and build tools 35.0.0. Run `android/build-apk`. It compiles the Java sources and resources, aligns the APK, and signs and verifies `android/build/Clipbridge.apk`. The local testing key is generated in `~/.android/clipbridge-local.p12`. Keep it private for future updates. This build is for personal testing.

Run `android/tests/run` with Pillow and the JDK on PATH for the Java transport test against the Python host. It does not need a device. On a real phone, test automatic receive after lock and unlock, Stop, text and image paste, widget and tile sends, and reconnect after a Tailscale interruption.

## Windows, Mac and Android

Install `requirements-desktop.txt` in a virtual environment. Run `python tests/portable.py` on an isolated desktop. **This test replaces the system clipboard.** Set `QT_QPA_PLATFORM=offscreen` to use a virtual clipboard instead. The test uses a temporary pairing ticket and loopback server.

`host.py` opens a listener directly on the selected Tailscale address. The HTTP workers call `linux/qt_clipboard.py` through queued Qt signals. The Android page uses the same authenticated sync URL with `X-Op: send` (POST raw UTF-8 text or image) and `X-Op: receive` (GET text, picture or 204 when empty). These explicit operations skip shortcut conflict resolution.

## How the Linux and iPhone transfer works

1. The user socket binds at login. systemd passes the listener to the service on first contact. The server checks the source IP, host and pairing key.
2. The shortcut sends a check request containing text or an image fingerprint. Linux compares both sides to their previous keyed fingerprints. If both changed, a menu resolves the conflict before uploading an image.
3. Text travels in JSON. Images use binary upload or a staged download with a short-lived ID. After copying a downloaded image the phone sends a fingerprint of its local representation. The desktop stores separate fingerprints so conversion does not force another upload.

## Shortcut provenance

[ClipbridgeFast.cherri](../linux/ClipbridgeFast.cherri) is the editable [Cherri](https://cherrilang.org/) source. The bundled signed shortcut has SHA-256:

```
161c76e90a5bf76f5bc9d4c11ccf4f708feda94eeb7e5833bb9f96e82e8e52e7
```

Use `cherri linux/ClipbridgeFast.cherri --skip-sign` to inspect the unsigned workflow. Generated UUIDs can differ. iOS requires signing to import the file. Only sign a blank template. Never upload a personalized shortcut to a signing service.

## Before releasing

Test a clean install with a new pairing. Confirm both directions with Unicode text, an opaque photo and a transparent screenshot. Check a conflict and a repeat press. Reconnect Tailscale, log out and back in, then repeat a sync without opening the app. Check the signed artifact’s import question and network actions before changing the checksum.

## Credits

The Qt shell, theme integration and initial test harness use the Omarchy application templates by David Heinemeier Hansson under the MIT license. The iOS workflow was compiled with Cherri and the blank template was signed through RoutineHub HubSign.
