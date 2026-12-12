import assert from 'node:assert/strict';
import net from 'node:net';
import { createHash } from 'node:crypto';
import { test } from 'node:test';
import { toolMap } from '../src/tools.js';

const standard = {
  project: 'TEST_PROJECT', label: 'MCP_Create_Example', kind: 'standard',
  nodes: [
    { id: 'source_1', component: 'tFixedFlowInput', x: 120, y: 80,
      schema: [{ name: 'message', type: 'id_String' }], parameters: { NB_ROWS: 2, VALUES: ['hello'] } },
    { id: 'sink_1', component: 'tLogRow', x: 300, y: 80,
      schema: [{ name: 'message', type: 'id_String' }], parameters: { PRINT_HEADER: true } },
  ],
  links: [{ from: 'source_1', to: 'sink_1', label: 'sample', connector: 'FLOW' }],
};
const spark = {
  ...standard, kind: 'sparkBatch', label: 'MCP_Create_Spark',
  nodes: [standard.nodes[0],
    { id: 'sql_1', component: 'tSqlRow', x: 300, y: 80,
      schema: [{ name: 'message', type: 'id_String' }], parameters: { SQL_QUERY: 'SELECT message FROM sample' } },
    { ...standard.nodes[1], x: 480 }],
  links: [
    { from: 'source_1', to: 'sql_1', label: 'sample', connector: 'FLOW' },
    { from: 'sql_1', to: 'sink_1', label: 'projected', connector: 'FLOW' },
  ],
};

const source = `<node componentName="tFixedFlowInput" posX="120" posY="80">
  <elementParameter name="UNIQUE_NAME" value="source_1"/>
  <elementParameter name="NB_ROWS" value="2"/>
  <elementParameter name="USE_SINGLEMODE" value="true"/>
  <elementParameter name="VALUES" field="TABLE">
    <elementValue elementRef="SCHEMA_COLUMN" value="message"/><elementValue elementRef="VALUE" value="&quot;hello&quot;"/>
  </elementParameter>
  <metadata connector="FLOW" name="source_1"><column name="message" type="id_String" nullable="true"/></metadata>
</node>`;
const sink = `<node componentName="tLogRow" posX="300" posY="80">
  <elementParameter name="UNIQUE_NAME" value="sink_1"/>
  <elementParameter name="PRINT_HEADER" value="true"/>
  <metadata connector="FLOW" name="sink_1"><column name="message" type="id_String" nullable="true"/></metadata>
</node>`;
const standardXml = `<talendfile:ProcessType jobType="Standard">${source}${sink}
  <connection connectorName="FLOW" source="source_1" target="sink_1" label="sample" metaname="source_1"/>
</talendfile:ProcessType>`;
const sparkXml = `<talendfile:ProcessType jobType="Big_Data_Batch" framework="Spark">
  <parameters>
    <elementParameter name="DISTRIBUTION" value="SPARK"/>
    <elementParameter name="SPARK_MODE" value="SPARK_LOCAL"/>
    <elementParameter name="SPARK_VERSION" value="SPARK_3_5_x"/>
    <elementParameter name="SUPPORTED_SPARK_VERSION" value="SPARK_3_5_x"/>
    <elementParameter name="USE_DATASET_API" value="true"/>
  </parameters>${source}
  <node componentName="tSqlRow" posX="300" posY="80">
    <elementParameter name="UNIQUE_NAME" value="sql_1"/>
    <elementParameter name="SQL_CONTEXT" value="SparkSession"/>
    <elementParameter name="SQL_QUERY" value="&quot;SELECT message FROM sample&quot;"/>
    <metadata connector="FLOW" name="sql_1"><column name="message" type="id_String" nullable="true"/></metadata>
  </node>
  ${sink.replace('posX="300"', 'posX="480"')}
  <connection connectorName="FLOW" source="source_1" target="sql_1" label="sample" metaname="source_1"/>
  <connection connectorName="FLOW" source="sql_1" target="sink_1" label="projected" metaname="sql_1"/>
</talendfile:ProcessType>`;

async function call(t, spec, options = {}) {
  const calls = [];
  const xml = options.xml ?? (spec.kind === 'sparkBatch' ? sparkXml : standardXml);
  const type = spec.kind === 'sparkBatch' ? 'MapReduceProcessItemImpl' : 'ProcessItemImpl';
  const revision = createHash('sha256').update(xml, 'utf8').digest('hex');
  const item = { id: '_new_job', version: '0.1', label: spec.label, project: spec.project, type };
  const server = net.createServer((socket) => {
    socket.setEncoding('utf8');
    let buffer = '';
    socket.on('data', (data) => {
      buffer += data;
      if (!buffer.includes('\n')) return;
      const line = buffer.slice(0, buffer.indexOf('\n'));
      calls.push(line);
      let reply;
      if (line.startsWith('createJobGraph ')) {
        const request = JSON.parse(line.slice('createJobGraph '.length));
        if (options.transport === 'invalid') return socket.end('invalid json\n');
        if (options.transport === 'closed') return socket.end();
        reply = options.create ?? (request.dryRun
          ? { ok: true, dryRun: true, applied: false }
          : { ok: true, dryRun: false, applied: true, newItem: item });
      } else if (line === 'dump _new_job') {
        reply = { ok: true, ...item, revision, xml, ...options.dump };
      } else if (line === 'dirty _new_job') {
        reply = { ok: true, dirty: false };
      } else if (line === `projectBuild _new_job saved rev=${revision} project=TEST_PROJECT`) {
        reply = options.legacyBuild ? { ok: false, error: 'unknown command: projectBuild' }
          : options.build ?? { ok: true, compiled: true, packaged: true, mavenExit: 0 };
      } else {
        reply = { ok: false, error: 'unexpected command' };
      }
      socket.end(`${JSON.stringify(reply)}\n`);
    });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise((resolve) => server.close(resolve)));
  const tool = toolMap.get('gui_create_job');
  assert.ok(tool, 'gui_create_job is advertised');
  const result = await tool.handler({ guiPort: server.address().port }, spec);
  return { calls, result, revision };
}

test('default dry run previews without creating, dumping or building', async (t) => {
  const { calls, result } = await call(t, standard);
  assert.equal(result.ok, true);
  assert.equal(result.applied, false);
  assert.equal(calls.length, 1);
  assert.deepEqual(JSON.parse(calls[0].slice('createJobGraph '.length)),
    { ...standard, dryRun: true, confirm: false });
});

test('literal confirmation is required and unsafe labels cannot reach the bridge', async (t) => {
  for (const spec of [
    { ...standard, dryRun: false, confirm: 'true' },
    { ...standard, dryRun: false },
    { ...standard, label: '../escape' },
    { ...standard, nodes: [] },
    { ...standard, nodes: [{ ...standard.nodes[0], schema: [] }, standard.nodes[1]] },
    { ...standard, nodes: [{ ...standard.nodes[0], component: 'tJava' }, standard.nodes[1]] },
    { ...standard, nodes: [{ ...standard.nodes[0], parameters: { NB_ROWS: 1, VALUES: ['one', 'two'] } }, standard.nodes[1]] },
  ]) {
    const { calls, result } = await call(t, spec);
    assert.equal(result.ok, false);
    assert.deepEqual(calls, []);
  }
});

for (const spec of [standard, spark]) {
  test(`${spec.kind}: verifies the live graph then builds the exact revision`, async (t) => {
    const { calls, result, revision } = await call(t, { ...spec, dryRun: false, confirm: true });
    assert.equal(result.ok, true);
    assert.equal(result.applied, true);
    assert.equal(result.graphVerified, true);
    assert.equal(result.graphVerificationSource, 'liveStudioModel');
    assert.equal(result.newItem.id, '_new_job');
    assert.deepEqual(calls.slice(1), ['dump _new_job', 'dirty _new_job', `projectBuild _new_job saved rev=${revision} project=TEST_PROJECT`]);
  });
}

test('existing and uncertain targets stop before readback/build and report write state', async (t) => {
  for (const [options, applied] of [
    [{ create: { ok: false, applied: false, error: 'target already exists' } }, false],
    [{ transport: 'invalid' }, 'unknown'],
    [{ transport: 'closed' }, 'unknown'],
  ]) {
    const { calls, result } = await call(t, { ...standard, dryRun: false, confirm: true }, options);
    assert.equal(result.ok, false);
    assert.equal(result.applied, applied);
    assert.equal(calls.length, 1);
  }
});

test('identity, revision or graph mismatch never builds and retains the created id', async (t) => {
  for (const options of [
    { dump: { id: '_other_job' } },
    { dump: { revision: 'a'.repeat(64) } },
    { xml: standardXml.replace('posX="300"', 'posX="301"') },
    { xml: standardXml.replace('type="id_String"', 'type="id_Integer"') },
    { xml: standardXml.replace('label="sample"', 'label="wrong"') },
    { xml: standardXml.replace('&quot;hello&quot;', '&quot;wrong&quot;') },
  ]) {
    const { calls, result } = await call(t, { ...standard, dryRun: false, confirm: true }, options);
    assert.equal(result.ok, false);
    assert.equal(result.applied, true);
    assert.equal(result.newItem.id, '_new_job');
    assert.equal(result.graphVerified, false);
    assert.deepEqual(calls.slice(1), ['dump _new_job']);
  }
});

test('failed build is a partial success, without rollback or running the job', async (t) => {
  for (const build of [
    { ok: false, reason: 'generation failed' },
    { ok: false, reason: 'build project is no longer current in Studio' },
    { ok: true },
    { ok: true, compiled: false, packaged: true, mavenExit: 0 },
    { ok: true, compiled: true, packaged: true, mavenExit: 1 },
  ]) {
    const { calls, result, revision } = await call(t, { ...spark, dryRun: false, confirm: true }, { build });
    assert.equal(result.ok, false);
    assert.equal(result.applied, true);
    assert.equal(result.graphVerified, true);
    assert.deepEqual(result.build, build);
    assert.deepEqual(calls.slice(1), ['dump _new_job', 'dirty _new_job', `projectBuild _new_job saved rev=${revision} project=TEST_PROJECT`]);
  }
});

test('unsupported projectBuild never falls back to the legacy build verb', async (t) => {
  const { calls, result, revision } = await call(t, { ...standard, dryRun: false, confirm: true }, { legacyBuild: true });
  assert.equal(result.ok, false);
  assert.equal(result.applied, true);
  assert.equal(result.step, 'build');
  assert.deepEqual(calls.slice(1), ['dump _new_job', 'dirty _new_job', `projectBuild _new_job saved rev=${revision} project=TEST_PROJECT`]);
});

test('pinned builds reject missing revisions and unsafe project tokens before transport', async () => {
  const build = toolMap.get('gui_build').handler;
  for (const args of [
    { item: '_new_job', project: 'TEST_PROJECT' },
    { item: '_new_job', project: 'TEST_PROJECT\nOTHER', expectedRevision: 'c'.repeat(64) },
  ]) await assert.rejects(() => build({ guiPort: 0 }, args), /project-pinned builds/);
});
