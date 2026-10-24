# EvosLabs Paper Plugin

The official Paper server plugin for **EvosLabs**. This plugin pairs a Minecraft server with an EvosLabs workspace, allowing seamless synchronization of generated Skript files and live server feedback.

## Requirements

- Paper `26.3` (or compatible Bukkit-derived server, `api-version: 26.3`)
- Java 25+
- (Optional) Skript `2.7` – `2.17+`

## Commands & Permissions

| Command | Description | Permission |
| --- | --- | --- |
| `/evoslabs status` | Check connection and pairing status | `evoslabs.admin` |
| `/evoslabs link <token>` | Pair server with an EvosLabs project | `evoslabs.admin` |
| `/evoslabs sync` | Trigger script sync from workspace | `evoslabs.admin` |
| `/evoslabs reload` | Reload plugin configuration | `evoslabs.admin` |

## Building

```bash
./gradlew build
```

The output jar is located in `build/libs/`.

## Architecture & Integration

- See [docs/paper-dev-notes.md](docs/paper-dev-notes.md) for Paper API targets and threading model.
- See [docs/evoslabs-context.md](docs/evoslabs-context.md) for how workspaces and the EvosLabs backend interact with server instances.
