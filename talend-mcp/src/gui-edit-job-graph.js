import { createHash } from 'node:crypto';
import { guiRequest } from './gui.js';
import { parseGraph } from './items.js';

const name = { type: 'string', pattern: '^[A-Za-z][A-Za-z0-9_]{0,62}$' };
const id = { type: 'string', pattern: '^[A-Za-z0-9_-]{1,128}$' };
const hash = { type: 'string', pattern: '^[0-9a-f]{64}$' };
const cell = { type: 'integer', minimum: 0, maximum: 10000, description: 'Absolute cell; cell × grid must be at most 10000 pixels' };
const object = (properties, required = Object.keys(properties)) => ({
  type: 'object', additionalProperties: false, properties, required,
});
const op = (kind, properties) => object({ op: { const: kind }, ...properties });

export const editJobGraphSchema = object({
  project: { ...name, description: 'Exact technical name of the current Studio project' },
  item: { ...id, description: 'Exact repository item ID from gui_job_graph, not a label' },
  expectedRevision: { ...hash, description: 'Required for apply; use the revision from dry run or gui_job_graph' },
  grid: { type: 'integer', minimum: 1, maximum: 400, default: 10, description: 'Pixel spacing for absolute grid cells' },
  ops: {
    type: 'array', minItems: 1, maxItems: 64,
    description: 'A batch uses original node IDs and original FLOW endpoints/label, even when it also renames them.',
    items: { oneOf: [
      op('renameNode', { node: id, name }),
      op('setNodeLabel', { node: id, label: { type: 'string', maxLength: 128 } }),
      op('moveNode', { node: id, column: cell, row: cell }),
      op('renameFlow', { from: id, to: id, label: id, name }),
    ] },
  },
  dryRun: { type: 'boolean', default: true },
  confirm: { type: 'boolean', default: false },
}, ['project', 'item', 'ops']);

const matches = (value, { pattern }) => typeof value === 'string' && new RegExp(pattern).test(value);

function verifyEdits(graph, { ops, grid }) {
  const renamed = new Map(ops.filter(({ op }) => op === 'renameNode').map(({ node, name }) => [node, name]));
  const after = (id) => renamed.get(id) ?? id;
  for (const edit of ops) {
    if (edit.op === 'renameFlow') {
      const found = graph.connections.filter((edge) => edge.connector === 'FLOW' && edge.from === after(edit.from)
        && edge.to === after(edit.to) && edge.label === edit.name && edge.parameters.UNIQUE_NAME === edit.name);
      if (found.length !== 1) throw new Error(`FLOW rename did not persist: ${edit.label}`);
      continue;
    }
    const nodes = graph.nodes.filter((node) => node.id === after(edit.node));
    if (nodes.length !== 1) throw new Error(`node identity differs on readback: ${edit.node}`);
    const [node] = nodes;
    if (edit.op === 'renameNode' && edit.name !== edit.node
      && (graph.nodes.some(({ id }) => id === edit.node)
        || graph.connections.some((edge) => edge.from === edit.node || edge.to === edit.node))) {
      throw new Error(`old node identity remains in the graph: ${edit.node}`);
    }
    if (edit.op === 'setNodeLabel' && node.label !== edit.label) {
      throw new Error(`visible label differs on readback: ${edit.node}`);
    }
    if (edit.op === 'moveNode' && (node.posX !== edit.column * grid || node.posY !== edit.row * grid)) {
      throw new Error(`grid position differs on readback: ${edit.node}`);
    }
  }
}

export async function editJobGraph(config, args) {
  const dryRun = args?.dryRun !== false;
  const refuse = (error) => ({ ok: false, dryRun, applied: false, step: 'validate', error });
  if (!args || !matches(args.project, name) || !matches(args.item, id)
    || !Array.isArray(args.ops) || args.ops.length < 1 || args.ops.length > 64) {
    return refuse('expected a safe project, exact item ID and 1–64 operations');
  }
  if (config.project && config.project !== args.project) return refuse('project differs from the configured MCP project');
  if (Object.keys(args).some((key) => !Object.hasOwn(editJobGraphSchema.properties, key))) {
    return refuse('unknown graph-edit field');
  }
  for (const key of ['dryRun', 'confirm']) {
    if (Object.hasOwn(args, key) && typeof args[key] !== 'boolean') return refuse(`${key} must be a boolean`);
  }
  if (!dryRun && args.confirm !== true) return refuse('write refused: pass dryRun=false and confirm=true explicitly');
  if ((!dryRun || Object.hasOwn(args, 'expectedRevision')) && !matches(args.expectedRevision, hash)) {
    return refuse('expectedRevision must be a 64-character lowercase hex revision (required for apply)');
  }
  const grid = Object.hasOwn(args, 'grid') ? args.grid : 10;
  if (!Number.isInteger(grid) || grid < 1 || grid > 400) return refuse('grid must be an integer in [1, 400]');
  const maxCell = Math.floor(cell.maximum / grid);
  if (args.ops.some((edit) => edit?.op === 'moveNode'
    && [edit.column, edit.row].some((value) => !Number.isInteger(value) || value < 0 || value > maxCell))) {
    return refuse(`moveNode column and row must be integers in [0, ${maxCell}] at grid ${grid} (10000 pixels maximum)`);
  }
  const spec = { ...args, dryRun, confirm: args.confirm === true, grid };
  const payload = JSON.stringify(spec);
  if (payload.length > 32_000) return refuse('edit-job request is too large');
  let edited;
  try {
    edited = await guiRequest(config, `editJobGraph ${payload}`, 120_000);
  } catch (error) {
    return { ok: false, dryRun, applied: dryRun ? false : 'unknown', step: 'edit', transport: true, error: error.message };
  }
  if (edited?.ok !== true) {
    return { ...edited, ok: false, dryRun,
      applied: dryRun || edited?.applied === false ? false : edited?.applied === true ? true : 'unknown',
      step: 'edit', error: edited?.error ?? 'invalid edit response' };
  }
  if (dryRun) {
    if (edited.dryRun !== true || edited.applied !== false || !matches(edited.revision, hash)) {
      return { ok: false, dryRun, applied: 'unknown', step: 'edit', error: 'invalid dry-run acknowledgement' };
    }
    return edited;
  }
  const partial = { ...edited, graphVerified: false };
  try {
    if (edited.dryRun !== false || typeof edited.applied !== 'boolean' || edited.id !== spec.item
      || edited.previousRevision !== spec.expectedRevision || !matches(edited.revision, hash)) {
      throw new Error('bridge did not return the expected edit receipt');
    }
    const live = await guiRequest(config, `dump ${spec.item}`, 120_000);
    if (live?.ok !== true || live.id !== spec.item || live.version !== edited.version || live.type !== edited.type
      || live.revision !== edited.revision || typeof live.xml !== 'string'
      || createHash('sha256').update(live.xml, 'utf8').digest('hex') !== edited.revision) {
      throw new Error('edited Job identity or revision could not be verified');
    }
    verifyEdits(parseGraph(live.xml), spec);
    return { ...edited, graphVerified: true, graphVerificationSource: 'liveStudioModel' };
  } catch (error) {
    return { ...partial, ok: false, applied: edited.applied ?? 'unknown', step: 'readback', error: error.message };
  }
}
