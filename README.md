# talend-studio-mcp

A local [Model Context Protocol](https://modelcontextprotocol.io) server plus a tiny Eclipse plugin that let AI agents **read, edit, refactor, and build Talend Studio 8 jobs** without clicking through the IDE.

Two parts, both in this repo:

| Directory | What it is |
|---|---|
| `talend-mcp/` | Node.js (>= 20) stdio MCP server. Parses `.item` XML directly, talks to the bridge over loopback, and optionally drives the headless Talend CommandLine engine. |
| `talend-studio-bridge/` | Eclipse/OSGi plugin (Java 21) that runs **inside** Talend Studio and exposes the live repository model on `127.0.0.1:47531` as newline-delimited JSON. |

Not affiliated with Talend or Qlik. The MCP server and bridge share one release version. Historical live Studio verification was on bridge `0.11.95` with Talend Studio Lite 8.0.1 (patch R2026-10) on macOS only; it does not cover v0.12.0 or the changes slated for v0.13.0.

## Why a bridge inside the IDE

Talend designs are EMF-backed XML (`.item`). Editing the file on disk behind a running Studio risks lost saves and inconsistent indexes. The bridge reads and writes through Studio's own repository model. The graph tools below preview by default and verify against the live model, not an independent reload of the saved files.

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
- A local Java 21 JDK, including `javac`, to compile the bridge against the installed Studio jars.
- Node.js >= 20 for the MCP server.

## Install

### 1. Install from the release source archive

Download the source ZIP and `SHA256SUMS` from the same GitHub release. Compare the ZIP's SHA-256 digest with its entry in `SHA256SUMS` before extracting. Keep the extracted directory in a stable location: the client runs the server directly from it. The archive contains no Talend vendor jars or prebuilt bridge; the installer compiles the bridge locally. There is no npm publication.

The installer uses an explicit `JAVA_HOME` first and rejects it if it does not point to a complete Java 21 JDK. If `JAVA_HOME` is unset, it looks only inside the Studio root. On macOS, if the Zulu bundle sits beside `studio/` rather than inside it, set `JAVA_HOME` to that bundle's `Contents/Home`. Use `--dry-run` to check the selected JDK before installing.

Close Studio before installing. If upgrading, retain the previous server directory and client entry for rollback. From the extracted archive root:

```sh
node scripts/install.mjs --studio "/path/to/studio" --dry-run
node scripts/install.mjs --studio "/path/to/studio"
```

Pass the installation root that contains `plugins/`. The shell wrapper is `./install.sh --studio "/path/to/studio"`; the PowerShell wrapper is `.\install.ps1 --studio "C:\path\to\studio"`. Both take the same `--dry-run` option. Keep the backup path printed by the installer.

Installer fixture tests run automatically on Linux and Windows. To include macOS, select **Actions → CI → Run workflow** and enable the macOS option. That coverage does not verify the bridge, MCP tool workflows, or Job builds in a running Studio on Windows. The live build path uses POSIX conventions; see [Maven for live Job builds](#maven-for-live-job-builds).

Start Studio with its platform launcher and `-clean` once after installation. Once the workbench opens, verify the bridge (POSIX shell example):

```sh
port=$(cat "$HOME/.talend-mcp/port")
printf 'ping\n' | nc -w 5 127.0.0.1 "$port"
printf 'state\n' | nc -w 5 127.0.0.1 "$port"
```

Check for `ok: true` and a `version` matching the archive's `VERSION` in `ping`, and `workbench: true` in `state`. If these checks fail, see `~/.talend-mcp/bridge.log`. Open the intended project in Studio before verifying repository access.

### 2. Register and verify the MCP client

The server has no npm dependencies. The client starts it over stdio; the equivalent command from the archive root is:

```sh
node talend-mcp/bin/talend-mcp.js \
  --workspace /path/to/eclipse-workspace \
  --studio    /Applications/TalendStudio-8/studio \
  --project   MY_PROJECT
```

For a client that uses an `mcpServers` configuration, register it as follows (use the actual absolute paths and project technical name):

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

Reload the client configuration. Check that `tools/list` includes `job_graph`, `gui_create_job`, and `gui_edit_job_graph`; call `gui_ping` and check the same bridge version and workspace. Then confirm `gui_items` lists items in the intended project and use `item_get` on an existing Job to verify workspace reads. These checks do not write or run a Job.

| Flag | Env | Meaning |
|---|---|---|
| `--workspace` | `TALEND_MCP_WORKSPACE` | Eclipse workspace that contains the Talend project (default: cwd) |
| `--studio` | `TALEND_MCP_STUDIO` | Studio install dir, the one with `plugins/` |
| `--engine-data` | `TALEND_MCP_ENGINE_DATA` | Separate workspace for the headless engine. **Never** point it at the workspace the GUI has open |
| `--project` | `TALEND_MCP_PROJECT` | Default project technical name |
| `--login` | `TALEND_MCP_LOGIN` | Project user for `logonProject` |
| `--gui-port` | `TALEND_MCP_GUI_PORT` | Bridge port (default: `~/.talend-mcp/port`, else 47531) |
| `--java` | `TALEND_MCP_JAVA` | Java binary for the headless engine |

### Rollback

If installation fails while changing Studio files, the installer attempts to restore them. If it reports `Rollback incomplete`, keep Studio closed and use the printed backup directory to recover the files it could not restore.

To undo a successful installation, close Studio. Remove the bridge jar at the printed `Installed` path, then restore the files from the printed `Backups` directory to the same paths relative to the Studio root. Restore both the bundle registrations and any backed-up bridge jars; replacing only the jar does not restore the registration. Restore the client entry that points to the matching previous server, or remove the entry if this was a first install. Restart Studio with `-clean` and reload the client; if restoring a previous release, repeat the read-only checks with its version. This rolls back the installation, not changes made to Jobs in the workspace.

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
| `parameter_set` | Set one scalar component parameter, subject to the offline write guard below |
| `properties_set` | Set label/purpose/description on the sidecar `.properties`, subject to the same guard |
| `routine_write` | Replace routine source, subject to the same guard |

### Live, through the bridge (needs a running Studio)

| Tool | Purpose |
|---|---|
| `gui_ping` | Product, workspace, pid of the Studio the bridge lives in |
| `gui_projects` / `gui_items` | Live repository model, not disk |
| `gui_login` | Log the current Studio into its last local project without dialogs |
| `gui_open` / `gui_close` | Open/close designers; writes refuse while a target editor is open |
| `gui_job_graph` | Graph with port schemas from the live model or the saved file |
| `gui_contexts` / `gui_params` | Contexts and component parameters; distinguishes literals from `context.*` |
| `gui_apply_changes` | Validate and apply context/parameter changes; `dryRun: true` is the default and only prints the diff |
| `gui_create_job` | Preview or create one of two native root Job graphs; verify and build without running |
| `gui_edit_job_graph` | Preview or apply naming/layout edits to Standard or Spark Batch Jobs, guarded Spark Batch `tJava` edits, or one linear FLOW branch in a Spark Joblet; does not build or run |
| `gui_routine_read` / `gui_routine_status` | Read custom Java routine source and revision, or inspect cached editor and repository status without returning source |
| `gui_routine_write` | Preview or replace the source of an existing custom Java routine through Studio; does not compile it |
| `gui_extract_plan` | Dry-run plan for extracting a subgraph into a joblet: boundary schemas, rewire plan, symbols to rebind by hand (see limitations below) |
| `gui_extract_subgraph` | Create the joblet, copy the selection with ports, replace it in the source with an instance; refuses on cycles, stale revisions, fragments, incomplete boundaries, or without `confirm: true` |
| `gui_poms` / `gui_build` | Regenerate POMs / build the job from the live model without running it |

Spark Batch `tJava` operations include [insertion, Joblet replacement, flag normalization, and `CODE` replacement](docs/ARCHITECTURE.md#edit-a-tjava-in-a-spark-batch-job). See [Native Job Designer](docs/ARCHITECTURE.md#native-job-designer) for graph shapes and save limits, and [Live custom Java routines](docs/ARCHITECTURE.md#live-custom-java-routines) for routine revision and lock behavior.

On Windows, these Spark Batch edits require a private backup location on fixed local NTFS and inbox Windows PowerShell 5.1 for metadata checks. See [Windows private backup requirements](docs/ARCHITECTURE.md#windows-private-backup-requirements) for ownership, permissions, and paths that are refused before saving. This does not enable Windows offline writes or establish that live Studio workflows work on Windows.

#### Maven for live Job builds

`gui_build` and confirmed `gui_create_job` use Maven inside the Studio runtime to package the Job. This is separate from compiling the bridge during installation. The bridge invokes `mvn -B -o` with Studio's `configuration/maven_user_settings.xml`. Required dependencies and plugins must already be in the local repository Maven uses with those settings; this build does not download missing artifacts.

The bridge defaults to `/Applications/TalendStudio-8/studio` for the Studio root and `/opt/homebrew/bin/mvn` for Maven. For nonstandard paths, set `-Dtalend.mcp.studio=<studio-root>` and `-Dtalend.mcp.mvn=<absolute-path-to-mvn>` on the **Studio JVM**, not the Node server. The first property sets the root for both the Maven settings and the `license` path. If the configured Maven path is not a file, the bridge tries `mvn` on `PATH`. It sets the Maven process's `JAVA_HOME` to Studio's Java home and prepends its `bin` to `PATH` using a POSIX `:` separator; this path is not verified on native Windows.

Creation saves the Job before live readback and packaging. A failed build (including missing Maven or cache entries) can leave a created Job. Check `applied` and `newItem` before retrying; the tool does not automatically remove the Job.

### Headless engine (Talend CommandLine, separate workspace)

| Tool | Purpose |
|---|---|
| `engine_projects` / `engine_items` | Init the local repository, list projects/items |
| `engine_build` | `buildJob`: generate sources and build one job |
| `engine_export` | `exportJob`: export an artifact (needs a valid Studio licence) |
| `engine_run` | `executeJob`: run a job with its contexts (VPN/Kerberos/endpoints required) |

## Typical workflow

1. `items_search` → `item_get` / `job_graph` to understand a job offline.
2. `gui_ping` → `gui_login` → `gui_job_graph` for the live item ID and graph. Close the target editor before editing.
3. Preview context/parameter changes with `gui_apply_changes` or graph changes with `gui_edit_job_graph`. Inspect the diff, then apply with `dryRun: false`, `confirm: true`, and the matching `expectedRevision` for graph edits.
4. `gui_extract_plan` → `gui_extract_subgraph` (`dryRun: false`, `confirm: true`) to pull a subgraph into a reusable joblet.
5. `gui_build` to prove the job still compiles; `engine_export` when a deployable artifact is needed.

## Safety rules

- **One Studio instance per workspace.** A second instance on the same workspace can block on `.metadata/.lock`. The bridge runs inside Studio; it is not a separate process.
- **Never run the headless engine against the workspace the GUI has open.** Use a separate `--engine-data`.
- Offline writes are blocked on Windows and other platforms except macOS and Linux. On macOS and Linux, they also refuse if `pgrep` detects Studio or the check cannot determine whether Studio is running. Use the live bridge only for operations it supports; not every offline write has a live equivalent.
- Live writes go through Studio's model, so editors must be closed (`gui_close`) for the touched items. After an uncertain save or lock release, inspect the item and lock state before retrying.
- Some context and parameter views mask values based on names or types. Do not rely on this to redact arbitrary Job data, source code, or build output.
- Extraction refuses values it cannot rebind (nested schemas crossing a FLOW port, `rdd_*`, `RecordOut_*`, `tSqlRow` views). The plan tells you what to fix by hand; it does not guess.

## Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `ping` fails, port file missing, or version is wrong | Studio may still be starting, or the expected bridge did not load. Check `~/.talend-mcp/bridge.log`, verify the installed jar version and restart with `-clean` |
| Bridge answers but `gui_items` is empty | Studio has no project open; send `login` or open the project, then retry |
| `Widget is disposed` / workbench errors | Workbench is not up yet; poll `state` until `"workbench": true` |
| Second Studio hangs at startup | Another instance holds `.metadata/.lock` in the workspace |
| `extract_subgraph` reports "input port has no columns" | The cut has no upstream boundary: a source-only fragment cannot be turned into a joblet input port |
| `extract_subgraph` reports an external `CONNECTION` reference | Component parameters reference a `t*Configuration` that stays in the source job; rebind it or keep the connection inside the joblet |
| `gui_build` fails on Spark jobs in some installs | Known install-specific `ClassCastException` (`String` → `ComponentProperties`); offline build via `engine_build` is the fallback |
| Maven cannot start, find Studio settings, or resolve cached artifacts | Check the Studio JVM paths, its local Maven repository, and [Maven for live Job builds](#maven-for-live-job-builds). If this was a creation request, inspect the saved Job before retrying. |

## Development

From the repository root, run `(cd talend-mcp && npm test)` for the server smoke, graph-tool, and routine-tool tests. The port-contract test is separate and needs a compatible Spark Joblet dump fixture: in a repository checkout, run `TALEND_MCP_SPARK_JOBLET=/path/to/joblet-dump.json node talend-mcp/test/port-contract.mjs`. See the [release checklist in the source repository](https://github.com/atrevido/talend-studio-mcp/blob/main/AGENTS.md#release-checklist) for local versioning, bridge compilation, and the native test gate, and [CHANGELOG.md](CHANGELOG.md) for release notes.

The standalone Windows CI gate covers the Spark Batch backup policy, not a running Studio or a live repository save.

Bridge protocol: newline-delimited JSON over loopback, one request per line, e.g. `ping`, `items`, `dump <label>`, `apply <json>`, `build <json>`. Replies are single JSON objects.

## Licence

This project's own code and documentation are licensed under the [GNU Affero General Public License, version 3 only](LICENSE) (`AGPL-3.0-only`). This grant does not cover Talend Studio, Qlik software, vendor jars, or other third-party software.

Under section 13, if you modify the program and users interact with your modified version remotely over a computer network, your version must prominently offer those users access to its Corresponding Source over the network at no charge.
