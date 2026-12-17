#!/bin/sh
set -eu

CDPATH= cd "$(dirname "$0")/.."

# Explicit release inputs: never recurse into a directory or copy local fixtures.
set -- \
  VERSION LICENSE README.md CHANGELOG.md docs/ARCHITECTURE.md \
  install.sh install.ps1 scripts/install.mjs scripts/package.sh scripts/version.mjs test/install.mjs \
  talend-mcp/package.json talend-mcp/bin/talend-mcp.js \
  talend-mcp/src/config.js talend-mcp/src/engine.js \
  talend-mcp/src/gui-create-job.js talend-mcp/src/gui-edit-job-graph.js talend-mcp/src/gui.js \
  talend-mcp/src/gui-routine.js \
  talend-mcp/src/items.js talend-mcp/src/server.js talend-mcp/src/tools.js \
  talend-mcp/src/xml.js \
  talend-mcp/test/gui-create-job.mjs talend-mcp/test/gui-edit-job-graph.mjs talend-mcp/test/smoke.mjs \
  talend-mcp/test/gui-routine.mjs \
  talend-studio-bridge/META-INF/MANIFEST.MF talend-studio-bridge/build.sh \
  talend-studio-bridge/src/dev/talend/mcp/CreateJobGraph.java \
  talend-studio-bridge/src/dev/talend/mcp/EditJobGraph.java \
  talend-studio-bridge/src/dev/talend/mcp/Json.java \
  talend-studio-bridge/src/dev/talend/mcp/McpActivator.java \
  talend-studio-bridge/src/dev/talend/mcp/SparkBatchGraph.java \
  talend-studio-bridge/src/dev/talend/mcp/SparkBatchSave.java \
  talend-studio-bridge/src/dev/talend/mcp/SparkJobletGraph.java \
  talend-studio-bridge/src/dev/talend/mcp/StudioRoutine.java \
  talend-studio-bridge/src/dev/talend/mcp/WindowsSparkBackup.java \
  talend-studio-bridge/test/dev/talend/mcp/ApplyJobGraphTest.java \
  talend-studio-bridge/test/dev/talend/mcp/OpenSparkEditorTest.java \
  talend-studio-bridge/test/dev/talend/mcp/SparkBatchGraphTest.java \
  talend-studio-bridge/test/dev/talend/mcp/SparkBatchSaveTest.java \
  talend-studio-bridge/test/dev/talend/mcp/SparkCodeWireTest.java \
  talend-studio-bridge/test/dev/talend/mcp/SparkJobletGraphTest.java \
  talend-studio-bridge/test/dev/talend/mcp/StudioRoutineTest.java \
  talend-studio-bridge/test/dev/talend/mcp/WindowsSparkBackupTest.java \
  talend-studio-bridge/test/dev/talend/mcp/JobGraphTest.java

for source do
  # Reject symlinks in both the file and its parent directories.
  path=$source
  while :; do
    if [ -L "$path" ]; then
      printf 'Release input is a symlink: %s\n' "$path" >&2
      exit 1
    fi
    case "$path" in
      */*) path=${path%/*} ;;
      *) break ;;
    esac
  done
  if [ ! -f "$source" ]; then
    printf 'Missing release input: %s\n' "$source" >&2
    exit 1
  fi
done

version=$(node scripts/version.mjs)
archive="talend-studio-mcp-v$version.zip"
mkdir -p dist
work=$(mktemp -d dist/.package.XXXXXXXXXX)
trap 'rm -rf "$work"' 0
zip -q -X -MM "$work/$archive" "$@"
unzip -q "$work/$archive" -d "$work/extracted"

# Discover sources only for verification; the allowlist above controls the ZIP.
runtime_sources() {
  find talend-mcp/src talend-mcp/bin talend-studio-bridge/src \
    \( -type f -o -type l \) \( -name '*.js' -o -name '*.java' \)
}
runtime_sources > "$work/runtime.expected"
(cd "$work/extracted" && runtime_sources) > "$work/runtime.actual"
LC_ALL=C sort -o "$work/runtime.expected" "$work/runtime.expected"
LC_ALL=C sort -o "$work/runtime.actual" "$work/runtime.actual"
if ! diff -u "$work/runtime.expected" "$work/runtime.actual"; then
  printf 'Runtime source list differs from the ZIP; check the release allowlist.\n' >&2
  exit 1
fi
while IFS= read -r source; do
  cmp "$source" "$work/extracted/$source"
done < "$work/runtime.expected"
cmp LICENSE "$work/extracted/LICENSE"
(
  cd "$work/extracted"
  node scripts/version.mjs
  node --input-type=module -e '
    import assert from "node:assert/strict";
    import { readFileSync } from "node:fs";
    const pkg = JSON.parse(readFileSync("talend-mcp/package.json", "utf8"));
    assert.equal(pkg.license, "AGPL-3.0-only", "Incorrect archived package license");
    await import("./talend-mcp/src/tools.js");
  '
)
(
  cd "$work"
  shasum -a 256 "$archive" > SHA256SUMS
  shasum -a 256 -c SHA256SUMS
)
mv "$work/$archive" "$work/SHA256SUMS" dist/
