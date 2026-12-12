import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawn, spawnSync } from 'node:child_process';
import { studioRunning } from './config.js';
import { discoverProjects } from './items.js';

const SANE = /^[A-Za-z0-9_.:@/-]+$/;
const PROMPT = 'talend> ';

function safeToken(value, label) {
  const token = String(value ?? '').trim();
  if (!token) throw new Error(`${label} is required`);
  if (!SANE.test(token)) throw new Error(`unsafe characters in ${label}: ${token}`);
  return token;
}

// Item filters are `label="J_Example*"`, `path="process/Examples"`, `type="Job"`,
// combined with and/or/not. Only whitespace, command separators and escapes
// can turn one command into another.
function safeFilter(value) {
  const token = String(value ?? '').trim();
  if (!token) throw new Error('filter is required');
  if (/[\s;\\]/.test(token)) throw new Error(`unsafe characters in filter: ${token}`);
  return token;
}

export function findJava(config) {
  if (config.java) {
    if (!fs.existsSync(config.java)) throw new Error(`java not found: ${config.java}`);
    return config.java;
  }
  for (const ini of iniFiles(config)) {
    const text = fs.readFileSync(ini, 'utf8');
    const match = text.match(/^-vm\s*\n([^\r\n]+)/m);
    if (match && fs.existsSync(match[1].trim())) return match[1].trim();
  }
  if (process.env.JAVA_HOME) {
    const candidate = path.join(process.env.JAVA_HOME, 'bin', 'java');
    if (fs.existsSync(candidate)) return candidate;
  }
  const which = spawnSync('which', ['java'], { encoding: 'utf8' });
  if (which.status === 0) return which.stdout.trim();
  throw new Error('java not found: set TALEND_MCP_JAVA or install a JDK');
}

function iniFiles(config) {
  return fs.existsSync(config.studio)
    ? fs.readdirSync(config.studio).filter((name) => name.endsWith('.ini')).map((name) => path.join(config.studio, name))
    : [];
}

// Studio's own launcher passes a long --add-opens list; without it the Talend
// Component Kit server fails to boot and build/execute commands die.
function launcherVmArgs(config) {
  const kept = [];
  for (const ini of iniFiles(config)) {
    const text = fs.readFileSync(ini, 'utf8');
    const match = text.match(/-vmargs\s*\n([\s\S]*)$/m);
    if (!match) continue;
    for (const line of match[1].split(/\r?\n/)) {
      const flag = line.trim();
      if (!flag) continue;
      if (/^--add-opens=/.test(flag)) kept.push(flag);
      else if (/^-Djava\.security\.krb5\./.test(flag)) kept.push(flag);
      else if (/^-Dfile\.encoding=/.test(flag)) kept.push(flag);
    }
    break;
  }
  return kept;
}

export function findLauncher(studio) {
  const plugins = path.join(studio, 'plugins');
  if (!fs.existsSync(plugins)) throw new Error(`no plugins directory under ${studio}`);
  const jars = fs.readdirSync(plugins)
    .filter((name) => /^org\.eclipse\.equinox\.launcher_.*\.jar$/.test(name))
    .sort();
  if (!jars.length) throw new Error(`no equinox launcher jar under ${plugins}`);
  return path.join(plugins, jars[jars.length - 1]);
}

function engineData(config) {
  if (!config.engineData) {
    throw new Error(
      'engine tools need a headless workspace: pass --engine-data <dir> or set TALEND_MCP_ENGINE_DATA ' +
      '(a separate Eclipse workspace; do not share it with a running Studio)',
    );
  }
  if (!fs.existsSync(config.engineData)) {
    throw new Error(`engine workspace does not exist: ${config.engineData}`);
  }
  return config.engineData;
}

function samePath(a, b) {
  try {
    return fs.realpathSync(a) === fs.realpathSync(b);
  } catch {
    return path.resolve(a) === path.resolve(b);
  }
}

export function projectLogin(config, projectName) {
  if (config.login) return config.login;
  const project = discoverProjects(config)
    .find((entry) => entry.name === projectName || entry.technicalLabel === projectName);
  if (!project) return null;
  const text = fs.readFileSync(path.join(project.root, 'talend.project'), 'utf8');
  const users = [...text.matchAll(/<TalendProperties:User[^>]*\blogin="([^"]+)"/g)].map((match) => match[1]);
  const osUser = os.userInfo().username.toLowerCase();
  return users.find((login) => login.toLowerCase().startsWith(`${osUser}@`))
    ?? users.find((login) => login === 'administrator@localhost.localdomain')
    ?? users[0]
    ?? null;
}

export function runEngine(config, commands, options = {}) {
  const data = engineData(config);
  if (samePath(data, config.workspace) && studioRunning()) {
    throw new Error(
      'cannot confirm the engine workspace is free of a running Studio GUI; close Studio or set a separate --engine-data',
    );
  }
  const java = findJava(config);
  const launcher = findLauncher(config.studio);
  const timeoutMs = Math.min(Number(options.timeoutSec ?? 180), 3600) * 1000;
  const args = [
    '-Xmx3g',
    ...launcherVmArgs(config),
    '-jar', launcher,
    '-application', 'org.talend.commandline.CommandLine',
    '-data', data,
    '-nosplash', '-consoleLog',
    'shell',
  ];

  return new Promise((resolve, reject) => {
    const started = Date.now();
    const child = spawn(java, args, { cwd: config.studio });
    let stdout = '';
    let stderr = '';
    let scanned = 0;
    let next = 0;
    let quit = false;

    const finish = (code) => {
      clearTimeout(timer);
      resolve({
        exitCode: code,
        durationMs: Date.now() - started,
        commands: commands.join('; '),
        completed: /COMPLETED at/.test(stdout),
        stdout: stdout.length > 200_000 ? stdout.slice(-200_000) : stdout,
        stderr: stderr.length > 8_000 ? stderr.slice(-8_000) : stderr,
      });
    };

    const timer = setTimeout(() => {
      child.kill('SIGKILL');
      reject(new Error(`engine timed out after ${timeoutMs / 1000}s: ${commands.join('; ')}`));
    }, timeoutMs);

    child.stdout.on('data', (chunk) => {
      stdout += chunk;
      let at;
      while ((at = stdout.indexOf(PROMPT, scanned)) >= 0) {
        scanned = at + PROMPT.length;
        if (next < commands.length) {
          child.stdin.write(`${commands[next]}\n`);
          next++;
        } else if (!quit) {
          quit = true;
          child.stdin.write('quit\n');
        }
      }
    });
    child.stderr.on('data', (chunk) => { stderr += chunk; });
    child.on('error', (error) => { clearTimeout(timer); reject(error); });
    child.on('close', (code) => finish(code));
  });
}

function loginCommands(config, project) {
  const name = project || config.project;
  if (!name) throw new Error('project is required: engine commands must log on first');
  const login = projectLogin(config, name);
  if (!login) throw new Error(`no project user found for ${name}: pass --login or TALEND_MCP_LOGIN`);
  return ['initLocal', `logonProject -pn ${safeToken(name, 'project')} -ul ${safeToken(login, 'login')}`];
}

export async function engineProjects(config, project) {
  const name = project || config.project;
  if (!name) return runEngine(config, ['initLocal', 'listProject']);
  return runEngine(config, [...loginCommands(config, name), 'listProject']);
}

export async function engineItems(config, options = {}) {
  const filter = options.filter ? ` -if ${safeFilter(options.filter)}` : '';
  const meta = options.metadata ? ' -m' : '';
  return runEngine(config, [...loginCommands(config, options.project), `listItem${filter}${meta}`]);
}

export async function engineBuild(config, options) {
  const job = safeToken(options.job, 'job');
  const destination = options.destination ? ` -dd ${safeToken(options.destination, 'destination')}` : '';
  const context = options.context ? ` -jc ${safeToken(options.context, 'context')}` : '';
  return runEngine(
    config,
    [...loginCommands(config, options.project), `buildJob ${job}${destination}${context}`],
    { timeoutSec: options.timeoutSec ?? 900 },
  );
}

export async function engineExport(config, options) {
  const job = safeToken(options.job, 'job');
  const destination = safeToken(options.destination, 'destination');
  const context = options.context ? ` -jc ${safeToken(options.context, 'context')}` : '';
  return runEngine(
    config,
    [...loginCommands(config, options.project), `exportJob ${job} -dd ${destination}${context}`],
    { timeoutSec: options.timeoutSec ?? 900 },
  );
}

export async function engineRun(config, options) {
  const job = safeToken(options.job, 'job');
  const context = options.context ? ` -jc ${safeToken(options.context, 'context')}` : '';
  const timeout = options.timeoutSec ? ` -jt ${Math.max(1, Math.floor(Number(options.timeoutSec)))}` : '';
  return runEngine(
    config,
    [...loginCommands(config, options.project), `executeJob ${job}${context}${timeout}`],
    { timeoutSec: (options.timeoutSec ?? 600) + 120 },
  );
}
