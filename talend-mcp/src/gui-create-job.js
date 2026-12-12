import { createHash } from 'node:crypto';
import { isDeepStrictEqual } from 'node:util';
import { guiRequest } from './gui.js';
import { parseGraph } from './items.js';
import { scan } from './xml.js';

const name = { type: 'string', pattern: '^[A-Za-z][A-Za-z0-9_]{0,62}$' };
const coord = { type: 'integer', minimum: 0, maximum: 10000 };
const object = (properties, required = Object.keys(properties)) => ({
  type: 'object', additionalProperties: false, properties, required,
});
const sparkParameters = {
  DISTRIBUTION: 'SPARK', SPARK_MODE: 'SPARK_LOCAL', SPARK_VERSION: 'SPARK_3_5_x',
  SUPPORTED_SPARK_VERSION: 'SPARK_3_5_x', USE_DATASET_API: 'true',
};

export const createJobSchema = object({
  project: { ...name, description: 'Exact technical name of the current Studio project' },
  label: name,
  kind: { enum: ['standard', 'sparkBatch'] },
  nodes: {
    type: 'array', minItems: 2, maxItems: 3,
    items: object({
      id: name, component: { enum: ['tFixedFlowInput', 'tSqlRow', 'tLogRow'] }, x: coord, y: coord,
      schema: {
        type: 'array', minItems: 1, maxItems: 16,
        items: object({
          name, type: { enum: ['id_String', 'id_Integer', 'id_Long', 'id_Boolean'] },
          nullable: { type: 'boolean', default: true },
        }, ['name', 'type']),
      },
      parameters: {
        description: 'Use only NB_ROWS and VALUES for tFixedFlowInput, SQL_QUERY for tSqlRow, or PRINT_HEADER for tLogRow.',
        oneOf: [
          object({
            NB_ROWS: { type: 'integer', minimum: 1, maximum: 1000 },
            VALUES: { type: 'array', minItems: 1, maxItems: 16,
              items: { type: ['string', 'integer', 'boolean'], maxLength: 256 },
              description: 'Literal constants in schema order, not Java expressions' },
          }),
          object({ SQL_QUERY: { type: 'string', maxLength: 1500,
            description: 'Unquoted SELECT column[, column...] FROM incomingFlow, or SELECT * FROM incomingFlow; no SQL expressions' } }),
          object({ PRINT_HEADER: { type: 'boolean' } }),
        ],
      },
    }),
  },
  links: {
    type: 'array', minItems: 1, maxItems: 2,
    items: object({ from: name, to: name, label: name, connector: { const: 'FLOW' } }),
  },
  dryRun: { type: 'boolean', default: true },
  confirm: { type: 'boolean', default: false },
}, ['project', 'label', 'kind', 'nodes', 'links']);

const itemRef = /^[A-Za-z0-9_.-]+$/;
const types = { standard: 'ProcessItemImpl', sparkBatch: 'MapReduceProcessItemImpl' };
const at = (step, error, fields = {}) => ({ ok: false, step, error, ...fields });
const matches = (value, { pattern }) => typeof value === 'string' && new RegExp(pattern).test(value);

function validGraph({ kind, nodes, links }) {
  const expected = kind === 'sparkBatch' ? ['tFixedFlowInput', 'tSqlRow', 'tLogRow'] : ['tFixedFlowInput', 'tLogRow'];
  return Array.isArray(nodes) && nodes.length === expected.length
    && nodes.every((node, i) => node?.component === expected[i] && Array.isArray(node.schema)
      && node.schema.length >= 1 && node.schema.length <= 16
      && (i !== 0 || (Array.isArray(node.parameters?.VALUES) && node.parameters.VALUES.length === node.schema.length)))
    && Array.isArray(links) && links.length === expected.length - 1;
}

function verifyDesign(spec, { xml, revision, type }) {
  if (typeof xml !== 'string' || createHash('sha256').update(xml, 'utf8').digest('hex') !== revision) {
    throw new Error('readback XML has no matching revision');
  }
  const graph = parseGraph(xml);
  const tags = scan(xml);
  const root = tags.find((tag) => !tag.close && tag.name.endsWith(':ProcessType'));
  const spark = spec.kind === 'sparkBatch';
  if (!root || type !== types[spec.kind]
    || (spark ? root.attrs.framework !== 'Spark' || root.attrs.jobType !== 'Big_Data_Batch'
      : root.attrs.framework || (root.attrs.jobType && root.attrs.jobType !== 'Standard'))) {
    throw new Error('wrong Job design type or framework on readback');
  }
  if (spark) {
    const processParams = new Map(tags.slice(0, tags.findIndex((tag) => tag.name === 'node'))
      .filter((tag) => !tag.close && tag.name === 'elementParameter')
      .map((tag) => [tag.attrs.name, tag.attrs.value]));
    if (Object.entries(sparkParameters).some(([key, value]) => processParams.get(key) !== value)) {
      throw new Error('Spark local Dataset settings differ on readback');
    }
  }
  if (graph.nodes.length !== spec.nodes.length || graph.connections.length !== spec.links.length) {
    throw new Error('graph size differs on readback');
  }
  for (const expected of spec.nodes) {
    const [node] = graph.nodes.filter((candidate) => candidate.id === expected.id);
    if (!node || node.component !== expected.component || node.posX !== expected.x || node.posY !== expected.y) {
      throw new Error(`node type or position differs on readback: ${expected.id}`);
    }
    const flow = node.metadata.filter((table) => table.connector === 'FLOW');
    const cols = flow[0]?.columns.map(({ name, type, nullable }) => ({ name, type, nullable }));
    if (flow.length !== 1 || flow[0].name !== expected.id || !isDeepStrictEqual(cols,
      expected.schema.map(({ name, type, nullable = true }) => ({ name, type, nullable })))) {
      throw new Error(`FLOW schema differs on readback: ${expected.id}`);
    }
    const params = expected.parameters;
    let verified;
    if (expected.component === 'tFixedFlowInput') {
      const expectedValues = expected.schema.flatMap(({ name, type }, index) => {
        const value = params.VALUES[index];
        return [
          { ref: 'SCHEMA_COLUMN', value: name },
          { ref: 'VALUE', value: type === 'id_Long' ? `${value}L` : JSON.stringify(value) },
        ];
      });
      verified = node.parameters.NB_ROWS === String(params.NB_ROWS)
        && node.parameters.USE_SINGLEMODE === 'true'
        && ['USE_INTABLE', 'USE_INLINECONTENT', 'USE_CONTEXT'].every((key) => node.parameters[key] !== 'true')
        && isDeepStrictEqual(node.tableRefs.filter(({ ref }) => ref === 'SCHEMA_COLUMN' || ref === 'VALUE'), expectedValues);
    } else if (expected.component === 'tSqlRow') {
      verified = node.parameters.SQL_QUERY === JSON.stringify(params.SQL_QUERY)
        && node.parameters.SQL_CONTEXT === 'SparkSession';
    } else {
      verified = node.parameters.PRINT_HEADER === String(params.PRINT_HEADER);
    }
    if (!verified) throw new Error(`component parameters differ on readback: ${expected.id}`);
  }
  for (const { from, to, label, connector } of spec.links) {
    if (!graph.connections.some((edge) => edge.from === from && edge.to === to
      && edge.label === label && edge.connector === connector && edge.metaname === from
      && (edge.parameters.UNIQUE_NAME === undefined || edge.parameters.UNIQUE_NAME === label))) {
      throw new Error(`FLOW link differs on readback: ${label}`);
    }
  }
}

export async function createJob(config, args, build) {
  const dryRun = args?.dryRun !== false;
  const blocked = { dryRun, applied: false };
  if (!args || !matches(args.project, name) || !matches(args.label, name)
    || typeof args.kind !== 'string' || !Object.hasOwn(types, args.kind)) {
    return at('validate', 'expected a safe project, label and standard or sparkBatch kind', blocked);
  }
  if (config.project && config.project !== args.project) {
    return at('validate', 'project differs from the configured MCP project', blocked);
  }
  for (const key of ['dryRun', 'confirm']) {
    if (Object.hasOwn(args, key) && typeof args[key] !== 'boolean') {
      return at('validate', `${key} must be a boolean`, blocked);
    }
  }
  if (!dryRun && args.confirm !== true) {
    return at('validate', 'write refused: pass dryRun=false and confirm=true explicitly', blocked);
  }
  if (Object.keys(args).some((key) => !Object.hasOwn(createJobSchema.properties, key))) {
    return at('validate', 'unknown create-job field', blocked);
  }
  if (!validGraph(args)) {
    return at('validate', 'expected the ordered graph, 1–16 columns per schema and one source literal per column', blocked);
  }
  const spec = { ...args, dryRun, confirm: args.confirm === true };
  const payload = JSON.stringify(spec);
  if (payload.length > 32_000) return at('validate', 'create-job request is too large', blocked);
  let created;
  try {
    created = await guiRequest(config, `createJobGraph ${payload}`, 120_000);
  } catch (error) {
    return at('create', error.message, { dryRun, applied: dryRun ? false : 'unknown', transport: true });
  }
  if (created?.ok !== true) {
    const applied = dryRun ? false : created?.applied === false ? false : created?.applied === true ? true : 'unknown';
    return at(dryRun ? 'validate' : 'create', created?.error ?? 'invalid create response',
      { dryRun, applied, newItem: created?.newItem });
  }
  if (dryRun) {
    if (created.dryRun !== true || created.applied !== false) {
      return at('validate', 'bridge did not acknowledge a read-only dry run', { dryRun, applied: 'unknown' });
    }
    return { ok: true, dryRun, applied: false, plan: { ...args, dryRun, confirm: false } };
  }
  const newItem = created.newItem;
  const partial = { dryRun, applied: created.applied === true ? true : 'unknown', graphVerified: false, newItem };
  if (created.applied !== true || created.dryRun !== false || typeof newItem?.id !== 'string'
    || !itemRef.test(newItem.id) || newItem.project !== spec.project || newItem.label !== spec.label
    || newItem.version !== '0.1' || newItem.type !== types[spec.kind]) {
    return at('readback', 'bridge did not return the expected created Job identity', partial);
  }
  let live;
  try {
    live = await guiRequest(config, `dump ${newItem.id}`, 120_000);
    if (!live?.ok) throw new Error(live?.error ?? 'dump failed');
    if (live.id !== newItem.id || live.label !== newItem.label || live.version !== newItem.version) {
      throw new Error('readback identity differs from the created Job');
    }
    verifyDesign(spec, live);
  } catch (error) {
    return at('readback', error.message, partial);
  }
  const verified = { ...partial, graphVerified: true, graphVerificationSource: 'liveStudioModel', revision: live.revision };
  let built;
  try {
    built = await build(config, { item: newItem.id, project: newItem.project, source: 'saved', expectedRevision: live.revision });
  } catch (error) {
    return at('build', error.message, { ...verified, transport: true });
  }
  if (built?.ok !== true || built.compiled !== true || built.packaged !== true || built.mavenExit !== 0) {
    return at('build', built?.error ?? built?.reason ?? 'Job build failed', { ...verified, build: built });
  }
  return { ok: true, ...verified, build: built };
}
