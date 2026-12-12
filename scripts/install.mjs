import { spawnSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

const release = fileURLToPath(new URL('../', import.meta.url));
const bridge = path.join(release, 'talend-studio-bridge');
const windows = process.platform === 'win32';
const bundle = 'dev.talend.mcp';
const versionPattern = String.raw`\d+\.\d+\.\d+(?:\.[A-Za-z0-9_-]+)?`;
const bridgeJar = new RegExp(String.raw`^dev\.talend\.mcp_${versionPattern}\.jar$`);
const configurator = 'org.eclipse.equinox.simpleconfigurator';
const usage = 'Usage: node scripts/install.mjs --studio <root> [--dry-run]';

function run(command, args, env = process.env, timeout = 15_000) {
  const result = spawnSync(command, args, {
    env, timeout, killSignal: 'SIGKILL', encoding: 'utf8', windowsHide: true, maxBuffer: 8 * 1024 * 1024,
  });
  if (result.error?.code === 'ETIMEDOUT') throw new Error(`${path.basename(command)} timed out after ${timeout / 1000}s`);
  if (result.error) throw result.error;
  if (result.status !== 0) {
    throw new Error(`${path.basename(command)} failed (${result.status ?? result.signal}): ${result.stderr?.trim() ?? ''}`);
  }
  return result.stdout;
}

function studioClosed() {
  let pid;
  try {
    if (windows) {
      const powershell = path.join(process.env.SystemRoot ?? 'C:\\Windows', 'System32/WindowsPowerShell/v1.0/powershell.exe');
      const report = run(powershell, ['-NoProfile', '-NonInteractive', '-Command', `
        $ErrorActionPreference = 'Stop'
        $processes = @(Get-CimInstance Win32_Process)
        if ($processes.Count -eq 0) { throw 'Empty process list.' }
        foreach ($p in $processes) {
          if ($p.Name -match '^Talend[- ]Studio(?:-.*)?\\.exe$') {
            "running $($p.ProcessId)"
          } elseif ($p.Name -match '^javaw?\\.exe$') {
            if ([string]::IsNullOrWhiteSpace($p.CommandLine)) {
              "unknown $($p.ProcessId)"
            } elseif ($p.CommandLine -match 'org\\.talend\\.rcp\\.branding') {
              "running $($p.ProcessId)"
            }
          }
        }
        'checked'
      `]).trim().split(/\r?\n/);
      if (report.pop() !== 'checked' || report.some((line) => !/^(?:running|unknown) [1-9]\d*$/.test(line))) {
        throw new Error('Empty or unparseable process report.');
      }
      pid = report.find((line) => line.startsWith('running '))?.slice(8);
      const unknown = report.find((line) => line.startsWith('unknown '))?.slice(8);
      if (!pid && unknown) throw new Error(`Java process PID ${unknown} has no readable command line.`);
    } else {
      // ucomm is the executable name (possibly truncated), independent of argv and path arguments.
      const lines = run('ps', ['-axww', '-o', 'pid=', '-o', 'ucomm=', '-o', 'args=']).split(/\r?\n/)
        .filter((line) => line.trim());
      const processes = lines.map((line) => /^\s*([1-9]\d*)\s+(Talend Studio(?:-[\w.-]*)?|\S+)\s+(\S.*)$/i.exec(line));
      if (!processes.length || processes.some((entry) => !entry)) throw new Error('Empty or unparseable process list.');
      for (const [, id, executable, command] of processes) {
        if (/^Talend[- ]Studio(?:-|$)/i.test(executable)
            || (/^javaw?$/i.test(executable) && /[\s=]org\.talend\.rcp\.branding\b/i.test(command))) {
          pid = id;
          break;
        }
      }
    }
  } catch (error) {
    throw new Error(`Could not check whether Talend Studio is running: ${error.message}`);
  }
  if (pid) throw new Error(`Talend Studio is running (PID ${pid}). Close it before installing.`);
}

function stat(file) {
  return fs.lstatSync(file, { throwIfNoEntry: false });
}

function directory(file, optional = false) {
  const info = stat(file);
  if (!info && optional) return false;
  if (!info?.isDirectory()) throw new Error(`Expected a local directory: ${file}`);
  return true;
}

function regular(file) {
  const info = stat(file);
  if (!info?.isFile()) throw new Error(`Expected a local regular file: ${file}`);
  return info;
}

function studioLayout(root) {
  const plugins = path.join(root, 'plugins');
  const config = path.join(root, 'configuration');
  directory(plugins);
  directory(config);
  const base = path.join(config, configurator);
  directory(base);
  const registries = [path.join(base, 'bundles.info')];
  // Studio Lite can start Equinox with a project-specific registry instead of the base one.
  let profiles = config;
  for (const name of ['talend', 'studioLite', 'bundlesInfo']) {
    profiles = path.join(profiles, name);
    if (!directory(profiles, true)) return { plugins, config, registries };
  }
  for (const entry of fs.readdirSync(profiles, { withFileTypes: true })) {
    if (!entry.isDirectory() && !entry.isSymbolicLink()) continue;
    const profile = path.join(profiles, entry.name);
    directory(profile);
    const dir = path.join(profile, configurator);
    const registry = path.join(dir, 'bundles.info');
    if (directory(dir, true) && stat(registry)) registries.push(registry);
  }
  return { plugins, config, registries };
}

function jdk(root) {
  const insideStudio = (file) => {
    const relative = path.relative(root, file);
    return relative !== '..' && !relative.startsWith(`..${path.sep}`) && !path.isAbsolute(relative);
  };
  const probe = (candidate, bundled) => {
    try {
      const home = fs.realpathSync(candidate);
      if (bundled && !insideStudio(home)) return;
      const tool = (name) => fs.realpathSync(path.join(home, 'bin', name + (windows ? '.exe' : '')));
      const javac = tool('javac');
      const jar = tool('jar');
      const versionFile = fs.realpathSync(path.join(home, 'release'));
      if (bundled && ![javac, jar, versionFile].every(insideStudio)) return;
      for (const file of [javac, jar]) {
        if (!fs.statSync(file).isFile()) return;
        fs.accessSync(file, fs.constants.X_OK);
      }
      if (fs.statSync(versionFile).isFile()
          && /^JAVA_VERSION="21(?:[.+-][^"]*)?"/m.test(fs.readFileSync(versionFile, 'utf8'))) {
        return { home, javac, jar };
      }
    } catch (error) {
      if (['EACCES', 'EPERM'].includes(error.code)) {
        throw new Error(`Permission denied checking ${bundled ? 'bundled JDK' : 'JAVA_HOME'}: ${error.path ?? candidate}`);
      }
      if (!['ENOENT', 'ENOTDIR', 'ELOOP'].includes(error.code)) throw error;
    }
  };
  if (process.env.JAVA_HOME !== undefined) {
    const java = process.env.JAVA_HOME && probe(process.env.JAVA_HOME, false);
    if (!java) throw new Error('JAVA_HOME must point to a complete Java 21 JDK.');
    return java;
  }
  for (const name of fs.readdirSync(root).sort()) {
    if (!/^(?:zulu|jdk|jre|java|jvm)(?:[\d._-]|$)/i.test(name)) continue;
    const dir = path.join(root, name);
    const java = probe(path.join(dir, 'Contents', 'Home'), true) ?? probe(dir, true);
    if (java) return java;
  }
  throw new Error('Java 21 JDK not found inside the Studio root. Set JAVA_HOME to use a JDK elsewhere.');
}

function javaSources(dir) {
  return fs.readdirSync(dir, { withFileTypes: true }).flatMap((entry) => {
    const file = path.join(dir, entry.name);
    if (entry.isDirectory()) return javaSources(file);
    return entry.isFile() && entry.name.endsWith('.java') ? [file] : [];
  });
}

function build(tmp, java, filename, classpath, sources, manifest) {
  const classes = path.join(tmp, 'classes');
  const options = path.join(tmp, 'javac.args');
  const mf = path.join(tmp, 'MANIFEST.MF');
  const jar = path.join(tmp, filename);
  fs.mkdirSync(classes);
  fs.writeFileSync(mf, manifest);
  // An argument file keeps large Studio classpaths within Windows' command-line limit.
  fs.writeFileSync(options, ['-encoding', 'UTF-8', '--release', '21', '-proc:none',
    '-classpath', classpath.join(path.delimiter), '-d', classes, ...sources]
    .map((arg) => `"${arg.replace(/[\\"]/g, '\\$&')}"`).join('\n'));
  const env = { ...process.env };
  for (const key of ['JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS', 'JDK_JAVAC_OPTIONS', 'JDK_JAR_OPTIONS', 'CLASSPATH']) {
    delete env[key];
  }
  run(java.javac, [`@${options}`], env, 180_000);
  run(java.jar, ['cfm', jar, mf, '-C', classes, '.'], env, 180_000);
  return fs.readFileSync(jar);
}

function register(data, row) {
  const bom = data.startsWith('\uFEFF') ? '\uFEFF' : '';
  data = data.slice(bom.length);
  const eol = data.match(/\r?\n/)?.[0] ?? '\n';
  const trailing = data.endsWith('\n');
  let found = false;
  let updated = data.split(/(?<=\n)/).map((line) => {
    if (!line.startsWith(`${bundle},`)) return line;
    if (found) return '';
    found = true;
    return row + (line.match(/\r?\n$/)?.[0] ?? '');
  }).join('');
  if (!found) updated += (data && !trailing ? eol : '') + row + (trailing ? eol : '');
  if (!trailing) updated = updated.replace(/\r?\n$/, '');
  return bom + updated;
}

function plan(root, filename, row) {
  const layout = studioLayout(root);
  const target = path.join(layout.plugins, filename);
  const names = fs.readdirSync(layout.plugins);
  const jars = names.filter((name) => bridgeJar.test(name)).map((name) => path.join(layout.plugins, name));
  for (const file of jars) regular(file);
  if (!jars.includes(target) && stat(target)) throw new Error(`Conflicting plugin path: ${target}`);
  const changes = layout.registries.map((file) => {
    const mode = regular(file).mode;
    const data = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(fs.readFileSync(file));
    return { file, mode, updated: register(data, row) };
  });
  return { ...layout, changes, target, jars };
}

function cleanup(file, action) {
  try {
    action(file);
  } catch (error) {
    console.warn(`Warning: Could not clean up ${file}: ${error.message}`);
  }
}

function atomicWrite(file, data, mode) {
  const stage = path.join(path.dirname(file), `.talend-mcp-${randomUUID()}.tmp`);
  const fd = fs.openSync(stage, 'wx', mode & 0o777);
  let pending = true;
  try {
    try {
      fs.writeFileSync(fd, data);
      fs.fchmodSync(fd, mode & 0o777);
    } catch (error) {
      cleanup(stage, () => fs.closeSync(fd));
      throw error;
    }
    fs.closeSync(fd);
    fs.renameSync(stage, file);
    pending = false;
  } finally {
    if (pending) cleanup(stage, fs.unlinkSync);
  }
}

function install(root, current, payload) {
  const { config, changes, target, jars } = current;
  const backup = fs.mkdtempSync(path.join(config, 'talend-mcp-backup-'));
  const saved = new Map();
  for (const file of [...changes.map((change) => change.file), ...jars]) {
    const copy = path.join(backup, path.relative(root, file));
    fs.mkdirSync(path.dirname(copy), { recursive: true });
    fs.copyFileSync(file, copy, fs.constants.COPYFILE_EXCL);
    saved.set(file, copy);
  }
  const changed = [];
  const write = (file, data, mode) => {
    atomicWrite(file, data, mode);
    changed.push(file);
  };
  try {
    studioClosed();
    fs.writeSync(process.stdout.fd, `Backups: ${backup}\n`);
    write(target, payload, stat(target)?.mode ?? 0o644);
    for (const { file, mode, updated } of changes) write(file, updated, mode);
    for (const old of jars) {
      if (old === target) continue;
      fs.unlinkSync(old);
      changed.push(old);
    }
  } catch (error) {
    const rollbackErrors = [];
    for (const file of changed.reverse()) {
      try {
        const copy = saved.get(file);
        if (copy) atomicWrite(file, fs.readFileSync(copy), regular(copy).mode);
        else fs.unlinkSync(file);
      } catch (failure) {
        rollbackErrors.push(`${file}: ${failure.message}`);
      }
    }
    const status = rollbackErrors.length ? `Rollback incomplete: ${rollbackErrors.join('; ')}` : 'Original installation preserved.';
    throw new Error(`${error.message}\n${status} Backups: ${backup}`);
  }
  console.log(`Installed ${target}`);
}

function main() {
  if (Number(process.versions.node.split('.')[0]) < 20) throw new Error('Node.js 20 or newer is required.');
  const { values } = parseArgs({ options: {
    studio: { type: 'string' }, 'dry-run': { type: 'boolean' }, help: { type: 'boolean', short: 'h' },
  } });
  if (values.help) return console.log(usage);
  if (!values.studio) throw new Error(usage);
  const root = fs.realpathSync(values.studio);
  studioClosed();
  const version = fs.readFileSync(path.join(release, 'VERSION'), 'utf8').trim();
  if (!new RegExp(`^${versionPattern}$`).test(version)) throw new Error('VERSION must contain an OSGi bundle version.');
  const manifest = fs.readFileSync(path.join(bridge, 'META-INF', 'MANIFEST.MF'), 'utf8');
  const bundleVersion = /^Bundle-Version:[^\r\n]*/gm;
  if ([...manifest.matchAll(bundleVersion)].length !== 1) throw new Error('Expected one Bundle-Version in the bridge manifest.');
  const versionedManifest = manifest.replace(bundleVersion, `Bundle-Version: ${version}`);
  const filename = `${bundle}_${version}.jar`;
  const row = `${bundle},${version},plugins/${filename},4,true`;
  const current = plan(root, filename, row);
  const java = jdk(root);
  const sources = javaSources(path.join(bridge, 'src')).sort();
  if (!sources.length) throw new Error('The source release does not contain bridge Java sources.');
  const classpath = fs.readdirSync(current.plugins, { withFileTypes: true })
    .filter((entry) => entry.isFile() && entry.name.endsWith('.jar') && !bridgeJar.test(entry.name))
    .map((entry) => path.join(current.plugins, entry.name)).sort();
  if (!classpath.length) throw new Error(`No Studio dependency JARs found in ${current.plugins}`);
  if (classpath.some((file) => file.includes(path.delimiter))) {
    throw new Error(`Studio dependency paths cannot contain the Java classpath separator (${path.delimiter}).`);
  }
  if (values['dry-run']) {
    console.log(`Dry run: would build ${filename} using ${java.home}, install it at ${current.target}, and register it in:`);
    for (const file of current.registries) console.log(`  ${file}`);
    for (const file of current.jars) if (file !== current.target) console.log(`  Back up and retire ${file}`);
    return;
  }
  const lock = path.join(current.config, '.talend-mcp-install.lock');
  try {
    fs.mkdirSync(lock);
  } catch (error) {
    if (error.code !== 'EEXIST') throw error;
    throw new Error(`Install lock already exists: ${lock}. Remove a stale lock only after confirming no installer is running.`);
  }
  try {
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'talend-mcp-build-'));
    try {
      const payload = build(tmp, java, filename, classpath, sources, versionedManifest);
      studioClosed();
      install(root, plan(root, filename, row), payload);
    } finally {
      cleanup(tmp, (dir) => fs.rmSync(dir, { recursive: true, force: true }));
    }
  } finally {
    cleanup(lock, fs.rmdirSync);
  }
}

try {
  main();
} catch (error) {
  console.error(`Install failed: ${error.message}`);
  process.exitCode = 1;
}
