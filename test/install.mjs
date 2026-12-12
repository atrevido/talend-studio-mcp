import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';

const version = '1.2.3';
const oldJar = 'dev.talend.mcp_1.2.2.jar';
const newJar = 'dev.talend.mcp_1.2.3.jar';
const oldRow = 'dev.talend.mcp,1.2.2,plugins/dev.talend.mcp_1.2.2.jar,4,true';
const newRow = 'dev.talend.mcp,1.2.3,plugins/dev.talend.mcp_1.2.3.jar,4,true';
const otherRow = 'org.example.bundle,8.0.0,plugins/org.example.bundle_8.0.0.jar,4,false';
const registry = 'org.eclipse.equinox.simpleconfigurator/bundles.info';
const baseInfo = `configuration/${registry}`;
const liteInfo = `configuration/talend/studioLite/bundlesInfo/Project One/${registry}`;
const lockDir = 'configuration/.talend-mcp-install.lock';
const anchor = '#version=1';

function put(file, content) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, content);
}

function putJdk(home) {
  put(path.join(home, 'release'), 'JAVA_VERSION="21.0.2"\n');
  for (const name of ['javac', 'jar']) {
    const file = path.join(home, 'bin', name + (process.platform === 'win32' ? '.exe' : ''));
    put(file, '');
    fs.chmodSync(file, 0o755);
  }
}

function fixture(t) {
  const dir = fs.mkdtempSync(path.join(fs.realpathSync(os.tmpdir()), 'talend installer test '));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const studio = path.join(dir, 'Talend Studio');
  const release = path.join(dir, 'Source Release');
  const script = path.join(release, 'scripts', 'install.mjs');
  put(script, fs.readFileSync(new URL('../scripts/install.mjs', import.meta.url)));
  put(path.join(release, 'VERSION'), `${version}\n`);
  put(path.join(release, 'talend-studio-bridge/META-INF/MANIFEST.MF'),
    'Manifest-Version: 1.0\nBundle-SymbolicName: dev.talend.mcp;singleton:=true\nBundle-Version: 9.9.9\n');
  put(path.join(release, 'talend-studio-bridge/src/Path With Spaces/McpActivator.java'), '// fixture');
  put(path.join(studio, 'plugins', oldJar), 'old bridge');
  put(path.join(studio, 'plugins/org.example.bundle_8.0.0.jar'), 'unrelated plugin');
  put(path.join(studio, 'plugins/dev.talend.mcp_notes.jar'), 'unrelated lookalike');
  put(path.join(studio, baseInfo), `${anchor}\r\n${oldRow}\r\n${otherRow}\r\n`);
  put(path.join(studio, liteInfo), `${anchor}\n${otherRow}\n${oldRow}\n${oldRow}`);
  const javaHome = path.join(dir, 'JDK Home');
  const bundledHome = path.join(studio, 'zulu-21 fixture', 'Contents', 'Home');
  const siblingHome = path.join(dir, 'zulu-21 sibling');
  for (const home of [javaHome, bundledHome, siblingHome]) putJdk(home);
  // Stub system commands only; all mutations and the child CLI run on real fixture files.
  const preload = path.join(dir, 'system-stubs.cjs');
  put(preload, String.raw`
    const assert = require('node:assert/strict');
    const fs = require('node:fs');
    const path = require('node:path');
    const cp = require('node:child_process');
    const nativeSpawn = cp.spawnSync;
    const done = (stdout = '') => ({ status: 0, stdout, stderr: '' });
    let processChecks = 0;
    cp.spawnSync = (command, args, options) => {
      const name = path.basename(command).toLowerCase().replace(/\.exe$/, '');
      if (name === 'ps' || name === 'powershell') {
        if (process.env.TEST_CHECK_FAILURE) return { status: 1, stderr: 'process check failed' };
        if (process.env.TEST_CHECK_TIMEOUT) {
          assert.ok(options.timeout > 0 && options.timeout <= 30000);
          return { error: Object.assign(new Error('fixture process timeout'), { code: 'ETIMEDOUT' }) };
        }
        if (process.env.TEST_PROCESS_OUTPUT !== undefined) {
          return done(process.env.TEST_PROCESS_OUTPUT === '<empty>' ? '' : process.env.TEST_PROCESS_OUTPUT);
        }
        if (name === 'powershell' && process.env.TEST_WINDOWS_NULL_JAVA) {
          const mock = "function Get-CimInstance { [pscustomobject]@{Name='javaw.exe'; ProcessId=7342; CommandLine=$null} };";
          return nativeSpawn(command, [...args.slice(0, -1), mock + args.at(-1)], options);
        }
        processChecks++;
        if (!process.env.TEST_STUDIO_PROCESS || processChecks < Number(process.env.TEST_STUDIO_START_CHECK ?? 1)) {
          return done(name === 'ps' ? '1 init /sbin/init\n' : 'checked\n');
        }
        return done(name === 'ps' ? process.env.TEST_STUDIO_PROCESS + '\n' : 'running 7342\nchecked\n');
      }
      if (process.env.TEST_NO_BUILD) throw new Error('unexpected build in dry-run');
      const home = path.dirname(path.dirname(command));
      assert.equal(home, process.env.TEST_EXPECT_JAVA_HOME);
      if (name === 'javac') {
        if (process.env.TEST_COMPILER_FAILURE) return { status: 1, stderr: 'fixture compiler failure' };
        const options = fs.readFileSync(args[0].slice(1), 'utf8');
        assert.match(options, /--release"?\s+"?21/);
        assert.match(options, /Path With Spaces[/\\]+McpActivator\.java/);
        assert.match(options, /Talend Studio[/\\]+plugins[/\\]+org\.example\.bundle_8\.0\.0\.jar/);
        assert.doesNotMatch(options, /dev\.talend\.mcp_1\.2\.2\.jar/);
        return done();
      }
      if (name === 'jar') {
        // Stand-in archive exposing the exact manifest passed to the packager.
        fs.writeFileSync(args[1], fs.readFileSync(args[2]));
        return done();
      }
      throw new Error('unexpected command: ' + command);
    };
    const rename = fs.renameSync;
    let injected = false;
    fs.renameSync = (from, to) => {
      if (!injected && to === process.env.TEST_FAIL_RENAME) {
        injected = true;
        throw Object.assign(new Error('fixture replacement failure'), { code: 'EACCES' });
      }
      return rename(from, to);
    };
    const denied = (message) => Object.assign(new Error(message), { code: 'EACCES' });
    const unlink = fs.unlinkSync;
    let retirements = 0;
    fs.unlinkSync = (file) => {
      const name = path.basename(String(file));
      if (process.env.TEST_FAIL_SECOND_RETIREMENT && /^dev\.talend\.mcp_1\.2\.[12]\.jar$/.test(name)
          && ++retirements === 2) throw denied('fixture second retirement failure');
      if (process.env.TEST_FAIL_CLEANUP && name.endsWith('.tmp')) throw denied('fixture stage cleanup failure');
      return unlink(file);
    };
    const rmdir = fs.rmdirSync;
    fs.rmdirSync = (file) => {
      if (process.env.TEST_FAIL_CLEANUP && path.basename(file) === '.talend-mcp-install.lock') {
        throw denied('fixture lock cleanup failure');
      }
      return rmdir(file);
    };
    const rm = fs.rmSync;
    fs.rmSync = (file, options) => {
      if (process.env.TEST_FAIL_CLEANUP && path.basename(file).startsWith('talend-mcp-build-')) {
        throw denied('fixture build cleanup failure');
      }
      return rm(file, options);
    };
    const access = fs.accessSync;
    fs.accessSync = (file, mode) => {
      if (file === process.env.TEST_DENY_ACCESS) throw Object.assign(denied('fixture JDK access denied'), { path: file });
      return access(file, mode);
    };
    require('node:module').syncBuiltinESMExports();
  `);
  return {
    dir, studio, release, javaHome, bundledHome, siblingHome,
    run(flags = [], env = {}) {
      const inherited = { ...process.env };
      delete inherited.JAVA_HOME;
      return spawnSync(process.execPath, ['--require', preload, script, '--studio', studio, ...flags], {
        cwd: dir,
        encoding: 'utf8',
        env: {
          ...inherited, TMPDIR: dir, TMP: dir, TEMP: dir,
          TEST_EXPECT_JAVA_HOME: bundledHome, ...env,
        },
      });
    },
  };
}

function snapshot(root) {
  const entries = {};
  function walk(dir) {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const file = path.join(dir, entry.name);
      entries[path.relative(root, file)] = entry.isDirectory() ? null : fs.readFileSync(file);
      if (entry.isDirectory()) walk(file);
    }
  }
  walk(root);
  return entries;
}

function backups(studio) {
  return fs.readdirSync(path.join(studio, 'configuration'))
    .filter((name) => name.startsWith('talend-mcp-backup-'))
    .map((name) => path.join(studio, 'configuration', name));
}

function read(root, file) {
  return fs.readFileSync(path.join(root, file), 'utf8');
}

test('dry-run reports base and Studio Lite registration without building or writing', (t) => {
  const f = fixture(t);
  const before = snapshot(f.dir);
  const result = f.run(['--dry-run'], { TEST_NO_BUILD: '1' });
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /dev\.talend\.mcp_1\.2\.3\.jar/);
  assert.match(result.stdout, /Project One[/\\]org\.eclipse\.equinox\.simpleconfigurator[/\\]bundles\.info/);
  assert.deepEqual(snapshot(f.dir), before);
});

test('POSIX guard does not mistake launcher-like arguments for an executable',
  { skip: process.platform === 'win32' }, (t) => {
    const f = fixture(t);
    const result = f.run(['--dry-run'], {
      TEST_NO_BUILD: '1',
      TEST_PROCESS_OUTPUT: '7342 node node /release/scripts/install.mjs --studio /install/Talend-Studio-linux\n'
        + '7343 ls /bin/ls /Applications/Talend Studio\n',
    });
    assert.equal(result.status, 0, result.stderr);
  });

test('upgrades both registries, packages VERSION, and preserves originals in a backup', (t) => {
  const f = fixture(t);
  const originalBase = read(f.studio, baseInfo);
  const originalLite = read(f.studio, liteInfo);
  const result = f.run();
  assert.equal(result.status, 0, result.stderr);
  assert.match(read(f.studio, `plugins/${newJar}`), /^Bundle-Version: 1\.2\.3$/m);
  assert.equal(read(f.studio, baseInfo), `${anchor}\r\n${newRow}\r\n${otherRow}\r\n`);
  assert.equal(read(f.studio, liteInfo), `${anchor}\n${otherRow}\n${newRow}`);
  assert.equal(fs.existsSync(path.join(f.studio, 'plugins', oldJar)), false);
  assert.equal(read(f.studio, 'plugins/org.example.bundle_8.0.0.jar'), 'unrelated plugin');
  assert.equal(read(f.studio, 'plugins/dev.talend.mcp_notes.jar'), 'unrelated lookalike');
  const [backup] = backups(f.studio);
  assert.equal(read(backup, baseInfo), originalBase);
  assert.equal(read(backup, liteInfo), originalLite);
  assert.equal(read(backup, `plugins/${oldJar}`), 'old bridge');
  assert.ok(result.stdout.includes(backup));
});

test('fresh install uses explicit JAVA_HOME even when bundled Java 21 is available', (t) => {
  const f = fixture(t);
  fs.rmSync(path.join(f.studio, 'plugins', oldJar));
  put(path.join(f.studio, baseInfo), `${anchor}\r\n${otherRow}`);
  put(path.join(f.studio, liteInfo), `${anchor}\n`);
  const result = f.run([], { JAVA_HOME: f.javaHome, TEST_EXPECT_JAVA_HOME: f.javaHome });
  assert.equal(result.status, 0, result.stderr);
  assert.equal(read(f.studio, baseInfo), `${anchor}\r\n${otherRow}\r\n${newRow}`);
  assert.equal(read(f.studio, liteInfo), `${anchor}\n${newRow}\n`);
});

test('invalid explicit JAVA_HOME fails instead of falling back to bundled Java', (t) => {
  const f = fixture(t);
  put(path.join(f.javaHome, 'release'), 'JAVA_VERSION="17.0.1"\n');
  const before = snapshot(f.dir);
  const result = f.run(['--dry-run'], { JAVA_HOME: f.javaHome, TEST_NO_BUILD: '1' });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /JAVA_HOME.*Java 21/);
  assert.deepEqual(snapshot(f.dir), before);
});

test('permission failure in explicit JAVA_HOME identifies the tool that could not be accessed', (t) => {
  const f = fixture(t);
  const file = path.join(f.javaHome, 'bin', process.platform === 'win32' ? 'javac.exe' : 'javac');
  const before = snapshot(f.dir);
  const result = f.run(['--dry-run'], { JAVA_HOME: f.javaHome, TEST_DENY_ACCESS: file, TEST_NO_BUILD: '1' });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /permission denied.*JAVA_HOME/i);
  assert.ok(result.stderr.includes(file));
  assert.deepEqual(snapshot(f.dir), before);
});

test('requires explicit opt-in for sibling JDKs and does not follow links to external JDK tools', (t) => {
  const f = fixture(t);
  fs.rmSync(f.bundledHome, { recursive: true });
  const linked = path.join(f.studio, 'jdk-linked');
  const linkType = process.platform === 'win32' ? 'junction' : 'dir';
  const refuse = () => {
    const result = f.run(['--dry-run'], { TEST_NO_BUILD: '1' });
    assert.equal(result.status, 1, result.stdout);
    assert.match(result.stderr, /Java 21 JDK not found/);
  };
  refuse(); // An adjacent JDK is not in the supplied Studio root.
  fs.symlinkSync(f.siblingHome, linked, linkType);
  refuse(); // A Studio-relative path can still resolve outside it.
  const toolsLinked = path.join(f.studio, 'jdk-tools-linked');
  put(path.join(toolsLinked, 'release'), 'JAVA_VERSION="21.0.2"\n');
  fs.symlinkSync(path.join(f.siblingHome, 'bin'), path.join(toolsLinked, 'bin'), linkType);
  refuse(); // Even if the JDK home itself is inside, its tools cannot escape.

  const explicit = f.run([], { JAVA_HOME: f.siblingHome, TEST_EXPECT_JAVA_HOME: f.siblingHome });
  assert.equal(explicit.status, 0, explicit.stderr);
});

test('refuses launchers with spaces and Java Studio processes, and fails closed on check errors', (t) => {
  const f = fixture(t);
  const before = snapshot(f.dir);
  for (const command of [
    '7342 Talend-Studio-ma /Applications/Talend Studio/Talend-Studio-macosx-cocoa --launcher.suppressErrors',
    '7342 java /install path/java/bin/java -product org.talend.rcp.branding.lite.product',
  ]) {
    const result = f.run([], { TEST_STUDIO_PROCESS: command, TEST_NO_BUILD: '1' });
    assert.equal(result.status, 1, result.stderr);
    assert.match(result.stderr, /Studio is running.*7342/i);
  }
  const failed = f.run([], { TEST_CHECK_FAILURE: '1', TEST_NO_BUILD: '1' });
  assert.equal(failed.status, 1);
  assert.match(failed.stderr, /could not check.*Studio/i);
  assert.deepEqual(snapshot(f.dir), before);
});

test('inconclusive process queries and timeouts refuse installation before writes', (t) => {
  const f = fixture(t);
  const before = snapshot(f.dir);
  for (const stdout of ['<empty>', 'garbled result\n']) {
    const result = f.run([], { TEST_PROCESS_OUTPUT: stdout, TEST_NO_BUILD: '1' });
    assert.equal(result.status, 1);
    assert.match(result.stderr, /could not check.*Studio.*process/i);
  }
  const timedOut = f.run([], { TEST_CHECK_TIMEOUT: '1', TEST_NO_BUILD: '1' });
  assert.equal(timedOut.status, 1);
  assert.match(timedOut.stderr, /could not check.*Studio.*timed out/i);
  assert.deepEqual(snapshot(f.dir), before);
});

test('Windows refuses when a Java process command line is unavailable',
  { skip: process.platform !== 'win32' }, (t) => {
    const f = fixture(t);
    const before = snapshot(f.dir);
    const result = f.run([], { TEST_WINDOWS_NULL_JAVA: '1', TEST_NO_BUILD: '1' });
    assert.equal(result.status, 1);
    assert.match(result.stderr, /could not check.*Studio.*Java.*7342/i);
    assert.deepEqual(snapshot(f.dir), before);
  });

test('an existing install lock fails before building and remains untouched', (t) => {
  const f = fixture(t);
  const lock = path.join(f.studio, lockDir);
  fs.mkdirSync(lock);
  const before = snapshot(f.dir);
  const result = f.run([], { TEST_NO_BUILD: '1' });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /install lock already exists/i);
  assert.ok(result.stderr.includes(lock));
  assert.deepEqual(snapshot(f.dir), before);
});

test('compiler failure does not alter Studio, the release, or temp state', (t) => {
  const f = fixture(t);
  const before = snapshot(f.dir);
  const result = f.run([], { TEST_COMPILER_FAILURE: '1' });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /fixture compiler failure/);
  assert.deepEqual(snapshot(f.dir), before);
});

test('refuses to mutate plugins or registries if Studio starts during preparation', (t) => {
  const f = fixture(t);
  const original = snapshot(f.studio);
  const result = f.run([], {
    TEST_STUDIO_PROCESS: '7342 java /install path/java/bin/java -product org.talend.rcp.branding.lite.product',
    TEST_STUDIO_START_CHECK: '3',
  });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /Studio is running.*7342/i);
  for (const backup of backups(f.studio)) fs.rmSync(backup, { recursive: true });
  assert.deepEqual(snapshot(f.studio), original);
});

test('failure after replacing the base registry restores the original installation', (t) => {
  const f = fixture(t);
  put(path.join(f.studio, 'plugins', newJar), 'previous copy of current version');
  const original = snapshot(f.studio);
  const result = f.run([], { TEST_FAIL_RENAME: path.join(f.studio, liteInfo) });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /fixture replacement failure/);
  const [backup] = backups(f.studio);
  assert.equal(read(backup, `plugins/${newJar}`), 'previous copy of current version');
  assert.equal(read(backup, baseInfo), original[path.normalize(baseInfo)].toString());
  fs.rmSync(backup, { recursive: true });
  assert.deepEqual(snapshot(f.studio), original);
});

test('failed fresh install rolls back registries and removes the newly installed JAR', (t) => {
  const f = fixture(t);
  fs.unlinkSync(path.join(f.studio, 'plugins', oldJar));
  put(path.join(f.studio, baseInfo), `${anchor}\n${otherRow}\n`);
  put(path.join(f.studio, liteInfo), `${anchor}\n`);
  const original = snapshot(f.studio);
  const result = f.run([], { TEST_FAIL_RENAME: path.join(f.studio, liteInfo) });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /fixture replacement failure[\s\S]*Original installation preserved/);
  const [backup] = backups(f.studio);
  assert.ok(result.stdout.includes(backup));
  fs.rmSync(backup, { recursive: true });
  assert.deepEqual(snapshot(f.studio), original);
});

test('failure retiring the second old JAR restores the first and both registries', (t) => {
  const f = fixture(t);
  put(path.join(f.studio, 'plugins/dev.talend.mcp_1.2.1.jar'), 'another prior bridge');
  const original = snapshot(f.studio);
  const result = f.run([], { TEST_FAIL_SECOND_RETIREMENT: '1' });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /fixture second retirement failure[\s\S]*Original installation preserved/);
  for (const backup of backups(f.studio)) fs.rmSync(backup, { recursive: true });
  assert.deepEqual(snapshot(f.studio), original);
});

test('cleanup warnings do not hide the primary failure or turn success into failure', async (t) => {
  for (const fail of [true, false]) {
    await t.test(fail ? 'rollback' : 'success', (t) => {
      const f = fixture(t);
      const result = f.run([], {
        TEST_FAIL_CLEANUP: '1',
        ...(fail ? { TEST_FAIL_RENAME: path.join(f.studio, liteInfo) } : {}),
      });
      assert.equal(result.status, fail ? 1 : 0, result.stderr);
      assert.match(result.stderr, /Warning:.*fixture lock cleanup failure/);
      assert.match(result.stderr, /Warning:.*fixture build cleanup failure/);
      if (fail) {
        assert.match(result.stderr, /Warning:.*fixture stage cleanup failure/);
        assert.match(result.stderr, /Install failed: fixture replacement failure[\s\S]*Original installation preserved/);
        assert.ok(read(f.studio, baseInfo).includes(oldRow));
        assert.ok(!fs.existsSync(path.join(f.studio, 'plugins', newJar)));
      } else {
        assert.match(result.stdout, /Installed .*dev\.talend\.mcp_1\.2\.3\.jar/);
        assert.ok(read(f.studio, baseInfo).includes(newRow));
      }
    });
  }
});
