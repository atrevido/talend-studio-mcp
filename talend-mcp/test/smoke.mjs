import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { scan, encode, decode } from '../src/xml.js';
import { listItems, readItem, searchItems, itemDependencies } from '../src/items.js';
import { toolMap } from '../src/tools.js';
import { studioRunning } from '../src/config.js';

// 1. Scanner: escaped quotes and newlines must survive, spans must point at values.
const source = `<?xml version="1.0" encoding="UTF-8"?>
<talendfile:ProcessType jobType="Standard">
  <context name="Default">
    <contextParameter name="message" value="hello"/>
  </context>
  <node componentName="tJava" posX="1" posY="2">
    <elementParameter field="TEXT" name="UNIQUE_NAME" value="tJava_1"/>
    <elementParameter field="TEXT" name="LABEL" value="A &quot;quoted&quot; label"/>
    <elementParameter field="MEMO" name="COMMENT" value="line1&#xA;line2"/>
  </node>
  <node componentName="tJava" posX="3" posY="4">
    <elementParameter field="TEXT" name="UNIQUE_NAME" value="tJava_2"/>
    <elementParameter field="TEXT" name="LABEL" value="second"/>
  </node>
  <node componentName="JL_Example">
    <elementParameter field="TEXT" name="UNIQUE_NAME" value="JL_Example_1"/>
    <elementParameter field="TEXT" name="FAMILY" value="Joblets"/>
  </node>
  <connection connectorName="FLOW" label="row1" source="tJava_1" target="tJava_2"/>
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

// 2. Read and write only a self-contained, throwaway workspace.
const root = fs.mkdtempSync(path.join(os.tmpdir(), 'talend-mcp-'));
function fixture(relative, text) {
  const file = path.join(root, 'Project', relative);
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, text);
  return file;
}

try {
  fixture('talend.project',
    '<?xml version="1.0" encoding="UTF-8"?>\n<xmi:XMI><TalendProperties:Project technicalLabel="TEST_PROJECT"/></xmi:XMI>\n');
  const itemFile = fixture('process/Examples/J_Test_0.1.item', source);
  const properties = '<?xml version="1.0" encoding="UTF-8"?>\n<xmi:XMI><TalendProperties:Property id="1" label="J_Test" description="old"/></xmi:XMI>\n';
  const propertiesFile = fixture('process/Examples/J_Test_0.1.properties', properties);
  const routineSource = 'package routines;\npublic class R_Test {}\n';
  const routineFile = fixture('code/routines/R_Test_0.1.item', routineSource);
  const jobletFile = fixture('joblets/JL_Example_0.1.item', '<talendfile:JobletProcess/>');
  fixture('temp/Ignored_0.1.item', source);

  const config = { workspace: root, studio: path.join(root, 'no-studio'), project: 'TEST_PROJECT' };
  assert.deepEqual(listItems(config).map(({ id, type }) => [id, type]).sort(), [
    ['code/routines/R_Test_0.1', 'Routine'],
    ['joblets/JL_Example_0.1', 'Joblet'],
    ['process/Examples/J_Test_0.1', 'Job'],
  ]);
  const job = readItem(config, 'J_Test');
  assert.equal(job.label, 'J_Test', 'sidecar metadata must be readable');
  assert.deepEqual(job.nodes.map(({ id }) => id), ['tJava_1', 'tJava_2', 'JL_Example_1']);
  assert.equal(job.connections[0].label, 'row1');
  assert.equal(job.contexts[0].parameters.message, 'hello');
  assert.deepEqual(itemDependencies(config, 'J_Test'), [
    { kind: 'joblet', id: 'joblets/JL_Example_0.1', file: jobletFile, exists: true },
  ]);
  assert.equal(searchItems(config, { query: 'j_test' }).items[0].file, itemFile);

  const parameterSet = (args) => toolMap.get('parameter_set').handler(config, { item: 'J_Test', parameter: 'LABEL', ...args });
  const propertiesSet = () => toolMap.get('properties_set').handler(config, { item: 'J_Test', description: 'new\ndesc' });
  const routineWrite = (args) => toolMap.get('routine_write').handler(config, { item: 'R_Test', ...args });
  const labelChange = { node: 'tJava_1', value: 'new "label"' };
  const routineChange = { source: 'package routines;\npublic class R_Test { int x; }\n' };

  if (studioRunning()) {
    assert.throws(() => parameterSet(labelChange), /Talend Studio is running/);
    assert.throws(propertiesSet, /Talend Studio is running/);
    assert.throws(() => routineWrite(routineChange), /Talend Studio is running/);
    assert.equal(fs.readFileSync(itemFile, 'utf8'), source);
    assert.equal(fs.readFileSync(propertiesFile, 'utf8'), properties);
    assert.equal(fs.readFileSync(routineFile, 'utf8'), routineSource);
    console.log('smoke: Studio closure not confirmed; offline write refusal verified, successful-write cases skipped');
  } else {
    parameterSet(labelChange);
    propertiesSet();
    routineWrite(routineChange);
    assert.throws(() => parameterSet({ node: 'tJava', value: 'x' }), /ambiguous/);
    assert.throws(() => parameterSet({ node: 'tJava_1' }), /value is required/);
    assert.throws(() => routineWrite({}), /source is required/);
    assert.throws(() => routineWrite({ item: 'J_Test', source: 'x' }), /not a source item/);
    assert.equal(fs.readFileSync(itemFile, 'utf8'), source.replace('A &quot;quoted&quot; label', 'new &quot;label&quot;'));
    assert.equal(fs.readFileSync(propertiesFile, 'utf8'), properties.replace('description="old"', 'description="new&#xA;desc"'));
    assert.equal(fs.readFileSync(routineFile, 'utf8'), routineChange.source);
  }
} finally {
  fs.rmSync(root, { recursive: true, force: true });
}
console.log('smoke: ok');
