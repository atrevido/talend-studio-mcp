import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';

const USAGE = `talend-mcp — local stdio MCP server for Talend Studio 8

  --workspace <dir>    Eclipse workspace that contains the Talend project
                       (env TALEND_MCP_WORKSPACE, default: cwd)
  --studio <dir>       Talend Studio installation, the one containing plugins/
                       (env TALEND_MCP_STUDIO, default: /Applications/TalendStudio-8/studio)
  --engine-data <dir>  workspace for the headless CommandLine engine
                       (env TALEND_MCP_ENGINE_DATA). Never point it at a workspace
                       that the Studio GUI has open.
  --project <name>     default project technical name
  --login <email>      project user for logonProject
                       (env TALEND_MCP_LOGIN; default: the project user matching the OS user)
  --gui-port <port>    loopback port of the bridge plugin inside the open Studio
                       (env TALEND_MCP_GUI_PORT; default: ~/.talend-mcp/port)
  --java <path>        java binary for the engine (env TALEND_MCP_JAVA)
`;

function parseArgs(argv) {
  const args = {};
  for (let i = 0; i < argv.length; i++) {
    const token = argv[i];
    if (!token.startsWith('--')) continue;
    const eq = token.indexOf('=');
    if (eq > 0) {
      args[token.slice(2, eq)] = token.slice(eq + 1);
      continue;
    }
    const key = token.slice(2);
    const next = argv[i + 1];
    if (next === undefined || next.startsWith('--')) args[key] = true;
    else { args[key] = next; i++; }
  }
  return args;
}

export function loadConfig(argv = process.argv.slice(2)) {
  const args = parseArgs(argv);
  if (args.help) {
    process.stderr.write(USAGE);
    process.exit(0);
  }
  const workspace = path.resolve(args.workspace ?? process.env.TALEND_MCP_WORKSPACE ?? process.cwd());
  const studio = path.resolve(args.studio ?? process.env.TALEND_MCP_STUDIO ?? '/Applications/TalendStudio-8/studio');
  const engineData = args['engine-data'] ?? process.env.TALEND_MCP_ENGINE_DATA ?? null;
  return {
    workspace,
    studio,
    engineData: engineData ? path.resolve(engineData) : null,
    project: args.project ?? process.env.TALEND_MCP_PROJECT ?? null,
    login: args.login ?? process.env.TALEND_MCP_LOGIN ?? null,
    guiPort: args['gui-port'] ?? process.env.TALEND_MCP_GUI_PORT ?? null,
    java: args.java ?? process.env.TALEND_MCP_JAVA ?? null,
  };
}

export function assertWorkspace(config) {
  if (!fs.existsSync(config.workspace)) throw new Error(`workspace does not exist: ${config.workspace}`);
}

function studioStatus() {
  if (process.platform !== 'darwin' && process.platform !== 'linux') return 'unknown';
  const result = spawnSync('pgrep', ['-f', 'org\\.talend\\.rcp\\.branding|Talend-Studio-(macosx|linux|win)'], { timeout: 5000 });
  if (result.error || result.signal || result.stderr?.length) return 'unknown';
  if (result.status === 0) return 'running';
  return result.status === 1 ? 'closed' : 'unknown';
}

export function studioRunning() {
  return studioStatus() !== 'closed';
}

// Studio keeps an in-memory copy of every open item and rewrites it on save,
// so an external edit made while the GUI runs can be silently reverted.
export function assertStudioClosed(action) {
  const status = studioStatus();
  if (status === 'unknown') {
    throw new Error(`refusing to ${action}: cannot determine whether Talend Studio is running; use the Studio bridge instead`);
  }
  if (status === 'running') {
    throw new Error(
      `refusing to ${action}: Talend Studio is running. Close it, or use a separate workspace, ` +
      'because the Studio buffer would overwrite the external change on save.',
    );
  }
}
