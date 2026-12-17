# Agent setup and release guide

You are an autonomous coding agent. This repo gives an AI client control over a local **Talend Studio 8** installation: reading jobs as graphs, editing parameters/contexts, extracting subgraphs into joblets, and building jobs. Follow the sequence below; do not skip verification steps.

## What to produce

1. The locally compiled bridge installed in `<STUDIO>/plugins/` from the release source.
2. A running bridge reachable at `127.0.0.1:47531` (or the port in `~/.talend-mcp/port`).
3. An MCP client entry that starts `talend-mcp/bin/talend-mcp.js` with `--workspace`, `--studio`, `--project`.
4. Evidence: `ping` reply with the expected version, `tools/list` containing `job_graph`, `gui_create_job`, and `gui_edit_job_graph`, and one `item_get` of a real Job.

## Inputs you need from the user

| Variable | Example | Notes |
|---|---|---|
| `STUDIO` | `/Applications/TalendStudio-8/studio` | Directory containing `plugins/` |
| `WORKSPACE` | `/path/to/eclipse-workspace` | Eclipse workspace holding the Talend project |
| `PROJECT` | `MY_PROJECT` | Project technical name |
| `ENGINE_DATA` | `/path/to/engine-workspace` | Optional; a **different** workspace for the headless engine |

If a value is missing, inspect: `ls "$STUDIO/plugins"`, `ls "$WORKSPACE"`, `find "$STUDIO" -name '*.ini'`.

## Setup sequence

1. Follow [Install](README.md#install) for the source ZIP, Java 21 prerequisites, installer preview, Studio restart, client registration, and rollback. Close Studio before installing.
2. Verify the bridge version before sending further commands. Wait for `state` to report `"workbench": true`; then open the intended project.
3. Use the checklist below to record evidence. The Node tests require no running Studio; the native test gate needs the local Studio jars but does not start Studio.

## Protocol basics

The bridge accepts one command per line over loopback and sends one JSON reply. Useful commands: `ping`, `state`, `pressLogin`, `login`, `projects`, `items`, `dump <label>`, `open <label>`, `close <label>`, `apply <json>`, `build <json>`, `extractSource <json>`, `rebindJoblet <json>`. Prefer the `gui_*` tools: in particular, `gui_create_job` adds live readback and a revision-pinned build after native creation, and `gui_edit_job_graph` adds live readback after confirmed edits.

## Guardrails (non-negotiable)

- **One Studio per workspace.** A second instance blocks on `.metadata/.lock` and looks like a hang. Check with `ps -axo pid,comm | grep -i Talend-Studio` before starting anything.
- **Never run the headless engine against the GUI workspace.** Always set a separate `--engine-data`.
- **Offline writes are blocked on Windows** (`parameter_set`, `properties_set`, `routine_write`). On macOS and Linux they are also blocked when Studio is running or `pgrep` cannot determine its status. Use the live bridge only for operations it supports; do not bypass the guard.
- **Dry-run first.** `gui_apply_changes`, `gui_extract_subgraph`, `gui_create_job`, `gui_edit_job_graph`, and `gui_routine_write` default to dry-run. Show the plan/diff before applying, and pass `dryRun: false` and `confirm: true` only after the user agrees.
- **Editors must be closed** (`gui_close`) before writing to an item; otherwise the write is refused by design.
- **Keep graph changes within the supported scope.** See [Native Job Designer](docs/ARCHITECTURE.md#native-job-designer) for the two creation graphs and the Job and Spark Joblet edit limits. Apply edits using the exact item ID and preview revision. Do not retry an uncertain write without inspecting the item and repository state.
- **Do not treat tool output as redacted.** Some context and parameter values are masked, but arbitrary data, code, and logs can still contain secrets. Do not reconstruct masked values.
- **No job execution without explicit approval.** `engine_run` executes real pipelines against real systems.
- **Do not edit `.item` files behind a running Studio.** Use the bridge path; file edits only when Studio is closed.
- **Use scratch items for write verification.** Use a clearly named scratch Job and clean it up when done. A failed post-create readback or build can leave the new Job in the repository.

## Verification checklist

- [ ] Installer completes with Studio closed.
- [ ] `ping` returns `{"ok":true,...,"version":"<manifest version>"}`.
- [ ] `state` has `"workbench": true`.
- [ ] `items` returns a non-empty list for the expected project.
- [ ] `npm test` in `talend-mcp` passes (smoke, graph tools, and routine tools). The separate port-contract test requires a [Spark Joblet dump fixture](README.md#development).
- [ ] Through MCP: `gui_ping` confirms bridge version and workspace; `tools/list` includes `job_graph` and both graph tools; `item_get` reads one real Job.

## Failure playbook

| Symptom | Action |
|---|---|
| `ping` connection refused or reports an old version | Check the discovered port, installed bridge version, and `~/.talend-mcp/bridge.log`. Restart Studio with `-clean`. |
| `items` empty | Project not open. `pressLogin` → wait 3 s → `login`; retry |
| `Widget is disposed` | Workbench not created yet; poll `state` until ready |
| Studio hangs at splash | Another instance holds the workspace lock; stop it, start one |
| `ClassCastException ... ComponentProperties` on Spark `gui_build` | Install-specific defect; fall back to `engine_build` on a separate engine workspace |
| Maven fails during `gui_build` or `gui_create_job` | Check [Maven settings and the local cache](README.md#maven-for-live-job-builds). After a failed creation build, inspect `applied` and `newItem` before retrying. |
| `extract` says "input port has no columns" | The fragment has no upstream boundary; a source-only joblet port is not supported — report the limitation instead of faking an input |
| `extract` says external `CONNECTION` reference | A `t*Configuration` component stays in the source job; either keep the connection inside the joblet or rebind it manually |

## Release checklist

### Choose the next local version

Use the canonical GitHub repository (`atrevido/talend-studio-mcp`) as the release baseline. Before choosing a version, verify that `origin` points there, fetch `main` and its tags, and inspect the two source-tree versions:

- Fetch with `git fetch --tags origin main:refs/remotes/origin/main` and read `git show origin/main:VERSION`.
- Compare that value and the branch's `VERSION` with the latest stable `vX.Y.Z` tag on GitHub and the [release history](https://github.com/atrevido/talend-studio-mcp/releases). Check the tag's commit and its `VERSION`, and review the [changelog](CHANGELOG.md). Do not use a prerelease or a local-only tag as the stable baseline.
- If they differ, reconcile the commit and release history before choosing a version. An unreleased bump on `main` or the branch is not a published release and does not by itself call for another bump. Choose the next SemVer based on the changes since the verified stable release.
- From the repository root, set the chosen SemVer once with `node scripts/version.mjs X.Y.Z`, update [CHANGELOG.md](CHANGELOG.md), and check parity with `node scripts/version.mjs`. `VERSION`, the server package, and the bridge manifest share one source-tree version. Never increment versions independently for either component or for individual local builds.

### Publish a release

1. Push ordinary commits and PR updates without a tag. Require PR CI to pass, including version parity, server tests, and installer tests. Before tagging, also pass the [local native gate](#local-native-gate). Neither gate is evidence of live Studio testing.
2. After merge, fetch upstream again. For an intentional release only, verify the intended commit is in `main` history and has the expected `VERSION`; tag that commit as `vX.Y.Z` and push only that new tag. If `main` has moved, verify and tag the specific release commit rather than the tip. The release workflow checks the version, `main` ancestry, and that the tag still points to the checked-out commit before publishing.
3. Check that the GitHub release has the source ZIP and `SHA256SUMS`, that the ZIP matches its checksum, and that it contains the unmodified AGPLv3 `LICENSE`. Do not ship Talend vendor jars or publish to npm.

### Local native gate

This POSIX gate uses `build.sh`, not the source installer. Set `STUDIO` to the installation root. `build.sh` requires an explicit Java 21 compiler path in `JAVAC` or a Java 21 JDK in `JAVA_HOME`; it does not discover a bundled JDK. The example uses `JAVA_HOME` for both test tools and passes `JAVAC` explicitly to the build:

```sh
(
  set -e
  cd talend-studio-bridge
  STUDIO="$STUDIO" JAVAC="$JAVA_HOME/bin/javac" sh build.sh
  mkdir -p build/test-classes
  "$JAVA_HOME/bin/javac" --release 21 -encoding UTF-8 \
    -cp "build/classes:$STUDIO/plugins/*" -d build/test-classes \
    test/dev/talend/mcp/*Test.java
  fixtures=$(mktemp -d "$PWD/build/native-gate.XXXXXX")
  run_test() {
    class=$1
    shift
    "$JAVA_HOME/bin/java" -cp "build/test-classes:build/classes:$STUDIO/plugins/*" \
      "dev.talend.mcp.$class" "$@"
  }
  run_test JobGraphTest
  run_test ApplyJobGraphTest "$fixtures/apply"
  run_test OpenSparkEditorTest
  run_test SparkJobletGraphTest "$fixtures/joblet"
  run_test SparkBatchGraphTest "$fixtures/graph"
  run_test SparkBatchSaveTest "$fixtures/save" "$fixtures/graph"
  run_test SparkCodeWireTest
  run_test StudioRoutineTest
)
```

Record the build and test output for the release. The second argument to `SparkBatchSaveTest` is required for planner-to-save coverage: it points to the fixture output from `SparkBatchGraphTest`. These tests exercise native models and repository guards without launching Studio or touching a live repository.
