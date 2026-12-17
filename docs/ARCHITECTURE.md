# Architecture

## Components

```mermaid
flowchart TB
  subgraph client[AI client]
    MCP[MCP client / agent]
  end

  subgraph node[talend-mcp]
    S[Serve stdio JSON-RPC]
    X[XML scanner: read .item]
    W[Write guards: refuse while Studio runs]
    C[Bridge client: line JSON]
    E[Engine driver: Talend CommandLine]
  end

  subgraph studio[Talend Studio 8]
    P[talend-studio-bridge]
    R[Repository model / EMF]
  end

  MCP <--> S
  S --> X --> F[(workspace items)]
  S --> W --> F
  S <--> C <--> P <--> R
  S --> E --> F
```

## Data paths

| Path | Scope | Consistency |
|---|---|---|
| Offline reads (`projects`, `item_get`, `job_graph`, `deps`, `item_diff`) | `.item` XML on disk | Snapshot; may lag the live Studio model |
| Offline writes (`parameter_set`, `properties_set`, `routine_write`) | `.item` / `.properties` on disk | macOS and Linux only; refuses if `pgrep` finds Studio or cannot determine its status. No merge with unsaved edits |
| Live (`gui_*`) | Studio repository model | Authoritative while Studio runs; use revision pins where supported |
| Engine (`engine_*`) | Separate workspace, headless CommandLine | Isolated; must not share a workspace with the GUI |

## Bridge contract

- Transport: TCP on loopback, default port 47531, overridable with `-Dtalend.mcp.port`.
- Discovery: the plugin writes the bound port to `~/.talend-mcp/port`; diagnostics go to `~/.talend-mcp/bridge.log`.
- Framing: one request per line, one JSON reply per request. No IDs, no batching.
- Threading: one daemon thread per connection; the Eclipse UI thread is touched only through `Display.syncExec`.
- Identity: `ping` returns the bridge version, product id, workspace path, and pid, so a client can verify which Studio and bridge it is talking to.

## Write invariants

1. The write tools validate before saving; do not treat a transport, save, or readback failure as proof that no changes were saved.
2. Close an existing target item's editor before writing rather than relying on a merge.
3. If a revision-pinned operation refuses a stale revision, refresh the model and preview again.
4. Masking in some context and parameter views is not a general-purpose redaction pass for designs, code, or logs.
5. `gui_apply_changes`, `gui_extract_subgraph`, `gui_create_job`, `gui_edit_job_graph`, and `gui_routine_write` default to dry-run. To write, pass `dryRun: false` and `confirm: true`.

## Native Job Designer

### Create a Job

`gui_create_job` accepts exactly two ordered paths, with one native `FLOW` link per adjacent pair:

| `kind` | Ordered components |
|---|---|
| `standard` | `tFixedFlowInput` → `tLogRow` |
| `sparkBatch` | `tFixedFlowInput` → `tSqlRow` → `tLogRow` |

Supply the current project's exact technical name, a new Job label, `nodes`, and `links`. Each node has an `id`, `component`, `x` and `y` (integer coordinates from 0 to 10,000), `schema`, and `parameters`. Each link has `from`, `to`, `label`, and `connector: "FLOW"`. Schemas have 1–16 columns of type `id_String`, `id_Integer`, `id_Long`, or `id_Boolean`; `nullable` defaults to `true`.

- `tFixedFlowInput`: `NB_ROWS` from 1 to 1,000 and `VALUES` with one type-matched literal per column in schema order. No expressions.
- `tSqlRow`: `SQL_QUERY` is an unquoted `SELECT * FROM flowLabel` or `SELECT col1, col2 FROM flowLabel`. The table name is the exact first FLOW label, and the schema must match the projection in order. Spark Batch uses local Spark 3.5.x with the Dataset API.
- `tLogRow`: `PRINT_HEADER` is a boolean, and its schema must match the incoming FLOW.

Preview checks the request and native component availability without creating an item. On apply the bridge creates a new root Job at item version `0.1` in the current writable project. The server verifies its live Studio design, then builds at the verified revision without running it. Packaging uses [offline Maven in Studio](../README.md#maven-for-live-job-builds). Creation does not overwrite existing Jobs or roll back the new one if readback or build fails. Inspect the result's `applied` and `newItem` before retrying.

### Edit an existing graph

Target the latest version of one editable item in the current project. Use its exact repository item ID from `gui_job_graph`, not its label, and close its editor before preview or apply. Preview returns changes and a revision. Apply requires a matching `expectedRevision` from preview or live `gui_job_graph`, plus `dryRun: false` and `confirm: true`. A changed batch requires an exclusive repository lock and is rechecked after locking. Client readback verifies the live Studio model, not an independent reload of persisted files. The edit tool neither builds nor runs the item. On an uncertain result (`applied: "unknown"`, unverified rollback or lock release), inspect the item and lock state before retrying.

#### Naming and layout in Standard and Spark Batch Jobs

Submit 1–64 operations using original IDs, FLOW endpoints, and FLOW labels throughout, even when renaming them.

| Operation | Scope |
|---|---|
| `renameFlow` | Rename a native `FLOW` identified by original `from`, `to`, and `label`. `name` replaces both its label and technical name, not the connector or physical port. |
| `setNodeLabel` | Set the visible `label` of `node` without changing its technical ID. Labels are limited to 128 characters and cannot contain substitution tokens (`__`). |
| `renameNode` | Set the technical ID of `node` to `name` and update supported native references, including edge endpoints and matching FLOW metadata. Use this instead of editing `UNIQUE_NAME` through `gui_apply_changes`. |
| `moveNode` | Set the absolute `column` and `row` of `node`. Grid spacing defaults to 10 pixels and accepts 1–400 pixels. Each resulting coordinate must be 0–10,000 pixels; occupied final cells are refused. |

These operations do not add or remove nodes or links, rewire a graph, or edit arbitrary code, SQL, or schemas. Technical renames refuse collisions, opaque component models, unsupported executable parameters and table expressions, and unresolved or ambiguous references. The only SQL rewrite is the `FROM` identifier of an unambiguous literal projection on a single-FLOW-input Spark `tSqlRow` when its input FLOW is renamed.

#### Append a branch to a Spark Joblet

Use a separate structural batch to append one native `FLOW` path: `tFixedFlowInput` → [`tSqlRow` →] `tLogRow`. Use `addNode` for each new node, exactly one `setSchema` per new node, and `connect` for each link, in any operation order. New nodes follow the [creation schema and parameter rules](#create-a-job). The source can be new or an active `tFixedFlowInput` with a compatible built-in schema and exactly one free FLOW output whose metadata name equals its node ID. The batch cannot edit existing schemas or connect to physical `INPUT`/`OUTPUT` ports. The bridge checks the persisted design against the pinned model before editing and against the planned design after saving.

#### Edit a `tJava` in a Spark Batch Job

Submit exactly one Spark Batch operation per request, separate from naming/layout and Spark Joblet structural batches.

| Operation | Scope |
|---|---|
| `insertSparkJava` | Insert a native `tJava` on an eligible `FLOW` or physical `OUTPUT_1` edge at an unoccupied grid cell. Identify the original edge by `from`, `to`, and `label`, and supply a new outgoing label as `newFlow`. |
| `replaceSparkJoblet` | Replace the exact `node` of an eligible Spark Joblet instance with a native `tJava` in place, preserving both link labels. The instance must have one input and one physical `OUTPUT_1` port; the bridge also checks schemas and affected references. |
| `normalizeSparkJavaFlags` | Set only the existing `START`, `SUBTREE_START`, and `END_OF_FLOW` `CHECK` flags to `false` on the exact `node` of an active intermediate `tJava`. It must have one main `FLOW` or physical `OUTPUT_1` input and one main `FLOW` output. This preserves `CODE`, `LABEL`, and wiring, and refuses an already-normalized node. |
| `setSparkJavaCode` | Replace only the existing native `CODE` (`MEMO_EDITOR_JAVA`) on 1–64 distinct, exact `tJava` node IDs in one save. In the operation, supply the exact item `expectedVersion` (for example `0.1`) and `updates` entries with `node` and `code`. Each replacement must be nonblank XML-compatible text and differ from the current value. This does not edit `CLASS_CODE`, `IMPORT`, flags, or topology. |

Insert and replace use non-executable native defaults and set the three intermediate flags to `false`. The topology checks for insert, replace, and normalize require active main row edges with explicit `lineStyle="0"`; unsupported or ambiguous topology is refused. Use a bridge that supports the requested Spark Batch operation.

`setSparkJavaCode` has a **128 KiB (131,072 bytes)** limit for the full UTF-8 bridge request: `editJobGraph `, the serialized JSON (including escapes), and the terminating newline. Its preview and receipt report ordered before/after SHA-256 hashes of the UTF-8 source, not the source itself. The edit does not compile or validate Java semantics.

The Spark Batch save path verifies the locked baseline, retains a private backup before saving, and verifies the persisted design and repository lock release. A returned `backupId` identifies `~/.talend-mcp/<backupId>/` on the Studio host, with `design.item` and `locked.properties`. Treat backups as sensitive. The bridge does not automatically restore the backup or unlock a pre-existing lock.

#### Windows private backup requirements

The `.talend-mcp` backup root must be on a fixed local NTFS volume, on a path without reparse points (including junctions) in its ancestry. The Windows account running Studio must own both `.talend-mcp` and its immediate parent. The discretionary ACL (DACL) presented by .NET must allow only that account, `SYSTEM`, and the built-in Administrators group on the checked directories and files. The bridge uses inbox Windows PowerShell 5.1 only to check filesystem metadata, not to write backup contents or change permissions.

If the checks fail, the bridge refuses before the native repository save. It does not repair ownership or ACLs; a refused attempt can leave empty backup files or an empty directory. The bridge forces the backup files to storage and reads back their bytes. It does not flush directory entries on Windows; the POSIX path, including its directory flushes, is unchanged.

## Live custom Java routines

Use `gui_items` to obtain the exact ID of an existing custom routine in the current Java project. `gui_routine_read` returns source and a revision and refuses a dirty editor. `gui_routine_status` returns cached editor and repository status without source; its revision is not verified against persisted files, and its lock state is not authoritative. It does not refresh or unlock the routine.

Close the routine editor and preview the complete source replacement with `gui_routine_write`. Apply with `dryRun: false`, `confirm: true`, and the current `expectedRevision` from read or preview, not `proposedRevision`. The save path acquires a fresh exclusive lock, checks the persisted revision under lock, and verifies the saved source and lock release. The tool does not create, rename, or compile routines or edit built-in routines. On an uncertain result, inspect the source and lock state before retrying; a refresh refusal requires a fresh repository read or reload, not another write.

## Subgraph extraction

`gui_extract_plan` computes the cut boundary, the rewire plan, and symbols that cannot be moved automatically (`rdd_*`, `RecordOut_*`, `tSqlRow` views). `gui_extract_subgraph` then:

1. creates the joblet,
2. copies nodes with native component parameters,
3. creates ports for the boundary schemas,
4. rewires the source job to a joblet instance,
5. rebuilds and verifies when asked.

Refusals: cycles through the new joblet, dangling references, moving an entire fragment (nothing left behind), incomplete boundary schemas, source-only fragments without an upstream port, and external connection components (`t*Configuration`) that would stay behind while the moved node still references them.

## Known limitations

- Source-only fragments cannot become joblet inputs; the port would have to be faked.
- Nested schemas cannot cross a FLOW boundary without manual rebinding.
- `tJDBCInput`/similar connection-backed components reference external `t*Configuration` items; moving them requires keeping the connection inside the joblet or a manual rebind.
- Some Spark installs throw `ClassCastException: String -> ComponentProperties` on `gui_build`; use the headless engine.
- See the [README](../README.md) for the scope of live Studio verification.
