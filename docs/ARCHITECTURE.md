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
5. `gui_apply_changes`, `gui_extract_subgraph`, `gui_create_job`, and `gui_edit_job_graph` default to dry-run. To write, pass `dryRun: false` and `confirm: true`.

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

### Edit an existing Job

`gui_edit_job_graph` accepts 1–64 operations on the latest version of one existing editable Standard or Spark Batch Job in the current project. Use the exact repository item ID from `gui_job_graph`, not the Job label, and close its editor before preview or apply. Use original IDs, FLOW endpoints, and FLOW labels throughout the batch, even when the batch renames them.

| Operation | Scope |
|---|---|
| `renameFlow` | Rename a native `FLOW` identified by original `from`, `to`, and `label`. `name` replaces both its label and technical name, not the connector or physical port. |
| `setNodeLabel` | Set the visible `label` of `node` without changing its technical ID. Labels are limited to 128 characters and cannot contain substitution tokens (`__`). |
| `renameNode` | Set the technical ID of `node` to `name` and update supported native references, including edge endpoints and matching FLOW metadata. Use this instead of editing `UNIQUE_NAME` through `gui_apply_changes`. |
| `moveNode` | Set the absolute `column` and `row` of `node`. Grid spacing defaults to 10 pixels and accepts 1–400 pixels. Each resulting coordinate must be 0–10,000 pixels; occupied final cells are refused. |

The tool does not add or remove nodes or links, rewire a graph, or edit arbitrary code, SQL, or schemas. Technical renames refuse collisions, opaque component models, unsupported executable parameters and table expressions, and unresolved or ambiguous references. The only SQL rewrite is the `FROM` identifier of an unambiguous literal projection on a single-FLOW-input Spark `tSqlRow` when its input FLOW is renamed.

Preview returns the diff and revision. Apply requires that revision (or the matching live `gui_job_graph` revision) as `expectedRevision`, along with explicit confirmation. A changed batch requires an exclusive repository lock and is rechecked after locking. Readback verifies the live Studio model, not an independent reload of persisted files. The edit tool neither builds nor runs the Job. If the result reports `applied: "unknown"` or unverified rollback or lock release, inspect the Job and repository lock state before retrying.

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
