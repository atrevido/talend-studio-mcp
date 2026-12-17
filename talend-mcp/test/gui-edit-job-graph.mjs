import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import { readFile } from 'node:fs/promises';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { readItem } from '../src/items.js';
import { toolMap } from '../src/tools.js';
import { scan } from '../src/xml.js';

const before = 'a'.repeat(64);
const ops = [
  { op: 'renameNode', node: 'tFixedFlowInput_1', name: 'Source_1' },
  { op: 'setNodeLabel', node: 'tFixedFlowInput_1', label: 'Constant source' },
  { op: 'moveNode', node: 'tFixedFlowInput_1', column: 7, row: 3 },
  { op: 'renameFlow', from: 'tFixedFlowInput_1', to: 'tLogRow_1', label: 'row1', name: 'rows' },
];
const spec = { project: 'TEST_PROJECT', item: '_test_job', ops };
const edited = `<talendfile:ProcessType>
  <node componentName="tFixedFlowInput" posX="70" posY="30">
    <elementParameter name="UNIQUE_NAME" value="Source_1"/>
    <elementParameter name="LABEL" value="Constant source"/>
    <metadata connector="FLOW" name="Source_1"/>
  </node>
  <node componentName="tLogRow" posX="500" posY="30"><elementParameter name="UNIQUE_NAME" value="tLogRow_1"/></node>
  <connection connectorName="FLOW" label="rows" metaname="Source_1" source="Source_1" target="tLogRow_1">
    <elementParameter name="UNIQUE_NAME" value="rows"/>
  </connection>
</talendfile:ProcessType>`;
const hash = (xml) => createHash('sha256').update(xml, 'utf8').digest('hex');
const revision = hash(edited);

async function bridge(t, handler, { raw = false } = {}) {
  const calls = [];
  const server = net.createServer((socket) => {
    socket.setEncoding('utf8');
    let buffer = '';
    socket.on('data', (data) => {
      buffer += data;
      if (!buffer.includes('\n')) return;
      const line = buffer.slice(0, buffer.indexOf('\n'));
      calls.push(line);
      const response = handler(line);
      socket.end(`${raw ? response : JSON.stringify(response)}\n`);
    });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise((resolve) => server.close(resolve)));
  return { calls, config: { guiPort: server.address().port } };
}

test('default preview, with parsed grid and revision from native bridge', async (t) => {
  const { config, calls } = await bridge(t, () => ({ ok: true, dryRun: true, applied: false, revision: before,
    changes: [{ op: 'moveNode', node: 'tFixedFlowInput_1', before: [10, 10], after: [70, 30] }] }));
  const tool = toolMap.get('gui_edit_job_graph');
  assert.ok(tool, 'gui_edit_job_graph is advertised');
  const result = await tool.handler(config, spec);
  assert.equal(result.ok, true);
  assert.equal(result.applied, false);
  assert.equal(result.revision, before);
  assert.deepEqual(result.changes[0].after, [70, 30]);
  assert.equal(calls.length, 1);
  assert.deepEqual(JSON.parse(calls[0].slice('editJobGraph '.length)),
    { ...spec, dryRun: true, confirm: false, grid: 10 });
});

test('confirmed batch pins and verifies readback; mismatched FLOW technical name is partial failure', async (t) => {
  for (const [xml, ok] of [[edited, true], [edited.replace('value="rows"', 'value="row1"'), false]]) {
    const saved = hash(xml);
    const { config, calls } = await bridge(t, (line) => line === 'dump _test_job'
      ? { ok: true, id: '_test_job', label: 'Example', version: '0.1', type: 'ProcessItemImpl', revision: saved, xml }
      : { ok: true, applied: true, dryRun: false, id: '_test_job', version: '0.1',
        type: 'ProcessItemImpl', revision: saved, previousRevision: before, changes: [], references: [] });
    const result = await toolMap.get('gui_edit_job_graph').handler(config, {
      ...spec, dryRun: false, confirm: true, expectedRevision: before,
    });
    assert.equal(result.ok, ok);
    assert.equal(result.applied, true);
    assert.equal(result.graphVerified, ok);
    if (ok) assert.equal(result.graphVerificationSource, 'liveStudioModel');
    assert.equal(JSON.parse(calls[0].slice('editJobGraph '.length)).expectedRevision, before);
    assert.deepEqual(calls.slice(1), ['dump _test_job']);
  }
});

test('confirmation and revision gate; stale or open editor blocks readback', async (t) => {
  const { config, calls } = await bridge(t, () => ({ ok: false, applied: false, error: 'closed editor and current revision required' }));
  const edit = toolMap.get('gui_edit_job_graph').handler;
  for (const args of [
    { ...spec, dryRun: false, expectedRevision: before },
    { ...spec, dryRun: false, confirm: true },
    { ...spec, grid: 0 },
  ]) assert.equal((await edit(config, args)).ok, false);
  assert.deepEqual(calls, []);
  const result = await edit(config, { ...spec, dryRun: false, confirm: true, expectedRevision: before });
  assert.equal(result.applied, false);
  assert.equal(calls.length, 1);
});

test('move cell × grid accepts 10000 px and rejects overflow before transport', async (t) => {
  const { config, calls } = await bridge(t, () => ({ ok: true, dryRun: true, applied: false, revision: before }));
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const at = (column, row) => ({ ...spec, grid: 400, ops: [{ op: 'moveNode', node: 'Source_1', column, row }] });
  for (const [column, row] of [[26, 0], [0, 26], [1.5, 0], [-1, 0], [0, '5']]) {
    assert.equal((await edit(config, at(column, row))).step, 'validate');
  }
  assert.deepEqual(calls, []);
  assert.equal((await edit(config, at(25, 25))).ok, true);
  assert.equal(calls.length, 1);
});

test('unverified native rollback remains an unknown write outcome and stops before readback', async (t) => {
  const { config, calls } = await bridge(t, () => ({
    ok: false, applied: 'unknown', rollback: 'unverified', lockRelease: 'unverified', error: 'edit failed',
  }));
  const result = await toolMap.get('gui_edit_job_graph').handler(config, {
    ...spec, dryRun: false, confirm: true, expectedRevision: before,
  });
  assert.equal(result.ok, false);
  assert.equal(result.applied, 'unknown');
  assert.equal(result.rollback, 'unverified');
  assert.equal(result.lockRelease, 'unverified');
  assert.equal(calls.length, 1);
});

test('gui_job_graph self-closing connections do not capture subjob parameters', async (t) => {
  const xml = edited.replace('</talendfile:ProcessType>', `
    <connection connectorName="OUTPUT_1" label="physicalRows" metaname="OUTPUT_1"
      source="Source_1" target="tLogRow_1"/>
    <subjob>
      <elementParameter name="UNIQUE_NAME" value="Source_1"/>
    </subjob>
  </talendfile:ProcessType>`);
  const { config, calls } = await bridge(t, () => ({
    ok: true, id: '_test_job', label: 'Example', version: '0.1', revision: hash(xml), xml,
  }));
  const { connections } = await toolMap.get('gui_job_graph').handler(config, { item: '_test_job' });
  assert.deepEqual(connections.map(({ label, connector, parameters, values, uniqueName }) => ({
    label, connector, parameters, values, uniqueName,
  })), [
    { label: 'rows', connector: 'FLOW', parameters: { UNIQUE_NAME: 'rows' }, values: ['rows'], uniqueName: 'rows' },
    { label: 'physicalRows', connector: 'OUTPUT_1', parameters: {}, values: [], uniqueName: null },
  ]);
  assert.deepEqual(calls, ['dump _test_job']);
});

test('gui_job_graph summary exposes live pin, coordinates and FLOW UNIQUE_NAME; generic setter refuses technical rename', async (t) => {
  const { config, calls } = await bridge(t, () => ({
    ok: true, id: '_test_job', label: 'Example', version: '0.1', revision, xml: edited,
  }));
  const result = await toolMap.get('gui_job_graph').handler(config, { item: '_test_job' });
  assert.equal(result.revision, revision);
  assert.deepEqual(result.nodes.slice(0, 1).map(({ id, posX, posY }) => ({ id, posX, posY })),
    [{ id: 'Source_1', posX: 70, posY: 30 }]);
  assert.equal(result.connections[0].uniqueName, 'rows');
  const apply = await toolMap.get('gui_apply_changes').handler(config, { dryRun: false, confirm: true,
    items: [{ item: '_test_job', ops: [{ kind: 'param', node: 'Source_1', name: 'UNIQUE_NAME', value: 'Unsafe' }] }] });
  assert.equal(apply.ok, false);
  assert.match(apply.error, /gui_edit_job_graph/);
  assert.deepEqual(calls, ['dump _test_job']);
});

test('public graphs mask sensitive values in every structured representation', async (t) => {
  const xml = `<?xml version="1.0"?>
<talendfile:ProcessType>
  <node componentName="tFixedFlowInput">
    <elementParameter name="UNIQUE_NAME" value="source_1"/>
    <elementParameter name="PASSWORD" value="sentinel-first"/>
    <elementParameter name="PASSWORD" value="sentinel-last">
      <elementValue elementRef="ENTRY" value="sentinel-nested"/>
      <mapperTableEntries expression="sentinel-expression"/>
    </elementParameter>
    <elementParameter name="OPTIONS">
      <elementValue elementRef="apiToken" value="sentinel-table"/>
      <elementValue elementRef="enabled" value="true"/>
    </elementParameter>
    <elementParameter field="PASSWORD" name="AUTH" value="sentinel-typed"/>
    <elementParameter field="PASSWORD" name="AUTH_REF" value="context.auth"/>
    <elementParameter field="PASSWORD" name="AUTH_UNSET" value=""/>
    <elementParameter name="LABEL" value="Visible"/>
  </node>
  <node componentName="tLogRow">
    <elementParameter field="PASSWORD" name="UNIQUE_NAME" value="sentinel-typed-id"/>
    <elementParameter field="PASSWORD" name="LABEL" value="sentinel-typed-label"/>
  </node>
  <connection connectorName="FLOW" source="source_1" target="sink_1" label="rows">
    <elementParameter name="accessToken" value="sentinel-edge">
      <elementValue elementRef="ENTRY" value="sentinel-edge-nested"/>
    </elementParameter>
    <elementParameter name="UNIQUE_NAME" value="rows"/>
  </connection>
  <context name="Default">
    <contextParameter name="privateKey" value="sentinel-context"/>
    <contextParameter name="auth" type="id_Password" value="sentinel-context-typed" repositoryContextId="_exampleContext"/>
    <contextParameter name="authUnset" type="id_Password" value=""/>
    <contextParameter name="message" value="hello"/>
  </context>
</talendfile:ProcessType>`;
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'talend-graph-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  const item = path.join(root, 'Example_0.1.item');
  fs.writeFileSync(item, xml);
  const disk = { workspace: root };
  const live = await bridge(t, () => ({ ok: true, xml }));
  const graphs = [
    ['gui_job_graph (editor)', await toolMap.get('gui_job_graph').handler(live.config, { item: '_test_job', detail: 'full' })],
    ['gui_job_graph (saved)', await toolMap.get('gui_job_graph').handler(disk, { item, source: 'saved', detail: 'full' })],
    ...['item_get', 'job_graph'].map((name) => [name, toolMap.get(name).handler(disk, { item })]),
  ];
  for (const [name, graph] of graphs) {
    assert.equal(JSON.stringify(graph).includes('sentinel-'), false, `${name} leaked a sensitive value`);
    const [node] = graph.nodes;
    assert.equal(node.parameters.PASSWORD, '***', name);
    assert.deepEqual(node.parameterValues.PASSWORD, ['***', '***'], name);
    assert.equal(node.parameters.LABEL, 'Visible', name);
    assert.deepEqual(node.tableRefs, [
      { ref: 'ENTRY', value: '***' }, { ref: 'apiToken', value: '***' }, { ref: 'enabled', value: 'true' },
    ], name);
    assert.equal(graph.connections[0].parameters.UNIQUE_NAME, 'rows', name);
    assert.deepEqual(graph.connections[0].values, ['***', '***', 'rows'], name);
  }
  assert.deepEqual(graphs[2][1].contexts[0].parameters, { privateKey: '***', auth: '***', authUnset: '', message: 'hello' });
  assert.equal(readItem(disk, item).nodes[0].parameterValues.PASSWORD[0], 'sentinel-first');

  for (const [source, config, ref] of [['editor', live.config, '_test_job'], ['saved', disk, item]]) {
    await t.test(`gui_params (${source})`, async () => {
      const result = await toolMap.get('gui_params').handler(config, { item: ref, source });
      assert.equal(JSON.stringify(result).includes('sentinel-'), false, 'typed password leaked');
      const parameters = Object.fromEntries(result.nodes[0].parameters.map((parameter) => [parameter.name, parameter]));
      assert.equal(parameters.PASSWORD.value, '***');
      assert.deepEqual(parameters.AUTH, { name: 'AUTH', field: 'PASSWORD', value: '***', isContext: false });
      assert.deepEqual(parameters.AUTH_REF, { name: 'AUTH_REF', field: 'PASSWORD', value: '***', isContext: true });
      assert.equal(parameters.AUTH_UNSET.value, '');
      assert.equal(parameters.LABEL.value, 'Visible');
      assert.equal(result.nodes[1].id, '***');
      assert.equal(result.nodes[1].label, '***');
    });
    await t.test(`gui_contexts (${source})`, async () => {
      const result = await toolMap.get('gui_contexts').handler(config, { item: ref, source });
      const json = JSON.stringify(result);
      assert.equal(json.includes('sentinel-'), false, 'typed password leaked');
      assert.deepEqual(JSON.parse(json).groups[0].parameters, [
        { name: 'privateKey', type: '', source: 'built-in', valueSet: true },
        { name: 'auth', type: 'id_Password', source: 'repository', valueSet: true },
        { name: 'authUnset', type: 'id_Password', source: 'built-in', valueSet: false },
        { name: 'message', type: '', source: 'built-in', value: 'hello', valueSet: true },
      ]);
    });
  }
});

test('offline writes fail closed without pgrep', (t) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'talend-no-pgrep-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  const item = path.join(root, 'R_Example_0.1.item');
  fs.writeFileSync(item, 'package routines;\npublic class R_Example {}\n');
  const checkRefusal = () => {
    const result = spawnSync(process.execPath, ['--input-type=module', '-e', `
    import { toolMap } from ${JSON.stringify(new URL('../src/tools.js', import.meta.url).href)};
    const [workspace, item] = process.argv.slice(1);
    try {
      toolMap.get('routine_write').handler({ workspace }, { item, source: 'unexpected write' });
    } catch (error) {
      console.error(error.message);
      process.exitCode = 1;
    }
    `, root, item], { env: { ...process.env, PATH: root, Path: root }, encoding: 'utf8' });
    assert.ifError(result.error);
    assert.equal(result.status, 1, 'offline write should refuse without a successful process check');
    assert.match(result.stderr, /cannot determine whether Talend Studio is running/);
    assert.equal(fs.readFileSync(item, 'utf8'), 'package routines;\npublic class R_Example {}\n');
  };
  checkRefusal();
  if (process.platform === 'darwin' || process.platform === 'linux') {
    const probe = path.join(root, 'pgrep');
    fs.writeFileSync(probe, '#!/bin/sh\nexit 2\n', { mode: 0o755 });
    checkRefusal();
    fs.writeFileSync(probe, '#!/bin/sh\necho "process check failed" >&2\nexit 1\n');
    checkRefusal();
  }
});

const jobletType = 'SparkJobletProcessItemImpl';
const columns = [
  { name: 'title', type: 'id_String' },
  { name: 'count', type: 'id_Integer', nullable: false },
  { name: 'total', type: 'id_Long' },
  { name: 'active', type: 'id_Boolean' },
];
const structural = { project: 'TEST_PROJECT', item: '_test_joblet', grid: 20, ops: [
  { op: 'addNode', node: 'Source_1', component: 'tFixedFlowInput', column: 0, row: 4,
    parameters: { NB_ROWS: 2, VALUES: ['A "quote" \\ backslash', -3, 2147483648, true] } },
  { op: 'addNode', node: 'Sql_1', component: 'tSqlRow', column: 16, row: 4,
    parameters: { SQL_QUERY: 'SELECT * FROM rows' } },
  { op: 'addNode', node: 'Log_1', component: 'tLogRow', column: 30, row: 4,
    parameters: { PRINT_HEADER: false } },
  { op: 'setSchema', node: 'Source_1', schema: columns },
  { op: 'setSchema', node: 'Sql_1', schema: columns },
  { op: 'setSchema', node: 'Log_1', schema: columns },
  { op: 'connect', from: 'Source_1', to: 'Sql_1', label: 'rows', connector: 'FLOW' },
  { op: 'connect', from: 'Sql_1', to: 'Log_1', label: 'selected', connector: 'FLOW' },
] };
const columnXml = `<column name="title" type="id_String" nullable="true"/>
  <column name="count" type="id_Integer" nullable="false"/>
  <column name="total" type="id_Long" nullable="true"/>
  <column name="active" type="id_Boolean" nullable="true"/>`;
const sourceXml = `<node componentName="tFixedFlowInput" posX="0" posY="80">
  <elementParameter name="UNIQUE_NAME" value="Source_1"/>
  <elementParameter name="USE_SINGLEMODE" value="true"/>
  <elementParameter name="NB_ROWS" value="2"/>
  <elementParameter field="TABLE" name="VALUES">
    <elementValue elementRef="SCHEMA_COLUMN" value="title"/>
    <elementValue elementRef="VALUE" value="&quot;A \\&quot;quote\\&quot; \\\\ backslash&quot;"/>
    <elementValue elementRef="SCHEMA_COLUMN" value="count"/>
    <elementValue elementRef="VALUE" value="-3"/>
    <elementValue elementRef="SCHEMA_COLUMN" value="total"/>
    <elementValue elementRef="VALUE" value="2147483648L"/>
    <elementValue elementRef="SCHEMA_COLUMN" value="active"/>
    <elementValue elementRef="VALUE" value="true"/>
  </elementParameter>
  <metadata connector="FLOW" name="Source_1">${columnXml}</metadata>
</node>`;
const existingSourceXml = `<node componentName="tFixedFlowInput" posX="80" posY="80">
  <elementParameter name="UNIQUE_NAME" value="ExistingSource"/>
  <metadata connector="FLOW" name="freeOutput">${columnXml}</metadata>
</node>`;
const jobletXml = `<model:JobletProcess xmlns:model="http://www.talend.com/joblet.ecore"
    jobType="Big_Data_Batch" framework="Spark">
  ${sourceXml}
  <node componentName="tSqlRow" posX="320" posY="80">
    <elementParameter name="UNIQUE_NAME" value="Sql_1"/>
    <elementParameter name="SQL_CONTEXT" value="SparkSession"/>
    <elementParameter name="SQL_QUERY" value="&quot;SELECT * FROM rows&quot;"/>
    <metadata connector="FLOW" name="Sql_1">${columnXml}</metadata>
  </node>
  <node componentName="tLogRow" posX="600" posY="80">
    <elementParameter name="UNIQUE_NAME" value="Log_1"/>
    <elementParameter name="PRINT_HEADER" value="false"/>
    <metadata connector="FLOW" name="Log_1">${columnXml}</metadata>
  </node>
  <connection connectorName="FLOW" label="rows" metaname="Source_1" source="Source_1" target="Sql_1">
    <elementParameter name="UNIQUE_NAME" value="rows"/>
  </connection>
  <connection connectorName="FLOW" label="selected" metaname="Sql_1" source="Sql_1" target="Log_1"/>
  <jobletNodes componentName="OUTPUT">
    <elementParameter name="UNIQUE_NAME" value="OUTPUT_1"/>
    <metadata connector="FLOW" name="OUTPUT_1"/>
  </jobletNodes>
</model:JobletProcess>`;

async function jobletBridge(t, args, xml, { type = jobletType, receipt = {}, dump = {} } = {}) {
  const identity = { id: args.item, version: '0.1', label: 'ExistingJoblet', type };
  const revision = hash(xml);
  return bridge(t, (line) => line === `dump ${args.item}`
    ? { ok: true, ...identity, revision, xml, ...dump }
    : { ok: true, ...identity, dryRun: false, applied: true, previousRevision: args.expectedRevision,
      revision, changes: [], ...receipt });
}

test('Spark Joblet structural batch previews by default and verifies a confirmed native chain', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const { config, calls } = await jobletBridge(t, structural, jobletXml,
    { receipt: { dryRun: true, applied: false, revision: before } });
  const preview = await edit(config, structural);
  assert.equal(preview.ok, true, preview.error);
  assert.equal(preview.revision, before);
  assert.deepEqual(calls.map((line) => JSON.parse(line.slice('editJobGraph '.length))),
    [{ ...structural, dryRun: true, confirm: false }]);

  const apply = { ...structural, dryRun: false, confirm: true, expectedRevision: preview.revision };
  const saved = await jobletBridge(t, apply, jobletXml);
  const result = await edit(saved.config, apply);
  assert.equal(result.ok, true, result.error);
  assert.equal(result.applied, true);
  assert.equal(result.graphVerified, true);
  assert.equal(result.revision, hash(jobletXml));
  assert.deepEqual(JSON.parse(saved.calls[0].slice('editJobGraph '.length)), apply);
  assert.deepEqual(saved.calls.slice(1), ['dump _test_joblet']);
});

test('Spark Joblet connects to an existing free FLOW output with a named metadata table', async (t) => {
  const args = { ...structural, dryRun: false, confirm: true, expectedRevision: before,
    ops: structural.ops.filter(({ node }) => node !== 'Source_1')
      .map((op) => op.from === 'Source_1' ? { ...op, from: 'ExistingSource' } : op).reverse() };
  const body = jobletXml.replace(sourceXml, existingSourceXml)
    .replace('metaname="Source_1" source="Source_1"', 'metaname="freeOutput" source="ExistingSource"');
  const wrapped = `<xmi:XMI xmlns:xmi="http://www.omg.org/XMI">${body}</xmi:XMI>`;
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const good = await jobletBridge(t, args, wrapped);
  const result = await edit(good.config, args);
  assert.equal(result.graphVerified, true, result.error);

  const bad = await jobletBridge(t, args, wrapped.replace('metaname="freeOutput"', 'metaname="ExistingSource"'));
  const failed = await edit(bad.config, args);
  assert.equal(failed.applied, true);
  assert.equal(failed.graphVerified, false);
  assert.equal(failed.step, 'readback');
  assert.match(failed.error, /FLOW.*rows/);
});

test('Spark Joblet can connect a new source directly to the sink without SQL', async (t) => {
  const args = { ...structural, dryRun: false, confirm: true, expectedRevision: before,
    ops: [structural.ops[0], structural.ops[2], structural.ops[3], structural.ops[5],
      { op: 'connect', from: 'Source_1', to: 'Log_1', label: 'rows', connector: 'FLOW' }] };
  const xml = jobletXml.replace(/<node componentName="tSqlRow"[\s\S]*?<\/node>/, '')
    .replace('target="Sql_1"', 'target="Log_1"').replace(/<connection[^>]*label="selected"[^>]*\/>/, '');
  const { config } = await jobletBridge(t, args, xml);
  const result = await toolMap.get('gui_edit_job_graph').handler(config, args);
  assert.equal(result.ok, true, result.error);
  assert.equal(result.graphVerified, true);
});

test('Spark Joblet verifies source literals only under the VALUES parameter', async (t) => {
  const args = { ...structural, dryRun: false, confirm: true, expectedRevision: before };
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const withoutValues = await jobletBridge(t, args, jobletXml.replace('name="VALUES"', 'name="OTHER_TABLE"'));
  const invalid = await edit(withoutValues.config, args);
  assert.equal(invalid.graphVerified, false);
  assert.equal(invalid.applied, true);
  assert.match(invalid.error, /parameters.*Source_1/);

  const withOtherTable = await jobletBridge(t, args, jobletXml.replace('<elementParameter field="TABLE" name="VALUES">',
    `<elementParameter field="TABLE" name="OTHER_TABLE"><elementValue elementRef="VALUE" value="ignore"/></elementParameter>
     <elementParameter field="TABLE" name="VALUES">`));
  const valid = await edit(withOtherTable.config, args);
  assert.equal(valid.graphVerified, true, valid.error);
});

test('Spark Joblet structural batch rejects malformed operations before bridge transport', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const { config, calls } = await bridge(t, () => ({ ok: false, error: 'unexpected transport' }));
  const withOp = (index, fields) => structural.ops.map((op, i) => i === index ? { ...op, ...fields } : op);
  for (const [invalid, ops] of [
    ['mixed legacy and structural', [...structural.ops, spec.ops[0]]],
    ['non-allowlisted component', withOp(0, { component: 'tJava' })],
    ['grid overflow', withOp(0, { column: 501 })],
    ['duplicate node', withOp(1, { node: 'source_1' })],
    ['bad literal count', withOp(0, { parameters: { NB_ROWS: 2, VALUES: ['only one'] } })],
    ['bad literal type', withOp(0, { parameters: { NB_ROWS: 2, VALUES: ['ok', 2147483648, 1, true] } })],
    ['unbounded SQL', withOp(1, { parameters: { SQL_QUERY: 'SELECT 1 FROM rows; DROP TABLE x' } })],
    ['wrong parameter for component', withOp(2, { parameters: { SQL_QUERY: 'SELECT * FROM rows' } })],
    ['arbitrary parameters', withOp(2, { parameters: { PRINT_HEADER: true, CODE: 'code' } })],
    ['unsupported schema type', withOp(3, { schema: [{ name: 'data', type: 'id_Object' }] })],
    ['non-boolean nullable', withOp(3, { schema: [{ name: 'data', type: 'id_String', nullable: null }] })],
    ['duplicate schema column', withOp(3, { schema: [...columns, { name: 'TITLE', type: 'id_String' }] })],
    ['schema change on an existing node', withOp(3, { node: 'Existing_1' })],
    ['missing schema', structural.ops.filter((op) => op !== structural.ops[3])],
    ['duplicate schema', [...structural.ops, structural.ops[3]]],
    ['extra field', withOp(3, { table: 'other' })],
    ['unsafe endpoint', withOp(6, { from: '../Source_1' })],
    ['non-FLOW connector', withOp(6, { connector: 'ITERATE' })],
  ]) {
    const result = await edit(config, { ...structural, ops });
    assert.equal(result.ok, false, invalid);
    assert.equal(result.step, 'validate', invalid);
    assert.equal(result.applied, false, invalid);
  }
  assert.deepEqual(calls, []);
});

test('Spark Joblet accepts native default design attributes only with the confirmed Joblet type', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const args = { ...structural, dryRun: false, confirm: true, expectedRevision: before };
  for (const attrs of ['framework="Spark"', 'jobType="Big_Data_Batch"', '', 'jobType="" framework=""']) {
    const xml = jobletXml.replace('jobType="Big_Data_Batch" framework="Spark"', attrs);
    const { config } = await jobletBridge(t, args, xml);
    const result = await edit(config, args);
    assert.equal(result.ok, true, `${attrs || '(omitted)'}: ${result.error ?? ''}`);
    assert.equal(result.graphVerified, true);
  }

  const defaults = jobletXml.replace('jobType="Big_Data_Batch" framework="Spark"', '');
  const wrongType = await jobletBridge(t, args, defaults, { dump: { type: 'JobletProcessItemImpl' } });
  const mismatch = await edit(wrongType.config, args);
  assert.equal(mismatch.graphVerified, false);
  assert.equal(mismatch.step, 'readback');
  assert.equal(mismatch.applied, true);
  const wrongDesign = await jobletBridge(t, args, defaults.replaceAll('model:JobletProcess', 'model:ProcessType'));
  const wrongRoot = await edit(wrongDesign.config, args);
  assert.equal(wrongRoot.graphVerified, false);
  assert.match(wrongRoot.error, /Spark Joblet/);
});

test('Spark Joblet rejects wrong receipts and reports partial apply on mismatched readback', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const args = { ...structural, dryRun: false, confirm: true, expectedRevision: before };
  const stalePreview = { ...structural, expectedRevision: before };
  const preview = await jobletBridge(t, stalePreview, jobletXml, {
    receipt: { dryRun: true, applied: false, revision: 'b'.repeat(64) },
  });
  assert.equal((await edit(preview.config, stalePreview)).ok, false);
  assert.equal(preview.calls.length, 1);
  for (const receipt of [{ type: 'MapReduceProcessItemImpl' }, { previousRevision: 'b'.repeat(64) }]) {
    const stub = await jobletBridge(t, args, jobletXml, { receipt });
    const result = await edit(stub.config, args);
    assert.equal(result.ok, false);
    assert.equal(result.graphVerified, false);
    assert.equal(result.applied, true);
    assert.equal(stub.calls.length, 1);
  }
  for (const [xml, error] of [
    [jobletXml.replace('jobType="Big_Data_Batch"', 'jobType="Standard"'), /Spark Joblet/],
    [jobletXml.replace('framework="Spark"', 'framework="MapReduce"'), /Spark Joblet/],
    [jobletXml.replace('framework="Spark"', 'framework=" "'), /Spark Joblet/],
    [jobletXml.replace('posX="320"', 'posX="321"'), /position.*Sql_1/],
    [jobletXml.replace('name="count" type="id_Integer" nullable="false"',
      'name="count" type="id_Integer" nullable="true"'), /schema.*Source_1/],
    [jobletXml.replace('2147483648L', '2147483649L'), /parameters.*Source_1/],
    [jobletXml.replace('SELECT * FROM rows', 'SELECT title FROM rows'), /parameters.*Sql_1/],
    [jobletXml.replace('name="PRINT_HEADER" value="false"', 'name="PRINT_HEADER" value="true"'), /parameters.*Log_1/],
    [jobletXml.replace('<elementParameter name="UNIQUE_NAME" value="rows"/>',
      '<elementParameter name="UNIQUE_NAME" value="wrong"/>'), /FLOW.*rows/],
  ]) {
    const stub = await jobletBridge(t, args, xml);
    const result = await edit(stub.config, args);
    assert.equal(result.ok, false);
    assert.equal(result.graphVerified, false);
    assert.equal(result.applied, true);
    assert.equal(result.step, 'readback');
    assert.match(result.error, error);
    assert.deepEqual(stub.calls.slice(1), ['dump _test_joblet']);
  }
  const stub = await jobletBridge(t, args, jobletXml, { dump: { xml: `${jobletXml}\n` } });
  const result = await edit(stub.config, args);
  assert.equal(result.graphVerified, false);
  assert.equal(result.applied, true);
  assert.match(result.error, /revision/);
});

const { TALEND_GRAPH_REQUEST, TALEND_GRAPH_XMI } = process.env;
test('Spark Joblet readback of detached Java fixture', { skip: !TALEND_GRAPH_REQUEST && !TALEND_GRAPH_XMI }, async (t) => {
  assert.ok(TALEND_GRAPH_REQUEST && TALEND_GRAPH_XMI, 'provide paths to both request JSON and edited design XMI');
  const request = JSON.parse(await readFile(TALEND_GRAPH_REQUEST, 'utf8'));
  const xml = await readFile(TALEND_GRAPH_XMI, 'utf8');
  const args = { ...request, dryRun: false, confirm: true, expectedRevision: request.expectedRevision ?? before };
  const { config, calls } = await jobletBridge(t, args, xml);
  const result = await toolMap.get('gui_edit_job_graph').handler(config, args);
  assert.equal(result.ok, true, result.error);
  assert.equal(result.graphVerified, true);
  assert.deepEqual(calls.slice(1), [`dump ${args.item}`]);
});

const sparkBatchType = 'MapReduceProcessItemImpl';
const sparkItem = '_spark_job';
const integerSchema = '<column name="input_id" type="id_Integer" nullable="false" length="-1" precision="-1"/>';
const stringSchema = '<column name="output_code" type="id_String" nullable="true" length="40" precision="-1"/>';
const sparkFlags = ['START', 'SUBTREE_START', 'END_OF_FLOW'];
const fixtureNode = (id, component, x, y, table, connector, columns) => `<node componentName="${component}" posX="${x}" posY="${y}">
  <elementParameter name="UNIQUE_NAME" value="${id}"/>
  ${component === 'tJava' ? `<elementParameter name="CODE" value="  // provider default&#xA;&#xD;&#xA;&#x9;// sample"/>
    <elementParameter name="CLASS_CODE" value=""/>
    <elementParameter name="IMPORT" value="//import java.util.List;"/>
    ${sparkFlags.map((flag) => `<elementParameter field="CHECK" name="${flag}" value="false"/>`).join('\n')}` : ''}
  <metadata connector="${connector}" name="${table}">${columns}</metadata>
</node>`;
const fixtureEdge = (from, to, label, connector, metaname, outputId = '') => `<connection connectorName="${connector}" lineStyle="0"
  label="${label}" source="${from}" target="${to}" metaname="${metaname}"${outputId}>
  <elementParameter name="UNIQUE_NAME" value="${label}"/>
</connection>`;
const sourceNode = fixtureNode('Source_1', 'tFixedFlowInput', 20, 40, 'Source_1', 'FLOW', integerSchema);
const customNode = fixtureNode('Custom_1', 'MySparkJoblet', 140, 40, 'OUTPUT_1', 'OUTPUT_1', stringSchema);
const sinkNode = fixtureNode('Sink_1', 'tLogRow', 360, 40, 'Sink_1', 'FLOW', stringSchema);
const otherNode = fixtureNode('Other_1', 'tLogRow', 360, 240, 'Other_1', 'FLOW', integerSchema);
const inputEdge = fixtureEdge('Source_1', 'Custom_1', 'inputRows', 'FLOW', 'Source_1');
const outputEdge = fixtureEdge('Custom_1', 'Sink_1', 'outputRows', 'OUTPUT_1', 'OUTPUT_1', ' outputId="2"');
const otherEdge = fixtureEdge('Source_1', 'Other_1', 'otherRows', 'FLOW', 'Source_1');
const sparkXml = (nodes, edges) => `<talendfile:ProcessType xmlns:talendfile="http://www.talend.org/talendfile"
    framework="Spark" jobType="Big_Data_Batch">${nodes.join('\n')}${edges.join('\n')}</talendfile:ProcessType>`;
const sparkBefore = sparkXml([sourceNode, customNode, sinkNode, otherNode], [inputEdge, outputEdge, otherEdge]);
const insertOp = { op: 'insertSparkJava', from: 'Custom_1', to: 'Sink_1', label: 'outputRows', newFlow: 'afterJava', column: 12, row: 3 };
const replaceOp = { op: 'replaceSparkJoblet', node: 'Custom_1' };
const insertChange = { op: 'insertSparkJava', node: 'tJava_7', x: 240, y: 60, from: 'Custom_1', to: 'Sink_1',
  inputLabel: 'outputRows', outputLabel: 'afterJava' };
const replaceChange = { op: 'replaceSparkJoblet', node: 'tJava_9', x: 140, y: 40, from: 'Source_1', to: 'Sink_1',
  inputLabel: 'inputRows', outputLabel: 'outputRows' };
const sparkInserted = sparkXml([sourceNode, customNode, sinkNode, otherNode,
  fixtureNode('tJava_7', 'tJava', 240, 60, 'tJava_7', 'FLOW', stringSchema),
], [inputEdge, fixtureEdge('Custom_1', 'tJava_7', 'outputRows', 'OUTPUT_1', 'OUTPUT_1', ' outputId="2"'), otherEdge,
  fixtureEdge('tJava_7', 'Sink_1', 'afterJava', 'FLOW', 'tJava_7').replace('</connection>',
    '<elementParameter name="MONITOR_CONNECTION" value="false"/></connection>')]);
const sparkReplaced = sparkXml([sourceNode, fixtureNode('tJava_9', 'tJava', 140, 40, 'tJava_9', 'FLOW', stringSchema),
  sinkNode, otherNode], [fixtureEdge('Source_1', 'tJava_9', 'inputRows', 'FLOW', 'Source_1'),
  fixtureEdge('tJava_9', 'Sink_1', 'outputRows', 'FLOW', 'tJava_9'), otherEdge]);
const sparkSpec = (op, apply = true, baseline = sparkBefore) => ({
  project: 'TEST_PROJECT', item: sparkItem, grid: 20, ops: [op],
  ...(apply ? { dryRun: false, confirm: true, expectedRevision: hash(baseline) } : {}),
});

async function sparkBridge(t, change, after, { beforeDump = {}, afterDump = {}, receipt = {}, baseline = sparkBefore, item = sparkItem } = {}) {
  const identity = { id: item, label: 'SparkExample', version: '0.1', type: sparkBatchType };
  const dump = (xml) => ({ ok: true, ...identity, sparkJavaFlags: true, sparkJavaCode: true, revision: hash(xml), xml });
  let wrote = false;
  return bridge(t, (line) => {
    if (line === `dump ${item}`) return wrote ? { ...dump(after), ...afterDump } : { ...dump(baseline), ...beforeDump };
    const request = JSON.parse(line.slice('editJobGraph '.length));
    wrote = request.dryRun === false;
    return { ok: true, ...identity, dryRun: request.dryRun, applied: wrote,
      revision: hash(wrote ? after : baseline), ...(wrote ? { previousRevision: hash(baseline), lockRelease: 'verified' } : {}),
      changes: [change], ...receipt };
  });
}

function changeFixtureParameter(xml, node, parameter, edit) {
  const tags = scan(xml);
  const identity = tags.findIndex(({ name, attrs, close }) => !close && name === 'elementParameter'
    && attrs.name === 'UNIQUE_NAME' && attrs.value === node);
  const start = tags.slice(0, identity).findLastIndex(({ name, close }) => !close && name === 'node');
  const end = tags.findIndex(({ name, close }, index) => index > identity && close && name === 'node');
  const tag = tags.slice(start + 1, end).find(({ name, attrs, close }) => !close
    && name === 'elementParameter' && attrs.name === parameter);
  assert.ok(identity >= 0 && start >= 0 && end > identity && tag, `missing ${parameter} on fixture node ${node}`);
  return xml.slice(0, tag.start) + edit(xml.slice(tag.start, tag.end)) + xml.slice(tag.end);
}

function flagFailures(xml, node) {
  return sparkFlags.flatMap((flag) => [
    changeFixtureParameter(xml, node, flag, (tag) => tag.replace('value="false"', 'value="true"')),
    changeFixtureParameter(xml, node, flag, () => ''),
    changeFixtureParameter(xml, node, flag, (tag) => tag + tag),
    changeFixtureParameter(xml, node, flag, (tag) => tag.replace('field="CHECK"', 'field="TEXT"')),
  ]);
}

const sparkCodeBackup = 'graph-backup-12345678-9abc-4def-8123-456789abcdef';
const codeParameter = (value) => `<elementParameter field="MEMO_EDITOR_JAVA" name="CODE" value="${value
  .replaceAll('&', '&amp;').replaceAll('"', '&quot;').replaceAll('<', '&lt;')
  .replaceAll('\r', '&#xD;').replaceAll('\n', '&#xA;').replaceAll('\t', '&#x9;')}"/>`;
const codeNodes = Array.from({ length: 7 }, (_, i) => `Snippet_${i + 1}`);
const codeUpdates = codeNodes.map((node) => ({ node, code: `// CODENOTE_${node}: ${'界'.repeat(2700)}\r\n\tlabel("é 🚀 & <");\r\n` }));
const codeBefore = sparkXml(codeNodes.map((node, i) => fixtureNode(node, 'tJava', 20 * i, 40, node, 'FLOW', integerSchema)
  .replace(/<elementParameter name="CODE"[^>]+\/>/, codeParameter(`// before: ${node}\r\n`))), []);
const codeAfter = codeUpdates.reduce((xml, { node, code }) =>
  changeFixtureParameter(xml, node, 'CODE', () => codeParameter(code)), codeBefore);
const codeOp = { op: 'setSparkJavaCode', expectedVersion: '0.1', updates: codeUpdates };
const codeChange = { op: codeOp.op, updates: codeUpdates.map(({ node, code }) => ({
  node, beforeSha256: hash(`// before: ${node}\r\n`), afterSha256: hash(code),
})) };
const codeSpec = (op = codeOp, apply = true, baseline = codeBefore) => sparkSpec(op, apply, baseline);
const codeLine = (args, apply = args.dryRun === false) =>
  `editJobGraph ${JSON.stringify({ ...args, dryRun: !apply, confirm: apply, grid: args.grid ?? 10 })}`;

test('Spark Java CODE preview and apply preserve seven UTF-8/CRLF updates over 54KB through one write', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  for (const apply of [false, true]) {
    const args = codeSpec(codeOp, apply);
    const stub = await sparkBridge(t, codeChange, codeAfter, { baseline: codeBefore,
      receipt: apply ? { backupId: sparkCodeBackup, attachmentReason: 'resource-set-mismatch',
        substage: 'release-verify', lookupObject: 'distinct' } : {},
    });
    const result = await edit(stub.config, args);
    assert.equal(result.ok, true, result.error);
    assert.equal(result.applied, apply);
    assert.deepEqual(result.changes, [codeChange]);
    if (apply) {
      assert.equal(result.graphVerified, true);
      assert.equal(result.backupId, sparkCodeBackup);
      assert.equal(result.attachmentReason, 'resource-set-mismatch');
      assert.equal(result.substage, 'release-verify');
      assert.equal(result.lookupObject, 'distinct');
      assert.equal(stub.calls[0], `dump ${sparkItem}`);
      assert.equal(stub.calls[2], `dump ${sparkItem}`);
    }
    assert.doesNotMatch(JSON.stringify(result), /CODENOTE_/);
    const line = stub.calls[apply ? 1 : 0];
    assert.ok(Buffer.byteLength(`${line}\n`, 'utf8') > 54_000);
    assert.equal(hash(line), hash(codeLine(args)));
    assert.equal(stub.calls.length, apply ? 3 : 1);
  }
});

test('Spark Java CODE rejects oversized complete UTF-8 wire and malformed batches before bridge contact', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const stub = await sparkBridge(t, codeChange, codeAfter, { baseline: codeBefore });
  const single = (code) => ({ ...codeOp, updates: [{ node: codeNodes[0], code }] });
  const wide = '界'.repeat(42_000);
  const atLimit = wide + 'x'.repeat(131_072 - Buffer.byteLength(`${codeLine(codeSpec(single(wide)))}\n`, 'utf8'));
  const oversized = codeSpec(single(`${atLimit}x`));
  assert.equal(Buffer.byteLength(`${codeLine(oversized)}\n`, 'utf8'), 131_073);
  assert.ok(codeLine(oversized).length < 131_072);
  const wrongOps = [
    { ...codeOp, expectedVersion: '0.1\n' }, { ...codeOp, updates: [] },
    { ...codeOp, updates: Array.from({ length: 65 }, (_, i) => ({ node: `Node_${i}`, code: 'x;' })) },
    { ...codeOp, updates: [codeUpdates[0], { ...codeUpdates[1], node: codeUpdates[0].node.toLowerCase() }] },
    { ...codeOp, updates: [{ ...codeUpdates[0], unknown: true }] },
    single(' \t\r\n'), single('\0'), single('work();\u000b'), single('work();\ufffe'), single('\uD800'),
  ];
  for (const args of [oversized, ...wrongOps.map((op) => codeSpec(op)),
    { ...codeSpec(), ops: [codeOp, insertOp] }, { ...codeSpec(), expectedRevision: undefined }]) {
    const result = await edit(stub.config, args);
    assert.deepEqual([result.ok, result.applied, result.step], [false, false, 'validate']);
  }
  assert.deepEqual(stub.calls, []);
  const accepted = await edit(stub.config, codeSpec(single(atLimit)));
  assert.notEqual(accepted.step, 'validate');
  assert.equal(Buffer.byteLength(`${stub.calls[1]}\n`, 'utf8'), 131_072);
});

test('Spark Java CODE rejects missing support, version mismatch, ambiguous CODE and unchanged values before write', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const node = codeNodes[0];
  for (const [baseline, options, op] of [
    [codeBefore, { beforeDump: { sparkJavaCode: undefined } }, codeOp],
    [codeBefore, { beforeDump: { version: '0.2' } }, codeOp],
    [codeBefore, {}, { ...codeOp, updates: [{ node, code: `// before: ${node}\r\n` }] }],
    [changeFixtureParameter(codeBefore, node, 'CODE', (tag) => tag + tag), {}, codeOp],
    [changeFixtureParameter(codeBefore, node, 'CODE', (tag) => tag.replace('MEMO_EDITOR_JAVA', 'TEXT')), {}, codeOp],
    [codeBefore, {}, { ...codeOp, updates: [{ node: '_missing', code: 'work();' }] }],
  ]) {
    const stub = await sparkBridge(t, codeChange, codeAfter, { ...options, baseline });
    const result = await edit(stub.config, codeSpec(op, true, baseline));
    assert.deepEqual([result.ok, result.applied, result.step], [false, false, 'preflight']);
    assert.deepEqual(stub.calls, [`dump ${sparkItem}`]);
    assert.doesNotMatch(JSON.stringify(result), /CODENOTE_/);
  }
});

test('Spark Java CODE sanitizes adverse receipts and rejects collateral readback without retry', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const secret = 'ECHO_TEST_CODE();';
  for (const receipt of [
    { ok: false, applied: 'unknown', stage: 'verifyDetachedRepository', lockRelease: 'unverified', error: 'design-uri-changed' },
    { ok: false, applied: 'unknown', stage: 'verifyDetachedRepository', lockRelease: 'unverified', error: secret,
      attachmentReason: 'design-resource-missing' },
    { changes: [{ ...codeChange, updates: [{ ...codeChange.updates[0], code: secret }, ...codeChange.updates.slice(1)] }] },
    { changes: [{ ...codeChange, updates: [...codeChange.updates].reverse() }] },
    { changes: [{ ...codeChange, updates: [{ ...codeChange.updates[0], beforeSha256: before }, ...codeChange.updates.slice(1)] }] },
    { changes: [{ ...codeChange, updates: [{ ...codeChange.updates[0], afterSha256: before }, ...codeChange.updates.slice(1)] }] },
    { lockRelease: 'unverified', source: secret, attachmentReason: secret },
  ]) {
    const stub = await sparkBridge(t, codeChange, codeAfter, { baseline: codeBefore, receipt: { backupId: sparkCodeBackup, ...receipt } });
    const result = await edit(stub.config, codeSpec());
    assert.deepEqual([result.ok, result.applied, result.backupId], [false, 'unknown', sparkCodeBackup]);
    if (receipt.ok === false) assert.equal(result.error, 'Spark tJava CODE save could not be verified');
    assert.equal(result.reason, receipt.error === 'design-uri-changed' ? 'design-uri-changed' : undefined);
    assert.equal(result.attachmentReason, receipt.attachmentReason === secret ? undefined : receipt.attachmentReason);
    assert.doesNotMatch(JSON.stringify(result), /ECHO_TEST_CODE|CODENOTE_/);
    assert.equal(stub.calls.length, 2);
  }
  for (const backupId of [undefined, secret]) {
    const stub = await sparkBridge(t, codeChange, codeAfter, { baseline: codeBefore, receipt: { backupId } });
    const result = await edit(stub.config, codeSpec());
    assert.deepEqual([result.ok, result.applied, result.graphVerified], [false, 'unknown', false]);
    assert.equal(result.backupId, undefined);
    assert.doesNotMatch(JSON.stringify(result), /ECHO_TEST_CODE/);
    assert.equal(stub.calls.length, 2);
  }
  const node = codeNodes[0];
  const badReadbacks = [codeAfter.replace('posY="40"', 'posY="50"'),
    changeFixtureParameter(codeAfter, node, 'CODE', (tag) => tag.replaceAll('&#xD;', '')),
    changeFixtureParameter(codeAfter, node, 'CODE', (tag) => tag + tag),
    changeFixtureParameter(codeAfter, node, 'IMPORT', (tag) => tag.replace('//import', 'import')),
  ];
  for (const after of badReadbacks) {
    const stub = await sparkBridge(t, codeChange, after, { baseline: codeBefore, receipt: { backupId: sparkCodeBackup } });
    const result = await edit(stub.config, codeSpec());
    assert.deepEqual([result.ok, result.applied, result.graphVerified, result.step, result.backupId],
      [false, true, false, 'readback', sparkCodeBackup]);
    assert.doesNotMatch(JSON.stringify(result), /CODENOTE_/);
    assert.equal(stub.calls.length, 3);
  }
});

test('Spark Java CODE preserves only enumerated split lookup diagnostics without retry', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const receipt = { ok: false, applied: 'unknown', stage: 'verifyDetached', lockRelease: 'unverified',
    backupId: sparkCodeBackup, error: 'resource-set-mismatch', attachmentReason: 'resource-set-mismatch' };
  for (const [substage, lookupObject, expected] of [
    ['resolve-visible', 'same', ['resolve-visible', 'same']],
    ['independent-disk', 'distinct', ['independent-disk', 'distinct']],
    ['ECHO_TEST_CODE();', ['same'], [undefined, undefined]],
    ['reload-verify\n', 'distinct\n', [undefined, undefined]],
  ]) {
    const stub = await sparkBridge(t, codeChange, codeAfter, { baseline: codeBefore, receipt: {
      ...receipt, substage, lookupObject, source: 'ECHO_TEST_CODE();',
    } });
    const result = await edit(stub.config, codeSpec());
    assert.deepEqual([result.substage, result.lookupObject], expected);
    assert.deepEqual([result.ok, result.applied, result.backupId, result.reason, result.attachmentReason],
      [false, 'unknown', sparkCodeBackup, 'resource-set-mismatch', 'resource-set-mismatch']);
    assert.doesNotMatch(JSON.stringify(result), /ECHO_TEST_CODE|CODENOTE_/);
    assert.equal(stub.calls.length, 2);
    assert.equal(stub.calls[0], `dump ${sparkItem}`);
    assert.equal(hash(stub.calls[1]), hash(codeLine(codeSpec())));
  }
});

test('Spark Java CODE preview and transport never echo an untrusted reply', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const secret = 'ECHO_TEST_CODE();';
  const preview = await sparkBridge(t, codeChange, codeAfter, { baseline: codeBefore, receipt: { debug: { code: secret }, label: secret } });
  const success = await edit(preview.config, codeSpec(codeOp, false));
  assert.equal(success.ok, true, success.error);
  assert.doesNotMatch(JSON.stringify(success), /ECHO_TEST_CODE/);
  const unsupported = await sparkBridge(t, codeChange, codeAfter, { baseline: codeBefore, receipt: {
    ok: false, applied: false, stage: 'plan', reason: 'spark-java-code-unchanged', error: secret, source: secret,
  } });
  const refused = await edit(unsupported.config, codeSpec(codeOp, false));
  assert.equal(refused.reason, 'spark-java-code-unchanged');
  assert.doesNotMatch(JSON.stringify(refused), /ECHO_TEST_CODE/);
  const alias = await sparkBridge(t, codeChange, codeAfter, { baseline: codeBefore, receipt: {
    ok: false, applied: false, stage: 'preflight', error: 'properties-design-resource-alias',
  } });
  const aliased = await edit(alias.config, codeSpec(codeOp, false));
  assert.deepEqual([aliased.stage, aliased.reason, aliased.applied], ['preflight', 'properties-design-resource-alias', false]);
  const blocked = await sparkBridge(t, codeChange, codeAfter, { baseline: codeBefore, receipt: {
    ok: false, applied: false, stage: 'backup', error: 'windows-backup-empty',
  } });
  const backupFailure = await edit(blocked.config, codeSpec());
  assert.deepEqual([backupFailure.stage, backupFailure.reason, backupFailure.applied], ['backup', 'windows-backup-empty', false]);
  assert.equal(blocked.calls.length, 2);
  const transport = await bridge(t, () => `unexpected ${secret}`, { raw: true });
  const failed = await edit(transport.config, codeSpec(codeOp, false));
  assert.deepEqual([failed.ok, failed.applied, failed.step, failed.transport], [false, false, 'edit', true]);
  assert.doesNotMatch(JSON.stringify(failed), /ECHO_TEST_CODE/);
  for (const stub of [preview, unsupported, alias, transport]) assert.equal(stub.calls.length, 1);
});

test('Spark Batch readback rejects non-intermediate, missing, duplicate or wrong-field tJava flags', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  for (const [op, diff, after] of [[insertOp, insertChange, sparkInserted], [replaceOp, replaceChange, sparkReplaced]]) {
    for (const xml of flagFailures(after, diff.node)) {
      const stub = await sparkBridge(t, diff, xml, { receipt: { backupId: 'flags-test-backup' } });
      const result = await edit(stub.config, sparkSpec(op));
      assert.deepEqual([result.ok, result.applied, result.graphVerified, result.step, result.backupId],
        [false, true, false, 'readback', 'flags-test-backup']);
      assert.match(result.error, /flags/);
      assert.equal(stub.calls.length, 3);
    }
  }
});

test('Spark Batch normalize edits only the existing active tJava flags and never reinserts', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const op = { op: 'normalizeSparkJavaFlags', node: 'tJava_7' };
  const diff = { ...insertChange, op: op.op };
  const after = changeFixtureParameter(sparkInserted, op.node, 'CODE',
    () => '<elementParameter name="CODE" value="existingWork();"/><elementParameter name="LABEL" value="Keep label"/>'
      + '<elementParameter name="KEEP" value="first"/><elementParameter name="KEEP" value="second"/>');
  const baseline = sparkFlags.reduce((xml, flag) =>
    changeFixtureParameter(xml, op.node, flag, (tag) => tag.replace('value="false"', 'value="true"')), after);
  const args = sparkSpec(op, true, baseline);
  const preview = await sparkBridge(t, diff, after, { baseline });
  const dryRun = await edit(preview.config, sparkSpec(op, false));
  assert.equal(dryRun.ok, true, dryRun.error);
  assert.deepEqual(dryRun.changes, [diff]);
  assert.equal(preview.calls.length, 1);
  const applied = await sparkBridge(t, diff, after, { baseline });
  const result = await edit(applied.config, args);
  assert.equal(result.ok, true, result.error);
  assert.equal(result.graphVerified, true);
  assert.deepEqual(applied.calls, [`dump ${sparkItem}`, `editJobGraph ${JSON.stringify(args)}`, `dump ${sparkItem}`]);

  for (const xml of [after.replace('existingWork();', 'changedWork();'), after.replace('Keep label', 'Different label'),
    after.replace('name="KEEP" value="first"', 'name="KEEP" value="changed"'), after.replace('label="afterJava"', 'label="changed"')]) {
    const stub = await sparkBridge(t, diff, xml, { baseline, receipt: { backupId: 'normalization-test-backup' } });
    const failed = await edit(stub.config, args);
    assert.deepEqual([failed.ok, failed.applied, failed.graphVerified, failed.step, failed.backupId],
      [false, true, false, 'readback', 'normalization-test-backup']);
    assert.equal(stub.calls.length, 3);
  }

  for (const xml of [
    after, baseline.replace('name="START"', 'name="OTHER_FLAG"'),
    baseline.replace('<elementParameter name="CODE" value="existingWork();"/>',
      '<elementParameter field="CHECK" name="ACTIVATE" value="false"/><elementParameter name="CODE" value="existingWork();"/>'),
    baseline.replace('<elementParameter name="UNIQUE_NAME" value="outputRows"/>',
      '<elementParameter name="UNIQUE_NAME" value="outputRows"/>'
        + '<elementParameter name="ACTIVATE" value="true"/><elementParameter name="ACTIVATE" value="true"/>'),
    baseline.replace(/lineStyle="0"(\s+label="afterJava")/, 'lineStyle="8"$1'),
  ]) {
    const stub = await sparkBridge(t, diff, after, { baseline: xml });
    const failed = await edit(stub.config, sparkSpec(op, true, xml));
    assert.deepEqual([failed.ok, failed.applied, failed.step], [false, false, 'preflight']);
    assert.deepEqual(stub.calls, [`dump ${sparkItem}`]);
  }
});

test('Spark Batch Java edits preview actual bridge IDs without a dump and verify pinned apply', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const normalFlow = { ...insertOp, from: 'Source_1', to: 'Other_1', label: 'otherRows', column: 8, row: 12 };
  const normalChange = { ...insertChange, from: 'Source_1', to: 'Other_1', inputLabel: 'otherRows', x: 160, y: 240 };
  const normalAfter = sparkXml([sourceNode, customNode, sinkNode, otherNode,
    fixtureNode('tJava_7', 'tJava', 160, 240, 'tJava_7', 'FLOW', integerSchema),
  ], [inputEdge, outputEdge, fixtureEdge('Source_1', 'tJava_7', 'otherRows', 'FLOW', 'Source_1'),
    fixtureEdge('tJava_7', 'Other_1', 'afterJava', 'FLOW', 'tJava_7')]);
  for (const [op, change, xml] of [[insertOp, insertChange, sparkInserted], [normalFlow, normalChange, normalAfter],
    [replaceOp, replaceChange, sparkReplaced]]) {
    const preview = await sparkBridge(t, change, xml);
    const dryRun = await edit(preview.config, sparkSpec(op, false));
    assert.equal(dryRun.ok, true, dryRun.error);
    assert.deepEqual(dryRun.changes, [change]);
    assert.equal(dryRun.revision, hash(sparkBefore));
    assert.deepEqual(preview.calls, [`editJobGraph ${JSON.stringify({ ...sparkSpec(op, false), dryRun: true, confirm: false })}`]);

    const backupId = 'spark-batch-backup-test';
    const applied = await sparkBridge(t, change, xml, { receipt: { backupId } });
    const result = await edit(applied.config, sparkSpec(op));
    assert.equal(result.ok, true, result.error);
    assert.equal(result.applied, true);
    assert.equal(result.lockRelease, 'verified');
    assert.equal(result.graphVerified, true);
    assert.equal(result.backupId, backupId);
    assert.deepEqual(applied.calls, [`dump ${sparkItem}`, `editJobGraph ${JSON.stringify(sparkSpec(op))}`, `dump ${sparkItem}`]);
  }
});

test('Spark Batch Java edits reject mixed/malformed operations and unsafe or stale baselines before write', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const stub = await sparkBridge(t, insertChange, sparkInserted);
  for (const ops of [
    [insertOp, replaceOp], [insertOp, { op: 'moveNode', node: 'Other_1', column: 20, row: 31 }],
    [{ ...insertOp, from: 'unsafe\n' }], [{ ...insertOp, newFlow: 'Other_1', code: 'not accepted' }],
    [{ ...insertOp, newFlow: 'unsafe flow' }], [{ ...insertOp, column: 501 }], [{ ...replaceOp, row: 1 }],
  ]) {
    const result = await edit(stub.config, { ...sparkSpec(insertOp), ops });
    assert.equal(result.step, 'validate');
    assert.equal(result.applied, false);
  }
  assert.deepEqual(stub.calls, []);
  for (const beforeDump of [
    { type: 'ProcessItemImpl' }, { revision: before }, { xml: `${sparkBefore}\n` }, { id: '_other' },
  ]) {
    const invalid = await sparkBridge(t, insertChange, sparkInserted, { beforeDump });
    const result = await edit(invalid.config, sparkSpec(insertOp));
    assert.equal(result.ok, false);
    assert.equal(result.applied, false);
    assert.deepEqual(invalid.calls, [`dump ${sparkItem}`]);
  }
  for (const sparkJavaFlags of [undefined, false]) {
    const invalid = await sparkBridge(t, insertChange, sparkInserted, { beforeDump: { sparkJavaFlags } });
    const result = await edit(invalid.config, sparkSpec(insertOp));
    assert.deepEqual([result.ok, result.applied, result.step], [false, false, 'preflight']);
    assert.match(result.error, /Spark tJava flag support/);
    assert.deepEqual(invalid.calls, [`dump ${sparkItem}`]);
  }
  for (const xml of [
    sparkBefore.replace('framework="Spark"', 'framework="MapReduce"'),
    sparkBefore.replace('connector="OUTPUT_1" name="OUTPUT_1"', 'connector="FLOW" name="OUTPUT_1"'),
    sparkBefore.replace(customNode, customNode.replace('</node>', '<metadata connector="OUTPUT_1" name="OUTPUT_1"/></node>')),
  ]) {
    const revision = hash(xml);
    const invalid = await sparkBridge(t, insertChange, sparkInserted, { beforeDump: { xml, revision } });
    const result = await edit(invalid.config, { ...sparkSpec(insertOp), expectedRevision: revision });
    assert.equal(result.ok, false);
    assert.equal(result.applied, false);
    assert.deepEqual(invalid.calls, [`dump ${sparkItem}`]);
  }
  const collision = await sparkBridge(t, insertChange, sparkInserted);
  const result = await edit(collision.config, sparkSpec({ ...insertOp, newFlow: 'OTHERROWS' }));
  assert.equal(result.applied, false);
  assert.match(result.error, /already in use/);
  assert.deepEqual(collision.calls, [`dump ${sparkItem}`]);
});

test('Spark Batch Java edits fail closed on invented receipts and wrong post-write graphs', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  for (const changes of [[{ ...insertChange, node: 'tJavaRow_7' }], [{ ...insertChange, extra: true }], []]) {
    const preview = await sparkBridge(t, insertChange, sparkInserted, { receipt: { changes } });
    assert.equal((await edit(preview.config, sparkSpec(insertOp, false))).ok, false);
    assert.equal(preview.calls.length, 1);
  }
  for (const [op, change, xml] of [
    [insertOp, insertChange, sparkInserted.replace('posY="240"', 'posY="241"')],
    [insertOp, insertChange, sparkInserted.replace('metaname="OUTPUT_1"', 'metaname="Custom_1"')],
    [insertOp, insertChange, sparkInserted.replace('value="afterJava"', 'value="wrongTechnicalName"')],
    [insertOp, insertChange, sparkInserted.replace(otherEdge, '')],
    [insertOp, insertChange, sparkInserted.replace(
      '<metadata connector="FLOW" name="tJava_7">', '<metadata connector="OTHER" name="other"/><metadata connector="FLOW" name="tJava_7">')],
    [replaceOp, replaceChange, sparkReplaced.replace(
      fixtureNode('tJava_9', 'tJava', 140, 40, 'tJava_9', 'FLOW', stringSchema),
      fixtureNode('tJava_9', 'tJava', 140, 40, 'tJava_9', 'FLOW', integerSchema))],
    [replaceOp, replaceChange, sparkReplaced.replace('metaname="tJava_9"', 'metaname="tJava_9" outputId="2"')],
  ]) {
    const applied = await sparkBridge(t, change, xml);
    const result = await edit(applied.config, sparkSpec(op));
    assert.equal(result.ok, false);
    assert.equal(result.applied, true);
    assert.equal(result.graphVerified, false);
    assert.equal(result.step, 'readback');
    assert.equal(applied.calls.filter((line) => line.startsWith('editJobGraph ')).length, 1);
  }
});

test('Spark Batch Java edits never claim apply from an unverified success acknowledgement', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  for (const receipt of [
    { applied: false }, { applied: 'true' }, { type: 'ProcessItemImpl' },
    { lockRelease: undefined }, { lockRelease: 'unverified' }, { lockRelease: true },
    { changes: [{ ...insertChange, inputLabel: 'wrongInput' }] },
    { changes: [{ ...insertChange, node: 'tJava_7', extra: 'unexpected' }] },
    { changes: [{ ...replaceChange, inputLabel: 'wrongInput' }] },
  ]) {
    const replace = receipt.changes?.[0].op === 'replaceSparkJoblet';
    const stub = await sparkBridge(t, replace ? replaceChange : insertChange, replace ? sparkReplaced : sparkInserted, { receipt });
    const result = await edit(stub.config, sparkSpec(replace ? replaceOp : insertOp));
    assert.deepEqual([result.ok, result.applied, result.graphVerified, result.step], [false, 'unknown', false, 'readback']);
    assert.equal(stub.calls.length, 2, 'baseline dump and write, without follow-up after a bad acknowledgement');
  }
  const failed = await sparkBridge(t, insertChange, sparkInserted, { receipt: { ok: false, applied: true } });
  assert.equal((await edit(failed.config, sparkSpec(insertOp))).applied, 'unknown');
  assert.equal(failed.calls.length, 2);
});

test('Spark Batch Java readback rejects executable defaults and duplicate generated parameters without echoing values', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  for (const [needle, patch] of [
    ['name="CODE" value="  // provider default&#xA;&#xD;&#xA;&#x9;// sample"', 'name="CODE" value="// sample&#xA;externalPayload();"'],
    ['name="CLASS_CODE" value=""', 'name="CLASS_CODE" value="class PrivatePayload {}"'],
    ['name="IMPORT" value="//import java.util.List;"', 'name="IMPORT" value="import privatepayload.Secret;"'],
    ['name="IMPORT" value="//import java.util.List;"', 'name="IMPORT" value="// sample \\u000a import privatepayload.Secret;"'],
    ['<elementParameter name="CLASS_CODE" value=""/>',
      '<elementParameter name="CLASS_CODE" value="// first"/><elementParameter name="CLASS_CODE" value=""/>'],
    ['<elementParameter name="UNIQUE_NAME" value="tJava_7"/>',
      '<elementParameter name="UNIQUE_NAME" value="Wrong_1"/><elementParameter name="UNIQUE_NAME" value="tJava_7"/>'],
  ]) {
    // Replace only inside the generated node, not an existing tJava.
    const start = sparkInserted.indexOf('name="UNIQUE_NAME" value="tJava_7"') - '<elementParameter '.length;
    const invalid = sparkInserted.slice(0, start) + sparkInserted.slice(start).replace(needle, patch);
    assert.notEqual(invalid, sparkInserted);
    const stub = await sparkBridge(t, insertChange, invalid);
    const result = await edit(stub.config, sparkSpec(insertOp));
    assert.deepEqual([result.ok, result.applied, result.graphVerified, result.step], [false, true, false, 'readback']);
    assert.doesNotMatch(result.error, /privatepayload|externalPayload|Wrong_1/i);
    assert.equal(stub.calls.length, 3);
  }
});

test('Spark Batch Java edit does not retry after an uncertain write or after an unpinned dump', async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const args = sparkSpec(insertOp);
  const backupId = 'spark-batch-backup-uncertain-test';
  const uncertain = await sparkBridge(t, insertChange, sparkInserted, { receipt: {
    ok: false, applied: 'unknown', stage: 'verifyRepository', error: 'repository reread failed', backupId,
  } });
  const failure = await edit(uncertain.config, args);
  assert.deepEqual([failure.ok, failure.applied, failure.step, failure.stage, failure.backupId],
    [false, 'unknown', 'edit', 'verifyRepository', backupId]);
  assert.deepEqual(uncertain.calls, [`dump ${sparkItem}`, `editJobGraph ${JSON.stringify(args)}`]);

  const disconnected = await bridge(t, (line) => line === `dump ${sparkItem}`
    ? { ok: true, id: sparkItem, label: 'SparkExample', version: '0.1', type: sparkBatchType,
      sparkJavaFlags: true, revision: hash(sparkBefore), xml: sparkBefore }
    : undefined);
  const unknown = await edit(disconnected.config, args);
  assert.deepEqual([unknown.ok, unknown.applied, unknown.step, unknown.transport], [false, 'unknown', 'edit', true]);
  assert.deepEqual(disconnected.calls, [`dump ${sparkItem}`, `editJobGraph ${JSON.stringify(args)}`]);

  const wrongDump = await sparkBridge(t, insertChange, sparkInserted, { afterDump: { xml: `${sparkInserted}\n` } });
  const result = await edit(wrongDump.config, args);
  assert.deepEqual([result.ok, result.applied, result.graphVerified, result.step], [false, true, false, 'readback']);
  assert.deepEqual(wrongDump.calls, [`dump ${sparkItem}`, `editJobGraph ${JSON.stringify(args)}`, `dump ${sparkItem}`]);
});

test('typed tMap replacement preview preserves the binding refusal without retry', async (t) => {
  const refusal = { ok: false, applied: false, dryRun: true, stage: 'plan',
    reason: 'downstream-tmap-input-binding-mismatch', error: 'Spark Batch operation is not valid for the selected graph' };
  const { config, calls } = await bridge(t, () => refusal);
  const result = await toolMap.get('gui_edit_job_graph').handler(config, {
    project: 'TEST', item: sparkItem, ops: [replaceOp],
  });
  assert.deepEqual(result, { ...refusal, step: 'edit' });
  assert.equal(calls.length, 1);
  assert.match(calls[0], /^editJobGraph /);
});

const { TALEND_SPARK_BATCH_FIXTURES } = process.env;
test('detached Spark Batch fixture: exact Java XMI through Node readback', { skip: !TALEND_SPARK_BATCH_FIXTURES }, async (t) => {
  const edit = toolMap.get('gui_edit_job_graph').handler;
  for (const kind of ['insert', 'insert-flow', 'replace', 'replace-physical-upstream', 'replace-tmap', 'normalize']) {
    await t.test(kind, async (fixture) => {
      const read = (suffix) => readFile(path.join(TALEND_SPARK_BATCH_FIXTURES, `${kind}-${suffix}`), 'utf8');
      const [baseline, after, request, diff] = await Promise.all(['before.item', 'after.item', 'request.json', 'diff.json'].map(read));
      const args = { ...JSON.parse(request), dryRun: false, confirm: true, expectedRevision: hash(baseline) };
      const change = JSON.parse(diff);
      const backupId = 'detached-fixture-backup-id';
      const options = { baseline, item: args.item, receipt: { backupId } };
      const expectedCalls = [`dump ${args.item}`, `editJobGraph ${JSON.stringify({ ...args, grid: args.grid ?? 10 })}`, `dump ${args.item}`];
      const stub = await sparkBridge(fixture, change, after, options);
      const result = await edit(stub.config, args);
      assert.equal(result.ok, true, result.error);
      assert.equal(result.graphVerified, true);
      assert.equal(result.backupId, backupId);
      assert.deepEqual(stub.calls, expectedCalls);

      for (const xml of flagFailures(after, change.node)) {
        const negative = await sparkBridge(fixture, change, xml, options);
        const failed = await edit(negative.config, args);
        assert.deepEqual([failed.ok, failed.applied, failed.graphVerified, failed.step, failed.backupId],
          [false, true, false, 'readback', backupId]);
        assert.match(failed.error, /flags|CHECK parameter/);
        assert.deepEqual(negative.calls, expectedCalls);
      }
    });
  }
});

const { TALEND_SPARK_CODE_FIXTURES } = process.env;
test('detached Spark Java CODE fixture: native Unicode and CRLF through Node readback', { skip: !TALEND_SPARK_CODE_FIXTURES }, async (t) => {
  const read = (suffix) => readFile(path.join(TALEND_SPARK_CODE_FIXTURES, `code-${suffix}`), 'utf8');
  const [baseline, after, request, diff] = await Promise.all(['before.item', 'after.item', 'request.json', 'diff.json'].map(read));
  const args = { ...JSON.parse(request), dryRun: false, confirm: true, expectedRevision: hash(baseline) };
  const change = JSON.parse(diff);
  assert.ok(args.ops[0].updates.some(({ code }) => code.includes('\r\n') && /[\u{10000}-\u{10ffff}]/u.test(code)));
  const options = { baseline, item: args.item, receipt: { backupId: sparkCodeBackup } };
  const edit = toolMap.get('gui_edit_job_graph').handler;
  const good = await sparkBridge(t, change, after, options);
  const result = await edit(good.config, args);
  assert.equal(result.ok, true, result.error);
  assert.equal(result.graphVerified, true);
  assert.deepEqual(result.changes, [change]);
  assert.equal(result.backupId, sparkCodeBackup);
  assert.equal(good.calls.length, 3);

  const altered = changeFixtureParameter(after, change.updates[0].node, 'CODE', () => codeParameter('// not the planned code'));
  const bad = await sparkBridge(t, change, altered, options);
  const failed = await edit(bad.config, args);
  assert.deepEqual([failed.ok, failed.applied, failed.graphVerified, failed.step, failed.backupId],
    [false, true, false, 'readback', sparkCodeBackup]);
  assert.equal(bad.calls.length, 3);
});
