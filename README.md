# EvosLabs Paper Plugin

The official Paper server plugin for **EvosLabs** ([evoslabs.dev](https://evoslabs.dev/)).
It links one Minecraft server to one EvosLabs project, writes the project's Skript
files into a dedicated folder, and reports real reload diagnostics back to the
workspace and the agent.

- **Author:** EvosLabs
- **Website:** <https://evoslabs.dev/>
- **Source:** <https://github.com/infranext-dev/evoslabs-plugin>
- **License:** [MIT](LICENSE)

## Verified Compatibility

One jar (`api-version: "1.21"`, Java 21 bytecode) runs across all rows below.
Every row listed here passed the automated live verification matrix on the
released plugin build:

| Paper | Java (Runtime) | Skript | Mode Tested | Result |
| --- | --- | --- | --- | --- |
| 1.21 (build 130) | 21 | 2.9.0 | Async (`1`) & Sync (`0`) | Pass |
| 1.21.4 (build 232) | 21 | 2.10.0 | Async (`script loader thread size: 1`) | Pass |
| 1.21.11 (build 133) | 21 | 2.17.2 | Async (`script loader thread size: 1`) | Pass |
| 26.3 (build 278) | 25 | 2.17.2 | Async (`script loader thread size: 1`) | Pass |

Paper and Skript are `compileOnly` dependencies and are never bundled into the
jar. Gson `2.14.0` is relocated inside the jar so runtime behavior does not
depend on the server's bundled version.

- **Not supported:** Folia (the plugin assumes a single main server thread).
- **Not claimed:** Spigot, Bukkit, Purpur, or intermediate Paper/Skript versions
  not listed in the table above.
- **Synchronous Skript loading:** when `script loader thread size: 0` is set in
  Skript's `config.sk`, Skript itself executes script parsing synchronously on
  the server thread.

## Install

1. Download `EvosLabs-<version>.jar` and `EvosLabs-<version>.jar.sha256` from
   [Releases](https://github.com/infranext-dev/evoslabs-plugin/releases).
2. Verify the download checksum:

   ```bash
   sha256sum -c EvosLabs-<version>.jar.sha256
   ```

3. Put `EvosLabs-<version>.jar` in the server's `plugins/` folder.
4. Install Skript if it is not already installed.
5. Restart the server.

On first start the plugin creates `plugins/EvosLabs/config.yml`. The default
`api.url` is `https://api.evoslabs.dev`. Plain HTTP is refused for non-loopback
addresses; bearer tokens are never sent over unencrypted remote HTTP.

## Link a project

1. Open the project in EvosLabs and find **Server** in the Overview panel.
2. Click **Link with server**. A single-use pairing code appears (valid briefly).
3. Run the command in the server console or as an operator:

   ```
   /evos link ABC1-DEF2
   ```

4. The plugin sends the server's implementation name (fork), Minecraft version,
   Skript version, and installed plugin names so EvosLabs can flag missing
   Skript, version drift, fork drift, or missing addons.

Each project pairs with at most one server. Linking again replaces the previous
link and revokes its token. The token is stored locally in
`plugins/EvosLabs/server-token` with owner-only permissions where supported by
the OS and is never printed to chat or logs. The EvosLabs API stores only its
SHA-256 hash.

## Commands

| Command | Description |
| --- | --- |
| `/evos link <code>` | Pair this server with the project that generated the code |
| `/evos status` | Show the link, live versions, and manifest drift |
| `/evos sync` | Queue a sync now instead of waiting for a dashboard action |
| `/evos unlink` | Revoke the link; scripts already on disk are left in place |
| `/evos reload` | Reload `config.yml` and restart the poll timer (rejected while a sync or link operation is active) |

Permission: `evoslabs.admin` (default: `op`). Alias: `/evoslabs`.

## How sync works

The EvosLabs project is authoritative for script content. Sync never relies on
local file timestamps.

1. The plugin fetches a snapshot containing each project path, SHA-256 content
   hash, and revision.
2. For each path it compares:
   - `remote` — current project content;
   - `disk` — what is inside `plugins/Skript/scripts/evoslabs`;
   - `state` — the last `writtenHash` and `loadedHash` recorded in
     `plugins/EvosLabs/sync-state.json`.
3. Only changed paths are written, and only new, changed, missing-from-memory,
   or previously failed scripts are reloaded.
4. Files deleted from the project are removed from the managed folder and
   unloaded via Skript's `ScriptLoader` (never `/sk reload all`).
5. A failed script keeps its previous `loadedHash`, so the next sync retries it
   without needlessly reloading clean scripts.
6. Local edits to a managed file are backed up to
   `plugins/EvosLabs/backups/<timestamp>/` before overwrite or deletion.
7. Files outside `plugins/Skript/scripts/evoslabs` are never read, rewritten, or
   deleted.
8. Diagnostics (file, line, severity, message) are returned to EvosLabs.

### Full-reload rule

A full reload of all managed scripts occurs when a full reload is explicitly
requested, when the installed Skript version changes, or when the majority
predicate matches:

```java
boolean majorityChanged = reload.size() > 5 && reload.size() * 2 > remote.size();
```

Absent an explicit full-reload request or Skript version change:

| Changed / total managed | Full reload? |
| --- | --- |
| 4 / 4 | No |
| 5 / 5 | No |
| 6 / 6 | Yes |
| 6 / 10 | Yes |

## Data sent to EvosLabs

- **Link/status/poll:** server fork label, Minecraft version, Skript version (if
  present), plugin version, and installed plugin names (for addon checks).
- **Sync results:** per-script status (`loaded`, `unchanged`, `backed_up`,
  `removed`, `failed`), bounded reload diagnostics (file, line, severity,
  message), and timing metadata.
- **Not sent:** full server logs, player data, world files, or files outside
  `plugins/Skript/scripts/<folder>`.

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

server_name: ""               # dashboard label; empty uses the server implementation name
```

The folder must be a single path segment; traversal values fall back to
`evoslabs`.

## Build and test

Building compiles main sources against Paper `1.21-R0.1-SNAPSHOT` and Skript
`2.9.0` with Java 21 bytecode (`--release 21`), forward-compiles against pinned
Paper `26.3.build.278-stable` and Skript `2.17.2`, and runs unit tests on both
Java 21 and Java 25 toolchains.

```bash
./gradlew --no-daemon clean check build
python3 scripts/verify_artifact.py build/libs/EvosLabs-0.1.0-SNAPSHOT.jar
```

To run with a custom release version:

```bash
./gradlew --no-daemon build -Pversion=1.2.3
```

### Live verification harness

The plugin includes a self-contained loopback live-verification harness (run
manually via `.github/workflows/live.yml` or locally):

```bash
./gradlew --no-daemon build live1_21 live1_21_4 live1_21_11 live26_3
PYTHONDONTWRITEBYTECODE=1 python3 scripts/live_verify.py --all
```

## Releases

Releases are tag-driven (`vMAJOR.MINOR.PATCH`). Pushing a `v*` tag triggers
`.github/workflows/release.yml`, which builds the shadow jar with the tag
version, verifies the artifact contract, writes a `.sha256` checksum, and
attaches both files to the GitHub Release.

## Security

See [SECURITY.md](SECURITY.md) for private vulnerability reporting and safe log
redaction guidance.

## Design notes

- **Outbound-only:** the plugin polls over HTTPS every 5 seconds with no inbound
  port, SFTP, FTP, or RCON.
- **No overlapping jobs:** the API enforces one active job per server and the
  plugin guards execution locally while continuing routine heartbeat polls.
- **Threading:** Skript calls run on the server main thread; HTTP, hashing, and
  file writes run asynchronously.
- **Bounded capture:** console capture uses a bounded handler so a noisy script
  cannot exhaust memory.
