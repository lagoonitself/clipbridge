# Troubleshooting

Run commands from the cloned repository, inside your graphical session.

```bash
./clipbridge status
systemctl --user status clipbridge.socket
journalctl --user -u clipbridge.service -n 20 --no-pager
```

An active socket and an idle service are normal before the first sync. “Ready to sync” checks the listener and Tailscale status. It cannot verify the key saved on your phone.

| Symptom | What to do |
| --- | --- |
| No iPhone listed | Open Tailscale on both devices. Confirm that the iPhone appears in `tailscale status` on Linux. Check device approval and tailnet policy. |
| QR expired or Safari cannot connect | Run `./clipbridge pair`. Keep Tailscale on. The phone must be allowed to reach the laptop’s Tailscale IPv4 on TCP 8732. Check the firewall and Tailscale incoming connection settings. Do not expose a public port. |
| No URL Specified or key mismatch | Run `./clipbridge pair` and tap **Copy private URL** on the new page. In Shortcuts tap **•••** on Clipbridge Fast. Replace the entire first **Text** field with the copied URL. It should contain `/sync/`. No reinstall needed. |
| It sends the wrong way | Confirm Settings → Action Button points to Clipbridge Fast. When both sides changed, select the source you want to keep. Identical content cannot register as a new copy. |
| Dynamic Island seems stuck | Tap it to check for a conflict menu or permission request. Wait for the current upload to finish before retrying. Run the shortcut directly from Shortcuts to see prompts. |
| A photo becomes a filename | Choose **Copy Photo** or **Copy Image**. Use Clipbridge Fast. For localized iOS labels, check the Get Type comparisons in the shortcut. Test with one small screenshot. |
| Clipboard unavailable | Run `wl-paste --list-types`. If it cannot connect to Wayland, check that the compositor supports data control and the user manager has WAYLAND_DISPLAY. Run `systemctl --user import-environment WAYLAND_DISPLAY` and `systemctl --user restart clipbridge.service` in a desktop terminal. |
| A new phone or new Tailscale address | Follow [key rotation](../SECURITY.md). An ordinary Wi-Fi change does not require this. |

## Remove the status app

If installed with the README’s prefix, remove just the four files listed below. This leaves the sync service alone.

```bash
rm -f ~/.local/bin/clipbridge ~/.local/share/applications/clipbridge.desktop \
  ~/.local/share/icons/hicolor/scalable/apps/clipbridge.svg ~/.local/share/licenses/clipbridge/LICENSE
```
