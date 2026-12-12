# Clipbridge

Copy text or a picture on your iPhone or Wayland desktop, hold the iPhone Action Button once, then paste on the other device. Clipbridge runs on your Linux computer and uses Apple Shortcuts over Tailscale. You can close the terminal and the optional status window after setup.

**One button press per transfer.** The shortcut checks what changed when you run it. If both devices have new content, you decide which copy to keep.

[See the user flow](docs/flow.md) · [Install on Linux](#1-prepare-linux) · [Set up iPhone](#2-connect-your-iphone) · [Test both directions](#4-try-it) · [Troubleshooting](docs/troubleshooting.md) · [Privacy](SECURITY.md)

## Before you start

- One Linux desktop running Wayland with clipboard data control, systemd user services and an active graphical session. Developed on Omarchy/Hyprland. Automated clipboard tests use headless Sway. X11 and stock GNOME are outside the tested setup.
- One iPhone with Shortcuts, Camera and Tailscale. An Action Button is convenient but optional. The shortcut uses English media type names. Other phone languages may need edits.
- Both devices signed into the same Tailscale network, with the phone allowed to reach the desktop on TCP 8732. No router port forwarding. Different Wi-Fi networks and mobile data work when both devices are reachable through Tailscale.

## 1. Prepare Linux

On Omarchy or Arch Linux, install the dependencies from a terminal inside your desktop session.

```bash
sudo pacman -S --needed git python python-pillow wl-clipboard qrencode tailscale libnotify libvips
sudo systemctl enable --now tailscaled
tailscale status
```

If you are signed out, run `sudo tailscale up` and follow the sign-in link. For other distributions see [Tailscale’s Linux guide](https://tailscale.com/docs/install/linux). Clipbridge uses the system Python 3 interpreter with Pillow 10.1 or newer. The `vips` and `notify-send` commands are optional.

## 2. Connect your iPhone

Install [Tailscale](https://apps.apple.com/app/id1470499037), sign in to the same network and turn it on. Keep the phone nearby and unlocked.

Back on Linux, run the following **as your regular user**.

```bash
git clone https://github.com/lagoonitself/clipbridge.git
cd clipbridge
./clipbridge install
```

Select your iPhone by number. Check its device name and Tailscale IP before confirming. The installer starts a user service and shows a private setup QR code. Scan it with the iPhone Camera and open the page in Safari. The link expires after 15 minutes. Run `./clipbridge pair` to get a fresh link if needed.

## 3. Add Clipbridge Fast

1. Tap **Copy private URL** on the setup page. This is the address containing `/sync/`. Keep it private.
2. Tap **Download Clipbridge Fast**. Open the downloaded shortcut from Safari’s Downloads or the Files app.
3. Tap **Set Up Shortcut**. Paste the complete private URL into the **Text** field and tap **Add Shortcut**. The download link and the QR link will not work in this field.
4. Open **Settings → Action Button**, swipe to **Shortcut**, tap **Choose a Shortcut**, and select **Clipbridge Fast**. [Apple’s instructions](https://support.apple.com/guide/shortcuts/run-shortcuts-with-the-action-button-apdfea15680b/ios) show the controls. Without an Action Button, tap Clipbridge Fast in Shortcuts.
5. Close the setup page. The saved shortcut keeps working after the QR expires. You only need to pair again if you change devices, reset the key, or lose the saved URL.

## 4. Try it

| Copy | Run on iPhone | Paste |
| --- | --- | --- |
| Copy a test word in your Linux browser | Hold the Action Button. Allow clipboard and network access when prompted. If asked, tap **Use Omarchy**. | In iPhone Notes, tap **Paste**. |
| Copy a different sentence in Notes | Hold the button. Choose **Use iPhone** if asked. | In a Linux text editor, press **Ctrl+V**. |
| Copy one photo or screenshot | Hold the button and wait for the shortcut to finish. | Paste in an app that accepts images. |

“Use Omarchy” means keep the Linux clipboard, even on another distribution. To send an image from Linux, use **Copy Image** or take a screenshot to the clipboard. Copying a file path is different. Keep Linux awake and logged in. The listener starts with your graphical session and the sync process starts on demand.

## Optional status app

![Clipbridge status window showing Ready to sync](docs/status.png)

On Arch, build the Qt status window separately. It checks Tailscale and the listener. It does not need to stay open.

```bash
sudo pacman -S --needed base-devel cmake qt6-base qt6-declarative qt6-svg
desktop/bin/build
cmake --install desktop/build --prefix "$HOME/.local"
```

Open **Clipbridge** in your launcher. Your session needs `~/.local/bin` in PATH. Press **Space** to refresh, **?** for help, and **Q** to close.

## Image quality and limits

Clipbridge Fast checks an image fingerprint before transferring the file. A repeat press with an unchanged image can skip the upload. Transfer time depends on the image, Shortcuts and the network.

- iPhone sends PNG and JPEG directly when recognized. Other image types use JPEG quality 0.85. Linux converts incoming JPEG to PNG for Wayland.
- Linux sends existing JPEGs and small PNGs directly. Opaque PNGs above 1,500,000 bytes use JPEG quality 88. Transparent PNGs retain transparency. JPEG conversion is lossy. There is no intentional resizing.
- One still image per transfer. Limits are 1 MiB for UTF-8 text, 32 MiB per image on the wire, 50 million pixels and 64 MiB for the desktop PNG. An image may exceed a limit after conversion. No video or general file sync.

## Maintain your installation

From the repository directory, run `./clipbridge status` to check connectivity. Run `git pull --ff-only` followed by `./clipbridge install` to update the service while keeping the pairing. Install a new shortcut only when an update calls for it.

`./clipbridge uninstall` removes the user service and keeps pairing state. Use `./clipbridge uninstall --purge` instead to delete the local pairing and fingerprints too. Remove the shortcut on the phone separately. For the optional Qt app see [removal instructions](docs/troubleshooting.md#remove-the-status-app).

[Privacy and trust model](SECURITY.md) · [Developer guide](docs/development.md) · [MIT license](LICENSE)
