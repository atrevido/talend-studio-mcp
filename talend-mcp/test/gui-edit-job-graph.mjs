import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { readItem } from '../src/items.js';
import { toolMap } from '../src/tools.js';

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

async function bridge(t, handler) {
  const calls = [];
  const server = net.createServer((socket) => {
    socket.setEncoding('utf8');
    let buffer = '';
    socket.on('data', (data) => {
      buffer += data;
      if (!buffer.includes('\n')) return;
      const line = buffer.slice(0, buffer.indexOf('\n'));
      calls.push(line);
      socket.end(`${JSON.stringify(handler(line))}\n`);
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
