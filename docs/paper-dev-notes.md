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
