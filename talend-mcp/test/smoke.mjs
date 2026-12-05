import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { scan, encode, decode } from '../src/xml.js';
import { listItems, readItem, searchItems, itemDependencies } from '../src/items.js';
import { toolMap } from '../src/tools.js';

const here = path.dirname(new URL(import.meta.url).pathname);
const workspace = process.env.TALEND_MCP_WORKSPACE ?? path.resolve(here, '../../talend-tac');

// 1. Scanner: escaped quotes and newlines must survive, spans must point at values.
const source = `<talendfile:ProcessType jobType="Standard">
  <node componentName="tJava" posX="1" posY="2">
    <elementParameter field="TEXT" name="UNIQUE_NAME" value="tJava_1"/>
    <elementParameter field="TEXT" name="LABEL" value="A &quot;quoted&quot; label"/>
    <elementParameter field="MEMO" name="COMMENT" value="line1&#xA;line2"/>
  </node>
  <node componentName="tJava" posX="3" posY="4">
    <elementParameter field="TEXT" name="UNIQUE_NAME" value="tJava_2"/>
    <elementParameter field="TEXT" name="LABEL" value="second"/>
  </node>
  <connection connectorName="FLOW" label="x" source="a" target="b"/>
</talendfile:ProcessType>`;
const tags = scan(source);
const node = tags.find((tag) => tag.name === 'node');
const label = tags.find((tag) => tag.attrs.name === 'LABEL');
assert.equal(label.attrs.value, 'A "quoted" label');
assert.equal(tags.find((tag) => tag.attrs.name === 'COMMENT').attrs.value, 'line1\nline2');
assert.equal(source.slice(label.spans.value[0], label.spans.value[1]), 'A &quot;quoted&quot; label');
assert.equal(encode('a\nb"c&d'), 'a&#xA;b&quot;c&amp;d');
assert.equal(decode(encode('a\nb"c&d')), 'a\nb"c&d');
assert.ok(node.spans, 'node spans recorded');

// 2. Real workspace reads, when it is present.
if (fs.existsSync(path.join(workspace, 'talend-211465637'))) {
  const config = { workspace, studio: '/nonexistent', engineData: null, project: 'CDP', java: null };
  const items = listItems(config);
  assert.ok(items.length > 200, `expected a populated project, got ${items.length} items`);
  assert.ok(items.every((item) => !item.id.startsWith('temp/')), 'temp/ must be excluded');
  assert.ok(items.some((item) => item.type === 'Routine'));

  const job = items.find((item) => item.type === 'Job' && item.name === 'J_META_CheckConnections');
  assert.ok(job, 'expected J_META_CheckConnections');
  assert.equal(job.label, 'J_META_CheckConnections', 'sidecar metadata must be readable');
  const parsed = readItem(config, job.file);
  assert.ok(parsed.nodes.length > 1, 'job must have nodes');
  assert.ok(parsed.connections.length > 0, 'job must have connections');
  assert.ok(parsed.contexts.length > 0, 'job must have contexts');

  const orchestrated = itemDependencies(config, 'J_META_IngestionBatch');
  assert.ok(orchestrated.some((dep) => dep.kind === 'joblet'), 'joblet references must be resolved');

  const found = searchItems(config, { query: 'ImpalaConnectionDefault', limit: 5 });
  assert.ok(found.total >= 1, 'context search must find something');
  console.log(`workspace: ${items.length} items, ${parsed.nodes.length} nodes in ${parsed.name}`);
} else {
  console.log(`workspace skipped: ${workspace}`);
}

// 3. Write path on a throwaway project: parameter_set must edit only the value.
const root = fs.mkdtempSync(path.join(os.tmpdir(), 'talend-mcp-'));
const project = path.join(root, 'Project');
fs.mkdirSync(path.join(project, 'process', 'Test'), { recursive: true });
fs.writeFileSync(path.join(project, 'talend.project'),
  '<?xml version="1.0" encoding="UTF-8"?>\n<xmi:XMI><TalendProperties:Project technicalLabel="T" label="t"/></xmi:XMI>\n');
const itemFile = path.join(project, 'process', 'Test', 'J_Test_0.1.item');
fs.writeFileSync(itemFile, source);
fs.writeFileSync(itemFile.replace(/\.item$/, '.properties'),
  '<?xml version="1.0" encoding="UTF-8"?>\n<xmi:XMI><TalendProperties:Property id="1" label="J_Test" description="old"/></xmi:XMI>\n');

const config = { workspace: root, studio: '/nonexistent', engineData: null, project: 'T', java: null };
toolMap.get('parameter_set').handler(config, { item: 'J_Test', node: 'tJava_1', parameter: 'LABEL', value: 'new "label"' });
toolMap.get('properties_set').handler(config, { item: 'J_Test', description: 'new\ndesc' });
assert.throws(
  () => toolMap.get('parameter_set').handler(config, { item: 'J_Test', node: 'tJava', parameter: 'LABEL', value: 'x' }),
  /ambiguous/,
  'two components of the same type must not be addressable by component name',
);
assert.throws(
  () => toolMap.get('parameter_set').handler(config, { item: 'J_Test', node: 'tJava_1', parameter: 'LABEL' }),
  /value is required/,
  'a missing value must not blank the parameter',
);

const written = fs.readFileSync(itemFile, 'utf8');
assert.match(written, /name="LABEL" value="new &quot;label&quot;"/);
assert.match(written, /name="COMMENT" value="line1&#xA;line2"/, 'other parameters must stay intact');
assert.match(fs.readFileSync(itemFile.replace(/\.item$/, '.properties'), 'utf8'), /description="new&#xA;desc"/);

const routineDir = path.join(project, 'code', 'routines');
fs.mkdirSync(routineDir, { recursive: true });
const routineFile = path.join(routineDir, 'R_Test_0.1.item');
fs.writeFileSync(routineFile, 'package routines;\npublic class R_Test {}\n');
toolMap.get('routine_write').handler(config, { item: 'R_Test', source: 'package routines;\npublic class R_Test { int x; }\n' });
assert.match(fs.readFileSync(routineFile, 'utf8'), /int x;/);
assert.throws(
  () => toolMap.get('routine_write').handler(config, { item: 'R_Test' }),
  /source is required/,
  'a missing source must not truncate the routine',
);
assert.throws(
  () => toolMap.get('routine_write').handler(config, { item: 'J_Test', source: 'x' }),
  /not a source item/,
  'routine_write must refuse XML designs',
);

fs.rmSync(root, { recursive: true, force: true });
console.log('smoke: ok');
