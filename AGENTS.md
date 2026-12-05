# Agent setup guide

You are an autonomous coding agent. This repo gives an AI client control over a local **Talend Studio 8** installation: reading jobs as graphs, editing parameters/contexts, extracting subgraphs into joblets, and building jobs. Follow the sequence below; do not skip verification steps.

## What to produce

1. `talend-studio-bridge/build/dev.talend.mcp_<version>.jar` built and copied into `<STUDIO>/plugins/`.
2. A running bridge reachable at `127.0.0.1:47531` (or the port in `~/.talend-mcp/port`).
3. An MCP client entry that starts `talend-mcp/bin/talend-mcp.js` with `--workspace`, `--studio`, `--project`.
4. Evidence: `ping` reply, `tools/list` containing `job_graph`, and one `item_get` of a real job.

## Inputs you need from the user

| Variable | Example | Notes |
|---|---|---|
| `STUDIO` | `/Applications/TalendStudio-8/studio` | Directory containing `plugins/` |
| `WORKSPACE` | `/path/to/eclipse-workspace` | Eclipse workspace holding the Talend project |
| `PROJECT` | `MY_PROJECT` | Project technical name |
| `ENGINE_DATA` | `/path/to/engine-workspace` | Optional; a **different** workspace for the headless engine |

If a value is missing, inspect: `ls "$STUDIO/plugins"`, `ls "$WORKSPACE"`, `find "$STUDIO" -name '*.ini'`.

## Setup sequence

```sh
# 1. prerequisites
node --version                 # >= 20
ls "$STUDIO/plugins" | head    # Studio install present

# 2. build the plugin
cd talend-studio-bridge
./build.sh                     # JAVAC finds the bundled Zulu 21; otherwise set JAVAC or JAVA_HOME
ls build/dev.talend.mcp_*.jar

# 3. install it (Studio must be closed)
cp build/dev.talend.mcp_*.jar "$STUDIO/plugins/"
open -a "$STUDIO/Talend-Studio-macosx-cocoa-aarch64.app"   # or the platform launcher, with -clean once

# 4. wait for the workbench, then verify the bridge
sleep 60
cat ~/.talend-mcp/port
printf 'ping\n' | nc -w 5 127.0.0.1 "$(cat ~/.talend-mcp/port)"
printf 'state\n' | nc -w 5 127.0.0.1 "$(cat ~/.talend-mcp/port)"   # wait for "workbench": true

# 5. if the project is not open yet
printf 'pressLogin\n' | nc -w 30 127.0.0.1 47531
printf 'login\n'      | nc -w 60 127.0.0.1 47531
printf 'items\n'      | nc -w 60 127.0.0.1 47531 | head -c 300     # non-empty repository

# 6. server smoke test (no Studio needed)
cd ../talend-mcp && npm test
```

Then register the MCP server in the client's config (see README) and call `gui_ping` through the MCP tools.

## Protocol basics

The bridge speaks newline-delimited JSON on loopback: one command per line, one JSON reply. Useful commands: `ping`, `state`, `pressLogin`, `login`, `projects`, `items`, `dump <label>`, `open <label>`, `close <label>`, `apply <json>`, `build <json>`, `extractSource <json>`, `rebindJoblet <json>`. The MCP server wraps the same operations as `gui_*` tools; prefer the tools.

## Guardrails (non-negotiable)

- **One Studio per workspace.** A second instance blocks on `.metadata/.lock` and looks like a hang. Check with `ps -axo pid,comm | grep -i Talend-Studio` before starting anything.
- **Never run the headless engine against the GUI workspace.** Always set a separate `--engine-data`.
- **Offline write tools refuse while Studio runs** (`parameter_set`, `properties_set`, `routine_write`). Do not work around the refusal; use the `gui_apply_changes` path instead.
- **Dry-run first.** `gui_apply_changes` defaults to `dryRun: true`; `gui_extract_subgraph` defaults to `dryRun: true`. Show the plan/diff before applying, and pass `confirm: true` only after the user agrees.
- **Editors must be closed** (`gui_close`) before writing to an item; otherwise the write is refused by design.
- **Secrets stay masked.** Do not try to reconstruct passwords from tool output.
- **No job execution without explicit approval.** `engine_run` executes real pipelines against real systems.
- **Do not edit `.item` files behind a running Studio.** Use the bridge path; file edits only when Studio is closed.
- **Clean up scratch items.** Clone (`createJob`) into a clearly named scratch item and delete it when done.

## Verification checklist

- [ ] `build.sh` exits 0 and prints the jar path.
- [ ] `ping` returns `{"ok":true,...,"version":"<manifest version>"}`.
- [ ] `state` has `"workbench": true`.
- [ ] `items` returns a non-empty list for the expected project.
- [ ] `npm test` in `talend-mcp` passes.
- [ ] Through MCP: `gui_ping` ok, `job_graph` of one real job returns nodes and connections.

## Failure playbook

| Symptom | Action |
|---|---|
| `ping` connection refused | Plugin not loaded: jar version mismatch with manifest, or Studio started before the copy. Restart with `-clean`; check `~/.talend-mcp/bridge.log` |
| `items` empty | Project not open. `pressLogin` → wait 3 s → `login`; retry |
| `Widget is disposed` | Workbench not created yet; poll `state` until ready |
| Studio hangs at splash | Another instance holds the workspace lock; stop it, start one |
| `ClassCastException ... ComponentProperties` on Spark `gui_build` | Install-specific defect; fall back to `engine_build` on a separate engine workspace |
| `extract` says "input port has no columns" | The fragment has no upstream boundary; a source-only joblet port is not supported — report the limitation instead of faking an input |
| `extract` says external `CONNECTION` reference | A `t*Configuration` component stays in the source job; either keep the connection inside the joblet or rebind it manually |
