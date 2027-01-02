# Paper plugin technical notes

Read-only technical reference documenting how the EvosLabs Paper companion plugin is built and operated. Source code and documentation are provided for transparency and inspection only — see [LICENSE](../LICENSE) (All Rights Reserved — Read-Only).

## Compilation and runtime target

- **Bytecode target:** Java 21 (`--release 21`, class-file major version 65)
- **Plugin descriptor:** `plugin.yml` with `api-version: "1.21"` and `softdepend: [Skript]`
- **Oldest compile target:** Paper `1.21-R0.1-SNAPSHOT` and Skript `2.9.0`
- **Forward compile gate:** Paper `26.3.build.278-stable` and Skript `2.17.2`
- **Bundled dependency:** Gson `2.14.0` is relocated to `com.evoslabs.plugin.libs.gson` in the shadow jar. Paper and Skript are `compileOnly` and never shaded.
- **Website:** <https://evoslabs.dev/>

See `README.md` for the verified live compatibility table — only rows that passed the live verification matrix are listed as supported.

## Descriptor choice

The plugin uses `plugin.yml` rather than `paper-plugin.yml` so it stays compatible across Paper 1.21.x and 26.x without Paper-experimental classloader isolation or Brigadier-only command registration. `api-version` matches the oldest supported Paper line (`"1.21"`).

## Threading

- Skript API calls (`ScriptLoader`, loaded scripts, unload/load) run on the main server thread.
- HTTP requests, SHA-256 hashing, backup copies, and file writes run on async worker tasks.
- When Skript asynchronous script loading is enabled (`script loader thread size` > 0), `ModernSkriptBridge` returns immediately with a `ReloadHandle` whose future completes after Skript finishes loading.
- When Skript asynchronous loading is disabled (`script loader thread size` = 0), Skript itself parses synchronously on the main thread.
- Folia is not supported; the plugin assumes a main server thread.

## Outbound WebSocket console

- **Outbound only:** the plugin connects to `/v1/servers/console` over WSS (or loopback WS for local tests). The bearer token is sent in the `Authorization` header, never in a URL.
- **Identity and ordering:** every boot gets a new random `bootId`; sequenced frames carry a monotonic per-boot `seq`. The hello handshake uses `seq = 0` and reports `oldestRetainedSeq`, `nextSeq`, and `droppedFrames` so reconnect backfill can replay retained frames with their original sequence numbers.
- **Ring buffer:** `console.ring_capacity` bounds unacknowledged outbound frames. When full, the oldest frame is dropped and counted as a gap. Server `ack` frames advance a cumulative sequence watermark.
- **Heartbeat and batching:** heartbeats run every `console.heartbeat_ms`; console lines are batched by `console.batch_lines` or `console.batch_ms`. Lines pass through the in-plugin redactor and persisted drop rules, and plugin-internal loggers are skipped.
- **Lease epochs and idempotent commands:** inbound command frames must match the active boot id and server-issued lease epoch. A command id is persisted as `started` before dispatch, so duplicates, poll-fallback replays, late frames on an old socket, and restarts never execute the same command twice. A stale lease rejection does not poison the command id.
- **Poll fallback:** while the WebSocket handshake is not active, a periodic HTTP poll carries lease updates, commands, acks, and rules through the same lease-fenced, idempotent command service.
- **Command classification:** `CommandClassifier` unwraps nested `execute ... run <command>` wrappers token-by-token (quoted text is never a wrapper), classifies the inner command into tiers 1/2/3, and escalates any command using a Minecraft selector outside message text to tier 3.
- **Persisted rules:** `plugins/EvosLabs/console-state.json` stores the last accepted lease epoch, up to 1024 processed command ids, and console drop rules. The `bootId`, sequence counter, and outbound ring are per-process and are not persisted.

## HTTP and security

- Uses Java's built-in `java.net.http.HttpClient`.
- Requires HTTPS for all API URLs except explicit loopback test hosts (`127.0.0.1`, `localhost`, `::1`).
- Never sends bearer tokens over non-loopback plain HTTP.
- Stores `plugins/EvosLabs/server-token` with owner-only permissions where supported by the OS and never logs it.

## Skript integration

- Scripts managed by EvosLabs live strictly under `plugins/Skript/scripts/<folder>` (default `evoslabs`).
- Files outside that folder are never read, modified, or deleted.
- Reload uses Skript's `ScriptLoader` directly (no `/sk reload all`).
- The reflective probe in `SkriptBridgeFactory` validates every referenced class, method, field, and return shape before selecting `ModernSkriptBridge`, failing explicitly with `UnsupportedSkriptException` if a required API is missing.

### Full-reload predicate

In `SyncPlanner.java`:

```java
boolean majorityChanged = reload.size() > 5 && reload.size() * 2 > remote.size();
boolean fullReload = forceFullReload || skriptChanged || majorityChanged;
```

Absent `forceFullReload` or a Skript version change:

| Changed / total managed | `majorityChanged` |
| --- | --- |
| 4 / 4 | `false` |
| 5 / 5 | `false` |
| 6 / 6 | `true` |
| 6 / 10 | `true` |

## Testing

- Unit tests run on both Java 21 and Java 25 via `./gradlew --no-daemon clean check build`.
- Artifact gate: `python3 scripts/verify_artifact.py build/libs/EvosLabs-0.1.0-SNAPSHOT.jar`.
- Live verification matrix uses the plugin-local loopback mock backend and `scripts/live_verify.py --all` (triggered manually via `.github/workflows/live.yml`).

## Gotchas

- Never use `/reload` or `Bukkit.reload()`; restart the server cleanly.
- Keep `paper-api` and `Skript` as `compileOnly`.
- Permissions default to `op` explicitly in `plugin.yml`.
- Use Adventure `Component` rather than legacy `ChatColor`.
