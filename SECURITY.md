# Privacy and security

Clipbridge shares a sensitive system resource. Pair only a phone and desktop you control.

## What crosses the network

The shortcut runs when invoked. For text it sends the iPhone clipboard to Linux to decide which side changed, even when you want to receive text. For images it first sends a SHA-256 fingerprint. When the phone needs to upload an image, the shortcut sends the binary file. Existing image files can include location and other metadata. Consider clearing sensitive clipboard content before syncing.

The service binds to one Tailscale IPv4 address and accepts the configured phone’s Tailscale source address. Sync requires the random key in the URL. HTTP travels inside the [encrypted Tailscale connection](https://tailscale.com/kb/1504/encryption). Safari may label the page “Not Secure” because the application itself does not use HTTPS. Do not expose the listener through a proxy, public tunnel or router forwarding rule. Restrict tailnet access to the paired phone where possible.

The service can read and replace the clipboard while the desktop session is available, including potentially while the screen is locked. A compromised phone with the pairing key could do the same. To pause access, run `systemctl --user stop clipbridge.socket clipbridge.service`. Resume with `systemctl --user start clipbridge.socket`.

## What is stored

- `~/.local/state/clipbridge/` contains device addresses, a private key, keyed clipboard fingerprints and a short-lived setup ticket. The setup page reveals the sync URL to the selected phone for 15 minutes. Opening a new pairing session invalidates the previous ticket, not the long-term key.
- The desktop keeps a small image cache in memory. Download identifiers expire after two minutes. Cached bytes can remain until replaced or the process stops. Optional libvips uses temporary private files, normally under /dev/shm.
- Logs include operation type, timing, transfer size and error locations. Application logging omits clipboard contents and request URLs. System clipboard managers, terminal scrollback, browser history, backups and iCloud Shortcuts sync have their own retention settings.

**Never publish your configured shortcut, pairing QR, private URL or a screenshot of its first Text field.** The signed shortcut here has a blank URL. RoutineHub HubSign signed the generic template. Signing is not part of normal syncing.

If a key leaks or you replace a phone, run `./clipbridge uninstall --purge` and then `./clipbridge install`. Replace the phone shortcut’s first Text field with the new sync URL. Remove stale shortcuts and revoke lost devices in Tailscale.

Report security issues privately through GitHub’s **Security → Report a vulnerability** option when available. Never attach a live key or private clipboard data.
