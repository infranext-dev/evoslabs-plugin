# V2 Batch 01 — Enforcement and Redaction Verification Report

- **Base:** `9625a5c9f042f56e3027c62bedc1d47e10ef287a`
- **Implementation head:** `a68039a` (branch `feat/v2-batch01-enforcement-redaction`)
- **Scope:** plugin enforcement surface, in-plugin redaction, encrypted vault, write validation, and circuit breaker. PR only; no merge, tag, or release.

## Delivered

- **Access scope (`enforce.AccessScope`):** canonical server-root paths; rejects absolute paths, backslashes, NUL, traversal segments, empty/`.` segments, symlink components, and real paths outside the root. Writes: `plugins/**` except `plugins/EvosLabs/**`, `server.properties`, `config/paper-global.yml`, `config/paper-world-defaults.yml`, `bukkit.yml`, `spigot.yml`, `commands.yml`, `permissions.yml`, `help.yml`, `world/datapacks/**`, and per-world `*/paper-world.yml`. Reads: `logs/**`, `crash-reports/**`, `whitelist.json`, `ops.json`, `banned-players.json`, `banned-ips.json`, `usercache.json`, `eula.txt`. Never readable or writable: world data (except the write-allowed exceptions), `libraries/**`, `versions/**`, `cache/**`, `.paper-remapped/**`. Sensitive files (`permissions.yml`, `commands.yml`, datapack functions) are tier-raised.
- **Jar writes:** generic `file.write`/`file.delete` of `.jar` is denied; jar access is allowed only through `JAR_WRITE_MARKETPLACE`, `JAR_WRITE_DEPLOY`, or `JAR_DELETE` under `plugins/**` outside `plugins/EvosLabs/**`.
- **Startup loading:** `plugin.yml` declares `load: STARTUP`.
- **Circuit breaker (`enforce.CircuitBreaker`):** 10 jar operations, 30 commands, 5 privilege actions, and 3 restarts per rolling server-hour, with persisted state in `plugins/EvosLabs/enforcement-breaker.json` so a restart does not reset the restart budget.
- **Typed `secret.set` (`enforce.Operation.SecretSet`):** validates key/value, stores the value in the encrypted vault through `VaultSecretSink`, returns only a placeholder, and never includes the value in decisions or `toString`.
- **Redaction (`redact.Redactor`):** five layers in-plugin — key-name values, known formats, JDBC/webhook/rcon, high-entropy hex (fixed thresholds: length ≥32, Shannon entropy ≥3.0 bits/char, ≥8 distinct chars, repeated-pattern rejection), and IPv4/IPv6 player IPs. Each occurrence gets a fresh UUID placeholder (`__EVOS_SECRET_<uuid>__`) with no secret hash, prefix, or oracle.
- **Encrypted vault (`redact.EncryptedVault`):** AES-256-GCM with a random 32-byte key in `secret-vault.key` (owner-only permissions where POSIX is supported); path + placeholder are AEAD associated data; ciphertext persists in `secret-vault.dat`; restore survives re-open; cross-file and tampered entries fail closed.
- **Write validation (`redact.WriteValidator`, `redact.PatchEditor`):** multiset validation rejects malformed, unknown, moved/duplicated, and cross-file placeholders; patch edits are preferred over full replacements; accepted content restores to plaintext for disk.
- **Metadata-only:** files whose secret character ratio exceeds 40% return metadata only (no content and no placeholders).
- **Wiring:** `EvosLabsPlugin` initializes the vault, redactor, validator, and enforcement gate with persisted breaker state.

## Verification (observed locally)

- `./gradlew --no-daemon clean check build` with JDK 21 and JDK 25 toolchains: **BUILD SUCCESSFUL**.
  - `testJava21`: 328 tests, 0 failures, 0 errors, 0 skipped.
  - `testJava25`: 328 tests, 0 failures, 0 errors, 0 skipped.
  - `compileForwardJava` (Paper 26.3 / Skript 2.17.2) passed.
- New suites: `AccessScopeTest`, `CircuitBreakerTest`, `EnforcementGateTest`, `RedactorTest`, `EncryptedVaultTest`, `WriteValidatorTest`, `RedactionGauntletTest` — all passed on both JDK 21 and JDK 25.
- **500-fixture gauntlet** (`src/test/resources/redaction/gauntlet.tsv`, generated deterministically by `scripts/generate_redaction_gauntlet.py`): 400 secret fixtures across key-name, known formats, entropy hex, JDBC/webhook/rcon, IP, and mixed multi-line content; 100 false-positive fixtures. Observed: **100% recall (400/400)** including round-trip restore, and **0 false positives (100/100 preserved)**. Gate: recall ≥99.5%.
- **Traversal/symlink tests:** absolute paths, `..`, backslashes, NUL, empty/`.` segments, symlinked file and directory components rejected; never-scope paths rejected for read and write.
- `python3 scripts/verify_artifact.py build/libs/EvosLabs-0.1.0-SNAPSHOT.jar`: **OK: artifact contract satisfied**.
- Python gates (`test_verify_artifact.py`, `test_live_mock_backend.py`, `test_b5_a6.py`, `test_b5_evidence.py`): **PASS**.

## Unverified / not run

- No live Paper server run for this batch: the `load: STARTUP` descriptor change and plugin wiring were not observed on a real server; the live-verification harness (`scripts/live_verify.py`) was not run.
- No end-to-end exercise of the vault key/data files across a real server restart; persistence and tamper behavior were verified in-process with temporary directories.
- No B2+ network protocol or socket operation surface exists in this base, so enforcement/redaction is exposed as library and plugin wiring only; request/response transport, pending-op replay, and backend egress wiring are not part of this batch.
- No additional live compatibility rows were claimed beyond the existing verified matrix.
