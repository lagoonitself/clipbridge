# Clipbridge

Copy text or a picture on Windows or Mac and paste it on another connected computer or an unlocked Android phone. Clipbridge uses Tailscale. One computer hosts the connection for one phone and any invited Windows or Mac computers.

| Direction | What you do after setup |
| --- | --- |
| Windows ↔ Mac | Copy on one computer and paste on the other |
| Windows, Mac or Linux ↔ Android | Enable **Clipbridge Automatic Sync** once, then copy on either device and paste on the other |
| Windows, Mac or Linux ↔ iPhone | Run Clipbridge Fast on the phone, optionally with the Action Button |

The Windows, Mac and Android apps are experimental. Linux on Wayland supports the phone flows. The browser transfer page remains available for manual transfers.

**Automatic sharing includes passwords, screenshots and verification codes.** A new copy can overwrite unsent content. Only link trusted personal devices. Close the desktop host to stop sharing. See [privacy and revocation](SECURITY.md).

## Downloads

[Windows x64 installer](https://github.com/lagoonitself/clipbridge/releases/download/desktop-v0.1/Clipbridge-Windows-x64-Setup.exe) · [Mac with Apple silicon](https://github.com/lagoonitself/clipbridge/releases/download/desktop-v0.1/Clipbridge-macOS-Apple-Silicon.dmg) · [Mac with Intel](https://github.com/lagoonitself/clipbridge/releases/download/desktop-v0.1/Clipbridge-macOS-Intel.dmg) · [Android APK](https://github.com/lagoonitself/clipbridge/releases/download/android-v0.1/Clipbridge.apk)

These prereleases include the required application libraries. The Windows installer is unsigned and the Mac apps lack Developer ID signing and notarization. Your operating system may warn or block installation. See the [desktop release notes](https://github.com/lagoonitself/clipbridge/releases/tag/desktop-v0.1).

## Before you start

Install [Tailscale](https://tailscale.com/download) on all devices and sign in to the same network. Allow the phone and invited computers to reach the host on TCP 8732 through Tailscale. Keep the computer awake and logged in. No router port forwarding is needed.

Choose your computer below. Linux users and developers running from source should clone this repository and open a terminal in its root directory. After scanning the QR, follow the [Android](#android) or [iPhone](#iphone) steps.

## Windows and Mac

On Windows, run the downloaded installer and open Clipbridge from Start. On Mac, open the disk image, drag Clipbridge into Applications and launch it there. Check **Apple menu → About This Mac** if you’re unsure which download to use. An Apple M-series chip means Apple silicon.

Choose **Connect a phone**, select the phone by name and Tailscale IP, then scan the QR within 15 minutes. After pairing once, reopening Clipbridge starts sharing immediately with live connection status. Use **Show setup QR** to reopen pairing, minimize the window while sharing, and close the app to stop. Click **Forget all devices** in the window to revoke saved keys or switch modes.

For [computer-to-computer sync](#automatic-windows-and-mac-sync), you can skip phone setup.

<details>
<summary>Optional developer setup from source</summary>

Install Python 3.12 and check that `tailscale status` works. On Mac, the launcher also checks the standard Tailscale app location. On Windows, run in PowerShell.

```powershell
py -3.12 -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements-desktop.txt
.\.venv\Scripts\python.exe host.py
```

On Mac, run in Terminal.

```bash
python3.12 -m venv .venv
.venv/bin/python -m pip install -r requirements-desktop.txt
.venv/bin/python host.py
```

Select your phone by name and Tailscale IP. Scan the QR within 15 minutes. Minimize the window and keep the terminal open while sharing. Closing the window stops access. On subsequent launches, run just the last command. Use **Show setup QR** to reopen setup. To change phones or revoke a key, close the host, repeat the launch command with `--reset` appended, then launch again.

</details>

### Automatic Windows and Mac sync

1. Pick one computer as the host. Choose **Connect a phone** if you want a phone too, or **Host computers only** (from source, append `--desktop-only`).
2. Check the other computer’s Tailscale IPv4. On the host, click **Invite a computer for automatic sync** and select that exact IP.
3. Within two minutes open Clipbridge on the invited computer and choose **Join a computer** (from source, append `--join`). Enter the host’s Tailscale IPv4. Continue choosing **Join a computer** on subsequent launches. Repeat for additional computers.
4. Keep both windows running. Wait for **Sharing new copies automatically** and copy a new item on either computer. Try pasting after a second or two. A paired Android phone with automatic receive enabled follows the host too.

Connecting establishes a baseline. Existing contents are left in place. The latest distinct item wins between polls. If two computers change before a poll, Clipbridge leaves both copies in place. Copy a different item and then the one you want to share. To remove all saved pairings, reopen the host and choose **Forget all devices** (from source, append `--reset`). Reset previously joined clients before pairing again.

## Linux on Wayland

Use an active Wayland session with clipboard data control and systemd user services. Developed on Omarchy/Hyprland and tested with headless Sway. X11 and stock GNOME are outside the tested setup.

On Omarchy or Arch Linux, install the dependencies from a terminal inside your desktop session.

```bash
sudo pacman -S --needed git python python-pillow wl-clipboard qrencode tailscale libnotify libvips
sudo systemctl enable --now tailscaled
tailscale status
```

If you are signed out, run `sudo tailscale up` and follow the sign-in link. For other distributions see [Tailscale’s Linux guide](https://tailscale.com/docs/install/linux). Clipbridge uses the system Python 3 interpreter with Pillow 10.1 or newer. The `vips` and `notify-send` commands are optional.

From the repository directory, run `./clipbridge install` as your regular desktop user. Select your phone by name and Tailscale IP. Scan the QR within 15 minutes. Run `./clipbridge pair` for a fresh link. You can close the terminal after setup.

## Android

### Android app (Android 10 or newer)

1. Install [Clipbridge.apk](https://github.com/lagoonitself/clipbridge/releases/download/android-v0.1/Clipbridge.apk) on your phone. [Build instructions](docs/development.md#android-build) are available for a fresh checkout. Keep Tailscale connected.
2. Scan the computer’s setup QR and tap **Open in Clipbridge Android app** to pair in one tap (or copy the private `/sync/` URL, paste it into Clipbridge, and tap **Pair computer**).
3. **Recommended — True hands-free two-way sync via Shizuku (no root, catches 100% of copies):**
   - Install [Shizuku](https://shizuku.rikka.app/download/) and start it on-device via **Wireless Debugging** (no computer needed on Android 11+).
   - Open Clipbridge and tap **Authorize Shizuku (1 tap)**.
   - Clipbridge runs a lightweight Shell (UID 2000) clipboard monitor that receives real OS clipboard change events with zero focus stealing, keeps your keyboard, and syncs copies to your computer in under 250 ms. It also automatically grants fallback permissions so syncing can continue after a reboot.
4. **Optional reboot fallback — Accessibility Service (no Shizuku required):**
   - On Android 13 or newer, tap **Open App Info (Allow restricted settings)** in Clipbridge, then tap **⋮ → Allow restricted settings**.
   - Tap **Enable Accessibility fallback** and turn on **Clipbridge Automatic Sync** in Accessibility Settings.
   - Stands down automatically whenever Shizuku is running, and takes over seamlessly after a reboot until Shizuku is started again.
5. **Alternative — Standalone ADB shell daemon (no Shizuku app):**
   - You can also launch the same UID 2000 monitor directly over ADB:
     ```bash
     adb shell 'APK=$(pm path io.clipbridge.android | sed "s/^package://"); CLASSPATH="$APK" app_process /system/bin io.clipbridge.android.ShellClipDaemon "<your-sync-url>" &'
     ```
6. **Manual & Share options:** You can also use **Send to computer** in the text-selection toolbar (`PROCESS_TEXT`), the Android Share sheet, the Quick Settings tile, or the home-screen widget.

Android [restricts background clipboard reads to the focused app, default keyboard, or shell](https://developer.android.com/about/versions/10/privacy/changes#clipboard-data). Clipbridge uses Shizuku's Shell (UID 2000) monitor as its primary hands-free engine and keeps the hardened Accessibility Service as an automatic fallback. Sensitive copies (passwords/OTPs marked `EXTRA_IS_SENSITIVE` on Android 13+) are skipped by default and can be toggled in Clipbridge preferences.

### Android browser option

Tap **Open Android browser page** and bookmark the page that opens. Keep that bookmark private. It contains a long-lived key. Close the setup tab.

- **Phone to computer** — Paste text into the page and tap **Send text**, or choose a picture and tap **Send picture**. This replaces the computer clipboard. Paste in your desktop app.
- **Computer to phone** — Copy text or an image on the desktop and tap **Receive from computer**. Tap **Copy text** or select the text and copy manually. Press and hold a picture to copy or save it, depending on your browser.

The page works in the foreground. It does not monitor the phone clipboard or resolve conflicts automatically.

## iPhone

Open the setup page in Safari. The signed shortcut uses English media type names. Other languages may need edits.

1. Tap **Copy private URL** on the setup page. This is the address containing `/sync/`. Keep it private.
2. Tap **Download Clipbridge Fast**. Open the downloaded shortcut from Safari’s Downloads or the Files app.
3. Tap **Set Up Shortcut**. Paste the complete private URL into the **Text** field and tap **Add Shortcut**. The download link and the QR link will not work in this field.
4. Open **Settings → Action Button**, swipe to **Shortcut**, tap **Choose a Shortcut**, and select **Clipbridge Fast**. [Apple’s instructions](https://support.apple.com/guide/shortcuts/run-shortcuts-with-the-action-button-apdfea15680b/ios) show the controls. Without an Action Button, tap Clipbridge Fast in Shortcuts.
5. Close the setup page. The saved shortcut keeps working after the QR expires. You only need to pair again if you change devices, reset the key, or lose the saved URL.

### Try the shortcut

| Copy | Run on iPhone | Paste |
| --- | --- | --- |
| Copy a test word in your desktop browser | Hold the Action Button. Allow clipboard and network access when prompted. If asked, tap **Use Omarchy**. | In iPhone Notes, tap **Paste**. |
| Copy a different sentence in Notes | Hold the button. Choose **Use iPhone** if asked. | In a desktop text editor, press **Ctrl+V** or **⌘V**. |
| Copy one photo or screenshot | Hold the button and wait for the shortcut to finish. | Paste in an app that accepts images. |

“Use Omarchy” means keep the computer clipboard, including on Windows and Mac. To send an image from your computer, use **Copy Image** or take a screenshot to the clipboard. Copying a file path is different.

## Optional Linux status app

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

- iPhone sends PNG and JPEG directly when recognized. Other image types use JPEG quality 0.85. The desktop converts incoming JPEG to PNG before writing to the clipboard.
- The desktop sends existing JPEGs and small PNGs directly. Opaque PNGs above 1,500,000 bytes use JPEG quality 88. Transparent PNGs retain transparency. JPEG conversion is lossy. There is no intentional resizing.
- One still image per transfer. Limits are 1 MiB for UTF-8 text, 32 MiB per image on the wire, 50 million pixels and 64 MiB for the desktop PNG. An image may exceed a limit after conversion. No video or general file sync.

## Maintain your Linux installation

From the repository directory, run `./clipbridge status` to check connectivity. Run `git pull --ff-only` followed by `./clipbridge install` to update the service while keeping the pairing. Install a new shortcut only when an update calls for it.

`./clipbridge uninstall` removes the user service and keeps pairing state. Use `./clipbridge uninstall --purge` instead to delete the local pairing and fingerprints too. Remove the shortcut on the phone separately. For the optional Qt app see [removal instructions](docs/troubleshooting.md#remove-the-status-app).

[Privacy and trust model](SECURITY.md) · [Developer guide](docs/development.md) · [MIT license](LICENSE)
