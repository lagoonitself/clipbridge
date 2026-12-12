# First run and everyday use on Linux and iPhone

For Windows, Mac or Android see the [cross-platform setup guide](../README.md).

## Pair once

```mermaid
sequenceDiagram
    actor You
    participant L as Linux
    participant P as iPhone
    You->>L: Connect both devices to Tailscale and run ./clipbridge install
    L-->>You: List iOS and Android peers
    You->>L: Select your iPhone
    L-->>You: Show a setup QR valid for 15 minutes
    You->>P: Scan with Camera and open Safari
    P->>L: Open private setup page over Tailscale
    L-->>P: Show sync URL and signed shortcut download
    You->>P: Copy URL, add shortcut, paste URL in Text
    You->>P: Assign Clipbridge Fast to the Action Button
    You->>L: Close the terminal
```

The QR opens a setup page. The URL **inside** the page is the one saved in Shortcuts. Do not paste the browser address or the shortcut download link.

## Sync on demand

```mermaid
flowchart TD
    A[Copy on either device] --> B[Hold Action Button or run Clipbridge Fast]
    B --> C{Which clipboard changed?}
    C -->|Only iPhone| D[Update Linux clipboard]
    C -->|Only Linux| E[Update iPhone clipboard]
    C -->|Both differ| F{Choose the source}
    F -->|Use iPhone| D
    F -->|Use Omarchy| E
    C -->|Already synced| G[No change needed]
    D --> H[Paste in a compatible app]
    E --> H
    G --> H
```

On the first sync there may be two different items and no shared history. Choose the device with the item you just copied. Selecting a source replaces the other clipboard. Once the shortcut finishes, paste normally.

[Start installation](../README.md#1-prepare-linux) · [Fix a problem](troubleshooting.md)
