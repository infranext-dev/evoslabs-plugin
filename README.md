# EvosLabs Companion Plugin

The official Paper server companion plugin for **EvosLabs** ([evoslabs.dev](https://evoslabs.dev/)).

It connects one Minecraft server to one EvosLabs workspace, syncs generated Skript files into a dedicated managed folder, and sends reload diagnostics back to your workspace — with no SFTP, FTP, RCON, or open inbound ports.

- **Author:** EvosLabs (Infranext)
- **Website:** <https://evoslabs.dev/>
- **Official Releases:** <https://github.com/infranext-dev/evoslabs-plugin/releases/tag/v0.2.0>
- **License:** [Source-Available — All Rights Reserved (Read-Only)](LICENSE)

> **Why is this repository public?**
> So you can read the code and verify exactly what runs on your server before installing it. This repository is **not open source** — you may read the source and run official, unmodified release JARs with EvosLabs, but you may not copy, modify, redistribute, or reuse the code. See [LICENSE](LICENSE).

## Compatibility

One release JAR (`api-version: "1.21"`, Java 21 bytecode) is tested across all rows below:

| Paper | Java Runtime | Skript | Tested Mode | Result |
| --- | --- | --- | --- | --- |
| 1.21 (build 130) | 21 | 2.9.0 | Async (`1`) & Sync (`0`) | Pass |
| 1.21.4 (build 232) | 21 | 2.10.0 | Async (`1`) | Pass |
| 1.21.11 (build 133) | 21 | 2.17.2 | Async (`1`) | Pass |
| 26.3 (build 278) | 25 | 2.17.2 | Async (`1`) | Pass |

- Paper and Skript are **not** bundled in the JAR.
- Gson `2.14.0` (Apache-2.0) is bundled and relocated to avoid version conflicts.
- **Not supported:** Folia (single main server thread assumed).
- **Not claimed:** Spigot, Bukkit, Purpur, or unlisted Paper/Skript combinations.

## Install

1. Download `EvosLabs-<version>.jar` and `EvosLabs-<version>.jar.sha256` from the [official releases page](https://github.com/infranext-dev/evoslabs-plugin/releases).
2. Verify the checksum before installing:

   ```bash
   sha256sum -c EvosLabs-<version>.jar.sha256
   ```

3. Place `EvosLabs-<version>.jar` into your server's `plugins/` folder.
4. Make sure **Skript** is installed.
5. Restart your server (avoid `/reload`).

On first launch, the plugin generates `plugins/EvosLabs/config.yml` pointing to `https://api.evoslabs.dev`. Non-loopback plain HTTP URLs are refused — bearer tokens are never sent unencrypted over the network.

## Link Your Server

1. Open your project in EvosLabs and find **Server** in the **Overview** panel.
2. Click **Link with server** to generate a short-lived, single-use pairing code.
3. Run the pairing command in your server console or as an operator:

   ```
   /evos link ABC1-DEF2
   ```

4. The plugin reports your server fork label, Minecraft version, Skript version, plugin version, enabled plugin names and versions, and whether a known permission plugin (or Vault permission provider) is present, so EvosLabs can detect missing Skript, version drift, missing addons, and choose a command shape that matches the server.

One project links to at most one server. Re-linking replaces the previous link and revokes its token. The plaintext token stays locally in `plugins/EvosLabs/server-token` (owner-only permissions where supported) and is never printed to chat or logs; the EvosLabs API stores only its SHA-256 hash.

## Commands

| Command | Purpose |
| --- | --- |
| `/evos link <code>` | Pair this server with the EvosLabs project for that code |
| `/evos status` | Show link state, live server versions, and manifest drift |
| `/evos sync` | Queue a sync immediately |
| `/evos unlink` | Unlink this server (existing scripts on disk stay untouched) |
| `/evos reload` | Reload `config.yml` and restart the poll timer (blocked during an active sync/link) |

- **Permission:** `evoslabs.admin` (default: `op`)
- **Alias:** `/evoslabs`

## How Sync Works

Your EvosLabs workspace is the source of truth for script content. Sync compares SHA-256 hashes (never local file timestamps):

1. Fetches a snapshot of project script paths, content hashes, and revisions.
2. Compares `remote` content, local `disk` content inside `plugins/Skript/scripts/evoslabs`, and last recorded `writtenHash` / `loadedHash` in `plugins/EvosLabs/sync-state.json`.
3. Writes only changed files and reloads only new, modified, missing-from-memory, or previously failed scripts.
4. Removes deleted project scripts from the managed folder and unloads them via Skript's `ScriptLoader` (never `/sk reload all`).
5. Backs up local edits inside the managed folder to `plugins/EvosLabs/backups/<timestamp>/` before overwriting or deleting.
6. Never reads, modifies, or deletes files outside `plugins/Skript/scripts/<folder>`.
7. Returns bounded reload diagnostics (file path, line, severity, message) back to EvosLabs.

A full reload of all managed scripts happens when explicitly requested, when the installed Skript version changes, or when more than 5 scripts and more than half of all managed scripts change in one sync.

## Data Sent & Not Sent

- **Sent on link, and on a poll only when server state changed:** server fork label, Minecraft version, Skript version (if installed), plugin version, installed plugin names (for addon compatibility checks), enabled plugin names and versions (for example `LuckPerms 5.4.7`), and a boolean stating whether a known permission plugin or a registered Vault permission provider is present. Unchanged heartbeats send no server info, so the 5-second poll stays small and the backend keeps the last reported state.
- **Not sent:** default-player capabilities. Bukkit does not expose reliable default permission rules for vanilla commands, so the plugin omits this field instead of guessing.
- **Sent on sync:** per-script status (`loaded`, `unchanged`, `backed_up`, `removed`, `failed`), bounded reload diagnostics (file, line, severity, message), timing metadata, and after a Skript reload the names of commands registered in the server's command map. The command list is registration proof only; the plugin never runs a command to probe it.
- **Sent on the outbound WebSocket console (when enabled and linked):** bounded server console lines on a redacted WebSocket stream, heartbeats, and command acknowledgements. Each frame carries a per-boot id and sequence number. Console commands from the workspace are lease-fenced and idempotent; duplicate or late frames are never executed twice. If the socket is unavailable, polling carries the console command fallback.
- **Never sent:** full server logs, player names, IP addresses, chat, world data, or any files outside `plugins/Skript/scripts/<folder>`.

See the [EvosLabs Privacy Policy](https://evoslabs.dev/privacy) and [Terms of Service](https://evoslabs.dev/terms) for full details.

## Configuration

```yaml
api:
  url: "https://api.evoslabs.dev"

sync:
  folder: "evoslabs"          # single folder segment under plugins/Skript/scripts
  poll_interval_seconds: 5
  verify_window_ms: 1500
  auto_reload: true
  reload_timeout_ms: 60000    # clamped to 1000..300000

console:
  enabled: true               # outbound WebSocket console while linked
  heartbeat_ms: 15000         # clamped to 1000..120000
  batch_ms: 250               # clamped to 50..10000
  batch_lines: 50             # clamped to 1..400
  ring_capacity: 512          # clamped to 16..4096 unacknowledged frames

server_name: ""               # optional label; empty uses server implementation name
```

`sync.folder` must be a single path segment; invalid traversal values fall back to `evoslabs`.

## Security & Design Guarantees

- **Outbound-only polling:** HTTPS polling every 5 seconds — no inbound ports, SFTP, FTP, or RCON required.
- **Single-flight sync:** only one sync job runs at a time per server while heartbeats continue.
- **Main-thread safety:** Skript API calls execute on the main server thread; HTTP, hashing, and disk I/O run asynchronously.
- **Bounded logging:** console capture is bounded so noisy scripts cannot exhaust memory.

Report suspected security vulnerabilities privately — see [SECURITY.md](SECURITY.md).

## Technical Reference & Verification

- **Architecture notes (read-only):** [docs/paper-dev-notes.md](docs/paper-dev-notes.md)
- **Live compatibility verification report:** [docs/verification/live-smoke.md](docs/verification/live-smoke.md)
- **Release readiness record (`v0.2.0`):** [docs/verification/public-release-report.md](docs/verification/public-release-report.md)

## License

Copyright (c) 2026 EvosLabs (Infranext). **All rights reserved.**

This repository is source-available for **viewing and security auditing only**. You may download and run official, unmodified release JARs solely to connect your Minecraft server(s) to EvosLabs. Copying, modifying, distributing, sublicensing, selling, creating derivative works, or reusing the code for other or competing services is prohibited without prior written permission. See [LICENSE](LICENSE) for full terms.

For licensing inquiries, contact `support@evoslabs.dev`.
