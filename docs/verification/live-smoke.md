# Live Smoke Verification Report

- **Date:** 2026-12-25
- **Branch:** `prep/public-and-1.21-support`
- **Artifact:** `build/libs/EvosLabs-0.1.0-SNAPSHOT.jar`
- **Artifact SHA-256:** `c1d0ac23567cf17fea4bb590ab1d14f5c1b5202e4e7810ceeff2bbabf194e826`
- **Harness:** `scripts/live_verify.py` (plugin-local loopback mock server, isolated fresh run directories, pinned official Paper and Skript artifacts, in-memory canary redaction)

## Matrix Results

Every row below ran against the exact final legacy-free shadow jar above:

| Paper | Build | Java | Skript | Mode | Long-Load Duration | Heartbeats While Pending | Result |
| --- | ---: | ---: | --- | --- | ---: | ---: | --- |
| 1.21 | 130 | 21 | 2.9.0 | Async (`size: 1`) | 24.94s | 12 | PASS (47/47) |
| 1.21 | 130 | 21 | 2.9.0 | Sync (`size: 0`) | n/a (sync mode) | n/a | PASS (36/36) |
| 1.21.4 | 232 | 21 | 2.10.0 | Async (`size: 1`) | 27.64s | 13 | PASS (47/47) |
| 1.21.11 | 133 | 21 | 2.17.2 | Async (`size: 1`) | 29.04s | 14 | PASS (47/47) |
| 26.3 | 278 | 25 | 2.17.2 | Async (`size: 1`) | 26.14s | 12 | PASS (47/47) |

## Checks Exercised Per Row

- Pinned Paper and Skript artifact SHA-256 and size verification against official metadata
- Clean plugin enable on expected bytecode/descriptor (`api-version: "1.21"`, Java 21 class major 65)
- `/evos link <code>` (single-use pairing code), `/evos status`, and server fingerprint reporting
- Initial sync writing and loading `valid.sk`, `local-edit.sk`, and `delete.sk`
- Modern `ScriptLoader` selection marker (`EvosLabs Skript bridge=modern`)
- Content update (`valid.sk` v1 → v2)
- Local edit backup before overwrite (`plugins/EvosLabs/backups/`)
- Deleted script removal and unload without touching `unmanaged.sk` or running `/sk reload all`
- Broken script diagnostics (`path="broken.sk"`, `line=6`)
- Idle `/evos reload` accepted
- `/evos unlink` revokes token hash server-side and deletes local `server-token`
- Zero pairing-code or bearer-token canary leaks across raw and redacted consoles, mock results, and emitted evidence
- Async rows only: dedicated `long.sk` server (`33,945` lines / `769,977` bytes), monotonic marker duration >15s, exact busy-reload rejection while pending, `>= 2` routine heartbeats while pending, no early result, no watchdog stall, and exactly one final result after quiescence

## Notes

- Internal retained-entry and pre-dedupe diagnostic collection counts are excluded per the 2026-12-25 amendment in `docs/design/2026-12-24-public-and-1.21-support-design.md`.
- Only the four Paper/Skript rows above are claimed as supported. Folia, Spigot, Bukkit, Purpur, and untested intermediate versions are not claimed.
- On Skript with `script loader thread size: 0`, Skript executes script parsing synchronously on the main thread by design.
