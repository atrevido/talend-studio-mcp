import { guiRequest } from './gui.js';

const project = { type: 'string', pattern: '^[A-Za-z][A-Za-z0-9_]{0,62}$' };
const item = { type: 'string', pattern: '^[A-Za-z0-9_-]{1,128}$', description: 'Exact routine repository ID from gui_items, not a label' };
const hash = { type: 'string', pattern: '^[0-9a-f]{64}$' };
const object = (properties, required) => ({ type: 'object', additionalProperties: false, properties, required });
const SOURCE_LIMIT = 512_000;

export const routineReadSchema = object({ project, item }, ['project', 'item']);
export const routineWriteSchema = object({
  project, item,
  source: { type: 'string', minLength: 1, maxLength: SOURCE_LIMIT, description: 'Complete replacement Java source (UTF-8)' },
  expectedRevision: { ...hash, description: 'Required to save; pass the current revision from read or preview, not proposedRevision' },
  dryRun: { type: 'boolean', default: true },
  confirm: { type: 'boolean', default: false },
}, ['project', 'item', 'source']);

const matches = (value, { pattern }) => typeof value === 'string' && new RegExp(pattern).test(value);

function validate(config, args, schema) {
  if (!args || !matches(args.project, project) || !matches(args.item, item)) {
    return 'expected the current project technical name and exact routine repository ID';
  }
  if (config.project && config.project !== args.project) return 'project differs from the configured MCP project';
  if (Object.keys(args).some((key) => !Object.hasOwn(schema.properties, key))) return 'unknown routine request field';
}

function matchesTarget(reply, target) {
  return reply?.project === target.project && reply.id === target.item && typeof reply.label === 'string'
    && typeof reply.version === 'string' && matches(reply.revision, hash);
}

function identity({ project, id, label, version, revision }) { return { project, id, label, version, revision }; }

const STAGES = new Set(['validate', 'read', 'preview', 'pre-save', 'save', 'refresh', 'readback']);
const LOCK_STAGES = new Set(['lock-status', 'unlock', 'refresh-before-unlock', 'refresh-after-unlock', 'prepare-unlock']);
const REPOSITORY_STATUSES = new Set([
  'NEW', 'LOCK_BY_USER', 'LOCK_BY_OTHER', 'DEFAULT', 'NOT_UP_TO_DATE', 'DELETED', 'READ_ONLY', 'EDITABLE', 'WARN', 'ERROR',
]);
const UNLOCKED_STATUSES = new Set(['DEFAULT', 'NEW', 'EDITABLE']);
const LOCK_STATES = new Set(['unlocked', 'held-by-current-user', 'held-by-other', 'unknown']);
const SAFE_REASONS = new Set([
  'cache-revision-unverified',
  'cached-attachment-unverified',
  'cached-lookup-failed',
  'cached-revision-changed',
  'editor-dirty',
  'editor-identity-unverified',
  'editor-open',
  'invalid-request',
  'lock-acquire-failed',
  'lock-ownership-unverified',
  'lock-refused',
  'lock-release-unverified',
  'lock-unavailable',
  'persisted-readback-failed',
  'persisted-readback-mismatch',
  'persisted-revision-changed',
  'pre-save-check-failed',
  'project-mismatch',
  'project-not-java',
  'refresh-required',
  'reload-failed',
  'reload-not-independent',
  'reloaded-attachment-unverified',
  'repository-identity-changed',
  'repository-lookup-failed',
  'repository-revision-changed',
  'revision-mismatch',
  'routine-data-missing',
  'routine-kind-unsupported',
  'routine-not-found',
  'routine-owner-mismatch',
  'save-failed',
  'stage-check-failed',
  'staged-attachment-unverified',
  'staged-repository-revision-changed',
  'staged-revision-changed',
  'workspace-resource-out-of-sync',
]);
const SAFE_LOCK_REASONS = new Set(['lock-ownership-unverified', 'lock-release-unknown', 'lock-still-held']);
const SAFE_LOCK_DETAILS = new Set([
  'location-mismatch', 'view-disagreement', 'status-unrecognized', 'stamp-unavailable',
  'stamp-conflict', 'state-conflict', 'provider-exception',
]);
const SAFE_ERRORS = new Set([
  'routine editor has unsaved changes',
  'routine editor is open; close it first',
  'cannot verify the Talend Java editor identity; close it first',
  'routine revision changed; reread the source and preview again',
  'routine changed while acquiring the exclusive repository lock',
  'routine changed before save',
  'routine requires a fresh Studio repository reload',
  'routine repository resource changed outside Studio; refresh it first',
  'requested project is not current in Studio',
  'current Studio project is not Java',
  'active routine not found by exact ID',
  'routine identity changed',
  'target is not an existing custom Java routine',
  'routine does not belong to the current project',
  'routine source or repository identity is missing',
  'routine is not available for an exclusive repository lock',
  'cannot acquire a fresh routine repository lock',
  'could not acquire the routine repository lock',
  'routine save returned but lock release could not be verified',
  'routine readback differs after repository save',
  'Studio could not save the routine',
  'Studio could not verify the saved routine',
  'Studio routine operation did not complete',
]);
const CLASS_NAME = /^(?:Refusal|(?:[A-Za-z_$][A-Za-z0-9_$]{0,100})?(?:Exception|Error))$/;
const safeError = (error, unsupported = 'installed Studio bridge does not support live routines') => SAFE_ERRORS.has(error) ? error
  : typeof error === 'string' && error.startsWith('unknown command:') ? unsupported
  : 'Studio refused the routine operation';
const reasonDetails = ({ reason } = {}, allowed = SAFE_REASONS) => allowed.has(reason) ? { reason } : {};
const errorClassDetails = ({ errorClass } = {}) => typeof errorClass === 'string' && CLASS_NAME.test(errorClass)
  ? { errorClass } : {};

function failureDetails(response, stage) {
  return {
    stage: STAGES.has(response?.stage) ? response.stage : stage,
    error: safeError(response?.error),
    ...errorClassDetails(response ?? {}),
    ...(response?.ok === false ? reasonDetails(response) : {}),
  };
}

function lockDetails({ lockRelease, lockReleaseError } = {}) {
  const { stage, errorClass, reason, detail } = lockReleaseError ?? {};
  const allowedDetail = (stage === 'lock-status' && reason === 'lock-release-unknown' && SAFE_LOCK_DETAILS.has(detail))
    || (stage === 'refresh-after-unlock' && errorClass === 'Refusal' && reason === undefined && detail === 'location-mismatch');
  return {
    ...(['verified', 'unverified'].includes(lockRelease) ? { lockRelease } : {}),
    ...(LOCK_STAGES.has(stage) && typeof errorClass === 'string' && CLASS_NAME.test(errorClass)
      ? { lockReleaseError: { stage, errorClass, ...reasonDetails(lockReleaseError, SAFE_LOCK_REASONS),
        ...(allowedDetail ? { detail } : {}) } }
      : {}),
  };
}

export async function readRoutine(config, args) {
  const invalid = validate(config, args, routineReadSchema);
  if (invalid) return { ok: false, step: 'validate', error: invalid };
  let live;
  try {
    live = await guiRequest(config, `routineRead ${JSON.stringify(args)}`);
  } catch {
    return { ok: false, step: 'read', stage: 'read', transport: true, error: 'Studio bridge did not return a routine-read response' };
  }
  if (live?.ok === true && matchesTarget(live, args) && typeof live.source === 'string') {
    return { ok: true, ...identity(live), source: live.source };
  }
  return { ok: false, step: 'read', ...(live?.ok === false ? failureDetails(live, 'read')
    : { stage: 'read', error: 'invalid routine-read response' }) };
}

export async function statusRoutine(config, args) {
  const failed = (error, stage = 'status') => ({ ok: false, applied: false, stage, error });
  const invalid = validate(config, args, routineReadSchema);
  if (invalid) return failed(invalid, 'validate');
  const { project, item } = args;
  let reply;
  try {
    reply = await guiRequest(config, `routineStatus ${JSON.stringify({ project, item })}`);
  } catch {
    return failed('Studio bridge did not return a routine-status response');
  }
  if (reply?.ok === false) {
    const error = safeError(reply.error, 'installed Studio bridge does not support routine status');
    return { ...failed(error, reply.stage === 'validate' ? 'validate' : 'status'),
      ...reasonDetails(reply), ...errorClassDetails(reply) };
  }
  const { repositoryStatus, lock, editor } = reply ?? {};
  if (reply?.ok !== true || !matchesTarget(reply, args) || reply.cacheOnly !== true || reply.persistedVerified !== false
    || (repositoryStatus !== null && !REPOSITORY_STATUSES.has(repositoryStatus))
    || !LOCK_STATES.has(lock?.state) || lock.authoritative !== false
    || (repositoryStatus === null && lock.state !== 'unknown')
    || (lock.state === 'unlocked' && !UNLOCKED_STATUSES.has(repositoryStatus))
    || ['open', 'dirty', 'uncertain'].some((key) => typeof editor?.[key] !== 'boolean')
    || (editor.dirty && !editor.open && !editor.uncertain)) {
    return failed('invalid routine-status response');
  }
  return { ok: true, ...identity(reply), cacheOnly: true, persistedVerified: false, repositoryStatus,
    lock: { state: lock.state, authoritative: false },
    editor: { open: editor.open, dirty: editor.dirty, uncertain: editor.uncertain } };
}

export async function writeRoutine(config, args) {
  const dryRun = args?.dryRun !== false;
  const reject = (error) => ({ ok: false, dryRun, applied: false, step: 'validate', error });
  const invalid = validate(config, args, routineWriteSchema);
  if (invalid) return reject(invalid);
  const { project, item, source, expectedRevision } = args;
  if (typeof source !== 'string' || source.length > SOURCE_LIMIT || !source.trim()
    || source.includes('\0') || !source.isWellFormed()) return reject('expected nonblank valid Java source text within the size limit');
  for (const key of ['dryRun', 'confirm']) {
    if (Object.hasOwn(args, key) && typeof args[key] !== 'boolean') return reject(`${key} must be a boolean`);
  }
  if (!dryRun && args.confirm !== true) return reject('write refused: pass dryRun=false and confirm=true explicitly');
  if ((!dryRun || Object.hasOwn(args, 'expectedRevision')) && !matches(expectedRevision, hash)) {
    return reject('expectedRevision must be a 64-character lowercase hex revision (required to save)');
  }
  const target = { project, item };
  let reply;
  try {
    reply = await guiRequest(config, `routineWrite ${JSON.stringify({ ...target, source, dryRun,
      confirm: args.confirm === true, expectedRevision })}`, 120_000);
  } catch {
    return { ok: false, dryRun, applied: dryRun ? false : 'unknown', step: 'write', transport: true,
      error: 'Studio bridge did not return a routine-write response; read the current routine before retrying' };
  }
  if (reply?.ok !== true) {
    const applied = typeof reply?.applied === 'boolean' ? reply.applied : dryRun ? false : 'unknown';
    return { ok: false, dryRun, applied, step: 'write', ...failureDetails(reply, dryRun ? 'preview' : 'save'),
      ...lockDetails(reply ?? {}) };
  }
  if (matchesTarget(reply, target) && reply.dryRun === dryRun && typeof reply.applied === 'boolean') {
    if (dryRun && !reply.applied && typeof reply.changed === 'boolean' && matches(reply.proposedRevision, hash)
      && reply.changed === (reply.revision !== reply.proposedRevision)
      && (expectedRevision === undefined || reply.revision === expectedRevision)) {
      return { ok: true, ...identity(reply), dryRun: true, applied: false, previousRevision: reply.revision,
        proposedRevision: reply.proposedRevision, changed: reply.changed };
    }
    if (!dryRun && reply.previousRevision === expectedRevision && reply.applied === (reply.revision !== expectedRevision)) {
      const saved = { ...identity(reply), dryRun: false, applied: reply.applied, previousRevision: expectedRevision,
        ...lockDetails(reply) };
      const live = await readRoutine(config, target);
      if (!live.ok) return { ...saved, ok: false, routineVerified: false, step: 'readback', stage: live.stage ?? live.step,
        error: live.error, ...(live.transport ? { transport: true } : {}), ...errorClassDetails(live), ...reasonDetails(live) };
      if (live.revision === reply.revision && live.version === reply.version && live.label === reply.label
        && live.source === source) return { ...saved, ok: true, routineVerified: true };
      return { ...saved, ok: false, routineVerified: false, step: 'readback', stage: 'readback',
        error: 'routine identity, revision or source did not match on live readback' };
    }
  }
  return { ok: false, dryRun, applied: 'unknown', step: 'write', error: 'invalid routine-write receipt' };
}
