# Development

The executable at the repository root manages installation. The separate Qt binary is optional. Run the following from the repository root as a regular user.

```bash
# Arch, after installing the README dependencies
sudo pacman -S --needed sway
tests/run
desktop/bin/test
```

The Linux suite uses synthetic clipboard fixtures, an isolated headless Sway compositor and loopback HTTP. It also runs the installer with a temporary home, mocked Tailscale and mocked systemctl. The Qt suite runs offscreen. Local timings exclude iOS conversion and the real network.

## How a transfer works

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
