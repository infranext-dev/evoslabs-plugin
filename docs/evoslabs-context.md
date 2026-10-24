# EvosLabs context for the plugin

Notes from reading `../repo/` (the main EvosLabs monorepo) on 2026-10-24. This
is a summary for plugin design work; the repository documents are authoritative.
When this file and `../repo/` disagree, the repository wins.

## What EvosLabs is today

EvosLabs is an AI development suite for game servers, starting with Minecraft.
The shipped product is an **AI Skript generator**: a customer describes a
command, event, or minigame, and an agent writes validated `.sk` files into a
workspace.

Status, from `../repo/README.md`:

- Landing site, customer app, backend, admin panel, and a small Skript linter are
  built.
- Billing is not integrated; plans are granted by staff.
- Plugin generation, mod generation, config editing, console analysis,
  moderation, hosting integrations, and server management are roadmap items, not
  built features.
- The landing site is deliberately Skript-only. Do not add plugin-generation
  copy or links there until that product exists.

## The concept that matters: a workspace is a server

`../repo/docs/adr/0010-workspace-is-a-server.md` decides that a workspace
corresponds to one real server: the files under `plugins/Skript/scripts` plus the
manifest describing that server. The API and data model still say "project".

The natural end of the flow is installing to the server, not downloading a ZIP.
But `../repo/docs/adr/0006-script-export.md` and
`../repo/business-docs/bdrs/0007-workspace-import-install.md` currently rule out
server connections for this cycle:

- No SFTP, FTP, RCON, or hosting-panel integration.
- No live-server manifest reading.
- Install-scripts-to-server stays out until a hosting/integration decision is
  made.
- The only delivery paths are per-file download and a ZIP of the project.

A plugin that connects a Paper server to EvosLabs is therefore a **new product
decision**, not an implementation of an approved feature. It should be treated
as such in design and docs, and the relevant ADRs/BDRs should be updated if the
plugin becomes the integration path.

`../repo/docs/adr/0004-verification-promise.md` also rules out live-reload
verification as a product promise. The linter checks indentation structure,
variable naming and namespacing, Skript version constraints, and addon usage. It
does **not** parse Skript grammar and does not prove a script loads. A plugin
that runs `/sk reload` and reports the result would change what the product can
honestly claim; that needs an explicit decision.

## Manifest

Defined in `../repo/packages/shared/src/schemas/project.ts`:

```ts
{
  fork: "paper" | "purpur" | "spigot" | "bukkit",
  mcVersion: string,          // /^\d+\.\d+(\.\d+)?$/, e.g. "1.20.4"
  skriptVersion: "2.7" | "2.8" | ... | "2.17",
  addons: string[],           // max 32
  sharedVars: string[]        // max 200
}
```

The manifest is agent-inferred and user-editable (`ADR 0005`); the agent may
propose values, the user can override them. It is not a gate in front of the
user.

## Project files

From the same schema and `docs/architecture.md`:

- Paths are relative, no `..`, no leading `/`, max 256 characters.
- Allowed extensions: `.sk`, `.skript`, `.yml`, `.yaml`, `.md`, `.txt`.
- Max file size: 200,000 bytes.
- Every file has an append-only revision history.
- The workspace UI can create, read, edit, rename, delete, restore, and
  download files; the agent has matching tools (ADR 0011).

## Export

`GET /v1/projects/:id/export` streams a ZIP built server-side from the
authoritative file list. Entries are the project files themselves with no
wrapper directory, so the archive unpacks straight into
`plugins/Skript/scripts/`. The filename is `<project-slug>-skript.zip`.

That ZIP shape is the closest thing to an install contract the product has
today. A plugin-side sync should preserve the same layout and refuse paths that
escape the scripts directory.

## Backend

Source: `../repo/backend/`, architecture in `../repo/docs/architecture.md` and
`../repo/docs/agent-architecture.md`.

- Express 4 + TypeScript on Cloud Run, local port 3002.
- Auth: Firebase ID token as a bearer token, verified with the Firebase Admin
  SDK on every request. Admin routes additionally require the `admin: true`
  custom claim.
- REST surface is mounted under `/v1`:
  - `/v1/projects` — CRUD, export ZIP, import
  - `/v1/projects/:id/files`, `/dirs`, rename, restore
  - `/v1/messages` — SSE agent turn stream, plus `/stop`
  - `/v1/chats`, `/v1/users`, `/v1/addons`, `/v1/billing`, `/v1/enhance`
  - `/v1/admin/*` — staff only
- The browser never writes Firestore directly; all mutations go through the API.
- State lives in Firestore: `users`, `projects` (with `files` and `dirs`
  subcollections), `chats`, `turns`, `audit`, `telemetry_turns`,
  `telemetry_daily`, `eval_runs`, `config/llm`.
- `MOCK_AGENT=1` runs the service with in-memory stores and a scripted model, no
  Firebase project and no model key. It is the intended mode for local UI and
  browser work.

## Agent

- One turn is a `streamText` loop capped at 24 steps.
- Files are the only output; the model does not emit code for the user to copy.
- Every Skript write goes through the deterministic linter before it is saved.
  A failing write returns diagnostics and the agent repairs it.
- Tool set: `listProjectFiles`, `listDirectory`, `readFile`, `grepProject`,
  `writeFile`, `editFile`, `createDirectory`, `deleteFile`, `renameFile`,
  `listVersions`, `restoreFile`, `validateSkript`, `checkSyntax`,
  `syntaxExamples`, `listAddons`, `addonSyntax`, `pluginRequirements`,
  `webSearch`, `updateManifest`.
- History is trimmed to 75,000 tokens; no summarisation.
- Agent and user capabilities must stay at parity (ADR 0011).

## Repository conventions, if code is contributed back

- npm workspaces, Node 18+, TypeScript, Next.js 14 for web surfaces.
- Tests are vitest; run with `npm run test -w <workspace>`.
- Typecheck with `npm run typecheck -w <workspace>`.
- Conventional commits scoped by workspace, e.g.
  `feat(backend): ...`, `docs(adr): ...`.
- ADRs outrank specs and the landing site. Change the code and its owning
  document together.
- The documentation index is `../repo/docs/README.md`; the agent rules are
  `../repo/AGENTS.md`.

## Where to read more

| Topic | File |
| --- | --- |
| Product and current status | `../repo/README.md` |
| Repo rules and commands | `../repo/AGENTS.md` |
| System topology and data model | `../repo/docs/architecture.md` |
| Agent turn lifecycle | `../repo/docs/agent-architecture.md` |
| Linter scope and promise | `../repo/docs/skript-engine-design.md` |
| Workspace UI intent | `../repo/docs/app-workspace-spec.md` |
| Server-as-workspace decision | `../repo/docs/adr/0010-workspace-is-a-server.md` |
| No server integration in v1 | `../repo/docs/adr/0006-script-export.md` |
| Live-reload verification ruled out | `../repo/docs/adr/0004-verification-promise.md` |
| Install decision | `../repo/business-docs/bdrs/0007-workspace-import-install.md` |
| Roadmap | `../repo/business-docs/vision-and-roadmap.md` |
