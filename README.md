# talend-studio-mcp

A local [Model Context Protocol](https://modelcontextprotocol.io) server plus a tiny Eclipse plugin that let AI agents **read, edit, refactor, and build Talend Studio 8 jobs** without clicking through the IDE.

Two parts, both in this repo:

| Directory | What it is |
|---|---|
| `talend-mcp/` | Node.js (>= 20) stdio MCP server. Parses `.item` XML directly, talks to the bridge over loopback, and optionally drives the headless Talend CommandLine engine. |
| `talend-studio-bridge/` | Eclipse/OSGi plugin (Java 21) that runs **inside** Talend Studio and exposes the live repository model on `127.0.0.1:47531` as newline-delimited JSON. |

Not affiliated with Talend or Qlik. Tested with **Talend Studio Lite 8.0.1 (patch R2026-10)** on macOS; Linux should work, Windows is untested.

## Why a bridge inside the IDE

Talend designs are EMF-backed XML (`.item`). Editing the file on disk behind a running Studio leads to lost saves and inconsistent indexes. The bridge reads and writes through Studio's own repository model, so the IDE stays coherent, validation and code generation see the same graph the agent sees, and every write can be dry-run first.

```mermaid
flowchart LR
  A[AI agent / MCP client] -->|stdio JSON-RPC| S[talend-mcp server]
  S -->|filesystem| F[workspace .item files]
  S -->|127.0.0.1:47531 line JSON| B[bridge plugin in Studio]
  S -->|spawn| E[headless Talend CommandLine]
  B --> M[live Studio repository model]
  M --> F
```

## Requirements

- Talend Studio 8 (a full install directory containing `plugins/`), first start completed, project credentials cached.
- The JDK shipped with Studio (Zulu 21) is enough for the plugin.
- Node.js >= 20 for the MCP server.

## Install

### 1. Build and install the bridge plugin

```sh
cd talend-studio-bridge
./build.sh                      # uses javac from the Studio bundle, or set JAVAC / JAVA_HOME
cp build/dev.talend.mcp_*.jar  /Applications/TalendStudio-8/studio/plugins/
```

Restart Studio once with `-clean` so it picks up the new bundle:

```sh
/Applications/TalendStudio-8/studio/Talend-Studio-macosx-cocoa-aarch64.app/Contents/MacOS/Talend-Studio-macosx-cocoa -clean
```

Verify the bridge is alive (port file is written by the plugin, log next to it):

```sh
cat ~/.talend-mcp/port                                   # default 47531
printf 'ping\n' | nc -w 5 127.0.0.1 47531                # {"ok":true,"bridge":"talend-mcp",...}
tail -n 20 ~/.talend-mcp/bridge.log
```

If Studio opens a project-login page, either log in manually or send `login` to the bridge after the workbench is up.

### 2. Run the MCP server

There is nothing to install; the server has no npm dependencies.

```sh
node talend-mcp/bin/talend-mcp.js \
  --workspace /path/to/eclipse-workspace \
  --studio    /Applications/TalendStudio-8/studio \
  --project   MY_PROJECT
```

Register it with any MCP client:

```json
{
  "mcpServers": {
    "talend": {
      "command": "node",
      "args": [
        "/abs/path/talend-studio-mcp/talend-mcp/bin/talend-mcp.js",
        "--workspace", "/path/to/eclipse-workspace",
        "--studio", "/Applications/TalendStudio-8/studio",
        "--project", "MY_PROJECT"
      ]
    }
  }
}
```

| Flag | Env | Meaning |
|---|---|---|
| `--workspace` | `TALEND_MCP_WORKSPACE` | Eclipse workspace that contains the Talend project (default: cwd) |
| `--studio` | `TALEND_MCP_STUDIO` | Studio install dir, the one with `plugins/` |
| `--engine-data` | `TALEND_MCP_ENGINE_DATA` | Separate workspace for the headless engine. **Never** point it at the workspace the GUI has open |
| `--project` | `TALEND_MCP_PROJECT` | Default project technical name |
| `--login` | `TALEND_MCP_LOGIN` | Project user for `logonProject` |
| `--gui-port` | `TALEND_MCP_GUI_PORT` | Bridge port (default: `~/.talend-mcp/port`, else 47531) |
| `--java` | `TALEND_MCP_JAVA` | Java binary for the headless engine |

## Tools

### Offline, file-level (fast, no Studio needed)

| Tool | Purpose |
|---|---|
| `projects` | Projects found in the workspace, with item counts |
| `items_search` | Search jobs, joblets, routes, routines, contexts, test cases |
| `item_get` | Metadata, component counts, contexts, graph summary; routines return Java source |
| `job_graph` | Nodes with parameters, connections, ports with schema columns, contexts |
| `contexts` | Context groups and parameter names |
| `routine_get` | Routine Java source |
| `deps` | Resolve item references (heuristic over `.item` hrefs) |
| `item_diff` | `git diff` of one item against a revision |
| `parameter_set` | Set one scalar component parameter — **refuses while Studio is running** |
| `properties_set` | Set label/purpose/description on the sidecar `.properties` — same refusal |
| `routine_write` | Replace routine source — same refusal |

### Live, through the bridge (needs a running Studio)

| Tool | Purpose |
|---|---|
| `gui_ping` | Product, workspace, pid of the Studio the bridge lives in |
| `gui_projects` / `gui_items` | Live repository model, not disk |
| `gui_login` | Log the current Studio into its last local project without dialogs |
| `gui_open` / `gui_close` | Open/close designers; writes refuse while a target editor is open |
| `gui_job_graph` | Graph with port schemas from the live model or the saved file |
| `gui_contexts` / `gui_params` | Contexts and component parameters; distinguishes literals from `context.*`; secrets masked |
| `gui_apply_changes` | Validate and apply context/parameter changes; `dryRun: true` is the default and only prints the diff |
| `gui_extract_plan` | Dry-run plan for extracting a subgraph into a joblet: boundary schemas, rewire plan, symbols to rebind by hand (see limitations below) |
| `gui_extract_subgraph` | Create the joblet, copy the selection with ports, replace it in the source with an instance; refuses on cycles, stale revisions, fragments, incomplete boundaries, or without `confirm: true` |
| `gui_poms` / `gui_build` | Regenerate POMs / build the job from the live model without running it |

### Headless engine (Talend CommandLine, separate workspace)

| Tool | Purpose |
|---|---|
| `engine_projects` / `engine_items` | Init the local repository, list projects/items |
| `engine_build` | `buildJob`: generate sources and build one job |
| `engine_export` | `exportJob`: export an artifact (needs a valid Studio licence) |
| `engine_run` | `executeJob`: run a job with its contexts (VPN/Kerberos/endpoints required) |

## Typical workflow

1. `items_search` → `item_get` / `job_graph` to understand a job offline.
2. `gui_ping` → `gui_login`; `gui_open` when the change must be validated by Studio.
3. `gui_apply_changes` with `dryRun: true`, inspect the diff, then apply.
4. `gui_extract_plan` → `gui_extract_subgraph` (`dryRun: false`, `confirm: true`) to pull a subgraph into a reusable joblet.
5. `gui_build` to prove the job still compiles; `engine_export` when a deployable artifact is needed.

## Safety rules

- **One Studio instance per workspace.** A second instance on the same workspace hangs on the `.metadata/.lock`. Stop the GUI before starting the bridge process yourself.
- **Never run the headless engine against the workspace the GUI has open.** Use a separate `--engine-data`.
- Offline write tools refuse while Studio is running — that is deliberate, not a bug.
- Writes go through Studio's model, so editors must be closed (`gui_close`) for the touched items.
- Secrets (passwords in contexts/parameters) are masked in tool output.
- Extraction refuses values it cannot rebind (nested schemas crossing a FLOW port, `rdd_*`, `RecordOut_*`, `tSqlRow` views). The plan tells you what to fix by hand; it does not guess.

## Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `ping` fails, port file missing | Plugin not loaded, or Studio still starting. Check `~/.talend-mcp/bridge.log`, restart with `-clean` |
| Bridge answers but `gui_items` is empty | Studio has no project open; send `login` or open the project, then retry |
| `Widget is disposed` / workbench errors | Workbench is not up yet; poll `state` until `"workbench": true` |
| Second Studio hangs at startup | Another instance holds `.metadata/.lock` in the workspace |
| `extract_subgraph` reports "input port has no columns" | The cut has no upstream boundary: a source-only fragment cannot be turned into a joblet input port |
| `extract_subgraph` reports an external `CONNECTION` reference | Component parameters reference a `t*Configuration` that stays in the source job; rebind it or keep the connection inside the joblet |
| `gui_build` fails on Spark jobs in some installs | Known install-specific `ClassCastException` (`String` → `ComponentProperties`); offline build via `engine_build` is the fallback |

## Development

```sh
cd talend-mcp && npm test           # smoke + port-contract tests; workspace fixtures are skipped when absent
cd talend-studio-bridge && ./build.sh
```

Bridge protocol: newline-delimited JSON over loopback, one request per line, e.g. `ping`, `items`, `dump <label>`, `apply <json>`, `build <json>`. Replies are single JSON objects.

## Licence

No licence file yet — add one before redistributing.
