import assert from 'node:assert/strict';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { toolMap } from '../src/tools.js';

const fixture = process.env.TALEND_MCP_SPARK_JOBLET ?? '/tmp/orig_jl_xml.json';
if (!fs.existsSync(fixture)) {
  console.error('missing fixture:', fixture);
  process.exit(1);
}
const model = JSON.parse(fs.readFileSync(fixture, 'utf8'));
const parentFixture = process.env.TALEND_MCP_PARENT_JOB ?? '/tmp/talend-evidence/t1/sj.json';
const parentModel = fs.existsSync(parentFixture) ? JSON.parse(fs.readFileSync(parentFixture, 'utf8')) : model;
const revision = 'a'.repeat(64);

function capture(xml, itemType = 'SparkJobletProcessItemImpl') {
  const calls = { createJoblet: 0, fill: 0, extract: 0, fills: [], extracts: [] };
  const server = net.createServer((socket) => {
    socket.setEncoding('utf8');
    let buffer = '';
    socket.on('data', (chunk) => {
      buffer += chunk;
      const end = buffer.indexOf('\n');
      if (end < 0) return;
      const line = buffer.slice(0, end);
      let reply = { ok: true };
      if (line.startsWith('dump ')) {
        const ref = line.slice(5).trim();
        const xmlFor = ref.startsWith('MCP_SJ') ? parentModel.xml : xml;
        reply = { ok: true, xml: xmlFor, source: 'editor', id: ref, label: ref, type: itemType, revision, note: null };
      } else if (line.startsWith('createJoblet')) {
        calls.createJoblet += 1;
        reply = { ok: true, id: 'stub-reader', label: 'MCP_JL_READER_T1', version: '0.1' };
      } else if (line.startsWith('fillJoblet ')) {
        calls.fill += 1;
        calls.fills.push(JSON.parse(line.slice(11)));
        reply = { ok: true, revision, receipt: 'receipt-1' };
      } else if (line.startsWith('extractSource ')) {
        calls.extract += 1;
        calls.extracts.push(JSON.parse(line.slice(14)));
        reply = { ok: true, revision };
      } else if (line.startsWith('open') || line.startsWith('close')) {
        reply = { ok: true };
      } else if (line.startsWith('build')) {
        reply = { ok: true, compiled: true, classes: 1, entry: 'stub' };
      }
      socket.end(JSON.stringify(reply) + '\n');
    });
  });
  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => resolve({ port: server.address().port, calls, server }));
  });
}

const columns = [
  { name: 'stream_name', type: 'id_String' }, { name: 'producer_name', type: 'id_String' },
  { name: 'batch_id', type: 'id_String' }, { name: 'loaded_at', type: 'id_Long' },
  { name: 'input_windows', type: 'id_String' }, { name: 'source_batch_id', type: 'id_String' },
  { name: 'outputs_json', type: 'id_String' },
];

async function run(xml, args) {
  const stub = await capture(xml);
  const config = { workspace: 'x', studio: 'x', engineData: null, project: 'CDP', login: null, guiPort: String(stub.port), java: null };
  let result;
  try {
    result = await toolMap.get('gui_extract_subgraph').handler(config, {
      item: 'MCP_JL_T1', nodeIds: ['tJava_1', 'tSqlRow_1'], newName: 'MCP_JL_READER_T1',
      dryRun: false, confirm: true, verify: true, parentJob: 'MCP_SJ_T1', ...args,
    });
  } finally {
    stub.server.close();
  }
  return { result, calls: stub.calls };
}

const fragments = [
  { node: 'tJava_1', texts: { source: '//keep', joblet: '//move' } },
  { node: 'tSqlRow_1', texts: { source: 'SELECT 1', joblet: 'SELECT 1' } },
];

// 1. Success: both payloads agree on physical port and keep the flow label separate.
{
  const { calls } = await run(model.xml, {
    ports: { output: { name: 'manifestContents', physical: 'OUTPUT_1', replace: true, reason: 'validator', columns } },
    fragments,
  });
  assert.equal(calls.fills.length, 1, 'one fill payload');
  assert.equal(calls.extracts.length, 1, 'one extract payload');
  const fillPorts = calls.fills[0].ports;
  assert.equal(fillPorts.output.physical, 'OUTPUT_1');
  assert.equal(fillPorts.output.name, 'manifestContents');
  const extract = calls.extracts[0];
  assert.equal(extract.portNames.output, 'OUTPUT_1', 'extract output must be the physical port');
  assert.equal(extract.flowLabel, 'manifestContents');
  assert.equal(extract.upstreamMeta, 'tJava_1');
  assert.deepEqual(fillPorts.output.columns.map((column) => `${column.name}:${column.type}`),
    columns.map((column) => `${column.name}:${column.type}`), 'fill output schema/order');
}

// 2. Explicit physical conflict: no bridge writes at all.
{
  const { result, calls } = await run(model.xml, {
    ports: { output: { name: 'manifestContents', physical: 'OUTPUT_9', replace: true, reason: 'r', columns } },
    fragments,
  });
  assert.equal(result.ok, false);
  assert.equal(calls.createJoblet, 0);
  assert.equal(calls.fill, 0);
  assert.equal(calls.extract, 0);
}

// 3. Two OUTPUT ports: refused before any write.
{
  const marker = model.xml.indexOf('componentName="OUTPUT"');
  const start = model.xml.lastIndexOf('<jobletNodes', marker);
  const end = model.xml.indexOf('</jobletNodes>', marker) + '</jobletNodes>'.length;
  const block = model.xml.slice(start, end);
  const clone = block
    .replace('value="OUTPUT_1"', 'value="OUTPUT_2"')
    .replace(/xmi:id="_[A-Za-z0-9_-]+"/g, (match, offset) => `xmi:id="_dup${offset}"`);
  const duplicated = model.xml.slice(0, end) + clone + model.xml.slice(end);
  const { parseGraph } = await import('../src/items.js');
  const ports = parseGraph(duplicated).nodes.filter((node) => node.component === 'OUTPUT').map((node) => node.id);
  assert.deepEqual(ports.sort(), ['OUTPUT_1', 'OUTPUT_2'], 'fixture must expose two OUTPUT ports');
  const { result, calls } = await run(duplicated, {
    ports: { output: { name: 'manifestContents', physical: 'OUTPUT_1', replace: true, reason: 'r', columns } },
    fragments,
  });
  assert.equal(result.ok, false);
  assert.equal(calls.createJoblet, 0, 'no create before validation');
}

// 4. Single fragment keeps the previous payload shape.
{
  const { calls } = await run(model.xml, {
    ports: { output: { name: 'manifestContents' } },
    fragments: [fragments[0]],
    allowUnknownSchemas: true,
  });
  assert.equal(calls.extracts.length, 1);
  assert.equal(calls.extracts[0].portNames.output, 'manifestContents');
  assert.equal(calls.extracts[0].physicalPort, null);
}


// 5. Ambiguous upstream table: cut metaname must resolve before create.
{
  const parts = model.xml.split('<connection');
  let mutated = null;
  for (let index = 0; index < parts.length; index += 1) {
    const part = parts[index];
    const tagEnd = part.indexOf('>');
    const tag = part.slice(0, tagEnd);
    if (tag.includes('source="tJava_1"') && tag.includes('target="tSqlRow_1"')) {
      const next = tag.replace('metaname="tJava_1"', 'metaname="tJava_missing"');
      parts[index] = next + part.slice(tagEnd);
      mutated = parts.join('<connection');
      break;
    }
  }
  assert.ok(mutated, 'fixture must contain the tJava_1 -> tSqlRow_1 connection');
  const { result, calls } = await run(mutated, {
    ports: { output: { name: 'manifestContents', physical: 'OUTPUT_1', replace: true, reason: 'r', columns } },
    fragments,
  });
  assert.equal(result.ok, false);
  assert.equal(calls.createJoblet, 0, 'ambiguous upstream stops before create');
}



// 6. Two FLOW tables with the same name: ambiguity must stop before create.
{
  const i = model.xml.indexOf('name="UNIQUE_NAME" value="tJava_1"');
  const start = model.xml.lastIndexOf('<node', i);
  const end = model.xml.indexOf('</node>', i);
  const block = model.xml.slice(start, end);
  const metaStart = block.indexOf('<metadata');
  const metaEnd = block.indexOf('</metadata>', metaStart) + '</metadata>'.length;
  const meta = block.slice(metaStart, metaEnd);
  const duplicate = meta.replace(/xmi:id="_[A-Za-z0-9_-]+"/g, (m, o) => `xmi:id="_dupmeta${o}"`);
  const mutatedBlock = block.slice(0, metaEnd) + duplicate + block.slice(metaEnd);
  const mutated = model.xml.slice(0, start) + mutatedBlock + model.xml.slice(end);
  const { parseGraph } = await import('../src/items.js');
  const tables = (parseGraph(mutated).nodes.find((node) => node.id === 'tJava_1')?.metadata ?? [])
    .filter((table) => table.connector === 'FLOW' && table.name === 'tJava_1');
  assert.equal(tables.length, 2, 'fixture must expose two same-name FLOW tables');
  const { result, calls } = await run(mutated, {
    ports: { output: { name: 'manifestContents', physical: 'OUTPUT_1', replace: true, reason: 'r', columns } },
    fragments,
  });
  assert.equal(result.ok, false);
  assert.equal(calls.createJoblet, 0);
  assert.equal(calls.fill, 0);
  assert.equal(calls.extract, 0);
}


// 7. Standard joblet dry-run parity: no Spark port contract.
{
  const standardFixture = process.env.TALEND_MCP_STANDARD_JOBLET ?? '/tmp/std_jl.json';
  if (fs.existsSync(standardFixture)) {
    const standard = JSON.parse(fs.readFileSync(standardFixture, 'utf8'));
    const { parseGraph } = await import('../src/items.js');
    const graph = parseGraph(standard.xml);
    const code = graph.nodes.find((node) => node.parameters?.CODE !== undefined);
    assert.ok(code, 'standard fixture needs a CODE node');
    const stub = await capture(standard.xml, 'JobletProcessItemImpl');
    const config = { workspace: 'x', studio: 'x', engineData: null, project: 'CDP', login: null, guiPort: String(stub.port), java: null };
    const dry = await toolMap.get('gui_extract_subgraph').handler(config, {
      item: 'MCP_JL_STD', nodeIds: [code.id], newName: 'MCP_JL_STD_READER',
      fragments: [{ node: code.id, texts: { source: '//keep', joblet: '//move' } }],
    });
    stub.server.close();
    assert.equal(dry.portContract, null, 'standard joblet must not get a Spark port contract');
    assert.equal(dry.schemaChange, null, 'standard joblet keeps the old payload shape');
  }
}



// 8. Spark cut with replace but no physical port: refused before any write.
{
  const { result, calls } = await run(model.xml, {
    ports: { output: { name: 'manifestContents', replace: true, reason: 'r', columns } },
    fragments,
  });
  assert.equal(result.ok, false);
  assert.equal(calls.createJoblet, 0);
  assert.equal(calls.fill, 0);
  assert.equal(calls.extract, 0);
}

console.log('port-contract: ok');console.log('port-contract: ok');console.log('port-contract: ok');
