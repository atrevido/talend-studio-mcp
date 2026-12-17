import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { scan } from './xml.js';

const SKIP_DIRS = new Set([
  'temp', '.metadata', '.Java', '.JavaJoblet', '.JETEmitters', '.repositories',
  'poms', 'target', '.git', 'recycle_bin', 'node_modules',
]);

const TYPES = {
  process: 'Job',
  process_mr: 'Spark Job',
  process_storm: 'Storm Job',
  joblets: 'Joblet',
  joblets_spark: 'Spark Joblet',
  joblets_spark_streaming: 'Spark Streaming Joblet',
  routes: 'Route',
  routelets: 'Routelet',
  services: 'Service',
  context: 'Repository Context',
  metadata: 'Metadata',
  tests: 'Test Case',
  sqlPatterns: 'SQL Pattern',
  documentations: 'Documentation',
};

export const isXmlText = (text) => /^\s*<(\?xml|talendfile:|xmi:)/.test(text);

function typeOf(relative) {
  const parts = relative.split('/');
  if (parts[0] === 'code') return parts[1] === 'beans' ? 'Java Bean' : 'Routine';
  return TYPES[parts[0]] ?? parts[0];
}

function walk(dir, out) {
  let entries;
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true });
  } catch {
    return;
  }
  for (const entry of entries) {
    if (entry.isSymbolicLink()) continue;
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      if (!SKIP_DIRS.has(entry.name) && !entry.name.startsWith('.')) walk(full, out);
    } else if (entry.isFile() && entry.name.endsWith('.item')) {
      out.push(full);
    }
  }
}

function readProperties(file) {
  const sibling = file.replace(/\.item$/, '.properties');
  if (!fs.existsSync(sibling)) return { meta: {}, propertiesFile: null };
  const text = fs.readFileSync(sibling, 'utf8');
  const meta = {};
  for (const tag of scan(text)) {
    if (tag.close) continue;
    if (tag.name.endsWith('Property')) {
      meta.label = tag.attrs.label ?? '';
      meta.displayName = tag.attrs.displayName ?? '';
      meta.purpose = tag.attrs.purpose ?? '';
      meta.description = tag.attrs.description ?? '';
      meta.version = tag.attrs.version ?? '';
      meta.statusCode = tag.attrs.statusCode ?? '';
      meta.itemId = tag.attrs.id ?? '';
    } else if (tag.name.endsWith('ItemState')) {
      meta.path = tag.attrs.path ?? '';
    } else if (tag.name.endsWith('Item') && tag.attrs.property) {
      meta.itemTag = tag.name;
    }
  }
  return { meta, propertiesFile: sibling };
}

export function parseGraph(text, { parameterValue = (value) => value } = {}) {
  const nodes = [];
  const connections = [];
  const contexts = [];
  const open = [];
  let currentContext = null;
  let currentTable = null;
  let currentConnection = null;
  let currentParameter = null;

  for (const tag of scan(text)) {
    if (tag.close) {
      if (tag.name === 'node' || tag.name === 'jobletNodes') open.pop();
      if (tag.name === 'connection') currentConnection = null;
      if (tag.name === 'elementParameter') currentParameter = null;
      if (tag.name === 'metadata') currentTable = null;
      if (tag.name === 'context' || tag.name.endsWith('ContextType')) currentContext = null;
      continue;
    }
    if (tag.name === 'node' || tag.name === 'jobletNodes') {
      const node = {
        id: null,
        component: tag.attrs.componentName ?? '',
        label: '',
        port: tag.name === 'jobletNodes' ? (tag.attrs.input === 'true' ? 'INPUT' : 'OUTPUT') : null,
        posX: Number(tag.attrs.posX ?? 0),
        posY: Number(tag.attrs.posY ?? 0),
        parameters: {},
        parameterFields: {},
        parameterValues: Object.create(null),
        values: [],
        tableRefs: [],
        metadata: [],
      };
      nodes.push(node);
      open.push(node);
      continue;
    }
    if (tag.name === 'elementParameter' && (open.length || currentConnection)) {
      const name = tag.attrs.name ?? '';
      const field = tag.attrs.field ?? '';
      const value = parameterValue(tag.attrs.value ?? '', name, field);
      if (!tag.selfClosing) currentParameter = { name, field };
      if (open.length) {
        const node = open[open.length - 1];
        node.parameters[name] = value;
        node.parameterFields[name] = field;
        if (!node.parameterValues[name]) node.parameterValues[name] = [];
        node.parameterValues[name].push(value);
        if (name === 'UNIQUE_NAME') node.id = tag.attrs.value === undefined ? null : value;
        if (name === 'LABEL') node.label = value;
      } else {
        currentConnection.parameters[name] = value;
        currentConnection.values.push(value);
      }
      continue;
    }
    if (tag.name === 'metadata' && open.length) {
      const node = open[open.length - 1];
      currentTable = { name: tag.attrs.name ?? '', connector: tag.attrs.connector ?? '', columns: [] };
      node.metadata.push(currentTable);
      continue;
    }
    if (tag.name === 'elementValue') {
      let value = tag.attrs.value ?? '';
      if (currentParameter) value = parameterValue(value, currentParameter.name, currentParameter.field);
      value = parameterValue(value, tag.attrs.elementRef ?? '', '');
      if (open.length) {
        const node = open[open.length - 1];
        node.values.push(value);
        if (tag.attrs.elementRef) node.tableRefs.push({ ref: tag.attrs.elementRef, value });
      }
      if (currentConnection) currentConnection.values.push(value);
      continue;
    }
    if ((tag.name === 'outputTables' || tag.name === 'inputTables' || tag.name === 'mapperTableEntries' || tag.name === 'mapperTable' || tag.name === 'globalMapKeysValues') && open.length) {
      const node = open[open.length - 1];
      for (const expression of [tag.attrs.expression, tag.attrs.expressionFilter]) {
        if (expression) node.values.push(currentParameter
          ? parameterValue(expression, currentParameter.name, currentParameter.field)
          : expression);
      }
      continue;
    }
    if (tag.name === 'column' && currentTable) {
      currentTable.columns.push({
        name: tag.attrs.name ?? '',
        type: tag.attrs.type ?? '',
        sourceType: tag.attrs.sourceType ?? '',
        nullable: tag.attrs.nullable === 'true',
        key: tag.attrs.key === 'true',
        pattern: tag.attrs.pattern ?? '',
        length: tag.attrs.length == null ? null : Number(tag.attrs.length),
        precision: tag.attrs.precision == null ? null : Number(tag.attrs.precision),
        comment: tag.attrs.comment ?? '',
      });
      continue;
    }
    if (tag.name === 'connection') {
      currentConnection = {
        from: tag.attrs.source ?? '',
        to: tag.attrs.target ?? '',
        connector: tag.attrs.connectorName ?? '',
        label: tag.attrs.label ?? '',
        metaname: tag.attrs.metaname ?? '',
        outputId: tag.attrs.outputId == null ? null : Number(tag.attrs.outputId),
        parameters: {},
        values: [],
      };
      connections.push(currentConnection);
      if (tag.selfClosing) currentConnection = null;
      continue;
    }
    if (tag.name === 'context' || tag.name.endsWith('ContextType')) {
      currentContext = { name: tag.attrs.name ?? '', parameters: {}, details: {} };
      contexts.push(currentContext);
      continue;
    }
    if (tag.name === 'contextParameter' && currentContext) {
      const name = tag.attrs.name ?? '';
      const type = tag.attrs.type ?? '';
      currentContext.parameters[name] = parameterValue(tag.attrs.value ?? '', name, type);
      currentContext.details[name] = {
        type,
        repositoryContextId: tag.attrs.repositoryContextId ?? '',
      };
    }
  }
  return { nodes, connections, contexts };
}

export function discoverProjects(config) {
  const found = [];
  const visit = (dir, depth) => {
    if (depth > 3) return;
    let entries;
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    if (entries.some((entry) => entry.isFile() && entry.name === 'talend.project')) {
      const projectFile = path.join(dir, 'talend.project');
      const text = fs.readFileSync(projectFile, 'utf8');
      const projectTag = scan(text).find((tag) => !tag.close && tag.name.endsWith('Project'));
      found.push({
        root: dir,
        name: path.basename(dir),
        technicalLabel: projectTag?.attrs.technicalLabel ?? path.basename(dir),
        label: projectTag?.attrs.label ?? path.basename(dir),
      });
      return;
    }
    for (const entry of entries) {
      if (!entry.isDirectory() || entry.isSymbolicLink()) continue;
      if (SKIP_DIRS.has(entry.name) || entry.name.startsWith('.')) continue;
      visit(path.join(dir, entry.name), depth + 1);
    }
  };
  visit(config.workspace, 0);
  return found;
}

function projectFor(config, file) {
  const projects = discoverProjects(config);
  return projects.find((project) => file.startsWith(project.root + path.sep)) ?? null;
}

export function listItems(config, filter = {}) {
  const projects = discoverProjects(config);
  const chosen = filter.project
    ? projects.filter((project) => project.name === filter.project || project.technicalLabel === filter.project)
    : projects;
  const items = [];
  for (const project of chosen) {
    const files = [];
    walk(project.root, files);
    for (const file of files) {
      const relative = path.relative(project.root, file).split(path.sep).join('/');
      const base = path.basename(file, '.item');
      const versionAt = base.lastIndexOf('_');
      const { meta } = readProperties(file);
      items.push({
        id: relative.replace(/\.item$/, ''),
        file,
        project: project.name,
        technicalLabel: project.technicalLabel,
        type: typeOf(relative),
        name: versionAt > 0 ? base.slice(0, versionAt) : base,
        version: versionAt > 0 ? base.slice(versionAt + 1) : '',
        label: meta.label ?? '',
        displayName: meta.displayName ?? '',
        repositoryPath: meta.path ?? '',
      });
    }
  }
  return items;
}

export function resolveItem(config, ref) {
  if (!ref) throw new Error('item reference is required');
  const candidates = [];
  if (path.isAbsolute(ref) && fs.existsSync(ref)) candidates.push(ref);
  const asWorkspace = path.resolve(config.workspace, ref);
  if (fs.existsSync(asWorkspace)) candidates.push(asWorkspace);
  const asItemFile = asWorkspace.endsWith('.item') ? asWorkspace : `${asWorkspace}.item`;
  if (fs.existsSync(asItemFile)) candidates.push(asItemFile);

  for (const candidate of candidates) {
    if (fs.existsSync(candidate) && fs.statSync(candidate).isFile()) return candidate;
  }

  const items = listItems(config);
  const normalized = ref.split(path.sep).join('/').replace(/\.item$/, '');
  const matches = items.filter((item) =>
    item.id === normalized ||
    item.id.endsWith(`/${normalized}`) ||
    item.name === normalized ||
    item.label === normalized);
  if (matches.length === 1) return matches[0].file;
  if (matches.length > 1) {
    throw new Error(`item reference is ambiguous (${matches.length}): ${matches.slice(0, 10).map((m) => m.id).join(', ')}`);
  }
  throw new Error(`item not found: ${ref}`);
}

export function readItem(config, ref, graphOptions) {
  const file = resolveItem(config, ref);
  const text = fs.readFileSync(file, 'utf8');
  const project = projectFor(config, file);
  const relative = project ? path.relative(project.root, file).split(path.sep).join('/') : path.basename(file);
  const { meta, propertiesFile } = readProperties(file);
  const isXml = isXmlText(text);
  const graph = isXml ? parseGraph(text, graphOptions) : { nodes: [], connections: [], contexts: [] };
  const base = path.basename(file, '.item');
  const versionAt = base.lastIndexOf('_');

  return {
    id: relative.replace(/\.item$/, ''),
    file,
    propertiesFile,
    project: project?.name ?? null,
    type: typeOf(relative),
    name: versionAt > 0 ? base.slice(0, versionAt) : base,
    version: versionAt > 0 ? base.slice(versionAt + 1) : '',
    label: meta.label ?? '',
    displayName: meta.displayName ?? '',
    purpose: meta.purpose ?? '',
    description: meta.description ?? '',
    statusCode: meta.statusCode ?? '',
    repositoryPath: meta.path ?? '',
    itemTag: meta.itemTag ?? '',
    sizeBytes: Buffer.byteLength(text),
    kind: isXml ? 'xml' : 'source',
    source: isXml ? undefined : text,
    nodes: graph.nodes,
    connections: graph.connections,
    contexts: graph.contexts,
  };
}

export function searchItems(config, options = {}) {
  const limit = Math.min(Number(options.limit ?? 50), 500);
  const query = (options.query ?? '').toLowerCase();
  let items = listItems(config, { project: options.project });
  if (options.type) {
    const type = String(options.type).toLowerCase();
    items = items.filter((item) => item.type.toLowerCase() === type);
  }
  if (options.path) {
    const prefix = String(options.path).replace(/^\/+/, '');
    items = items.filter((item) => item.id.startsWith(prefix));
  }
  if (query) {
    items = items.filter((item) =>
      [item.id, item.label, item.displayName, item.name, item.repositoryPath]
        .some((value) => (value ?? '').toLowerCase().includes(query)));
  }
  return { total: items.length, items: items.slice(0, limit) };
}

export function listContexts(config, options = {}) {
  const items = listItems(config, { project: options.project })
    .filter((item) => item.type === 'Repository Context');
  const chosen = options.name
    ? items.filter((item) => item.name.toLowerCase() === String(options.name).toLowerCase())
    : items;
  return chosen.map((item) => {
    const parsed = readItem(config, item.file);
    return {
      name: item.name,
      label: item.label,
      group: item.repositoryPath,
      file: item.file,
      contexts: parsed.contexts.map((context) => ({
        name: context.name,
        parameters: Object.keys(context.parameters).length,
        names: Object.keys(context.parameters),
      })),
    };
  });
}

export function itemDependencies(config, ref) {
  const file = resolveItem(config, ref);
  const text = fs.readFileSync(file, 'utf8');
  const project = projectFor(config, file);
  const found = new Map();
  const relativeId = (target) =>
    project ? path.relative(project.root, target).split(path.sep).join('/').replace(/\.item$/, '') : target;

  for (const match of text.matchAll(/href="([^"#]+\.item)#/g)) {
    const target = path.resolve(path.dirname(file), match[1]);
    if (!found.has(target)) {
      found.set(target, { kind: 'link', file: target, id: relativeId(target), exists: fs.existsSync(target) });
    }
  }

  if (text.startsWith('<?xml')) {
    const items = listItems(config, { project: project?.name });
    const byName = new Map();
    for (const item of items) if (!byName.has(item.name)) byName.set(item.name, item);

    for (const node of parseGraph(text).nodes) {
      const family = node.parameters.FAMILY ?? '';
      const isJoblet = family.endsWith('Joblets');
      const process = node.parameters['PROCESS:PROCESS_TYPE_PROCESS'] ?? node.parameters.PROCESS;
      const name = isJoblet ? node.component : process;
      if (!name || !/^[A-Za-z][A-Za-z0-9_]*$/.test(name)) continue;
      const target = byName.get(name);
      if (!target || found.has(target.file)) continue;
      found.set(target.file, {
        kind: isJoblet ? (family === 'Spark Joblets' ? 'spark-joblet' : 'joblet') : 'job',
        id: target.id,
        file: target.file,
        exists: true,
      });
    }
  }
  return [...found.values()];
}

export function itemDiff(config, ref, rev = 'HEAD') {
  const file = resolveItem(config, ref);
  if (typeof rev !== 'string' || !/^[A-Za-z0-9_][A-Za-z0-9_./~^@{}-]*$/.test(rev)) {
    throw new Error(`unsafe revision: ${rev}`);
  }
  const repo = spawnSync('git', ['-C', path.dirname(file), 'rev-parse', '--show-toplevel'], { encoding: 'utf8' });
  if (repo.status !== 0) throw new Error(`not a git repository: ${path.dirname(file)}`);
  const root = repo.stdout.trim();
  const relative = path.relative(root, file);
  const diff = spawnSync(
    'git',
    ['-C', root, 'diff', '--end-of-options', rev, '--', relative],
    { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 },
  );
  if (diff.status !== 0) throw new Error(`git diff failed: ${diff.stderr.trim()}`);
  return { file, revision: rev, diff: diff.stdout };
}
