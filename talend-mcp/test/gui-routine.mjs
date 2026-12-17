import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { toolMap } from '../src/tools.js';

const target = { project: 'TEST_PROJECT', item: '_test_routine' };
const identity = { project: target.project, id: target.item, version: '0.1', label: 'Example' };
const original = 'package routines;\r\nclass Example {}\r\n';
const source = 'package routines;\nclass Example { String s = "\\"•🚀"; }\n';
const before = 'a'.repeat(64);
const after = 'b'.repeat(64);
const confirm = { ...target, source, dryRun: false, confirm: true, expectedRevision: before };
const receipt = { ok: true, ...identity, dryRun: false, applied: true, previousRevision: before, revision: after };
const read = (config, args = target) => toolMap.get('gui_routine_read').handler(config, args);
const write = (config, args = confirm) => toolMap.get('gui_routine_write').handler(config, args);
const status = (config, args = target) => toolMap.get('gui_routine_status').handler(config, args);

async function bridge(t, ...responses) {
  const calls = [];
  const server = net.createServer((socket) => {
    socket.setEncoding('utf8');
    let buffer = '';
    socket.on('data', (chunk) => {
      buffer += chunk;
      if (!buffer.includes('\n')) return;
      calls.push(buffer);
      const response = responses[calls.length - 1];
      socket.end(response === null ? '' : `${JSON.stringify(response ?? { ok: false })}\n`);
    });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise((resolve) => server.close(resolve)));
  return { calls, config: { guiPort: server.address().port } };
}
const wire = (command, args) => `${command} ${JSON.stringify(args)}\n`;
const model = (source, revision) => ({ ok: true, ...identity, revision, source });
const statusModel = (repositoryStatus, state, editor = { open: false, dirty: false, uncertain: false }) => ({
  ok: true, ...identity, revision: before, cacheOnly: true, persistedVerified: false, repositoryStatus,
  lock: { state, authoritative: false }, editor,
});

test('routine status returns only cached diagnostic fields after one exact status request', async (t) => {
  const tool = toolMap.get('gui_routine_status');
  assert.ok(tool, 'gui_routine_status is advertised');
  assert.deepEqual(tool.inputSchema, toolMap.get('gui_routine_read').inputSchema);
  const results = [
    statusModel('DEFAULT', 'unlocked'),
    statusModel('NEW', 'unlocked'),
    statusModel('EDITABLE', 'unlocked'),
    statusModel('LOCK_BY_USER', 'held-by-current-user', { open: true, dirty: true, uncertain: false }),
    statusModel('LOCK_BY_OTHER', 'held-by-other'),
    statusModel('WARN', 'unknown'),
    statusModel(null, 'unknown', { open: false, dirty: true, uncertain: true }),
  ];
  const { config, calls } = await bridge(t, ...results.map((reply) => ({
    ...reply, source, path: '/example/routine.java', user: 'someone',
    lock: { ...reply.lock, username: 'someone' }, editor: { ...reply.editor, path: '/example/buffer' },
  })));
  for (const result of results) assert.deepEqual(await status(config), result);
  assert.deepEqual(calls, results.map(() => wire('routineStatus', target)));
});

test('routine status rejects invalid input, malformed bridge statuses and contradictory flags without retry', async (t) => {
  const base = statusModel('DEFAULT', 'unlocked');
  const malformed = [
    { ...base, id: '_other' },
    { ...base, revision: 'not-a-pin' },
    { ...base, cacheOnly: false },
    { ...base, persistedVerified: true },
    { ...base, repositoryStatus: 'UNRECOGNIZED' },
    { ...base, repositoryStatus: null },
    { ...base, repositoryStatus: 'LOCK_BY_USER' },
    { ...base, repositoryStatus: 'LOCK_BY_OTHER' },
    ...['NOT_UP_TO_DATE', 'DELETED', 'READ_ONLY', 'WARN', 'ERROR'].map((repositoryStatus) => ({ ...base, repositoryStatus })),
    { ...base, lock: { state: 'not-known', authoritative: false } },
    { ...base, lock: { state: 'unlocked', authoritative: true } },
    { ...base, editor: { open: false, dirty: true, uncertain: false } },
    { ...base, editor: { open: 'false', dirty: false, uncertain: false } },
  ];
  const { config, calls } = await bridge(t, ...malformed, null);
  for (const args of [{ ...target, item: '../Example' }, { ...target, source }]) {
    const invalid = await status(config, args);
    assert.deepEqual([invalid.ok, invalid.applied, invalid.stage], [false, false, 'validate']);
  }
  assert.equal((await status({ ...config, project: 'OTHER_PROJECT' })).stage, 'validate');
  assert.deepEqual(calls, []);
  for (const _ of [...malformed, null]) {
    const result = await status(config);
    assert.deepEqual([result.ok, result.applied, result.stage], [false, false, 'status']);
    assert.equal(typeof result.error, 'string');
    assert.deepEqual(Object.keys(result).sort(), ['applied', 'error', 'ok', 'stage']);
  }
  assert.deepEqual(calls, [...malformed, null].map(() => wire('routineStatus', target)));
});

test('routine status failure preserves only safe stage, error, reason and errorClass', async (t) => {
  const refused = { ok: false, applied: false, stage: 'status',
    error: 'active routine not found by exact ID', reason: 'routine-not-found' };
  const failed = { ok: false, applied: false, stage: 'status',
    error: 'Studio routine operation did not complete', errorClass: 'PersistenceException' };
  const { config, calls } = await bridge(t,
    { ...refused, source, path: '/example/routine.java' },
    { ...failed, path: '/example/routine.java' },
    { ...failed, stage: 'save', error: '/example/routine.java', errorClass: 'com.example.InternalException',
      reason: 'arbitrary-synthetic-secret' },
    { ...refused, stage: 'validate', error: 'invalid routine request JSON or size', reason: 'invalid-request' });
  assert.deepEqual(await status(config), refused);
  assert.deepEqual(await status(config), failed);
  assert.deepEqual(await status(config), { ok: false, applied: false, stage: 'status', error: 'Studio refused the routine operation' });
  assert.deepEqual(await status(config), { ...refused, stage: 'validate', error: 'Studio refused the routine operation',
    reason: 'invalid-request' });
  assert.deepEqual(calls, Array(4).fill(wire('routineStatus', target)));
});

test('old bridge reports routine status unavailable without falling back to read or write', async (t) => {
  const command = wire('routineStatus', target);
  const { config, calls } = await bridge(t, { ok: false, error: `unknown command: ${command.trimEnd()}` });
  assert.deepEqual(await status(config), { ok: false, applied: false, stage: 'status',
    error: 'installed Studio bridge does not support routine status' });
  assert.deepEqual(calls, [command]);
});

test('reads exact live routine and preserves multiline Unicode in a default no-write preview', async (t) => {
  const preview = { ...receipt, dryRun: true, applied: false, revision: before, proposedRevision: after, changed: true };
  const { config, calls } = await bridge(t, model(original, before), preview);
  assert.deepEqual(await read(config), model(original, before));
  assert.deepEqual(await write(config, { ...target, source }), preview);
  assert.deepEqual(calls, [
    wire('routineRead', target),
    wire('routineWrite', { ...target, source, dryRun: true, confirm: false }),
  ]);
});

test('confirmed save is verified by a second exact live lookup', async (t) => {
  const { config, calls } = await bridge(t, receipt, model(source, after));
  const result = await write(config);
  assert.equal(result.ok, true);
  assert.equal(result.applied, true);
  assert.equal(result.routineVerified, true);
  assert.deepEqual(calls, [wire('routineWrite', confirm), wire('routineRead', target)]);
});

test('confirmed no-op still rereads and verifies the unchanged revision', async (t) => {
  const { config, calls } = await bridge(t, { ...receipt, applied: false, revision: before }, model(source, before));
  assert.equal((await write(config)).routineVerified, true);
  assert.equal(calls.length, 2);
});

test('rejects invalid confirmation, pin, scope, source or unexpected fields before contacting Studio', async (t) => {
  const { config, calls } = await bridge(t);
  for (const args of [
    { ...confirm, confirm: false }, { ...confirm, confirm: 'true' }, { ...confirm, dryRun: null },
    { ...confirm, expectedRevision: undefined }, { ...confirm, expectedRevision: after.toUpperCase() },
    { ...confirm, project: 'WRONG PROJECT' }, { ...confirm, item: '../Example' }, { ...confirm, extra: true },
    { ...confirm, source: ' \t\n' }, { ...confirm, source: '\0' }, { ...confirm, source: '\uD800' },
  ]) {
    const result = await write(config, args);
    assert.deepEqual([result.ok, result.applied, result.step], [false, false, 'validate']);
  }
  assert.equal((await read({ ...config, project: 'ANOTHER_PROJECT' })).step, 'validate');
  assert.deepEqual(calls, []);
});

test('native dirty/stale refusal is not retried; unknown save outcomes remain unknown', async (t) => {
  const dirty = { ok: false, applied: false, error: 'routine editor has unsaved changes' };
  const stale = { ok: false, applied: false, error: 'routine revision changed; reread the source and preview again' };
  const { config, calls } = await bridge(t, dirty, stale, null);
  assert.equal((await write(config)).error, dirty.error);
  assert.equal((await write(config)).error, stale.error);
  const disconnected = await write(config);
  assert.deepEqual([disconnected.ok, disconnected.applied, disconnected.step], [false, 'unknown', 'write']);
  assert.equal(calls.length, 3);
});

test('rejects wrong-source readback and does not claim verification on wrong receipt identity', async (t) => {
  const wrongReadback = { ...model(original, after) };
  const wrongReceipt = { ...receipt, id: '_other' };
  const { config, calls } = await bridge(t, receipt, wrongReadback, wrongReceipt);
  const reread = await write(config);
  assert.deepEqual([reread.ok, reread.applied, reread.routineVerified, reread.step], [false, true, false, 'readback']);
  const untrusted = await write(config);
  assert.deepEqual([untrusted.ok, untrusted.applied, untrusted.step], [false, 'unknown', 'write']);
  assert.equal(calls.length, 3);
});

test('preserves actual readback refusal or transport failure without exposing bridge fields', async (t) => {
  const extra = { source, token: 'unexpected', irrelevant: true };
  const failure = { ok: false, stage: 'refresh', error: 'routine requires a fresh Studio repository reload',
    reason: 'cache-revision-unverified' };
  const { config } = await bridge(t, { ...receipt, ...extra }, { ...failure, ...extra }, receipt, null,
    { ...failure, ...extra },
    { ok: false, stage: 'read', error: 'arbitrary upstream message with secret', reason: 'arbitrary-secret', ...extra });
  const refused = await write(config);
  assert.deepEqual(refused, { ...receipt, ok: false, routineVerified: false, step: 'readback', stage: 'refresh',
    error: failure.error, reason: 'cache-revision-unverified' });
  const disconnected = await write(config);
  assert.deepEqual(disconnected, { ...receipt, ok: false, routineVerified: false, step: 'readback', stage: 'read',
    transport: true, error: 'Studio bridge did not return a routine-read response' });
  assert.deepEqual(await read(config), { ...failure, step: 'read' });
  const untrusted = await read(config);
  assert.deepEqual(untrusted, { ok: false, step: 'read', stage: 'read', error: 'Studio refused the routine operation' });
});

test('preserves safe save and secondary unlock stages with no extra reply fields', async (t) => {
  const err = { ok: false, stage: 'save', error: 'Studio could not save the routine', errorClass: 'PersistenceException',
    applied: 'unknown', lockRelease: 'unverified', lockReleaseError: { stage: 'unlock', errorClass: 'IllegalStateException' } };
  const { config, calls } = await bridge(t, {
    ...err, source, unexpected: true, lockReleaseError: { ...err.lockReleaseError, error: 'raw secret text' },
  });
  assert.deepEqual(await write(config), { ...err, dryRun: false, step: 'write' });
  assert.equal(calls.length, 1);
});

test('routine write refusals expose only approved reasons independently of lock release', async (t) => {
  const refusal = { ok: false, applied: false, stage: 'pre-save',
    error: 'routine changed before save', reason: 'staged-repository-revision-changed' };
  const lockReleaseError = { stage: 'refresh-before-unlock', errorClass: 'PersistenceException' };
  const lockFailure = { lockRelease: 'unverified', lockReleaseError };
  const { config, calls } = await bridge(t,
    { ...refusal, ...lockFailure, lockReleaseError: { ...lockReleaseError, reason: 'repository-identity-changed' } },
    { ...refusal, ...lockFailure, reason: 'unapproved-but-kebab-case' },
    { ...refusal, stage: 'preview', reason: 'cached-revision-changed' });
  assert.deepEqual(await write(config), { ...refusal, ...lockFailure, dryRun: false, step: 'write' });
  const { reason, ...withoutReason } = refusal;
  assert.deepEqual(await write(config), { ...withoutReason, ...lockFailure, dryRun: false, step: 'write' });
  assert.deepEqual(await write(config, { ...target, source }), {
    ...refusal, stage: 'preview', reason: 'cached-revision-changed', dryRun: true, step: 'write',
  });
  assert.deepEqual(calls, [
    wire('routineWrite', confirm), wire('routineWrite', confirm),
    wire('routineWrite', { ...target, source, dryRun: true, confirm: false }),
  ]);
});

test('routine write preserves refresh refusal and only approved secondary lock reasons', async (t) => {
  const refresh = { ok: false, applied: false, stage: 'refresh',
    error: 'routine requires a fresh Studio repository reload', reason: 'refresh-required' };
  const { reason, ...failed } = refresh;
  const lockError = { stage: 'lock-status', errorClass: 'IllegalStateException' };
  const lockFailure = { ...failed, stage: 'readback', error: 'Studio routine operation did not complete',
    reason: 'lock-release-unverified', lockRelease: 'unverified' };
  const { config, calls } = await bridge(t, refresh,
    { ...lockFailure, lockReleaseError: { ...lockError, reason: 'lock-still-held' } },
    { ...lockFailure, lockReleaseError: { ...lockError, reason: 'lock-release-unknown', user: 'someone' } },
    { ...failed, reason: 'lock-still-held' });
  const writeFailure = { dryRun: false, step: 'write' };
  assert.deepEqual(await write(config), { ...refresh, ...writeFailure });
  for (const reason of ['lock-still-held', 'lock-release-unknown']) {
    assert.deepEqual(await write(config), { ...lockFailure, ...writeFailure, lockReleaseError: { ...lockError, reason } });
  }
  assert.deepEqual(await write(config), { ...failed, ...writeFailure });
  assert.deepEqual(calls, Array(4).fill(wire('routineWrite', confirm)));
});

test('routine write preserves lock ownership refusal in both diagnostic fields', async (t) => {
  const refusal = { ok: false, applied: false, stage: 'pre-save',
    error: 'routine changed while acquiring the exclusive repository lock', reason: 'lock-ownership-unverified',
    lockRelease: 'unverified', lockReleaseError: {
      stage: 'lock-status', errorClass: 'IllegalStateException', reason: 'lock-ownership-unverified',
    } };
  const { config, calls } = await bridge(t, refusal);
  assert.deepEqual(await write(config), { ...refusal, dryRun: false, step: 'write' });
  assert.deepEqual(calls, [wire('routineWrite', confirm)]);
});

test('post-save lock release refusal exposes only approved details without retry', async (t) => {
  const lockError = { stage: 'lock-status', errorClass: 'IllegalStateException', reason: 'lock-release-unknown' };
  const refusal = { ok: false, applied: true, stage: 'readback', reason: 'lock-release-unverified',
    error: 'routine save returned but lock release could not be verified', lockRelease: 'unverified' };
  const allowed = ['location-mismatch', 'view-disagreement', 'status-unrecognized', 'stamp-unavailable',
    'stamp-conflict', 'state-conflict', 'provider-exception'];
  const cases = [
    ...allowed.map((detail) => [{ ...lockError, detail }, { ...lockError, detail }]),
    [{ ...lockError, detail: 'unapproved-but-kebab-case' }, lockError],
    [{ ...lockError, detail: 'location-mismatch\n' }, lockError],
    [{ ...lockError, detail: ['location-mismatch'] }, lockError],
    [lockError, lockError],
    [{ ...lockError, stage: 'unlock', detail: 'location-mismatch' }, { ...lockError, stage: 'unlock' }],
    [{ ...lockError, reason: 'lock-still-held', detail: 'location-mismatch' }, { ...lockError, reason: 'lock-still-held' }],
  ];
  const { config, calls } = await bridge(t, ...cases.map(([lockReleaseError]) => ({ ...refusal,
    lockReleaseError: { ...lockReleaseError, path: '/example/routine.java' } })));
  for (const [, lockReleaseError] of cases) {
    assert.deepEqual(await write(config), { ...refusal, lockReleaseError, dryRun: false, step: 'write' });
  }
  assert.deepEqual(calls, Array(cases.length).fill(wire('routineWrite', confirm)));
});

test('post-save readback preserves the exact refresh attachment detail without retry', async (t) => {
  const refusal = { ok: false, applied: 'unknown', stage: 'readback', reason: 'reloaded-attachment-unverified',
    error: 'routine requires a fresh Studio repository reload', lockRelease: 'unverified' };
  const lockError = { stage: 'refresh-after-unlock', errorClass: 'Refusal' };
  const detail = 'location-mismatch';
  const cases = [
    [{ ...lockError, detail }, { ...lockError, detail }],
    [{ ...lockError, detail: 'provider-exception' }, lockError],
    [{ ...lockError, detail, reason: 'lock-release-unknown' }, { ...lockError, reason: 'lock-release-unknown' }],
    [{ ...lockError, detail, reason: null }, lockError],
    [{ ...lockError, detail, stage: 'refresh-before-unlock' }, { ...lockError, stage: 'refresh-before-unlock' }],
    [{ ...lockError, detail, errorClass: 'IllegalStateException' }, { ...lockError, errorClass: 'IllegalStateException' }],
  ];
  const { config, calls } = await bridge(t, ...cases.map(([lockReleaseError]) => ({ ...refusal, lockReleaseError })));
  for (const [, lockReleaseError] of cases) {
    assert.deepEqual(await write(config), { ...refusal, lockReleaseError, dryRun: false, step: 'write' });
  }
  assert.deepEqual(calls, Array(cases.length).fill(wire('routineWrite', confirm)));
});

test('offline routine_write still refuses simulated running Studio before looking up files', {
  skip: process.platform !== 'darwin' && process.platform !== 'linux',
}, async (t) => {
  const folder = await fs.mkdtemp(path.join(os.tmpdir(), 'talend-routine-pgrep-'));
  const saved = process.env.PATH;
  t.after(async () => {
    process.env.PATH = saved;
    await fs.rm(folder, { recursive: true, force: true });
  });
  await fs.writeFile(path.join(folder, 'pgrep'), '#!/bin/sh\nexit 0\n', { mode: 0o700 });
  process.env.PATH = `${folder}${path.delimiter}${saved}`;
  assert.throws(() => toolMap.get('routine_write').handler({}, { item: '_missing', source }), /Talend Studio is running/);
});
