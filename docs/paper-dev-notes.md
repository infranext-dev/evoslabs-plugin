# Paper plugin development notes

Working notes for building the EvosLabs Paper plugin. Facts here were checked
against the official sources on 2026-10-24; re-check version numbers before
pinning them in a build file.

## Versions in force

| Item | Value |
| --- | --- |
| Current stable Paper | `26.3` (builds `26.3.build.NNN-stable`) |
| Last 1.21 line | `1.21.11` |
| Minimum Java for Paper 26.3 | 25 |
| `api-version` values accepted | `1.13` through `26.3` |
| Paper API coordinate | `io.papermc.paper:paper-api:26.3.build.+` |
| Paper repository | `https://repo.papermc.io/repository/maven-public/` |

The version scheme changed at 26.1. Before it, coordinates looked like
`1.21.11-R0.1-SNAPSHOT`. From 26.1 onward use `{VERSION}.build.+` or a pinned
build such as `26.3.build.222-stable`. There is no `26.3-R0.1-SNAPSHOT`
artifact.

Gradle 9.1 or newer is required to compile with a Java 25 toolchain.

Sources:

- <https://fill.papermc.io/v3/projects/paper/versions>
- <https://docs.papermc.io/paper/dev/project-setup/>
- <https://docs.papermc.io/paper/dev/plugin-yml/>

## Minimal Gradle setup

`settings.gradle.kts`:

```kotlin
rootProject.name = "evoslabs-plugin"
```

`build.gradle.kts`:

```kotlin
plugins {
    java
}

group = "com.evoslabs"
version = "0.1.0-SNAPSHOT"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.+")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.0")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

tasks {
    compileJava {
        options.encoding = "UTF-8"
        options.release = 25
    }
    processResources {
        filesMatching(listOf("plugin.yml", "paper-plugin.yml")) {
            expand("version" to project.version)
        }
    }
    test {
        useJUnitPlatform()
    }
}
```

Add the Gradle wrapper with `gradle wrapper --gradle-version 9.1` (or the current
9.x release). Keep `paper-api` `compileOnly`; never shade it.

## Descriptor choice

Use `plugin.yml` unless the plugin genuinely needs Paper-only lifecycle
features. `paper-plugin.yml` is experimental and changes behaviour:

- Dependencies are declared per phase (`bootstrap` and `server`) with `load`,
  `required`, and `join-classpath` instead of `depend`/`softdepend`.
- Classloading is isolated between Paper plugins.
- There is no `commands` field; commands must be registered through Brigadier.
- `bootstrapper` and `loader` hooks exist only in this format.

Minimal `plugin.yml` for this plugin:

```yaml
name: EvosLabs
version: "${version}"
main: com.evoslabs.plugin.EvosLabsPlugin
description: Connect a Paper server to EvosLabs.
api-version: "26.3"
authors: [EvosLabs]
website: https://evoslabs.com
softdepend: [Skript]
commands:
  evoslabs:
    description: Manage the EvosLabs connection.
    usage: /evoslabs <status|link|sync|reload>
    permission: evoslabs.admin
permissions:
  evoslabs.admin:
    description: Manage the EvosLabs connection.
    default: op
```

Match `api-version` to the oldest Paper the plugin will support, not blindly to
the newest. Servers older than the declared value refuse to load the plugin.

Sources:

- <https://docs.papermc.io/paper/dev/plugin-yml/>
- <https://docs.papermc.io/paper/dev/getting-started/paper-plugins/>

## Commands

Two options:

- `plugin.yml` `commands` plus a `CommandExecutor`/`TabCompleter`. Simple and
  broadly compatible.
- Brigadier through `LifecycleEvents.COMMANDS`, which is reload-safe and gives
  client-side argument checking. Required if the plugin uses
  `paper-plugin.yml`.

Brigadier registration sketch:

```java
@Override
public void onEnable() {
    getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
        Commands commands = event.registrar();
        commands.register(
            Commands.literal("evoslabs")
                .then(Commands.literal("status").executes(ctx -> {
                    ctx.getSource().getSender().sendPlainMessage("EvosLabs: connected");
                    return Command.SINGLE_SUCCESS;
                }))
                .build()
        );
    });
}
```

Sources:

- <https://docs.papermc.io/paper/dev/command-api/basics/introduction/>
- <https://docs.papermc.io/paper/dev/command-api/basics/registration/>

## Threading

- Bukkit/Paper world, entity, inventory, and player APIs belong on the server
  main thread.
- Network and disk I/O go on an async scheduler task. Hand the result back with
  `Bukkit.getScheduler().runTask(plugin, ...)`.
- Folia (regionised threading) changes this: there is no single main thread.
  If Folia support is wanted, use the region/entity/global/async schedulers and
  avoid global-main-thread assumptions. Decide this explicitly; it affects the
  whole plugin structure.
- Paper 26.3 servers do not run Folia plugins and vice versa, but a plugin can
  support both with a small scheduler abstraction.

## HTTP from the plugin

Java 21+ has `java.net.http.HttpClient`; no dependency is required. Paper puts
Gson on the classpath (Paper API 26.3 depends on Gson 2.14.0), so JSON
serialisation can use Gson. If a library must be bundled, use the Shadow plugin
and relocate it.

Rules that matter for a server-to-service connection:

- Never block the main thread on a request. Use `sendAsync` or an async task.
- Treat the EvosLabs API as untrusted input: validate and bound responses.
- The server may have no players online, so plugin messaging cannot be the
  transport. Use outbound HTTPS (long-poll or WebSocket) from the server.
- Store the pairing token in the plugin's data folder with owner-only
  permissions where the OS supports it; do not log it.

## Skript integration

Skript is the product's target runtime and the reason the plugin exists. Key
points, checked against Skript 2.17.1:

- Declare `softdepend: [Skript]` and check
  `Bukkit.getPluginManager().getPlugin("Skript")` before using its API.
- Scripts live under `plugins/Skript/scripts`, recursively, as `.sk` files.
  `Skript.getInstance().getScriptsFolder()` returns that folder;
  `Skript.SCRIPTSFOLDER` is the constant.
- Version: `Skript.getVersion()` returns a `Version`; the plugin description
  version is also available. `Skript.getMinecraftVersion()` returns the server
  version Skript sees.
- Reload: run the console command `sk reload <script>` (or `sk reload all`).
  `Skript.dispatchCommand` is deprecated for removal, so prefer the normal
  command dispatcher. Reload runs on the main thread and can take time; errors
  are printed to the console.
- Skript 2.13+ supports an `auto reload` script structure, but it requires the
  `script loader thread size` config node to be positive. Do not depend on it
  without checking the server's config.
- EvosLabs' own manifest supports Skript 2.7 through 2.17 and the addons SkBee,
  SkQuery, TuSKe, and sk-reflect. A plugin-side check should read the installed
  Skript version and addon plugins rather than assume.

Sources:

- <https://docs.skriptlang.org/>
- <https://docs.skriptlang.org/javadocs/ch/njol/skript/Skript.html>
- <https://docs.skriptlang.org/docs.html>

## Capturing console errors

Paper logs through Log4j2. Two workable approaches:

1. Attach a custom `AbstractAppender` to the root logger in `onEnable`, filter
   for `ERROR`/`WARN` records, and detach it in `onDisable`. Lower latency and
   no file I/O.
2. Tail `logs/latest.log` and parse reload output. Simpler but racy and loses
   structure.

If reload errors are reported to EvosLabs, keep the original line plus enough
context (script name, timestamp) for the agent to act on. Do not upload the
whole log by default.

## Testing and local runs

- `xyz.jpenilla.run-paper` downloads a Paper server and installs the built
  plugin: `./gradlew runServer`. Pin the Minecraft version in the task.
- MockBukkit can test listeners and commands without a real server. It tracks
  the Bukkit/Paper API with some lag, so test against the Paper version the
  plugin targets and keep server-dependent code behind thin interfaces.
- A headless integration test needs a real Paper jar and a Skript install; there
  is no such harness in the EvosLabs monorepo today.

## Gotchas

- `/reload` and `Bukkit.reload()` are unsupported anti-patterns. Restart the
  server or use a plugin manager that handles lifecycle properly.
- Paper plugin classloaders are isolated; two Paper plugins cannot see each
  other's classes unless `join-classpath` is set.
- `plugin.yml` libraries are fetched from Paper's Maven Central mirror. Bundling
  large dependencies into the plugin jar is usually worse than declaring them.
- Permissions default to `op` when unspecified. Be explicit.
- Adventure `Component` and MiniMessage are native on Paper; do not introduce
  legacy `ChatColor`.
- Configuration is YAML through `saveDefaultConfig()`/`getConfig()`; use the
  Persistent Data Container only for small per-entity/item metadata.
