import { createHash } from 'node:crypto';
import { isDeepStrictEqual } from 'node:util';
import { createJobSchema } from './gui-create-job.js';
import { guiRequest } from './gui.js';
import { parseGraph } from './items.js';
import { scan } from './xml.js';

const name = { type: 'string', pattern: '^[A-Za-z][A-Za-z0-9_]{0,62}$' };
const id = { type: 'string', pattern: '^[A-Za-z0-9_-]{1,128}$' };
const hash = { type: 'string', pattern: '^[0-9a-f]{64}$' };
const version = { type: 'string', pattern: '^[0-9]+\\.[0-9]+$' };
const backupId = { pattern: '^graph-backup-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$' };
const cell = { type: 'integer', minimum: 0, maximum: 10000, description: 'Absolute cell; cell × grid must be at most 10000 pixels' };
const object = (properties, required = Object.keys(properties)) => ({
  type: 'object', additionalProperties: false, properties, required,
});
const op = (kind, properties) => object({ op: { const: kind }, ...properties });
const legacyOps = [
  op('renameNode', { node: id, name }),
  op('setNodeLabel', { node: id, label: { type: 'string', maxLength: 128 } }),
  op('moveNode', { node: id, column: cell, row: cell }),
  op('renameFlow', { from: id, to: id, label: id, name }),
];
const { component, schema, parameters } = createJobSchema.properties.nodes.items.properties;
const structuralOps = {
  addNode: op('addNode', { node: name, component, column: cell, row: cell, parameters }),
  setSchema: op('setSchema', { node: name, schema }),
  connect: op('connect', { from: id, to: id, label: name, connector: { const: 'FLOW' } }),
};
const codeUpdate = object({ node: id, code: { type: 'string', minLength: 1 } });
const sparkBatchOps = {
  insertSparkJava: op('insertSparkJava', { from: id, to: id, label: id, newFlow: name, column: cell, row: cell }),
  replaceSparkJoblet: op('replaceSparkJoblet', { node: id }),
  normalizeSparkJavaFlags: op('normalizeSparkJavaFlags', { node: id }),
  setSparkJavaCode: op('setSparkJavaCode', {
    expectedVersion: version,
    updates: { type: 'array', minItems: 1, maxItems: 64, items: codeUpdate },
  }),
};
const batch = (items) => ({ type: 'array', minItems: 1, maxItems: 64, items: { oneOf: items } });
const sparkJobletType = 'SparkJobletProcessItemImpl';
const sparkBatchType = 'MapReduceProcessItemImpl';
const sparkJavaFlags = ['START', 'SUBTREE_START', 'END_OF_FLOW'];
const sparkCodeWireLimit = 131_072;

export const editJobGraphSchema = object({
  project: { ...name, description: 'Exact technical name of the current Studio project' },
  item: { ...id, description: 'Exact repository item ID from gui_job_graph, not a label' },
  expectedRevision: { ...hash, description: 'Required for apply; use the revision from dry run or gui_job_graph' },
  grid: { type: 'integer', minimum: 1, maximum: 400, default: 10, description: 'Pixel spacing for absolute grid cells' },
  ops: {
    description: 'Keep legacy edits, Spark Joblet structural operations, and Spark Batch tJava operations in separate requests. Spark Joblet operations may be in any order; each added node needs exactly one setSchema. Spark Batch tJava requests must contain exactly one operation.',
    oneOf: [batch(legacyOps), batch(Object.values(structuralOps)), { ...batch(Object.values(sparkBatchOps)), maxItems: 1 }],
  },
  dryRun: { type: 'boolean', default: true },
  confirm: { type: 'boolean', default: false },
}, ['project', 'item', 'ops']);

const matches = (value, { pattern }) => typeof value === 'string' && new RegExp(pattern).exec(value)?.[0] === value;
const inRange = (value, min, max) => Number.isInteger(value) && value >= min && value <= max;
const validFields = (value, shape) => value && typeof value === 'object' && !Array.isArray(value)
  && shape.required.every((key) => Object.hasOwn(value, key))
  && Object.keys(value).every((key) => Object.hasOwn(shape.properties, key));
const literalType = {
  id_String: (value) => typeof value === 'string' && !/[^\x20-\x7e]/.test(value) && value.length <= 256,
  id_Integer: (value) => inRange(value, -2147483648, 2147483647),
  id_Long: Number.isSafeInteger,
  id_Boolean: (value) => typeof value === 'boolean',
};
const projection = /^SELECT +(?:\*|[A-Za-z][A-Za-z0-9_]*(?: *, *[A-Za-z][A-Za-z0-9_]*)*) +FROM +[A-Za-z][A-Za-z0-9_]*$/i;
const xmlText = (text) => typeof text === 'string' && !/[\u0000-\u0008\u000b\u000c\u000e-\u001f\ud800-\udfff\ufffe\uffff]/u.test(text);

function validParameters({ component, parameters: params }, columns) {
  const shape = parameters.oneOf.find(({ required }) => Object.hasOwn(params ?? {}, required[0]));
  if (!shape || !validFields(params, shape)) return false;
  switch (component) {
    case 'tFixedFlowInput':
      return inRange(params.NB_ROWS, 1, 1000) && Array.isArray(params.VALUES)
        && params.VALUES.length === columns.length
        && columns.every(({ type }, i) => literalType[type](params.VALUES[i]));
    case 'tSqlRow':
      return typeof params.SQL_QUERY === 'string' && params.SQL_QUERY.length <= 1500
        && projection.exec(params.SQL_QUERY)?.[0] === params.SQL_QUERY;
    case 'tLogRow':
      return typeof params.PRINT_HEADER === 'boolean';
    default:
      return false;
  }
}

function validateStructure(ops, maxCell, grid) {
  const added = new Map();
  const schemas = new Map();
  const names = new Set();
  const reserve = (name) => {
    const folded = name.toLowerCase();
    if (names.has(folded)) throw new Error(`duplicate structural name: ${name}`);
    names.add(folded);
  };
  for (const edit of ops) {
    const shape = typeof edit?.op === 'string' && Object.hasOwn(structuralOps, edit.op) && structuralOps[edit.op];
    if (!shape || !validFields(edit, shape)) throw new Error('expected only well-formed structural operations in this batch');
    if (edit.op === 'connect') {
      if (!matches(edit.from, id) || !matches(edit.to, id) || !matches(edit.label, name) || edit.connector !== 'FLOW') {
        throw new Error('connect requires safe endpoint IDs, a new label and the FLOW connector');
      }
      reserve(edit.label);
      continue;
    }
    if (!matches(edit.node, name)) throw new Error(`unsafe ${edit.op} node name`);
    if (edit.op === 'addNode') {
      if (!component.enum.includes(edit.component)
        || ![edit.column, edit.row].every((value) => inRange(value, 0, maxCell))) {
        throw new Error(`addNode requires a supported component and integer cells in [0, ${maxCell}] at grid ${grid}`);
      }
      reserve(edit.node);
      added.set(edit.node, edit);
    } else {
      const { schema: columns } = edit;
      if (schemas.has(edit.node) || !Array.isArray(columns) || !inRange(columns.length, schema.minItems, schema.maxItems)
        || !Array.from(columns).every((col) => validFields(col, schema.items) && matches(col.name, name)
          && typeof col.type === 'string' && Object.hasOwn(literalType, col.type)
          && (!Object.hasOwn(col, 'nullable') || typeof col.nullable === 'boolean'))
        || new Set(columns.map(({ name }) => name.toLowerCase())).size !== columns.length) {
        throw new Error(`setSchema requires one schema with 1–16 distinct supported columns: ${edit.node}`);
      }
      schemas.set(edit.node, columns);
    }
  }
  for (const node of schemas.keys()) {
    if (!added.has(node)) throw new Error(`setSchema can only target a node added in this batch: ${node}`);
  }
  for (const [node, edit] of added) {
    if (!schemas.has(node)) throw new Error(`addNode requires one setSchema in this batch: ${node}`);
    if (!validParameters(edit, schemas.get(node))) throw new Error(`invalid ${edit.component} parameters: ${node}`);
  }
  return schemas;
}

function sourceValues(tags, wanted) {
  const parents = [];
  let nodeId;
  let tables;
  for (const tag of tags) {
    if (tag.close) {
      if (tag.name === 'node' && nodeId === wanted) return tables.length === 1 ? tables[0] : null;
      parents.pop();
      continue;
    }
    const parent = parents.at(-1);
    if (tag.name === 'node') {
      nodeId = null;
      tables = [];
    } else if (tag.name === 'elementParameter' && parent?.name === 'node') {
      if (tag.attrs.name === 'UNIQUE_NAME') nodeId = tag.attrs.value;
      if (tag.attrs.name === 'VALUES') tables.push([]);
    } else if (tag.name === 'elementValue' && parent?.name === 'elementParameter' && parent.attrs.name === 'VALUES'
      && parents.at(-2)?.name === 'node') {
      const { elementRef: ref, value = '' } = tag.attrs;
      if (ref === 'SCHEMA_COLUMN' || ref === 'VALUE') tables.at(-1).push({ ref, value });
    }
    if (!tag.selfClosing) parents.push(tag);
  }
  return null;
}

function verifyParameters(node, params, columns, tags) {
  switch (node.component) {
    case 'tFixedFlowInput': {
      const values = columns.flatMap(({ name, type }, index) => {
        const value = params.VALUES[index];
        return [
          { ref: 'SCHEMA_COLUMN', value: name },
          { ref: 'VALUE', value: type === 'id_Long' ? `${value}L` : JSON.stringify(value) },
        ];
      });
      return node.parameters.NB_ROWS === String(params.NB_ROWS)
        && node.parameters.USE_SINGLEMODE === 'true'
        && ['USE_INTABLE', 'USE_INLINECONTENT', 'USE_CONTEXT'].every((key) => node.parameters[key] !== 'true')
        && isDeepStrictEqual(sourceValues(tags, node.id), values);
    }
    case 'tSqlRow':
      return node.parameters.SQL_QUERY === JSON.stringify(params.SQL_QUERY) && node.parameters.SQL_CONTEXT === 'SparkSession';
    case 'tLogRow':
      return node.parameters.PRINT_HEADER === String(params.PRINT_HEADER);
    default:
      return false;
  }
}

function verifyStructure(xml, { ops, grid }, schemas) {
  const tags = scan(xml);
  const root = tags.find(({ close, name }) => !close && name.split(':').at(-1) === 'JobletProcess');
  // The receipt and dump already attest SparkJobletProcessItemImpl; EMF may omit native defaults.
  if (!root || !['', 'Spark'].includes(root.attrs.framework ?? '')
    || !['', 'Big_Data_Batch'].includes(root.attrs.jobType ?? '')) {
    throw new Error('wrong Spark Joblet design on readback');
  }
  const graph = parseGraph(xml);
  const getNode = (id) => {
    const nodes = graph.nodes.filter((node) => node.id === id);
    if (nodes.length !== 1) throw new Error(`node identity differs on readback: ${id}`);
    return nodes[0];
  };
  for (const edit of ops) {
    if (edit.op === 'addNode') {
      const node = getNode(edit.node);
      if (node.port || node.component !== edit.component || node.posX !== edit.column * grid || node.posY !== edit.row * grid) {
        throw new Error(`node type or position differs on readback: ${edit.node}`);
      }
      const columns = schemas.get(edit.node);
      const flow = node.metadata.filter(({ connector }) => connector === 'FLOW');
      const actual = flow[0]?.columns.map(({ name, type, nullable }) => ({ name, type, nullable }));
      if (flow.length !== 1 || flow[0].name !== edit.node || !isDeepStrictEqual(actual,
        columns.map(({ name, type, nullable = true }) => ({ name, type, nullable })))) {
        throw new Error(`FLOW schema differs on readback: ${edit.node}`);
      }
      if (!verifyParameters(node, edit.parameters, columns, tags)) {
        throw new Error(`component parameters differ on readback: ${edit.node}`);
      }
    } else if (edit.op === 'connect') {
      const source = getNode(edit.from);
      getNode(edit.to);
      const edges = graph.connections.filter(({ label }) => label === edit.label);
      const [edge] = edges;
      if (edges.length !== 1 || edge.connector !== edit.connector || edge.from !== edit.from || edge.to !== edit.to
        || !edge.metaname || !source.metadata.some(({ name, connector }) => name === edge.metaname && connector === edge.connector)
        || (edge.parameters.UNIQUE_NAME !== undefined && edge.parameters.UNIQUE_NAME !== edge.label)) {
        throw new Error(`FLOW link differs on readback: ${edit.label}`);
      }
    }
  }
}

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

function validSparkBatchOp(edit, maxCell) {
  if (!validFields(edit, sparkBatchOps[edit.op])) return false;
  if (edit.op === 'setSparkJavaCode') {
    const { expectedVersion, updates } = edit;
    return matches(expectedVersion, version) && Array.isArray(updates) && inRange(updates.length, 1, 64)
      && Array.from(updates).every((update) => validFields(update, codeUpdate) && matches(update.node, id)
        && xmlText(update.code) && !!update.code.trim())
      && new Set(updates.map(({ node }) => node.toLowerCase())).size === updates.length;
  }
  if (edit.op !== 'insertSparkJava') return matches(edit.node, id);
  return [edit.from, edit.to, edit.label].every((value) => matches(value, id))
    && edit.from !== edit.to && matches(edit.newFlow, name) && edit.newFlow.toLowerCase() !== edit.label.toLowerCase()
    && [edit.column, edit.row].every((value) => inRange(value, 0, maxCell));
}

function parseSparkBatch(xml) {
  const tags = scan(xml);
  const [first, second] = tags;
  const localName = (tag) => tag?.name.split(':').at(-1);
  const root = localName(first) === 'XMI' ? second : first;
  if (localName(root) !== 'ProcessType' || root.close || root.attrs.framework !== 'Spark' || root.attrs.jobType !== 'Big_Data_Batch') {
    throw new Error('expected a Spark Batch design in the live dump');
  }
  const graph = parseGraph(xml);
  // The graph parser projects edge parameters by name; keep duplicate ACTIVATE entries and the native line style.
  let current = null;
  let index = 0;
  for (const tag of tags) {
    if (tag.name === 'connection') {
      if (tag.close) current = null;
      else {
        const edge = graph.connections[index++];
        edge.lineStyle = tag.attrs.lineStyle;
        edge.activation = [];
        current = tag.selfClosing ? null : edge;
      }
    } else if (current && !tag.close && tag.name === 'elementParameter' && tag.attrs.name?.toUpperCase() === 'ACTIVATE') {
      current.activation.push([tag.attrs.name, tag.attrs.value]);
    }
  }
  return graph;
}

function oneIndex(list, match, error) {
  const index = list.findIndex(match);
  if (index < 0 || list.findLastIndex(match) !== index) throw new Error(error);
  return index;
}

function isActiveSparkNode(node) {
  const activation = node.parameterValues.ACTIVATE;
  return node.port === null && !hasCaseAlias(node.parameterValues, 'ACTIVATE')
    && (activation === undefined || isDeepStrictEqual(activation, ['true']));
}

function hasCaseAlias(parameters, key) {
  return Object.keys(parameters).some((name) => name !== key && name.toUpperCase() === key);
}

function activeSparkNode({ nodes }, id) {
  const index = oneIndex(nodes, (node) => node.id === id, 'missing or ambiguous Spark Batch node');
  if (!isActiveSparkNode(nodes[index])) throw new Error('expected an active Spark Batch node');
  return index;
}

function sourceSchema(graph, edge) {
  const source = graph.nodes[activeSparkNode(graph, edge.from)];
  if (!isSparkMainEdge(edge) || !edge.metaname
    || (edge.connector === 'OUTPUT_1' && edge.metaname !== 'OUTPUT_1')) {
    throw new Error('expected an active main FLOW or physical OUTPUT_1');
  }
  const table = source.metadata[oneIndex(source.metadata, ({ connector, name }) => connector === edge.connector
    && name === edge.metaname, 'missing or ambiguous source schema')];
  return table.columns;
}

function isSparkMainEdge(edge) {
  return edge.lineStyle === '0' && ['FLOW', 'OUTPUT_1'].includes(edge.connector)
    && (edge.activation.length === 0 || isDeepStrictEqual(edge.activation, [['ACTIVATE', 'true']]));
}

function readSparkJavaFlags(node) {
  return sparkJavaFlags.map((flag) => {
    const values = node.parameterValues[flag];
    if (hasCaseAlias(node.parameterValues, flag) || node.parameterFields[flag] !== 'CHECK'
      || values?.length !== 1 || !['true', 'false'].includes(values[0])) {
      throw new Error('expected unique boolean CHECK parameters for the Spark tJava flags');
    }
    return values[0];
  });
}

function verifySparkJavaFlags(node) {
  if (readSparkJavaFlags(node).some((value) => value !== 'false')) {
    throw new Error('intermediate Spark tJava flags must be false on readback');
  }
}

function sparkNameTaken({ nodes, connections }, name) {
  const folded = name.toLowerCase();
  const same = (value) => typeof value === 'string' && value.toLowerCase() === folded;
  return nodes.some(({ id }) => same(id))
    || connections.some(({ label, parameters }) => same(label) || same(parameters.UNIQUE_NAME));
}

function planSparkBatch(graph, edit, grid) {
  const { nodes, connections } = graph;
  if (edit.op === 'insertSparkJava') {
    if (sparkNameTaken(graph, edit.newFlow)) throw new Error('new FLOW label is already in use');
    const incoming = oneIndex(connections, ({ label }) => label === edit.label, 'missing or ambiguous insertion edge');
    const edge = connections[incoming];
    if (edge.from !== edit.from || edge.to !== edit.to) throw new Error('insertion edge endpoints differ');
    activeSparkNode(graph, edit.to);
    return { incoming, columns: sourceSchema(graph, edge), change: {
      op: edit.op, from: edge.from, to: edge.to, inputLabel: edge.label, outputLabel: edit.newFlow,
      x: edit.column * grid, y: edit.row * grid,
    } };
  }
  const index = activeSparkNode(graph, edit.node);
  const incoming = oneIndex(connections, ({ to }) => to === edit.node, 'expected one incoming Spark Batch edge');
  const outgoing = oneIndex(connections, ({ from }) => from === edit.node, 'expected one outgoing Spark Batch edge');
  const input = connections[incoming];
  const output = connections[outgoing];
  const node = nodes[index];
  if (input === output || input.from === output.to) throw new Error('expected an intermediate Spark Batch node');
  activeSparkNode(graph, output.to);
  sourceSchema(graph, input); // The incoming source remains unchanged; its schema can differ from the output.
  const columns = sourceSchema(graph, output);
  const change = {
    op: edit.op, from: input.from, to: output.to, inputLabel: input.label, outputLabel: output.label,
    x: node.posX, y: node.posY,
  };
  if (edit.op === 'normalizeSparkJavaFlags') {
    if (node.component !== 'tJava' || node.parameterValues.UNIQUE_NAME?.length !== 1 || output.connector !== 'FLOW') {
      throw new Error('expected an existing intermediate tJava with a FLOW output');
    }
    if (readSparkJavaFlags(node).every((value) => value === 'false')) {
      throw new Error('Spark tJava flags are already normalized');
    }
    return { normalized: index, change };
  }
  if (output.connector !== 'OUTPUT_1') throw new Error('expected a physical Joblet output on replacement');
  return { removed: index, incoming, outgoing, columns, change };
}

const sha256 = (text) => createHash('sha256').update(text, 'utf8').digest('hex');
const codeChangeShape = op('setSparkJavaCode', { updates: {} });
const codeHashChange = object({ node: id, beforeSha256: hash, afterSha256: hash });

function withNodeValues(node, values) {
  const parameterValues = Object.assign(Object.create(null), node.parameterValues);
  for (const [key, value] of Object.entries(values)) parameterValues[key] = [value];
  return { ...node, parameters: { ...node.parameters, ...values }, parameterValues };
}

function planSparkJavaCode(graph, edit) {
  const nodes = [...graph.nodes];
  const updates = edit.updates.map(({ node: id, code }) => {
    const index = oneIndex(nodes, (node) => node.id?.toLowerCase() === id.toLowerCase(), 'missing or ambiguous Spark tJava node');
    const node = nodes[index];
    if (node.id !== id || node.port !== null || node.component !== 'tJava'
      || node.parameterValues.UNIQUE_NAME?.length !== 1 || hasCaseAlias(node.parameterValues, 'UNIQUE_NAME')) {
      throw new Error('CODE target is not an exact Spark tJava node');
    }
    const values = node.parameterValues.CODE;
    if (values?.length !== 1 || !xmlText(values[0]) || node.parameterFields.CODE !== 'MEMO_EDITOR_JAVA'
      || hasCaseAlias(node.parameterValues, 'CODE')) {
      throw new Error('expected exactly one native CODE parameter on each Spark tJava');
    }
    if (values[0] === code) throw new Error('Spark tJava CODE is unchanged');
    nodes[index] = withNodeValues(node, { CODE: code });
    return { node: id, beforeSha256: sha256(values[0]), afterSha256: sha256(code) };
  });
  return { expected: { ...graph, nodes }, change: { op: edit.op, updates } };
}

function sparkCodeChange(changes, edit, expected) {
  const change = Array.isArray(changes) && changes.length === 1 ? changes[0] : null;
  if (!validFields(change, codeChangeShape) || change.op !== edit.op || !Array.isArray(change.updates)
    || change.updates.length !== edit.updates.length
    || !edit.updates.every(({ node, code }, index) => {
      const update = change.updates[index];
      return validFields(update, codeHashChange) && update.node === node && matches(update.beforeSha256, hash)
        && update.afterSha256 === sha256(code) && update.beforeSha256 !== update.afterSha256;
    }) || (expected && !isDeepStrictEqual(change, expected))) {
    throw new Error('invalid Spark tJava CODE change acknowledgement');
  }
  return change;
}

const codeReasons = new Set([
  'spark-java-code-invalid-request', 'spark-java-code-target-invalid', 'spark-java-code-parameter-invalid',
  'spark-java-code-value-invalid', 'spark-java-code-unchanged',
]);
const codeStages = new Set([
  'validate', 'preflight', 'plan', 'lock', 'verifyBaseline', 'mutate', 'preSave', 'backup', 'save', 'verifyLive',
  'verifyDetached', 'verifyPersisted', 'afterSave', 'verifyDetachedRepository', 'verifyRepository', 'releaseLock',
]);
const codeSubstages = new Set([
  'original-handles', 'resolve-visible', 'acquired-stamp', 'expected-live-graph', 'independent-disk',
  'reload-verify', 'release-verify',
]);
const attachmentReasons = new Set([
  'item-resource-missing', 'properties-resource-missing', 'design-resource-missing',
  'properties-resource-set-missing', 'design-resource-set-missing', 'resource-set-mismatch',
]);
const codeErrorReasons = new Set([
  ...attachmentReasons,
  'windows-backup-preflight', 'windows-backup-empty', 'windows-backup-launch', 'windows-backup-timeout',
  'windows-backup-interrupted', 'windows-backup-cleanup', 'windows-backup-io',
  'post-save-model-handles-changed', 'post-save-detached-identity-changed', 'post-save-detached-resource-uri-changed',
  'post-save-detached-properties-attachment-changed', 'post-save-detached-design-attachment-changed',
  'spark-batch-version-mismatch', 'post-save-attachment-handles-changed', 'post-save-live-graph-mismatch',
  'property-missing', 'property-item-resource-mismatch', 'properties-design-resource-alias',
  'properties-uri-missing', 'design-uri-missing', 'property-id-missing', 'property-label-missing', 'property-version-missing',
  'repository-id-changed', 'repository-label-changed', 'repository-version-changed', 'repository-item-path-changed',
  'properties-uri-changed', 'design-uri-changed',
]);

// CODE is user-supplied. Never echo arbitrary bridge fields, labels or errors on this path.
function codeReceipt(reply, spec) {
  const reason = codeReasons.has(reply?.reason) ? reply.reason
    : reply?.ok === false && codeErrorReasons.has(reply.error) ? reply.error : undefined;
  return {
    ...(reply?.id === spec.item ? { id: reply.id } : {}),
    ...(reply?.version === spec.ops[0].expectedVersion ? { version: reply.version } : {}),
    ...(reply?.type === sparkBatchType ? { type: reply.type } : {}),
    ...(matches(reply?.revision, hash) ? { revision: reply.revision } : {}),
    ...(matches(reply?.previousRevision, hash) ? { previousRevision: reply.previousRevision } : {}),
    ...(matches(reply?.backupId, backupId) ? { backupId: reply.backupId } : {}),
    ...(['verified', 'unverified'].includes(reply?.lockRelease) ? { lockRelease: reply.lockRelease } : {}),
    ...(reply?.rollback === 'unverified' ? { rollback: reply.rollback } : {}),
    ...(codeStages.has(reply?.stage) ? { stage: reply.stage } : {}),
    ...(codeSubstages.has(reply?.substage) ? { substage: reply.substage } : {}),
    ...(reply?.lookupObject === 'same' || reply?.lookupObject === 'distinct' ? { lookupObject: reply.lookupObject } : {}),
    ...(reason ? { reason } : {}),
    ...(attachmentReasons.has(reply?.attachmentReason) ? { attachmentReason: reply.attachmentReason } : {}),
  };
}

async function graphRequest(config, line, codeEdit) {
  try {
    return await guiRequest(config, line, 120_000);
  } catch (error) {
    if (!codeEdit) throw error;
    throw new Error('Studio bridge did not return a graph-edit response');
  }
}

const sparkChangeShape = object({ op: {}, node: {}, x: {}, y: {}, from: {}, to: {}, inputLabel: {}, outputLabel: {} });

function sparkBatchChange(changes, edit, grid, expected) {
  const change = Array.isArray(changes) && changes.length === 1 ? changes[0] : null;
  const normalize = edit.op === 'normalizeSparkJavaFlags';
  if (!validFields(change, sparkChangeShape) || change.op !== edit.op
    || (normalize ? change.node !== edit.node : !matches(change.node, { pattern: '^tJava_[1-9][0-9]*$' }))
    || ![change.x, change.y].every(Number.isSafeInteger)
    || ![change.from, change.to, change.inputLabel, change.outputLabel].every((value) => matches(value, id))
    || [change.from, change.to, change.inputLabel, change.outputLabel, normalize ? undefined : edit.node]
      .some((value) => value?.toLowerCase() === change.node.toLowerCase())
    || (edit.op === 'insertSparkJava' && (change.from !== edit.from || change.to !== edit.to
      || change.inputLabel !== edit.label || change.outputLabel !== edit.newFlow
      || change.x !== edit.column * grid || change.y !== edit.row * grid))) {
    throw new Error('invalid Spark Batch change acknowledgement');
  }
  const { node, ...fields } = change;
  if (expected && !isDeepStrictEqual(fields, expected)) throw new Error('Spark Batch change differs from the pinned graph');
  return node;
}

function inertJavaDefaults({ parameterValues }) {
  return ['CODE', 'CLASS_CODE', 'IMPORT'].every((name) => {
    const values = parameterValues[name] ?? [];
    if (values.length > 1) return false;
    const text = values[0] ?? '';
    // Java expands Unicode escapes before recognizing line comments.
    return !/\\u|[\0\u0085\u2028\u2029]/.test(text)
      && text.split(/\r\n?|\n/).every((line) => /^[ \t\f]*(?:\/\/.*)?$/.test(line));
  });
}

function verifySparkBatch(before, after, plan, nodeId) {
  if (plan.normalized !== undefined) {
    const original = before.nodes[plan.normalized];
    const nodes = [...before.nodes];
    nodes[plan.normalized] = withNodeValues(original, Object.fromEntries(sparkJavaFlags.map((flag) => [flag, 'false'])));
    if (after.nodes[plan.normalized]?.id !== nodeId) throw new Error('normalized tJava identity differs on readback');
    verifySparkJavaFlags(after.nodes[plan.normalized]);
    if (!isDeepStrictEqual({ ...before, nodes }, after)) {
      throw new Error('tJava flag normalization changed other graph data on readback');
    }
    return;
  }
  const { incoming, outgoing, removed, columns, change } = plan;
  const nodeIndex = removed ?? before.nodes.length;
  const added = after.nodes[nodeIndex];
  const table = added?.metadata[0];
  if (!added || added.id !== nodeId || added.parameterValues.UNIQUE_NAME?.length !== 1 || added.component !== 'tJava'
    || !isActiveSparkNode(added) || added.posX !== change.x || added.posY !== change.y
    || added.metadata.length !== 1 || table.connector !== 'FLOW' || table.name !== nodeId
    || !isDeepStrictEqual(table.columns, columns)) {
    throw new Error('generated tJava identity, position or FLOW schema differs on readback');
  }
  verifySparkJavaFlags(added);
  if (!inertJavaDefaults(added)) throw new Error('generated tJava has executable or duplicate code parameters');
  const nodes = [...before.nodes];
  nodes.splice(nodeIndex, removed === undefined ? 0 : 1, added);
  if (!isDeepStrictEqual(nodes, after.nodes) || !isDeepStrictEqual(before.contexts, after.contexts)) {
    throw new Error('unrelated nodes, layout or contexts changed on readback');
  }
  const connections = [...before.connections];
  connections[incoming] = { ...connections[incoming], to: nodeId };
  if (outgoing === undefined) {
    const edge = after.connections[connections.length];
    if (!edge || !isSparkMainEdge(edge) || edge.from !== nodeId || edge.to !== change.to || edge.connector !== 'FLOW'
      || edge.label !== change.outputLabel || edge.metaname !== nodeId || edge.outputId !== null
      || edge.parameters.UNIQUE_NAME !== change.outputLabel) {
      throw new Error('appended FLOW differs on readback');
    }
    connections.push(edge);
  } else {
    connections[outgoing] = { ...connections[outgoing], from: nodeId, connector: 'FLOW', metaname: nodeId, outputId: null };
  }
  if (!isDeepStrictEqual(connections, after.connections)) throw new Error('FLOW wiring or unrelated connections changed on readback');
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
  const sparkEdit = args.ops.find((edit) => typeof edit?.op === 'string' && Object.hasOwn(sparkBatchOps, edit.op));
  const codeEdit = sparkEdit?.op === 'setSparkJavaCode';
  let schemas;
  if (sparkEdit) {
    if (args.ops.length !== 1 || !validSparkBatchOp(sparkEdit, maxCell)) {
      return refuse('expected exactly one well-formed Spark Batch tJava operation and valid grid cells');
    }
  } else if (args.ops.some((edit) => typeof edit?.op === 'string' && Object.hasOwn(structuralOps, edit.op))) {
    try {
      schemas = validateStructure(args.ops, maxCell, grid);
    } catch (error) {
      return refuse(error.message);
    }
  } else if (args.ops.some((edit) => edit?.op === 'moveNode'
    && [edit.column, edit.row].some((value) => !Number.isInteger(value) || value < 0 || value > maxCell))) {
    return refuse(`moveNode column and row must be integers in [0, ${maxCell}] at grid ${grid} (10000 pixels maximum)`);
  }
  const spec = { ...args, dryRun, confirm: args.confirm === true, grid };
  const payload = JSON.stringify(spec);
  const command = `editJobGraph ${payload}`;
  if (codeEdit ? Buffer.byteLength(`${command}\n`, 'utf8') > sparkCodeWireLimit : payload.length > 32_000) {
    return refuse('edit-job request is too large');
  }
  let baseline, beforeGraph, plan;
  if (sparkEdit && !dryRun) {
    try {
      baseline = await graphRequest(config, `dump ${spec.item}`, codeEdit);
      if (baseline?.ok !== true || baseline.id !== spec.item || baseline.type !== sparkBatchType
        || typeof baseline.version !== 'string' || !baseline.version || typeof baseline.label !== 'string'
        || baseline.revision !== spec.expectedRevision || typeof baseline.xml !== 'string'
        || createHash('sha256').update(baseline.xml, 'utf8').digest('hex') !== baseline.revision) {
        throw new Error('pinned Spark Batch identity or revision could not be verified');
      }
      if (codeEdit) {
        if (baseline.sparkJavaCode !== true) throw new Error('Studio Bridge does not support Spark tJava CODE writes');
        if (baseline.version !== sparkEdit.expectedVersion) throw new Error('Spark Batch target version differs from expectedVersion');
      } else if (baseline.sparkJavaFlags !== true) {
        throw new Error('Spark Batch tJava writes require a Studio bridge with Spark tJava flag support');
      }
      beforeGraph = parseSparkBatch(baseline.xml);
      plan = codeEdit ? planSparkJavaCode(beforeGraph, sparkEdit) : planSparkBatch(beforeGraph, sparkEdit, grid);
    } catch (error) {
      return { ok: false, dryRun, applied: false, step: 'preflight', error: error.message };
    }
  }
  let edited;
  try {
    edited = await graphRequest(config, command, codeEdit);
  } catch (error) {
    return { ok: false, dryRun, applied: dryRun ? false : 'unknown', step: 'edit', transport: true, error: error.message };
  }
  if (edited?.ok !== true) {
    const applied = dryRun || edited?.applied === false ? false : !sparkEdit && edited?.applied === true ? true : 'unknown';
    const error = codeEdit
      ? (applied === 'unknown' ? 'Spark tJava CODE save could not be verified' : 'Studio refused the Spark tJava CODE edit')
      : edited?.error ?? 'invalid edit response';
    return { ...(codeEdit ? codeReceipt(edited, spec) : edited), ok: false, dryRun,
      applied, step: 'edit', error };
  }
  const targetType = sparkEdit ? sparkBatchType : schemas ? sparkJobletType : null;
  const validTarget = !targetType || (edited.type === targetType && edited.id === spec.item
    && typeof edited.version === 'string' && edited.version.length > 0 && (!codeEdit || edited.version === sparkEdit.expectedVersion));
  const publicReceipt = codeEdit ? codeReceipt(edited, spec) : edited;
  if (dryRun) {
    if (edited.dryRun !== true || edited.applied !== false || !matches(edited.revision, hash) || !validTarget
      || (targetType && spec.expectedRevision !== undefined && edited.revision !== spec.expectedRevision)) {
      return { ok: false, dryRun, applied: 'unknown', step: 'edit', error: 'invalid dry-run acknowledgement' };
    }
    if (sparkEdit) {
      try {
        if (codeEdit) {
          return { ...publicReceipt, ok: true, dryRun, applied: false, changes: [sparkCodeChange(edited.changes, sparkEdit)] };
        }
        sparkBatchChange(edited.changes, sparkEdit, grid);
      } catch (error) {
        return { ok: false, dryRun, applied: false, step: 'edit', error: error.message };
      }
    }
    return edited;
  }
  const partial = { ...publicReceipt, ...(codeEdit ? { dryRun } : {}), graphVerified: false };
  let sparkAcknowledged = false;
  try {
    if (edited.dryRun !== false || typeof edited.applied !== 'boolean' || edited.id !== spec.item
      || edited.previousRevision !== spec.expectedRevision || !matches(edited.revision, hash) || !validTarget
      || (sparkEdit && (!edited.applied || edited.lockRelease !== 'verified' || edited.revision === baseline.revision
        || edited.version !== baseline.version || edited.label !== baseline.label))
      || (codeEdit && !publicReceipt.backupId)) {
      throw new Error('bridge did not return the expected edit receipt');
    }
    let generated;
    if (codeEdit) partial.changes = [sparkCodeChange(edited.changes, sparkEdit, plan.change)];
    else if (sparkEdit) generated = sparkBatchChange(edited.changes, sparkEdit, grid, plan.change);
    if (sparkEdit) {
      if (generated && plan.normalized === undefined && sparkNameTaken(beforeGraph, generated)) {
        throw new Error('generated tJava identity is already in use');
      }
      sparkAcknowledged = true;
    }
    const live = await graphRequest(config, `dump ${spec.item}`, codeEdit);
    if (live?.ok !== true || live.id !== spec.item || live.version !== edited.version || live.type !== edited.type
      || live.revision !== edited.revision || typeof live.xml !== 'string'
      || createHash('sha256').update(live.xml, 'utf8').digest('hex') !== edited.revision) {
      throw new Error('edited item identity or revision could not be verified');
    }
    if (sparkEdit) {
      if (live.label !== baseline.label) throw new Error('edited Spark Batch label differs on readback');
      const after = parseSparkBatch(live.xml);
      if (codeEdit) {
        if (!isDeepStrictEqual(plan.expected, after)) throw new Error('Spark tJava CODE or other graph data differs on readback');
        return { ...partial, ok: true, applied: true, graphVerified: true, graphVerificationSource: 'liveStudioModel' };
      }
      verifySparkBatch(beforeGraph, after, plan, generated);
    } else if (schemas) verifyStructure(live.xml, spec, schemas);
    else verifyEdits(parseGraph(live.xml), spec);
    return { ...edited, graphVerified: true, graphVerificationSource: 'liveStudioModel' };
  } catch (error) {
    const applied = sparkEdit ? (sparkAcknowledged ? true : 'unknown') : (edited.applied ?? 'unknown');
    return { ...partial, ok: false, applied, step: 'readback', error: error.message };
  }
}
