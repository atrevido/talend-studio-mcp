# Changelog

## v0.12.0 — Native Job Designer

- Unified the MCP server and Studio bridge release version.
- Added `gui_create_job` for two native root Job graphs: Standard `tFixedFlowInput` → `tLogRow`, and local Spark Batch `tFixedFlowInput` → `tSqlRow` → `tLogRow`. Confirmed creation verifies the live graph and builds without running the Job.
- Added `gui_edit_job_graph` for revision-guarded FLOW names, visible node labels, technical node IDs, and absolute grid positions on closed Standard and Spark Batch Jobs. The tool does not build or run the Job. See [Native Job Designer](docs/ARCHITECTURE.md#native-job-designer) for refusals and readback limits.
- Distribute a source ZIP with `SHA256SUMS`. Compile the bridge locally against Talend Studio with Java 21 using the [installer](README.md#install). No Talend vendor jars or npm publication.
- License the project's code and documentation under the [GNU Affero General Public License, version 3 only](LICENSE) (`AGPL-3.0-only`); third-party software is not covered.

Live Studio verification was on bridge `0.11.95` on macOS only; v0.12.0 has not been verified in a running Studio.
