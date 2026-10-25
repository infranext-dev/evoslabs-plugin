# EvosLabs Paper Plugin

The official Paper server plugin for **EvosLabs** ([evoslabs.dev](https://evoslabs.dev/)).
It links one Minecraft server to one EvosLabs project, writes the project's Skript
files into the right folder, and reports the real reload result back to the
dashboard and the agent.

- **Author:** EvosLabs
- **Website:** <https://evoslabs.dev/>
- **Source:** <https://github.com/infranext-dev/evoslabs-plugin>

## Requirements

| Requirement | Version |
| --- | --- |
| Server | Paper 26.3 or newer (or a compatible fork with `api-version: 26.3`) |
| Java | 25 |
| Skript | 2.7 – 2.17+ (optional for linking, required to load scripts) |

The plugin compiles against Paper 26.3 and Skript 2.17.1. Neither is shaded into
the jar. On Skript 2.11+ the plugin uses `ScriptLoader` directly, which gives
per-script unload/load and structured errors. On older Skript it falls back to
the same `/sk reload` command an admin would type, and errors are read from the
console.

## Install

1. Download `EvosLabs-<version>.jar` from
   [Releases](https://github.com/infranext-dev/evoslabs-plugin/releases).
2. Put it in the server's `plugins/` folder.
3. Install Skript if it is not already installed.
4. Restart the server.

On first start the plugin creates `plugins/EvosLabs/config.yml`. The default
`api.url` is the production API. Change it only for staging or local work.

## Link a project

1. Open the project in EvosLabs and find **Server** in the Overview panel.
2. Click **Link with server**. A single-use code valid for ten minutes appears.
3. Run the generated command in the server console or as an operator:

   ```
   /evos link ABC1-DEF2
   ```

4. The plugin sends the server's fork, Minecraft version, Skript version, and
   installed plugin names. EvosLabs compares them with the project manifest and
   shows warnings for Skript missing, version drift, fork drift, and missing
   addons.

Each project has at most one server. Linking again replaces the old link and
revokes its token. The server token is stored in
`plugins/EvosLabs/server-token` and is never shown in chat or logs; EvosLabs
stores only its SHA-256 hash.

## Commands

| Command | Description |
| --- | --- |
| `/evos link <code>` | Pair this server with the project that generated the code |
| `/evos status` | Show the link, live versions, and manifest drift |
| `/evos sync` | Queue a sync now instead of waiting for a dashboard action |
| `/evos unlink` | Revoke the link; scripts already on disk are left in place |
| `/evos reload` | Reload `config.yml` and restart the poll timer |

Permission: `evoslabs.admin` (default: op). Alias: `/evoslabs`.

## How a sync works

The backend is authoritative for project content. The plugin never trusts a
local file timestamp to decide what changed.

1. The plugin fetches a snapshot: every project path plus its SHA-256 content
   hash and revision.
2. It compares three hashes per path:
   - `remote` — the current workspace content;
   - `disk` — what is actually in `plugins/Skript/scripts/evoslabs`;
   - `state` — the last content the plugin wrote and the last content Skript
     successfully loaded (     `plugins/EvosLabs/sync-state.json`).
3. Only paths whose remote hash differs from the written hash are written, and
   only paths that are new, changed, missing from Skript's loaded set, or had a
   failed load are reloaded.
4. Files deleted from the project are deleted from the managed folder and
   unloaded from Skript.
5. If Skript's version changed, or more than half of the managed scripts changed,
   the plugin reloads every managed script in one batch instead of one by one.
6. After the reload it waits briefly for `on load` errors, then posts the
   diagnostics — file, line, severity, message — to EvosLabs.

The state file keeps `writtenHash` and `loadedHash` separate. A script whose
reload failed keeps its old `loadedHash`, so the next sync retries just that
script and leaves its clean neighbours alone. If the state file is lost, the
plugin compares against the files on disk and reloads rather than overwriting
them silently.

The dashboard's **Load on server and fix errors** action is the one deliberate
full reload: it reloads every managed script so an error in an unchanged script
is caught too. The agent's normal `loadOnServer` calls write and reload only the
changes.

Local edits to a managed file are copied to
`plugins/EvosLabs/backups/<timestamp>/` before the workspace version is written.
Files outside `plugins/Skript/scripts/evoslabs` are never read, rewritten, or
deleted.

## Configuration

```yaml
api:
  url: "https://api.evoslabs.dev"

sync:
  folder: "evoslabs"          # under plugins/Skript/scripts
  poll_interval_seconds: 5
  verify_window_ms: 1500      # how long to collect on-load errors
  auto_reload: true

server_name: ""               # dashboard label; empty uses the server name
```

The folder must be a single path segment; traversal values fall back to
`evoslabs`.

## Build

```bash
./gradlew build
```

The jar is `build/libs/EvosLabs-<version>.jar`. A local build uses the
`0.1.0-SNAPSHOT` version unless one is supplied:

```bash
./gradlew build -Pversion=1.2.3
```

Java 25 is required; Gradle 9.1 or newer is needed for the Java 25 toolchain.
The wrapper is checked in.

### Live test server

```bash
./gradlew runServer
```

This downloads Paper 26.3 and Skript 2.17.1 into `run/`, installs the plugin, and
starts the server. Point `config.yml` at a local backend running with
`MOCK_AGENT=1` to exercise the full link and sync flow.

## Release

Releases are tag-driven. Pushing a `v*` tag runs the `Release` workflow, builds
with the tag as the Gradle version, runs the tests, verifies that `plugin.yml`
contains that version, writes a `.sha256`, and creates a GitHub Release with
both files attached.

```bash
git tag v1.0.0
git push origin v1.0.0
```

The tag must be `vMAJOR.MINOR.PATCH` (a pre-release suffix is allowed). The
workflow is `.github/workflows/release.yml`; ordinary builds run on every push
and pull request through `.github/workflows/build.yml`.

## Project layout

```
src/main/java/com/evoslabs/plugin/
  api/       HTTP client and the backend's JSON types
  command/   /evos and tab completion
  config/    config.yml parsing and bounds
  link/      pairing, token storage, server fingerprint, warnings
  log/       console capture and diagnostic attribution
  skript/    Skript context, modern and legacy reload bridges
  sync/      snapshot diff, atomic file writes, poller, job runner
  util/      JSON, hashing, atomic files
src/test/java/  unit tests for the planner, path guard, and warnings
```

## Design notes

- The server never accepts an inbound connection. It polls outbound HTTPS every
  five seconds, which works behind NAT and without opening a port.
- One job per server is enforced with a Firestore transaction on the backend and
  an in-process guard in the plugin; two polls cannot run the same sync twice.
- Skript work runs on the server thread. HTTP, hashing, and file writes run
  asynchronously. Results are handed back with
  `Bukkit.getScheduler().runTask(...)`.
- Console capture uses a bounded JUL handler, so a broken script that logs in a
  loop cannot exhaust memory.
- Folia is not supported; the plugin assumes a main server thread.
