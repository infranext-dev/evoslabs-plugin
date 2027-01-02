# V2 Batch 02 — WebSocket Console Verification Report

- **Base:** `ad238657b3bd6716a6253b208cb18b52a126eb31` (main after PR #4 merge; verified before work)
- **Branch:** `feat/v2-batch02-websocket-console`
- **Implementation head:** `035b13b858bc270c7a82519706b841d0c5b47335`
- **Scope:** outbound WebSocket console, heartbeat/batching, bounded ring buffer with `bootId` + `seq`, lease-epoch fencing, idempotent command processing, HTTP poll fallback, persistence rules, command classification with wrapper unwrapping and selector tier-3, reconnect backfill, false-positive fixtures, Java 21 + 25 tests. PR only; no merge, tag, or release.

## Delivered

- **Outbound WebSocket transport (`console.ConsoleTransport`, `JdkConsoleTransport`, `ConsoleUrls`):** JDK `HttpClient` WebSocket client only; no inbound ports. HTTPS maps to WSS; plain WS is limited to loopback hosts. Bearer token is sent in the `Authorization` header, never in the URL. Only `https`/`wss` (or explicit loopback) is accepted.
- **Session identity and sequencing (`ConsoleSession`, `OutboundRingBuffer`):** each boot gets a random `bootId`; sequenced frames carry a monotonic per-boot `seq`. The hello handshake uses `seq = 0` and reports `oldestRetainedSeq`, `nextSeq`, and `droppedFrames` so backfill replay preserves original sequence numbers. Heartbeats consume sequence numbers but are not retained; console batches and command acks are retained.
- **Heartbeat and batching:** periodic heartbeat timer (`console.heartbeat_ms`), console line batching by line count (`console.batch_lines`) or timer (`console.batch_ms`). Console capture is bounded, skips plugin-internal loggers, applies persisted drop rules, and passes through the batch01 redactor when configured.
- **Lease epochs:** the server assigns the lease in `hello_ack` or the poll-fallback response. Lease epochs are persisted monotonically; a lower epoch is rejected. Inbound commands must match the active `bootId` and active lease epoch. Stale leases are acknowledged as `rejected_lease` and never executed.
- **Idempotent commands (`ConsoleCommandService`, `ConsoleStateStore`):** a command id is persisted as `started` before dispatch. Duplicate frames, duplicates across reconnects, duplicates delivered by both WebSocket and poll fallback, in-flight duplicates, and duplicates after a restart return `duplicate` and never re-invoke the executor. A stale-lease rejection does not poison the command id. Enforcement-gate denials, executor failures, and successes are stored with the id.
- **Poll fallback (`ConsoleService`, `EvosApiClient.pollConsole`, `postConsoleAck`):** while the WebSocket handshake is not active, a periodic HTTP poll carries lease updates, commands, acks, policies/rules, and outbound seq acknowledgement. Both transports feed the same command service and idempotency table.
- **Persist rules:** `plugins/EvosLabs/console-state.json` persists the last accepted lease epoch, up to 1024 processed command ids (marked before dispatch), and console drop rules. `bootId`, the sequence counter, and the outbound ring are per-process and are not persisted. Corrupt state is quarantined and starts clean; bad persisted regex rules fail safe without dropping all lines.
- **Command classification (`CommandClassifier`):** token-based parser that strips leading `/` and `minecraft:`/`bukkit:` command prefix for classification, unwraps nested `execute ... run <command>` wrappers (up to 8 levels), classifies the inner command into tier 1 read / tier 2 mutate / tier 3 destructive, and escalates any selector (`@a`, `@e`, `@p`, `@r`, `@s`, `@n`, with optional `[...]`) outside message text to tier 3. Quoted text is never treated as a wrapper or selector; message bodies in `say`, `broadcast`, `me`, `tell`, `msg`, `w`, `tellraw`, `title` are excluded appropriately.
- **Wiring:** `EvosLabsPlugin` creates and starts the console service when `console.enabled` is true, dispatches accepted commands on the main server thread through `Bukkit.dispatchCommand` from the console sender, and closes the console service on disable. New config keys are clamped in `PluginSettings`; the previous 7-argument constructor remains for compatibility.
- **False-positive fixtures:** `src/test/resources/console/classification-fixtures.tsv` has 68 command fixtures: 36 safe false-positive rows (quoted wrappers/selectors, message text, lookalike command names, read commands) and 32 dangerous true-positive rows (unwrapped wrappers, selectors, privileged/destructive commands).

## Verification (observed locally)

- `JAVA_HOME=<JDK 25> ./gradlew --no-daemon -Dorg.gradle.java.installations.paths=<JDK 21>,<JDK 25> clean check build`: **BUILD SUCCESSFUL**.
  - `testJava21`: 362 tests, 0 failures, 0 errors, 0 skipped.
  - `testJava25`: 362 tests, 0 failures, 0 errors, 0 skipped.
  - `compileForwardJava` (Paper 26.3 / Skript 2.17.2) passed.
  - `test` also ran: 362 tests, 0 failures.
- New suites: `CommandClassifierTest`, `ConsoleCommandServiceTest`, `ConsoleLogStreamTest`, `ConsoleServiceTest`, `ConsoleSessionTest`, `ConsoleStateStoreTest`, `ConsoleUrlsTest`, `OutboundRingBufferTest`, `ConsoleSettingsTest` — all passed on Java 21 and Java 25.
- `python3 scripts/verify_artifact.py build/libs/EvosLabs-0.1.0-SNAPSHOT.jar`: **OK: artifact contract satisfied**.
- Python gates (`test_verify_artifact.py`, `test_live_mock_backend.py`, `test_b5_a6.py`, `test_b5_evidence.py`): **185 tests OK**.

## Unverified / not run

- No live Paper server run and no live backend WebSocket endpoint: the JDK WebSocket transport handshake/frames were exercised through the injectable transport boundary, not against a real socket server; reconnect, backfill, and command dispatch were not observed on a real Paper server.
- The new HTTP poll-fallback routes (`/v1/servers/console/poll`, `/v1/servers/console/ack`) were verified with an in-process fake API only, not against a live backend.
- No real `Bukkit.dispatchCommand` execution of workspace commands was observed; main-thread dispatch wiring compiles and is unit-covered at the command-service seam.
- No crash/kill test across a real process restart; persisted lease/dedupe/rules behavior was verified by reopening the state store in-process.
- `/evos reload` keeps the existing console service and its startup endpoint/timing values; only the API client and token supplier are dynamic. A full console reconfiguration still requires a server restart.
