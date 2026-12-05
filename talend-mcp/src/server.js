import fs from 'node:fs';
import path from 'node:path';
import readline from 'node:readline';
import { fileURLToPath } from 'node:url';
import { loadConfig } from './config.js';
import { toolMap, tools, render } from './tools.js';

const PROTOCOL_VERSION = '2025-06-18';
const here = path.dirname(fileURLToPath(import.meta.url));
const { version } = JSON.parse(fs.readFileSync(path.join(here, '..', 'package.json'), 'utf8'));
const SERVER_INFO = { name: 'talend-mcp', version };

function send(message) {
  process.stdout.write(`${JSON.stringify(message)}\n`);
}

function failure(id, code, message) {
  send({ jsonrpc: '2.0', id, error: { code, message } });
}

async function callTool(name, args, config) {
  const tool = toolMap.get(name);
  if (!tool) {
    return { content: [{ type: 'text', text: `unknown tool: ${name}` }], isError: true };
  }
  try {
    const result = await tool.handler(config, args ?? {});
    return { content: [{ type: 'text', text: render(result) }] };
  } catch (error) {
    return { content: [{ type: 'text', text: error?.message ?? String(error) }], isError: true };
  }
}

async function handle(line, config) {
  let message;
  try {
    message = JSON.parse(line);
  } catch {
    process.stderr.write(`talend-mcp: dropped non-JSON input line\n`);
    return;
  }
  if (message.id === undefined || message.id === null) return;
  const { id, method, params } = message;

  if (method === 'initialize') {
    send({
      jsonrpc: '2.0',
      id,
      result: {
        protocolVersion: PROTOCOL_VERSION,
        capabilities: { tools: {} },
        serverInfo: SERVER_INFO,
        instructions:
          `Local Talend Studio 8 artifacts. Workspace: ${config.workspace}. ` +
          'gui_* tools talk to the open Studio through the bridge plugin on loopback. ' +
          'Read tools parse .item/.properties directly. Engine tools run the headless Talend CommandLine ' +
          'against --engine-data. Write tools refuse while the Studio GUI is running.',
      },
    });
    return;
  }
  if (method === 'ping') {
    send({ jsonrpc: '2.0', id, result: {} });
    return;
  }
  if (method === 'tools/list') {
    send({
      jsonrpc: '2.0',
      id,
      result: {
        tools: tools.map(({ name, description, inputSchema }) => ({ name, description, inputSchema })),
      },
    });
    return;
  }
  if (method === 'tools/call') {
    const result = await callTool(params?.name, params?.arguments, config);
    send({ jsonrpc: '2.0', id, result });
    return;
  }
  failure(id, -32601, `unknown method: ${method}`);
}

export function start() {
  const config = loadConfig();
  process.stderr.write(
    `talend-mcp: workspace=${config.workspace} studio=${config.studio} ` +
    `engine-data=${config.engineData ?? '(unset)'}\n`,
  );
  const input = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
  input.on('line', (line) => {
    if (!line.trim()) return;
    handle(line, config).catch((error) => {
      process.stderr.write(`talend-mcp: ${error?.stack ?? error}\n`);
    });
  });
  input.on('close', () => process.exit(0));
  process.stdout.on('error', (error) => {
    if (error.code === 'EPIPE') process.exit(0);
    throw error;
  });
}
