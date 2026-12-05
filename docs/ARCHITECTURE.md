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
| Offline writes (`parameter_set`, `properties_set`, `routine_write`) | `.item` / `.properties` on disk | Refused while Studio runs; no merge with unsaved edits |
| Live (`gui_*`) | Studio repository model | Authoritative while Studio runs; revisions checked before write |
| Engine (`engine_*`) | Separate workspace, headless CommandLine | Isolated; must not share a workspace with the GUI |

## Bridge contract

- Transport: TCP on loopback, default port 47531, overridable with `-Dtalend.mcp.port`.
- Discovery: the plugin writes the bound port to `~/.talend-mcp/port`; diagnostics go to `~/.talend-mcp/bridge.log`.
- Framing: one request per line, one JSON reply per request. No IDs, no batching.
- Threading: one daemon thread per connection; the Eclipse UI thread is touched only through `Display.syncExec`.
- Identity: `ping` returns product id, workspace path, and pid, so a client can tell which Studio it is talking to.

## Write invariants

1. Any mutation is validated against the live model first; a failed validation saves nothing.
2. A target item with an open editor is refused rather than silently merged.
3. A stale revision (source or target changed since the plan) is refused; the caller must re-plan.
4. Secrets are masked on the way out; no tool echoes context passwords.
5. Dry-run is the default for `gui_apply_changes` and `gui_extract_subgraph`; applying requires `confirm: true` for extraction.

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
- Windows is untested; process and launcher details differ.
