# Public Release Readiness Report

- **Date:** 2026-12-25
- **License update:** 2026-12-27 — replaced the original MIT license with the EvosLabs Source-Available License (All Rights Reserved — Read-Only). See [LICENSE](../../LICENSE).
- **Branch:** `prep/public-and-1.21-support`
- **Artifact:** `build/libs/EvosLabs-0.1.0-SNAPSHOT.jar`
- **Artifact SHA-256:** `c1d0ac23567cf17fea4bb590ab1d14f5c1b5202e4e7810ceeff2bbabf194e826`

## Automated Verification Summary

| Check | Result |
| --- | --- |
| `./gradlew --no-daemon clean check build` | PASS (Java 21 compile, Paper 26.3 forward compile, shadowJar) |
| JUnit `test` | 288 passed, 0 failed, 0 errors, 0 skipped |
| JUnit `testJava21` | 288 passed, 0 failed, 0 errors, 0 skipped |
| JUnit `testJava25` | 288 passed, 0 failed, 0 errors, 0 skipped |
| `scripts/verify_artifact.py` | PASS (`api-version: "1.21"`, major 65, relocated Gson, no shaded Paper/Skript) |
| Live matrix (`1.21` async/sync, `1.21.4` async, `1.21.11` async, `26.3` async) | PASS — see [live-smoke.md](live-smoke.md) |
| Legacy bridge removal | `LegacySkriptBridge.java`, `modernApi()`, and `SkriptPaths.skriptName()` removed after oldest row passed |

## Public Repository Files

- Added MIT `LICENSE` (`Copyright (c) 2026 EvosLabs (Infranext)`).
- Added `SECURITY.md` directing reports to GitHub Private Vulnerability Reporting.
- Deleted `docs/evoslabs-context.md` from the branch. (History was not rewritten; note that deleting a file on a branch does not remove it from earlier commits.)
- Rewrote `README.md` and `docs/paper-dev-notes.md` with verified requirements, compatibility rows, outbound-only design, commands, permissions, full-reload predicate/boundaries, data sent, and checksum verification.
- Updated `.gitignore` to ignore `__pycache__/`, `*.pyc`, `.env*`, `server-token`, `sync-state.json*`, and `backups/`.
- Updated `.github/workflows/build.yml` (Java 21 & 25, exact shadow jar path, artifact gate, Python tests), `.github/workflows/release.yml` (Java 21 & 25, artifact verification, checksum install instructions), and added manual `.github/workflows/live.yml`.

## Pre-Public Owner Actions

1. Review and merge the draft PR to `main`.
2. Tag and push a release (for example `v0.2.0`) to trigger `.github/workflows/release.yml`.
3. Enable **GitHub Private Vulnerability Reporting** in repository security settings.
4. Confirm whether the repository history (which previously held `docs/evoslabs-context.md`) is acceptable before switching visibility from private to public.
