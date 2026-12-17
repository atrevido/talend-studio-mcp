# Changelog

## v0.13.0 — Unreleased

This minor release adds compatible operations on top of v0.12.0, the first source release.

- Extend `gui_edit_job_graph` to append one native FLOW branch to an existing Spark Joblet, using `addNode`, `setSchema`, and `connect`; no physical Joblet port or existing-schema edits.
- Add guarded Spark Batch `tJava` insertion, single-input/single-output Spark Joblet replacement, and intermediate flag normalization. `setSparkJavaCode` updates only native `CODE` on 1–64 exact `tJava` nodes, pins the item version and revision, and reports hashes rather than source. Its 128 KiB limit covers the full bridge request. Spark Batch saves require an exclusive repository lock and retain a pre-save backup. See [Native Job Designer](docs/ARCHITECTURE.md#native-job-designer).
- Add [Spark Batch private backups on Windows](docs/ARCHITECTURE.md#windows-private-backup-requirements) for fixed local NTFS paths that pass ownership, DACL, and reparse-point checks. Add a standalone Windows CI gate for the backup policy; this does not verify live Studio or enable offline writes. POSIX behavior is unchanged.
- Add [live custom Java routine tools](docs/ARCHITECTURE.md#live-custom-java-routines) for source read, cache-only status, and revision-pinned source replacement without compilation.

## v0.12.0 — Native Job Designer

- Unified the MCP server and Studio bridge release version.
- Added `gui_create_job` for two native root Job graphs: Standard `tFixedFlowInput` → `tLogRow`, and local Spark Batch `tFixedFlowInput` → `tSqlRow` → `tLogRow`. Confirmed creation verifies the live graph and builds without running the Job.
- Added `gui_edit_job_graph` for revision-guarded FLOW names, visible node labels, technical node IDs, and absolute grid positions on closed Standard and Spark Batch Jobs. The tool does not build or run the Job. See [Native Job Designer](docs/ARCHITECTURE.md#native-job-designer) for refusals and readback limits.
- Distribute a source ZIP with `SHA256SUMS`. Compile the bridge locally against Talend Studio with Java 21 using the [installer](README.md#install). No Talend vendor jars or npm publication.
- License the project's code and documentation under the [GNU Affero General Public License, version 3 only](LICENSE) (`AGPL-3.0-only`); third-party software is not covered.

Live Studio verification was on bridge `0.11.95` on macOS only; v0.12.0 has not been verified in a running Studio.
