import fs from 'node:fs';
import path from 'node:path';
import { assertStudioClosed } from './config.js';
import { scan, encode } from './xml.js';
import {
  discoverProjects, listItems, readItem, resolveItem, searchItems,
  listContexts, itemDependencies, itemDiff, isXmlText, parseGraph,
} from './items.js';
import {
  engineProjects, engineItems, engineBuild, engineExport, engineRun,
} from './engine.js';
import { guiRequest } from './gui.js';
import { createJobSchema, createJob } from './gui-create-job.js';
import { editJobGraphSchema, editJobGraph } from './gui-edit-job-graph.js';
import { routineReadSchema, routineWriteSchema, readRoutine, statusRoutine, writeRoutine } from './gui-routine.js';

function text(value) {
  return typeof value === 'string' ? value : JSON.stringify(value, null, 2);
}

function writeAtomic(file, content) {
  const temporary = `${file}.tmp-${process.pid}`;
  fs.writeFileSync(temporary, content);
  fs.renameSync(temporary, file);
}

function nodeSlice(source, tags, nodeTag) {
  let depth = 0;
  for (const tag of tags) {
    if (tag.start < nodeTag.start) continue;
    if (tag.name !== 'node') continue;
    if (tag.close) {
      depth--;
      if (depth === 0) return { start: nodeTag.start, end: tag.end };
    } else if (!tag.selfClosing) {
      depth++;
    }
  }
  return { start: nodeTag.start, end: nodeTag.end };
}

function uniqueNameOf(source, tags, nodeTag) {
  const slice = nodeSlice(source, tags, nodeTag);
  for (const tag of scan(source.slice(slice.start, slice.end))) {
    if (tag.name === 'elementParameter' && !tag.close && tag.attrs.name === 'UNIQUE_NAME') {
      return tag.attrs.value ?? '';
    }
  }
  return '';
}

function parameterSet(config, args) {
  assertStudioClosed('edit a component parameter');
  const file = resolveItem(config, args.item);
  const source = fs.readFileSync(file, 'utf8');
  const tags = scan(source);
  const wanted = String(args.node ?? '').trim();
  if (typeof args.value !== 'string') throw new Error('value is required (string)');
  const nodes = tags.filter((tag) => tag.name === 'node' && !tag.close);

  const byUniqueName = nodes.filter((tag) => wanted && uniqueNameOf(source, tags, tag) === wanted);
  const candidates = byUniqueName.length
    ? byUniqueName
    : nodes.filter((tag) => tag.attrs.componentName === wanted);
  if (!candidates.length) throw new Error(`node not found: ${wanted}`);
  if (candidates.length > 1) {
    const ids = candidates.map((tag) => uniqueNameOf(source, tags, tag) || tag.attrs.componentName);
    throw new Error(`node reference is ambiguous: ${ids.join(', ')}`);
  }

  const nodeTag = candidates[0];
  const slice = nodeSlice(source, tags, nodeTag);
  const inner = source.slice(slice.start, slice.end);
  const innerTags = scan(inner);
  const parameter = innerTags.find((tag) =>
    tag.name === 'elementParameter' && !tag.close && tag.attrs.name === args.parameter);
  if (!parameter) throw new Error(`parameter not found: ${args.parameter} on ${wanted}`);
  const span = parameter.spans.value;
  if (!span) throw new Error(`parameter ${args.parameter} has no value attribute`);

  const absoluteStart = slice.start + span[0];
  const absoluteEnd = slice.start + span[1];
  const updated = source.slice(0, absoluteStart) + encode(String(args.value)) + source.slice(absoluteEnd);
  writeAtomic(file, updated);
  // ponytail: item_key in the .properties sidecar is not recomputed; no known
  // algorithm, and a wrong value is worse than an unchanged one. If importItems
  // rejects the pair, re-save it in Studio.
  return { file, node: wanted, parameter: args.parameter, value: args.value };
}

function propertiesSet(config, args) {
  assertStudioClosed('edit item properties');
  const file = resolveItem(config, args.item);
  const propertiesFile = file.replace(/\.item$/, '.properties');
  if (!fs.existsSync(propertiesFile)) throw new Error(`missing properties sidecar: ${propertiesFile}`);
  const source = fs.readFileSync(propertiesFile, 'utf8');
  const tags = scan(source);
  const propertyTag = tags.find((tag) => !tag.close && tag.name.endsWith('Property'));
  if (!propertyTag) throw new Error('no TalendProperties:Property element found');

  const changes = [];
  for (const attribute of ['label', 'purpose', 'description']) {
    if (args[attribute] === undefined) continue;
    if (typeof args[attribute] !== 'string') throw new Error(`${attribute} must be a string`);
    const span = propertyTag.spans[attribute];
    if (!span) throw new Error(`attribute ${attribute} is not present on the item`);
    changes.push({ start: span[0], end: span[1], value: encode(args[attribute]) });
  }
  if (!changes.length) throw new Error('nothing to change: pass label, purpose or description');

  let updated = source;
  for (const change of changes.sort((a, b) => b.start - a.start)) {
    updated = updated.slice(0, change.start) + change.value + updated.slice(change.end);
  }
  writeAtomic(propertiesFile, updated);
  return { file: propertiesFile, changed: changes.length };
}

function routineWrite(config, args) {
  assertStudioClosed('write a routine');
  const file = resolveItem(config, args.item);
  if (!file.endsWith('.item')) throw new Error('routine item must end with .item');
  const current = fs.readFileSync(file, 'utf8');
  if (isXmlText(current)) throw new Error(`not a source item (XML design): ${file}`);
  if (typeof args.source !== 'string') throw new Error('source is required (string)');
  writeAtomic(file, args.source);
  return { file, bytes: Buffer.byteLength(args.source) };
}

function summarizeItem(config, args) {
  const item = readItem(config, args.item, PUBLIC_GRAPH);
  const counts = {};
  for (const node of item.nodes) counts[node.component] = (counts[node.component] ?? 0) + 1;
  return {
    ...item,
    componentCount: item.nodes.length,
    components: counts,
    connectionCount: item.connections.length,
  };
}


const SECRET = /pass(word)?|secret|token|keytab|credential|private.?key/i;
const ITEM_REF = /^[A-Za-z0-9_.-]+$/;

function isSensitiveParameter(name, field) {
  return SECRET.test(name) || /password/i.test(field);
}

function publicParameterValue(value, name, field) {
  return value && isSensitiveParameter(name, field) ? '***' : value;
}

const PUBLIC_GRAPH = { parameterValue: publicParameterValue };

async function withWorkbenchRetry(send) {
  for (let attempt = 0; attempt < 30; attempt++) {
    const response = await send();
    if (response.ok || !/Workbench has not been created/.test(String(response.error ?? ''))) {
      return response;
    }
    await new Promise((resolve) => setTimeout(resolve, 2000));
  }
  return { ok: false, error: 'workbench did not appear within 60s' };
}

async function modelXml(config, args) {
  const source = args.source === 'saved' ? 'saved' : 'editor';
  if (source === 'saved') {
    const file = resolveItem(config, args.item);
    return { source, xml: fs.readFileSync(file, 'utf8'), id: args.item, label: null, version: null };
  }
  const ref = String(args.item ?? '').trim();
  if (!ITEM_REF.test(ref)) throw new Error(`unsafe item reference: ${ref}`);
  const response = await withWorkbenchRetry(() => guiRequest(config, `dump ${ref}`, 120_000));
  if (!response.ok) throw new Error(response.error ?? 'dump failed');
  return { source, xml: response.xml, id: response.id, label: response.label, version: response.version, revision: response.revision };
}

function contextGroups(graph) {
  return graph.contexts.map((context) => ({
    name: context.name,
    parameters: Object.entries(context.parameters).map(([name, value]) => {
      const detail = context.details?.[name] ?? {};
      const type = String(detail.type ?? '');
      const repositoryId = String(detail.repositoryContextId ?? '');
      return {
        name,
        type,
        source: repositoryId && repositoryId !== 'built-in' ? 'repository' : 'built-in',
        value: isSensitiveParameter(name, type) ? undefined : value,
        valueSet: value !== '',
      };
    }),
  }));
}


const NESTED_TYPE = /id_(Record|Object|List)|Struct|Array/i;
const NESTED_SQL = /\b(ARRAY|STRUCT)\s*</i;

async function designFor(config, ref) {
  let note = null;
  try {
    const live = await withWorkbenchRetry(() => guiRequest(config, `dump ${ref}`, 90_000));
    if (live.ok && /<node\s/.test(String(live.xml))) {
      return { xml: live.xml, source: 'editor', id: live.id, label: live.label, version: live.version, revision: live.revision, type: live.type ?? null, note };
    }
    note = live.ok
      ? 'live model returned item properties, not the design; using the saved .item'
      : `live model unavailable (${live.error}); using the saved .item`;
  } catch (error) {
    note = `live model unavailable (${error.message}); using the saved .item`;
  }
  const file = resolveItem(config, ref);
  return { xml: fs.readFileSync(file, 'utf8'), source: 'saved', id: ref, label: null, version: null, revision: null, type: null, note };
}


function declaredNames(text, sqlMode = false) {
  text = maskCode(text, sqlMode);
  const names = new Set();
  for (const match of text.matchAll(/\b(?:class|interface|enum)\s+([A-Za-z_]\w*)/g)) names.add(match[1]);
  for (const match of text.matchAll(/\b([A-Za-z_]\w*)\s+AS\s*\(/gi)) {
    names.add(sqlMode ? match[1].toLowerCase() : match[1]);
  }
  if (!sqlMode) {
  for (const match of text.matchAll(/(?:^|[\r\n])\s*(?:final\s+)?(?:(?:[a-z_][A-Za-z0-9_]*\.)*[A-Z][A-Za-z0-9_<>\[\],\. ]*|int|long|double|float|boolean|char|byte|short|var)\s+([a-z_][A-Za-z0-9_]*)\s*(?:=(?!=)|;)/g)) names.add(match[1]);
  }
  return names;
}

const BLANK = /[^\s\u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff"'`]/;

function hasContent(value) {
  return BLANK.test(String(value ?? ''));
}

function mentionsSymbol(text, name, caseInsensitive = false) {
  const flags = caseInsensitive ? 'i' : '';
  return new RegExp(`(?<![A-Za-z0-9_.])${name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}(?![A-Za-z0-9_])`, flags).test(text);
}

function tokenizeCode(text) {
  const tokens = [];
  const pattern = /[A-Za-z_$][\w$]*|\d+|\+\+|--|<<=|>>=|>>>=|[+\-*/%&|^]=|[<>=!]=|&&|\|\||[.(),;{}\[\]?:+\-*/%&|^<>=!~]/g;
  let match;
  while ((match = pattern.exec(text)) !== null) {
    tokens.push({ value: match[0], index: match.index });
  }
  return tokens;
}

const ASSIGN_OPS = new Set(['=', '+=', '-=', '*=', '/=', '%=', '&=', '|=', '^=', '<<=', '>>=', '>>>=']);

function fieldAccesses(text) {
  const tokens = tokenizeCode(text);
  const result = [];
  for (let index = 0; index < tokens.length; index++) {
    const token = tokens[index];
    if (token.value !== 'outputRow' && token.value !== 'output') continue;
    if (tokens[index - 1]?.value === '.') continue;
    let opens = 0;
    while (tokens[index - 1 - opens]?.value === '(') opens++;
    const caller = tokens[index - 2 - opens];
    if (opens > 0 && caller && /^[A-Za-z_$]/.test(caller.value)) opens = 0;
    let dot = index + 1;
    for (let close = 0; close < opens; close++) {
      if (tokens[dot]?.value !== ')') { opens = -1; break; }
      dot += 1;
    }
    if (opens < 0) continue;
    const fieldIndex = dot + 1;
    if (tokens[dot]?.value !== '.') continue;
    const field = tokens[fieldIndex];
    if (!field || !/^[A-Za-z_$]/.test(field.value)) continue;
    const next = tokens[fieldIndex + 1]?.value;
    if (next === '(') continue;
    const before = tokens[index - 1]?.value;
    const write = before === '++' || before === '--' || ASSIGN_OPS.has(next) || next === '++' || next === '--';
    result.push({ field: field.value, write });
  }
  return result;
}

function fieldsWritten(text) {
  return new Set(fieldAccesses(text).filter((entry) => entry.write).map((entry) => entry.field));
}

function fieldsRead(text) {
  return new Set(fieldAccesses(text).filter((entry) => !entry.write).map((entry) => entry.field));
}

function rootElementName(text) {
  const clean = String(text ?? '').replace(/<!--[\s\S]*?-->/g, '');
  const match = clean.match(/<([A-Za-z_][\w.:-]*)[\s/>]/);
  return match ? match[1].split(':').pop() : null;
}

function maskCode(text, sqlMode = false) {
  const out = text.split('');
  let state = 'code';
  for (let index = 0; index < text.length; index++) {
    const ch = text[index];
    const next = text[index + 1];
    if (state === 'code') {
      if (ch === '/' && next === '/') { out[index] = ' '; out[index + 1] = ' '; index++; state = 'line'; continue; }
      if (sqlMode && ch === '-' && next === '-') { out[index] = ' '; out[index + 1] = ' '; index++; state = 'line'; continue; }
      if (ch === '/' && next === '*') { out[index] = ' '; out[index + 1] = ' '; index++; state = 'block'; continue; }
      if (ch === '"' || ch === "'") { out[index] = ' '; state = ch === '"' ? 'str' : 'char'; continue; }
      if (sqlMode && ch === '`') { out[index] = ' '; state = 'backtick'; }
      continue;
    }
    if (state === 'line') {
      if (ch === '\n' || ch === '\r') { state = 'code'; continue; }
      out[index] = ' ';
      continue;
    }
    if (state === 'block') {
      if (ch === '*' && next === '/') { out[index] = ' '; out[index + 1] = ' '; index++; state = 'code'; continue; }
      if (ch !== '\n') out[index] = ' ';
      continue;
    }
    if (ch === '\\') {
      out[index] = ' ';
      if (index + 1 < text.length && text[index + 1] !== '\n') { out[index + 1] = ' '; index++; }
      continue;
    }
    if (state === 'backtick') {
      if (ch === '`') { out[index] = ' '; state = 'code'; }
      continue;
    }
    if ((state === 'str' && ch === '"') || (state === 'char' && ch === "'")) { out[index] = ' '; state = 'code'; continue; }
    if (ch !== '\n') out[index] = ' ';
  }
  return out.join('');
}

function applyBindings(text, bind, sqlMode = false) {
  const keys = Object.keys(bind || {}).sort((a, b) => b.length - a.length);
  if (!keys.length) return text;
  const pattern = new RegExp(`(?<![A-Za-z0-9_.])(${keys.map((key) => key.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('|')})(?![A-Za-z0-9_])`, 'g');
  const masked = maskCode(text, sqlMode);
  const matches = [...masked.matchAll(pattern)].filter((match) => {
    let index = match.index - 1;
    while (index >= 0 && /\s/.test(masked[index])) index--;
    return index < 0 || masked[index] !== '.';
  });
  let out = text;
  for (const match of matches.reverse()) {
    out = out.slice(0, match.index) + String(bind[match[1]]) + out.slice(match.index + match[0].length);
  }
  return out;
}

function fragmentSplit(lines, fragment, sqlMode = false) {
  const keep = Array.isArray(fragment.keep) ? movedIndexSet(fragment.keep) : null;
  const moved = Array.isArray(fragment.move) ? movedIndexSet(fragment.move) : null;
  const texts = fragment.texts && typeof fragment.texts === 'object' ? fragment.texts : null;
  if (texts) {
    if (typeof texts.source !== 'string' || typeof texts.joblet !== 'string') {
      return { error: 'texts needs source and joblet strings' };
    }
    if (keep || moved) return { error: 'pass texts or line ranges, not both' };
    const bind = fragment.bind && typeof fragment.bind === 'object' ? fragment.bind : {};
    const applyBind = (value) => applyBindings(value, bind, sqlMode);
    const keptText = texts.source;
    const movedText = applyBind(texts.joblet);
    const declaredKeptRaw = declaredNames(keptText, sqlMode);
    const declaredMovedRaw = declaredNames(movedText, sqlMode);
    const norm = (value) => (sqlMode ? value.toLowerCase() : value);
    const declaredKept = new Set([...declaredKeptRaw].map(norm));
    const declaredMoved = new Set([...declaredMovedRaw].map(norm));
    const maskedKept = maskCode(keptText, sqlMode);
    const maskedMoved = maskCode(movedText, sqlMode);
    const boundNames = new Set(Object.keys(bind).filter((key) => String(bind[key]) === key).map(norm));
    const unresolved = [...declaredKept].filter((name) => mentionsSymbol(maskedMoved, name, sqlMode)
      && !declaredMoved.has(name) && !boundNames.has(name));
    const reverse = [...declaredMoved].filter((name) => mentionsSymbol(maskedKept, name, sqlMode)
      && !declaredKept.has(name) && !boundNames.has(name));
    return {
      texts: true,
      movedLines: [], keptLines: [], bind, keptText, movedText, unresolved,
      reverseUnresolved: reverse, movedIndices: new Set(),
      keptCount: keptText.split('\n').length, movedCount: movedText.split('\n').length,
    };
  }
  if (keep && moved) return { error: 'pass keep or move, not both' };
  if (!keep && !moved) return { error: 'pass keep or move line ranges' };
  const isMoved = (line) => (moved ? moved.has(line) : !keep.has(line));
  const movedIndices = new Set();
  lines.forEach((_, index) => { if (isMoved(index + 1)) movedIndices.add(index + 1); });
  const movedLines = lines.filter((_, index) => isMoved(index + 1));
  const keptLines = lines.filter((_, index) => !isMoved(index + 1));
  if (!movedLines.length) return { error: 'no lines are moved' };
  if (!keptLines.length) return { error: 'no lines stay in the source' };
  const bind = fragment.bind && typeof fragment.bind === 'object' ? fragment.bind : {};
  const applyBind = (value) => applyBindings(value, bind, sqlMode);
  const keptText = keptLines.join('\n');
  const movedText = applyBind(movedLines.join('\n'));
  const norm = (value) => (sqlMode ? value.toLowerCase() : value);
  const declaredKept = new Set([...declaredNames(keptText, sqlMode)].map(norm));
  const declaredMoved = new Set([...declaredNames(movedText, sqlMode)].map(norm));
  const maskedKept = maskCode(keptText, sqlMode);
  const maskedMoved = maskCode(movedText, sqlMode);
  const boundNames = new Set(Object.keys(bind).filter((key) => String(bind[key]) === key).map(norm));
  const unresolved = [...declaredKept].filter((name) => mentionsSymbol(maskedMoved, name, sqlMode)
    && !declaredMoved.has(name) && !boundNames.has(name));
  const reverse = [...declaredMoved].filter((name) => mentionsSymbol(maskedKept, name, sqlMode)
    && !declaredKept.has(name) && !boundNames.has(name));
  return {
    movedLines, keptLines, bind, keptText, movedText, unresolved, movedIndices,
    reverseUnresolved: reverse,
    keptCount: keptLines.length, movedCount: movedLines.length,
  };
}

function schemaOf(graph, nodeId, connector, connectionName) {
  const node = graph.nodes.find((candidate) => candidate.id === nodeId);
  if (!node) return [];
  const tables = node.metadata.filter((table) => !connector || table.connector === connector);
  const table = (connectionName && tables.find((candidate) => candidate.name === connectionName))
    || tables.find((candidate) => candidate.name === nodeId)
    || tables[0];
  return table ? table.columns : [];
}

function javaRefs(graph, selection) {
  const refs = [];
  const seen = new Set();
  for (const node of graph.nodes) {
    for (const [name, value] of Object.entries(node.parameters)) {
      if (name === 'COMMENT' || name === 'HELP') continue;
      let text = String(value ?? '');
      if (name === 'CLASS_CODE' || name === 'CODE') {
        text = text.split('\n').filter((line) => !line.trim().startsWith('//')).join('\n');
      }
      for (const match of text.matchAll(/\b((?:output)?rdd_[A-Za-z0-9_]+|RecordOut_[A-Za-z0-9_]+)\b/g)) {
        const symbol = match[1];
        if (/_cid$/.test(symbol)) continue;
        const key = `${node.id}|${symbol}`;
        if (seen.has(key)) continue;
        seen.add(key);
        refs.push({
          symbol,
          inNode: node.id,
          insideSelection: selection.has(node.id),
          kind: symbol.startsWith('rdd_') ? 'rdd' : 'RecordOut',
          parameter: name,
        });
      }
    }
  }
  return refs;
}

function nestedFindings(graph, selection, boundary) {
  const locations = [];
  for (const node of graph.nodes) {
    for (const [name, value] of Object.entries(node.parameters)) {
      const text = String(value ?? '');
      if (!NESTED_SQL.test(text)) continue;
      const tokens = [...text.matchAll(/\b(ARRAY\s*<|STRUCT\s*<)/gi)].map((m) => m[1]);
      locations.push({
        node: node.id,
        parameter: name,
        insideSelection: selection.has(node.id),
        tokens: [...new Set(tokens)],
        hasOutputs: /\boutputs\b/.test(text),
        excerpt: text.replace(/\s+/g, ' ').slice(0, 240),
      });
    }
  }
  const boundaryColumns = [];
  for (const edge of [...boundary.inputs, ...boundary.outputs]) {
    for (const column of edge.schema) {
      if (NESTED_TYPE.test(column.type) || NESTED_TYPE.test(column.name)) {
        boundaryColumns.push({ edge: `${edge.from}->${edge.to}`, column });
      }
    }
  }
  return { locations, boundaryColumns };
}

function sqlViews(graph, selection) {
  const views = [];
  for (const node of graph.nodes) {
    if (!/tSqlRow|tSql/i.test(node.component)) continue;
    const query = String(node.parameters.SQL_QUERY ?? node.parameters.QUERY ?? '');
    if (!query) continue;
    const incoming = graph.connections.filter((edge) => edge.to === node.id);
    const ctes = new Set([...query.matchAll(/(?:with|,)\s+([A-Za-z_][\w]*)\s+as\s*\(/gi)].map((m) => m[1].toLowerCase()));
    const fromTargets = [...query.matchAll(/\bfrom\s+([A-Za-z_][\w.]*)/gi)].map((m) => m[1]);
    const view = fromTargets.find((name) => !ctes.has(name.toLowerCase())) ?? null;
    views.push({
      node: node.id,
      insideSelection: selection.has(node.id),
      incomingFrom: incoming.map((edge) => edge.from),
      view,
      fromTargets,
      ctes: [...ctes],
    });
  }
  return views;
}


function splitLines(text) {
  return String(text ?? '').split('\n');
}

function declaredVars(lines) {
  const found = new Map();
  lines.forEach((line, index) => {
    const match = line.match(/^\s*(?:final\s+)?[A-Za-z_][\w<>\[\], .?]*\s+([A-Za-z_]\w*)\s*=/);
    if (match) found.set(match[1], index + 1);
  });
  return found;
}

function producedColumns(lines) {
  const columns = new Set();
  for (const line of lines) {
    const match = line.match(/result\.([A-Za-z_]\w*)\s*=/);
    if (match) columns.add(match[1]);
  }
  return [...columns];
}

function sideDependencies(movedLines, keptLines) {
  const movedVars = declaredVars(movedLines);
  const keptVars = declaredVars(keptLines);
  const problems = [];
  for (const [name, declaredAt] of movedVars) {
    const usedInKept = keptLines.some((line) => new RegExp(`\\b${name}\\b`).test(line));
    if (usedInKept) problems.push({ variable: name, declaredInMovedAt: declaredAt, usedInKept: true });
  }
  for (const [name, declaredAt] of keptVars) {
    const usedInMoved = movedLines.some((line) => new RegExp(`\\b${name}\\b`).test(line));
    if (usedInMoved) problems.push({ variable: name, declaredInKeptAt: declaredAt, usedInMoved: true });
  }
  return problems;
}

function movedIndexSet(ranges) {
  const set = new Set();
  for (const range of ranges) {
    const from = Math.max(1, Number(range[0]));
    const to = Math.max(from, Number(range[1]));
    for (let line = from; line <= to; line++) set.add(line);
  }
  return set;
}

function nestedColumns(columns) {
  return columns.filter((column) => /ARRAY\s*<|STRUCT\s*<|id_(Record|Object|List)/i.test(String(column.type ?? column)));
}


function lineStarts(lines) {
  const starts = [0];
  let offset = 0;
  for (const line of lines) {
    offset += line.length + 1;
    starts.push(offset);
  }
  return starts;
}

function lineOf(starts, offset) {
  let low = 0;
  let high = starts.length - 1;
  while (low < high) {
    const mid = (low + high + 1) >> 1;
    if (starts[mid] <= offset) low = mid; else high = mid - 1;
  }
  return low + 1;
}

function sqlCtes(lines) {
  const text = lines.join('\n');
  const starts = lineStarts(lines);
  const withMatch = /\bwith\b/i.exec(text);
  if (!withMatch) return { ctes: [], inputView: null, contextRefs: [] };
  let i = withMatch.index + withMatch[0].length;
  const ctes = [];
  const skip = () => { while (i < text.length && /\s/.test(text[i])) i++; };
  while (true) {
    skip();
    const nameMatch = /^[A-Za-z_][\w]*/.exec(text.slice(i));
    if (!nameMatch) break;
    const name = nameMatch[0];
    i += name.length;
    skip();
    if (!/^as\b/i.test(text.slice(i))) break;
    i += 2;
    skip();
    if (text[i] !== '(') break;
    const start = i;
    let depth = 0;
    let j = i;
    while (j < text.length) {
      const ch = text[j];
      if (ch === "'") { j++; while (j < text.length && text[j] !== "'") j++; }
      else if (ch === '"') { j++; while (j < text.length && text[j] !== '"') j++; }
      else if (ch === '(') depth++;
      else if (ch === ')') { depth--; if (depth === 0) break; }
      j++;
    }
    ctes.push({ name, start, end: j, startLine: lineOf(starts, start), endLine: lineOf(starts, j) });
    i = j + 1;
    skip();
    if (text[i] === ',') { i++; continue; }
    break;
  }
  const tailStart = i;
  const names = new Set(ctes.map((cte) => cte.name.toLowerCase()));
  const referencesOf = (body) => [...body.matchAll(/\b(?:from|join)\s+([A-Za-z_][\w]*)/gi)]
    .map((match) => match[1]).filter((name) => names.has(name.toLowerCase()));
  const inputs = [];
  for (const cte of ctes) {
    cte.references = referencesOf(text.slice(cte.start, cte.end));
    for (const ref of cte.references) inputs.push({ from: cte.name, to: ref });
  }
  const tail = text.slice(tailStart);
  const tailRefs = referencesOf(tail);
  for (const ref of tailRefs) inputs.push({ from: 'result', to: ref });
  const nonCte = [...text.matchAll(/\b(?:from|join)\s+([A-Za-z_][\w]*)/gi)]
    .map((match) => match[1]).filter((name) => !names.has(name.toLowerCase()));
  const contextRefs = [...new Set([...text.matchAll(/context\.([A-Za-z_][\w]*)/g)].map((m) => m[1]))];
  return { ctes, tailStartLine: lineOf(starts, tailStart), inputs, nonCteInputs: [...new Set(nonCte)], contextRefs };
}

const COMMON_ITEM = {
  type: 'object',
  properties: {
    item: { type: 'string', description: 'Item reference: absolute path, workspace-relative path, id (process/Folder/Name_0.1), name or label' },
  },
  required: ['item'],
};

export const tools = [
  {
    name: 'projects',
    description: 'List Talend projects found in the workspace, with item counts.',
    inputSchema: { type: 'object', properties: {} },
    handler: (config) => {
      const items = listItems(config);
      const projects = discoverProjects(config).map((project) => ({
        ...project,
        items: items.filter((item) => item.project === project.name).length,
      }));
      return { workspace: config.workspace, projects };
    },
  },
  {
    name: 'items_search',
    description: 'Search jobs, joblets, routes, routines, contexts and test cases by text, type or repository path. Excludes temp/ and workspace caches.',
    inputSchema: {
      type: 'object',
      properties: {
        query: { type: 'string', description: 'Case-insensitive substring over id, label, display name and repository path' },
        type: { type: 'string', description: 'Exact item type, e.g. Job, Spark Job, Joblet, Route, Routine, Repository Context, Test Case' },
        path: { type: 'string', description: 'Repository path prefix, e.g. process/Examples' },
        project: { type: 'string' },
        limit: { type: 'number', default: 50 },
      },
    },
    handler: (config, args) => searchItems(config, args),
  },
  {
    name: 'item_get',
    description: 'Read one item: metadata, component counts, contexts and graph summary. Routines return their Java source.',
    inputSchema: COMMON_ITEM,
    handler: summarizeItem,
  },
  {
    name: 'job_graph',
    description: 'Return the graph of a Job, Route or Joblet: nodes with parameters, connections and local contexts.',
    inputSchema: COMMON_ITEM,
    handler: (config, args) => {
      const item = readItem(config, args.item, PUBLIC_GRAPH);
      return {
        id: item.id,
        type: item.type,
        nodes: item.nodes,
        connections: item.connections,
        contexts: item.contexts,
      };
    },
  },
  {
    name: 'contexts',
    description: 'List repository context definitions and their parameter names. Without a name, lists all groups.',
    inputSchema: {
      type: 'object',
      properties: {
        project: { type: 'string' },
        name: { type: 'string', description: 'Context item name, e.g. ExampleContext' },
      },
    },
    handler: (config, args) => listContexts(config, args),
  },
  {
    name: 'routine_get',
    description: 'Return the Java source of a Routine item.',
    inputSchema: COMMON_ITEM,
    handler: (config, args) => {
      const item = readItem(config, args.item);
      if (item.kind !== 'source') throw new Error(`not a routine source item: ${args.item}`);
      return { id: item.id, name: item.name, version: item.version, file: item.file, source: item.source };
    },
  },
  {
    name: 'deps',
    description: 'List item references found in one item, resolved to files. Heuristic: follows .item href links.',
    inputSchema: COMMON_ITEM,
    handler: (config, args) => ({ item: args.item, references: itemDependencies(config, args.item) }),
  },
  {
    name: 'item_diff',
    description: 'git diff of one item against a revision.',
    inputSchema: {
      type: 'object',
      properties: {
        item: { type: 'string' },
        rev: { type: 'string', default: 'HEAD' },
      },
      required: ['item'],
    },
    handler: (config, args) => itemDiff(config, args.item, args.rev ?? 'HEAD'),
  },
  {
    name: 'gui_ping',
    description: 'Check the bridge inside the open Studio: product, workspace, pid. Fails when Studio is closed or the plugin is not installed.',
    inputSchema: { type: 'object', properties: {} },
    handler: (config) => guiRequest(config, 'ping'),
  },
  {
    name: 'gui_projects',
    description: 'List projects from the live Studio session (repository model, not files).',
    inputSchema: { type: 'object', properties: {} },
    handler: (config) => guiRequest(config, 'projects'),
  },
  {
    name: 'gui_items',
    description: 'List items from the live Studio repository model. Sees the session state, not just files on disk; filter client-side by text, type or path.',
    inputSchema: {
      type: 'object',
      properties: {
        query: { type: 'string', description: 'Case-insensitive substring over label and path' },
        type: { type: 'string', description: 'Repository type, e.g. PROCESS, JOBLET, ROUTINES, CONTEXT' },
        limit: { type: 'number', default: 200 },
      },
    },
    handler: async (config, args) => {
      const response = await guiRequest(config, 'items', 120_000);
      if (!response.ok) return response;
      const query = String(args.query ?? '').toLowerCase();
      const type = args.type ? String(args.type).toUpperCase() : null;
      let items = response.items ?? [];
      if (type) items = items.filter((item) => item.type.toUpperCase().includes(type));
      if (query) {
        items = items.filter((item) =>
          `${item.label} ${item.path}`.toLowerCase().includes(query));
      }
      const limit = Math.min(Number(args.limit ?? 200), 2000);
      return { ok: true, total: items.length, items: items.slice(0, limit) };
    },
  },
  {
    name: 'gui_login',
    description: 'Log the running Studio into its last local project without dialogs. Use after a restart, before item or editor tools.',
    inputSchema: { type: 'object', properties: {} },
    handler: async (config) => {
      let response;
      // Right after startup the workbench may not exist yet, so the first
      // attempts report ok:false with a null project.
      for (let attempt = 0; attempt < 30; attempt++) {
        response = await guiRequest(config, 'login', 180_000);
        if (response.ok && response.current) return response;
        await new Promise((resolve) => setTimeout(resolve, 2000));
      }
      return response;
    },
  },
  {
    name: 'gui_open',
    description: 'Open a job, route or joblet design in the running Studio by label or id. Returns the opened editor title.',
    inputSchema: {
      type: 'object',
      properties: {
        item: { type: 'string', description: 'Item label or id, e.g. J_Example' },
      },
      required: ['item'],
    },
    handler: async (config, args) => {
      const item = String(args.item ?? '').trim();
      if (!/^[A-Za-z0-9_.-]+$/.test(item)) throw new Error(`unsafe item reference: ${item}`);
      // Right after startup the project can be logged in before the workbench
      // window exists; open would fail until then.
      for (let attempt = 0; attempt < 30; attempt++) {
        const response = await guiRequest(config, `open ${item}`, 180_000);
        if (response.ok || !/Workbench has not been created/.test(String(response.error ?? ''))) {
          return response;
        }
        await new Promise((resolve) => setTimeout(resolve, 2000));
      }
      return { ok: false, error: 'workbench did not appear within 60s' };
    },
  },
  {
    name: 'gui_job_graph',
    description: 'Graph of a job from the live Studio model (default) or the saved file: nodes, ports with schema columns, connections, context groups. Secrets are masked.',
    inputSchema: {
      type: 'object',
      properties: {
        item: { type: 'string' },
        source: { type: 'string', enum: ['editor', 'saved'], description: 'editor = live model including unsaved edits; saved = file on disk' },
        select: { type: 'string', description: 'Return only nodes matching this id/label/component, plus their connections' },
        detail: { type: 'string', enum: ['summary', 'full'], default: 'summary' },
      },
      required: ['item'],
    },
    handler: async (config, args) => {
      const model = await modelXml(config, args);
      const graph = parseGraph(model.xml, PUBLIC_GRAPH);
      const detail = args.detail === 'full' ? 'full' : 'summary';
      let nodes = graph.nodes;
      let connections = graph.connections;
      const select = args.select ? String(args.select) : '';
      if (select) {
        nodes = graph.nodes.filter((node) =>
          node.id === select || node.label === select || String(node.component).includes(select));
        const ids = new Set(nodes.map((node) => node.id));
        connections = connections.filter((edge) => ids.has(edge.from) || ids.has(edge.to));
      }
      return {
        source: model.source,
        id: model.id,
        label: model.label,
        version: model.version,
        revision: model.revision ?? null,
        detail,
        nodes: nodes.map((node) => (detail === 'full' ? node : {
          id: node.id,
          component: node.component,
          label: node.label,
          posX: node.posX,
          posY: node.posY,
          ports: node.metadata.map((table) => ({
            connector: table.connector,
            name: table.name,
            columns: table.columns.length,
          })),
        })),
        connections: connections.map((edge) => ({ ...edge, uniqueName: edge.parameters.UNIQUE_NAME ?? null })),
        contexts: graph.contexts.map((context) => ({
          name: context.name,
          parameters: Object.keys(context.parameters).length,
        })),
      };
    },
  },
  {
    name: 'gui_contexts',
    description: 'Context groups of a job from the live model or saved file: parameter names, types, source (built-in or Repository Context) and values. Password-like values are omitted.',
    inputSchema: {
      type: 'object',
      properties: {
        item: { type: 'string' },
        source: { type: 'string', enum: ['editor', 'saved'], default: 'editor' },
      },
      required: ['item'],
    },
    handler: async (config, args) => {
      const model = await modelXml(config, args);
      const graph = parseGraph(model.xml);
      return {
        source: model.source,
        id: model.id,
        label: model.label,
        version: model.version,
        groups: contextGroups(graph),
      };
    },
  },
  {
    name: 'gui_params',
    description: 'Component parameters from the live model or saved file. One node by UNIQUE_NAME/component, or all nodes. Distinguishes literals from context.* references; secrets masked.',
    inputSchema: {
      type: 'object',
      properties: {
        item: { type: 'string' },
        node: { type: 'string', description: 'UNIQUE_NAME or component name; omit for all nodes' },
        source: { type: 'string', enum: ['editor', 'saved'], default: 'editor' },
      },
      required: ['item'],
    },
    handler: async (config, args) => {
      const model = await modelXml(config, args);
      const graph = parseGraph(model.xml);
      const wanted = args.node ? String(args.node) : '';
      let selected = graph.nodes;
      if (wanted) {
        selected = graph.nodes.filter((node) => node.id === wanted || node.component === wanted);
        if (!selected.length) throw new Error(`node not found: ${wanted}`);
        if (selected.length > 1) throw new Error(`node reference is ambiguous: ${selected.map((node) => node.id).join(', ')}`);
      }
      return {
        source: model.source,
        id: model.id,
        nodes: selected.map((node) => ({
          id: publicParameterValue(node.id, 'UNIQUE_NAME', node.parameterFields.UNIQUE_NAME),
          component: node.component,
          label: publicParameterValue(node.label, 'LABEL', node.parameterFields.LABEL),
          parameters: Object.entries(node.parameters)
            .filter(([name]) => !/^(UNIQUE_NAME|COMPONENT_NAME|VERSION|FAMILY|HELP|CONNECTION_FORMAT|START|STARTABLE|END_OF_FLOW|SUBTREE_START)$/.test(name))
            .map(([name, value]) => {
              const field = node.parameterFields[name] ?? '';
              return { name, field, value: publicParameterValue(value, name, field), isContext: /^context\./.test(value) };
            }),
        })),
      };
    },
  },
  {
    name: 'gui_close',
    description: 'Close every editor of one item in the running Studio. Needed before write operations, which refuse to touch an item with an open editor.',
    inputSchema: { type: 'object', properties: { item: { type: 'string' } }, required: ['item'] },
    handler: (config, args) => {
      const item = String(args.item ?? '').trim();
      if (!ITEM_REF.test(item)) throw new Error(`unsafe item reference: ${item}`);
      return withWorkbenchRetry(() => guiRequest(config, `close ${item}`, 120_000));
    },
  },
  {
    name: 'gui_extract_plan',
    description: 'Dry-run plan for extracting a subgraph out of a Job or Spark Joblet. Returns boundary input/output schemas, the rewire plan, symbols that must be rebound by hand (rdd_*, RecordOut_*, tSqlRow view), and an explicit limitation when a nested schema would have to cross a FLOW port. Never writes.',
    inputSchema: {
      type: 'object',
      properties: {
        item: { type: 'string' },
        nodeIds: { type: 'array', items: { type: 'string' }, description: 'UNIQUE_NAMEs to extract' },
        select: { type: 'string', description: 'Substring match over node id/component when nodeIds is omitted' },
        allowUnknownSchemas: { type: 'boolean', default: false, description: 'Allow extraction when a boundary port has no schema (joblet inputs)' },
        source: { type: 'string', enum: ['editor', 'saved'] },
      },
      required: ['item'],
    },
    handler: async (config, args) => {
      const model = args._xml
        ? { xml: args._xml, source: 'editor', id: args.item, label: null, version: null, revision: args._revision ?? null, note: null }
        : await designFor(config, args.item);
      const graph = parseGraph(model.xml);
      if (!graph.nodes.length) throw new Error('no nodes in the design');
      const isJoblet = rootElementName(model.xml) === 'JobletProcess' || /\/joblets(_spark)?\//i.test(String(model.id));
      const wanted = Array.isArray(args.nodeIds) ? args.nodeIds.map(String) : [];
      let selected = graph.nodes;
      if (wanted.length) {
        const missing = wanted.filter((id) => !graph.nodes.some((node) => node.id === id));
        if (missing.length) throw new Error(`nodes not found: ${missing.join(', ')}`);
        selected = graph.nodes.filter((node) => wanted.includes(node.id));
      } else if (args.select) {
        const needle = String(args.select);
        selected = graph.nodes.filter((node) =>
          String(node.id).includes(needle) || String(node.component).includes(needle));
      }
      if (!selected.length) {
        throw new Error('selection is empty; pass nodeIds or select');
      }
      if (selected.length === graph.nodes.length) {
        throw new Error('selection equals the whole design; nothing to extract');
      }
      const ids = new Set(selected.map((node) => node.id));
      const boundary = { inputs: [], outputs: [] };
      for (const edge of graph.connections) {
        if (ids.has(edge.to) && !ids.has(edge.from)) {
          const schema = schemaOf(graph, edge.from, edge.connector, edge.metaname || edge.label);
          boundary.inputs.push({
            from: edge.from,
            to: edge.to,
            connector: edge.connector,
            label: edge.label,
            metaname: edge.metaname ?? '',
            schema,
            schemaSource: schema.length ? 'source-node' : 'joblet-input (schema comes from the caller)',
          });
        }
        if (ids.has(edge.from) && !ids.has(edge.to)) {
          boundary.outputs.push({ from: edge.from, to: edge.to, connector: edge.connector, label: edge.label, metaname: edge.metaname ?? '', schema: schemaOf(graph, edge.from, edge.connector, edge.metaname || edge.label) });
        }
      }
      const fragments = Array.isArray(args.fragments) ? args.fragments : [];
      const splitPlan = [];
      const splitProblems = [];
      for (const fragment of fragments) {
        const node = graph.nodes.find((candidate) => candidate.id === fragment.node);
        if (!node) throw new Error(`fragment node not found: ${fragment.node}`);
        const parameterName = node.parameters.CODE !== undefined ? 'CODE' : (node.parameters.SQL_QUERY !== undefined ? 'SQL_QUERY' : null);
        if (!parameterName) throw new Error(`node ${node.id} has no CODE or SQL_QUERY to split`);
        const rawValue = String(node.parameters[parameterName] ?? '');
        const trimmed = rawValue.trim();
        const wrapped = parameterName === 'SQL_QUERY'
          && trimmed.startsWith('"') && trimmed.endsWith('"') && trimmed.length > 1;
        const firstQuote = wrapped ? rawValue.indexOf('"') : -1;
        const lastQuote = wrapped ? rawValue.lastIndexOf('"') : -1;
        const quotedSql = firstQuote >= 0 && lastQuote > firstQuote;
        const sqlBody = quotedSql
          ? rawValue.slice(0, firstQuote) + rawValue.slice(firstQuote + 1, lastQuote) + rawValue.slice(lastQuote + 1)
          : rawValue;
        const lines = splitLines(sqlBody);
        const split = fragmentSplit(lines, fragment, parameterName === 'SQL_QUERY');
        if (split.error) {
          splitProblems.push({ kind: 'fragment', node: node.id, parameter: parameterName, detail: split.error });
          continue;
        }
        const bindNames = Object.keys(split.bind);
        const problems = [];
        for (const name of split.unresolved) {
          splitProblems.push({ kind: 'unresolved', node: node.id, parameter: parameterName, variable: name,
            detail: `${name} is declared on the kept side and used in the moved code; bind it explicitly` });
        }
        for (const name of split.reverseUnresolved ?? []) {
          splitProblems.push({ kind: 'unresolved', node: node.id, parameter: parameterName, variable: name,
            detail: `${name} is declared in the moved code and used by the kept code; bind it explicitly` });
        }
        let sql = null;
        if (parameterName === 'SQL_QUERY' && !split.texts) {
          const sqlLines = splitLines(String(node.parameters.SQL_QUERY || '').replace(/^"|"$/g, ''));
          sql = sqlCtes(sqlLines);
          const moved = split.movedIndices;
          const overlaps = (startLine, endLine) => {
            for (let line = startLine; line <= endLine; line++) if (moved.has(line)) return true;
            return false;
          };
          const fullyMoved = (startLine, endLine) => {
            for (let line = startLine; line <= endLine; line++) if (!moved.has(line)) return false;
            return true;
          };
          const movedCtes = sql.ctes.filter((cte) => overlaps(cte.startLine, cte.endLine));
          const keptCtes = sql.ctes.filter((cte) => !movedCtes.includes(cte));
          const movedNames = new Set(movedCtes.map((cte) => cte.name));
          const keptNames = new Set(keptCtes.map((cte) => cte.name));
          for (const edge of sql.inputs ?? []) {
            if (edge.from === 'result' || edge.to === 'result') continue;
            const fromMoved = movedNames.has(edge.from);
            const toMoved = movedNames.has(edge.to);
            const fromKept = keptNames.has(edge.from);
            const toKept = keptNames.has(edge.to);
            const bound = bindNames.includes(edge.from) || bindNames.includes(edge.to);
            if (!bound && ((fromKept && toMoved) || (fromMoved && toKept))) {
              splitProblems.push({ kind: 'sql-cte', node: node.id, from: edge.from, to: edge.to,
                detail: `${edge.from} references ${edge.to} across the split` });
            }
          }
          sql = {
            ...sql,
            movedCtes: movedCtes.map((cte) => ({
              name: cte.name,
              startLine: cte.startLine,
              endLine: cte.endLine,
              fullyMoved: fullyMoved(cte.startLine, cte.endLine),
            })),
            keptCtes: keptCtes.map((cte) => cte.name),
          };
        }
        if (!hasContent(split.keptText) || !hasContent(split.movedText)) {
          splitProblems.push({ kind: 'fragment', node: node.id, parameter: parameterName,
            detail: 'both kept and moved halves must be non-empty' });
        }
        splitPlan.push({
          node: node.id,
          sql,
          component: node.component,
          parameter: parameterName,
          totalLines: lines.length,
          movedLines: split.movedCount,
          keptLines: split.keptCount,
          movedColumns: producedColumns(split.movedLines),
          keptColumns: producedColumns(split.keptLines),
          bind: split.bind,
          unresolved: split.unresolved,
          sourceCode: quotedSql ? `"${split.keptText}"` : split.keptText,
          jobletCode: quotedSql ? `"${split.movedText}"` : split.movedText,
          crossDependencies: problems,
        });
      }
      const proposedPorts = args.ports || null;
      const portColumnsOf = (value) => {
        if (Array.isArray(value)) return value;
        return value && Array.isArray(value.columns) ? value.columns : [];
      };
      const nestedPorts = proposedPorts
        ? [...portColumnsOf(proposedPorts.input), ...portColumnsOf(proposedPorts.output)].filter((column) =>
          /ARRAY\s*<|STRUCT\s*<|id_(Record|Object|List)/i.test(String(column.type ?? column.name ?? column)))
        : [];
      const blockerDetails = [];
      const unresolved = splitProblems.filter((entry) => entry.kind === 'unresolved');
      if (unresolved.length) {
        blockerDetails.push({ kind: 'unresolved',
          message: `unresolved cross-side references: ${unresolved.map((entry) => entry.variable).join(', ')}` });
      }
      const fragmentErrors = splitProblems.filter((entry) => entry.kind === 'fragment');
      for (const entry of fragmentErrors) {
        blockerDetails.push({ kind: 'fragment', message: `${entry.node}: ${entry.detail}` });
      }
      const javaProblems = splitProblems.filter((entry) => entry.kind !== 'sql-cte'
        && entry.kind !== 'unresolved' && entry.kind !== 'fragment');
      if (javaProblems.length) {
        blockerDetails.push({ kind: 'semantic',
          message: `cross-side references: ${javaProblems.map((entry) => entry.variable).join(', ')}` });
      }
      if (nestedPorts.length) {
        blockerDetails.push({ kind: 'structural',
          message: `nested type on a proposed port: ${nestedPorts.map((c) => c.name || c).join(', ')}` });
      }
      const blockers = blockerDetails.map((entry) => entry.message);
      const refs = javaRefs(graph, ids);
      const views = sqlViews(graph, ids);
      const labelHint = (model.label || String(model.id).split('/').pop().replace(/_\d+(\.\d+)?$/, '') || '').trim();
      const instancePrefix = (() => {
        if (!labelHint) return null;
        const text = [...refs.map((entry) => entry.symbol), ...views.map((entry) => entry.view || '')].join(' ');
        const match = text.match(new RegExp(`${labelHint.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}_(\\d+)`));
        return match ? `${labelHint}_${match[1]}` : null;
      })();
      const nested = nestedFindings(graph, ids, boundary);
      const crossNested = nested.boundaryColumns.length > 0;
      const unknownSchemas = [...boundary.inputs, ...boundary.outputs]
        .filter((edge) => !edge.schema || edge.schema.length === 0);
      const unknownAllowed = args.allowUnknownSchemas === true;
      const limitation = crossNested
        ? `nested schema on a FLOW boundary: ${nested.boundaryColumns.map((entry) => `${entry.edge}:${entry.column.name}`).join(', ')}`
        : unknownSchemas.length && !unknownAllowed
          ? `boundary schema unknown on ${unknownSchemas.map((edge) => `${edge.from}->${edge.to}`).join(', ')}`
          : null;
      const insideNested = nested.locations.filter((entry) => entry.insideSelection);
      const rewire = [];
      for (const edge of boundary.inputs) {
        rewire.push(`input: ${edge.from} -> new joblet input port -> ${edge.to} (${edge.connector}, ${edge.label})`);
      }
      for (const edge of boundary.outputs) {
        rewire.push(`output: ${edge.from} -> new joblet output port -> ${edge.to} (${edge.connector}, ${edge.label})`);
      }
      for (const node of selected) {
        if (isJoblet && /^tJoblet(Input|Output)/i.test(node.component)) {
          rewire.push(`remove boundary element ${node.id} (${node.component}) and re-create it on the new joblet`);
        }
      }
      if (instancePrefix) {
        rewire.push(`keep the joblet instance prefix ${instancePrefix} (or rewrite every rdd_/RecordOut_/SQL view name that carries it)`);
      }
      for (const ref of refs.filter((entry) => entry.insideSelection)) {
        rewire.push(`rebind ${ref.symbol} in ${ref.inNode}.${ref.parameter}`);
      }
      for (const view of views.filter((entry) => entry.insideSelection)) {
        rewire.push(`rebind SQL view in ${view.node} (incoming: ${view.incomingFrom.join(', ') || 'none'})`);
      }
      return {
        dryRun: true,
        applied: false,
        item: model.id,
        label: model.label,
        kind: isJoblet ? 'spark-joblet' : 'job',
        source: model.source,
        revision: model.revision,
        note: model.note,
        selection: selected.map((node) => ({ id: node.id, component: node.component })),
        boundary,
        rewire,
        manualRebind: {
          rdd: refs.filter((entry) => entry.kind === 'rdd'),
          recordOut: refs.filter((entry) => entry.kind === 'RecordOut'),
          sqlViews: views,
        },
        jobletInstance: instancePrefix,
        split: { fragments: splitPlan, problems: splitProblems, proposedPorts, nestedPorts, blockers, blockerDetails },
        nested: { ...nested, onFlowBoundary: crossNested },
        canExtract: limitation === null,
        limitation,
        nestedInsideSelection: insideNested,
      };
    },
  },
  {
    name: 'gui_apply_changes',
    description: 'Validate and apply context or component-parameter changes through the live Studio model. dryRun (default) returns the diff only. Refuses when any target has an open editor, a version mismatch, or an unknown parameter; saves nothing on validation failure.',
    inputSchema: {
      type: 'object',
      properties: {
        dryRun: { type: 'boolean', default: true },
        confirm: { type: 'boolean', default: false, description: 'Required together with dryRun:false; the bridge refuses writes otherwise' },
        items: {
          type: 'array',
          items: {
            type: 'object',
            properties: {
              item: { type: 'string' },
              expectedVersion: { type: 'string' },
              expectedRevision: { type: 'string', description: 'Revision from gui_job_graph; refuse changes if the Job or Spark Joblet has changed' },
              ops: {
                type: 'array',
                items: {
                  type: 'object',
                  properties: {
                    kind: { type: 'string', enum: ['ctx', 'ctxAdd', 'ctxRemove', 'param'] },
                    group: { type: 'string', description: 'Context group; default: the first group' },
                    node: { type: 'string', description: 'Component UNIQUE_NAME for param ops' },
                    name: { type: 'string' },
                    type: { type: 'string', description: 'Taled type for ctxAdd, e.g. id_String' },
                    value: { type: 'string' },
                  },
                  required: ['kind', 'name'],
                  if: { properties: { kind: { const: 'param' } } },
                  then: { required: ['node', 'value'] },
                },
              },
            },
            required: ['item', 'ops'],
          },
        },
      },
      required: ['items'],
    },
    handler: (config, args) => {
      if (Array.isArray(args.items) && args.items.some((entry) => Array.isArray(entry?.ops)
        && entry.ops.some((op) => op?.kind === 'param' && op.name === 'UNIQUE_NAME'))) {
        return { ok: false, applied: false, error: 'use gui_edit_job_graph to rename a component safely' };
      }
      const plan = { dryRun: args.dryRun !== false, confirm: args.confirm === true, items: args.items ?? [] };
      return withWorkbenchRetry(() => guiRequest(config, `apply ${JSON.stringify(plan)}`, 300_000));
    },
  },
  {
    name: 'gui_poms',
    description: 'Regenerate Maven POMs for one job in the live Studio without building it. Use when profiles are missing and the build falls back to temp_job_pom.',
    inputSchema: {
      type: 'object',
      properties: {
        item: { type: 'string' },
        context: { type: 'string' },
        timeoutSec: { type: 'number', default: 600 },
      },
      required: ['item'],
    },
    handler: (config, args) => {
      const item = String(args.item ?? '').trim();
      if (!ITEM_REF.test(item)) throw new Error(`unsafe item reference: ${item}`);
      const context = args.context ? String(args.context).trim() : '';
      if (context && !ITEM_REF.test(context)) throw new Error(`unsafe context: ${context}`);
      const timeoutMs = Math.min(Number(args.timeoutSec ?? 600), 3600) * 1000;
      return withWorkbenchRetry(() => guiRequest(config, `poms ${item}${context ? ` ${context}` : ''}`, timeoutMs));
    },
  },
  {
    name: 'gui_create_job',
    description: 'Preview or create a new root Job (0.1) in the current Studio project. Nodes and links are ordered: Standard tFixedFlowInput → tLogRow or local Spark Batch tFixedFlowInput → tSqlRow → tLogRow, with native FLOW edges only. Dry run by default; dryRun:false + confirm:true saves a new item, verifies the live Studio model (not an independent reload of persisted files), and builds it at the verified revision without running it. Does not overwrite or roll back.',
    inputSchema: createJobSchema,
    handler: (config, args) => createJob(config, args, toolMap.get('gui_build').handler),
  },
  {
    name: 'gui_edit_job_graph',
    description: 'Preview or edit one existing item. For a Standard or Spark Batch Job, rename a FLOW, change a visible label, rename a technical node ID, or move a node to absolute grid cells using original identifiers. '
      + 'Spark Batch also accepts insertSparkJava (insert a native tJava on a FLOW or physical OUTPUT_1 edge with an explicit new outgoing FLOW label), replaceSparkJoblet (replace a single-input, single-output Joblet instance with a native tJava in place, preserving link labels), normalizeSparkJavaFlags (set only the existing START, SUBTREE_START and END_OF_FLOW CHECK flags to false on a proven active intermediate tJava; preserves code, label and wiring), or setSparkJavaCode (replace only the native CODE parameter on 1–64 exact tJava node IDs in a single save). Submit one of these operations alone. '
      + 'setSparkJavaCode requires an exact expectedVersion such as 0.1 and a Studio bridge with Spark tJava CODE support. Preview returns ordered before/after UTF-8 SHA-256 hashes, never source. The entire CODE wire request is limited to 131072 UTF-8 bytes. The other Spark Batch tJava operations require a Studio bridge with Spark tJava flag support and return node IDs and link labels. '
      + 'Apply compares the pinned live graph with the result. Before saving, Studio retains a private backup; a returned backupId identifies ~/.talend-mcp/<backupId>/ on the Studio host, containing design.item and locked.properties. There is no automatic restore, retry after an uncertain result, or unlock of an existing lock. Does not build or run the Job. '
      + 'For a Spark Joblet, use a separate structural batch (addNode, setSchema, connect) for one linear FLOW branch: tFixedFlowInput → [tSqlRow →] tLogRow. The source may be new or a compatible active tFixedFlowInput with exactly one free FLOW output whose metadata.name equals the node ID; physical INPUT/OUTPUT ports are not supported in this batch. Use one setSchema per new node, none on existing nodes; structural operations may be in any order. Studio validates topology and schema compatibility. '
      + 'Dry run by default; apply requires dryRun:false, confirm:true, a matching expectedRevision and a closed editor. Client readback verifies the live Studio model; independent disk verification for Spark Batch is performed by the bridge.',
    inputSchema: editJobGraphSchema,
    handler: editJobGraph,
  },
  {
    name: 'gui_routine_read',
    description: 'Read Java source and revision of one existing custom routine by exact ID in the current Studio project. Refuses a dirty routine editor; never reads an unsaved Java buffer.',
    inputSchema: routineReadSchema,
    handler: readRoutine,
  },
  {
    name: 'gui_routine_status',
    description: 'Inspect the cached repository and editor status of an existing custom Java routine by exact ID. Returns no source; the reported revision is not verified against persisted files, and lock status is not authoritative. Does not refresh, write, or unlock.',
    inputSchema: routineReadSchema,
    handler: statusRoutine,
  },
  {
    name: 'gui_routine_write',
    description: 'Preview or replace the Java source of one existing custom routine through the live Studio repository. The routine editor must be closed. Defaults to dry run; saving requires dryRun:false, confirm:true and a matching expectedRevision, and rereads the result. Does not compile, create or rename routines.',
    inputSchema: routineWriteSchema,
    handler: writeRoutine,
  },
  {
    name: 'gui_build',
    description: 'Build a job in the running Studio: generate sources, POMs and the package without executing the job. Uses the live (possibly unsaved) model.',
    inputSchema: {
      type: 'object',
      properties: {
        item: { type: 'string', description: 'Item label or id, e.g. J_Example' },
        project: { type: 'string', description: 'Pin the current Studio project; requires an exact item ID and expectedRevision' },
        context: { type: 'string', description: 'Context name; omit for the designer default' },
        source: { type: 'string', enum: ['editor', 'saved'], default: 'editor', description: 'saved refuses when the editor holds unsaved changes' },
        expectedRevision: { type: 'string', description: 'Refuse when the item model changed since this revision' },
        pins: {
          type: 'array',
          description: 'Additional items that must not change before generation',
          items: { type: 'object', properties: { id: { type: 'string' }, revision: { type: 'string' } }, required: ['id', 'revision'] },
        },
        timeoutSec: { type: 'number', default: 900 },
      },
      required: ['item'],
    },
    handler: async (config, args) => {
      const item = String(args.item ?? '').trim();
      if (!/^[A-Za-z0-9_.-]+$/.test(item)) throw new Error(`unsafe item reference: ${item}`);
      let projectToken = '';
      if (args.project !== undefined) {
        if (typeof args.project !== 'string' || !/^[A-Za-z][A-Za-z0-9_]{0,62}$/.test(args.project)
          || !/^[A-Za-z0-9_-]{1,128}$/.test(item) || !args.expectedRevision) {
          throw new Error('project-pinned builds need a safe project, exact item ID and expectedRevision');
        }
        projectToken = ` project=${args.project}`;
      }
      const context = args.context ? String(args.context).trim() : '';
      if (context && !/^[A-Za-z0-9_.-]+$/.test(context)) throw new Error(`unsafe context: ${context}`);
      const timeoutMs = Math.min(Number(args.timeoutSec ?? 900), 3600) * 1000;
      const source = args.source === 'saved' ? 'saved' : 'editor';
      if (source === 'saved') {
        const state = await guiRequest(config, `dirty ${item}`, 30_000);
        if (!state.ok) return { ok: false, error: `cannot verify saved state: ${state.error}` };
        if (state.dirty) {
          return { ok: false, error: 'editor has unsaved changes; save it or use source=editor' };
        }
      }
      if (args.expectedRevision !== undefined
        && (typeof args.expectedRevision !== 'string' || !/^[0-9a-f]{64}$/.test(args.expectedRevision))) {
        throw new Error('expectedRevision must be a string of 64 lowercase hex chars');
      }
      if (args.pins !== undefined && !Array.isArray(args.pins)) {
        throw new Error('pins must be an array');
      }
      const pins = Array.isArray(args.pins) ? args.pins : [];
      for (const pin of pins) {
        if (!pin || typeof pin.id !== 'string' || typeof pin.revision !== 'string'
          || !/^[A-Za-z0-9_.-]+$/.test(pin.id) || !/^[0-9a-f]{64}$/.test(pin.revision)) {
          throw new Error('each pin needs a string id and a string 64-char lowercase hex revision');
        }
      }
      for (const legacy of ['joblet', 'jobletRevision']) {
        if (args[legacy] !== undefined) {
          throw new Error(`${legacy} is no longer accepted; use pins`);
        }
      }
      const revision = args.expectedRevision ? ` rev=${String(args.expectedRevision)}` : '';
      const pinToken = pins.length ? ` pins=${pins.map((pin) => `${pin.id}:${pin.revision}`).join(',')}` : '';
      const verb = projectToken ? 'projectBuild' : 'build';
      const line = `${verb} ${item}${context ? ` ${context}` : ''} ${source}${revision}${pinToken}${projectToken}`;
      // Same startup race as gui_open: the project can be logged in before the
      // workbench window exists.
      for (let attempt = 0; attempt < 30; attempt++) {
        const response = await guiRequest(config, line, timeoutMs);
        if (response.ok || !/Workbench has not been created/.test(String(response.error ?? ''))) {
          return response;
        }
        await new Promise((resolve) => setTimeout(resolve, 2000));
      }
      return { ok: false, error: 'workbench did not appear within 60s' };
    },
  },
  {
    name: 'gui_extract_subgraph',
    description: 'Extract a subgraph into a new joblet: dryRun (default) returns the plan and blockers; with dryRun:false and confirm:true it creates the joblet, copies the selection with ports, and replaces the selection in the source with the new joblet instance. Refuses on cycles through the new joblet, dangling references, fragment moves, incomplete boundaries, a stale source/target revision, or without confirm.',
    inputSchema: {
      type: 'object',
      properties: {
        item: { type: 'string' },
        nodeIds: { type: 'array', items: { type: 'string' } },
        select: { type: 'string' },
        newName: { type: 'string', description: 'Label for the new joblet' },
        dryRun: { type: 'boolean', default: true },
        confirm: { type: 'boolean', default: false, description: 'Required with dryRun:false' },
        verify: { type: 'boolean', default: false, description: 'Required with fragments and dryRun:false: validate the joblet model and build the source job' },
        parentJob: { type: 'string', description: 'Job that inlines the source joblet; required for verify when the source is a joblet' },
        ports: {
          type: 'object',
          properties: {
            input: {
              oneOf: [
                { type: 'array', items: { type: 'object' } },
                { type: 'object', properties: { name: { type: 'string' }, columns: { type: 'array', items: { type: 'object' } } } },
              ],
            },
            output: {
              oneOf: [
                { type: 'array', items: { type: 'object' } },
                { type: 'object', properties: { name: { type: 'string' }, columns: { type: 'array', items: { type: 'object' } } } },
              ],
            },
          },
        },
        fragments: { type: 'array', items: { type: 'object' }, description: 'Fragment moves: [{node, move:[[from,to]]}]' },
        allowUnknownSchemas: { type: 'boolean', default: false },
      },
      required: ['item', 'newName'],
    },
    handler: async (config, args) => {
      const model = await designFor(config, args.item);
      const graph = parseGraph(model.xml);
      const base = await toolMap.get('gui_extract_plan').handler(config, {
        item: args.item,
        nodeIds: args.nodeIds,
        select: args.select,
        fragments: args.fragments,
        ports: args.ports,
        allowUnknownSchemas: args.allowUnknownSchemas,
        _xml: model.xml,
        _revision: model.revision,
      });
      if (!base || base.ok === false) return base;
      const fragmentList = Array.isArray(args.fragments) ? args.fragments : [];
      const warnings = [];
      const blockers = [];
      {
        const keptIds = (base.split?.fragments ?? []).map((fragment) => String(fragment.node));
        if (keptIds.length > 2) {
          blockers.push('at most two kept fragments are supported');
        }
        if (keptIds.length === 2) {
          const graph = parseGraph(model.xml);
          const kept = new Set(keptIds);
          const cuts = graph.connections.filter((edge) => kept.has(edge.from) && kept.has(edge.to));
          if (cuts.length !== 1) {
            blockers.push('kept fragments must be connected by exactly one FLOW edge');
          } else if (String(cuts[0].connector || '') !== 'FLOW') {
            blockers.push('the kept-to-kept edge must be FLOW');
          } else {
            const first = cuts[0].from;
            const second = cuts[0].to;
            const badInput = (base.boundary?.inputs ?? []).find((edge) => String(edge.to) !== String(first));
            const badOutput = (base.boundary?.outputs ?? []).find((edge) => String(edge.from) !== String(second));
            if (badInput) blockers.push(`joblet input must feed ${first}, not ${badInput.to}`);
            if (badOutput) blockers.push(`joblet output must leave from ${second}, not ${badOutput.from}`);
            const order = new Map([[cuts[0].from, 0], [cuts[0].to, 1]]);
            fragmentList.sort((left, right) => (order.get(String(left.node)) ?? 0) - (order.get(String(right.node)) ?? 0));
          }
        }
      }
      const replaceOutputSchema = args.ports?.output?.replace === true;
      let schemaChange = null;
      const explicitPhysical = args.ports?.output?.physical;
      const sparkJobletType = /SparkJoblet/i.test(String(model.type ?? ''));
      const sparkRoot = /framework="Spark"|jobType="Big_Data/i.test(String(model.xml ?? ''));
      const sparkCut = sparkJobletType && fragmentList.length > 1;
      if (!sparkJobletType && sparkRoot && base.kind === 'job' && fragmentList.length > 1) {
        blockers.push('two-fragment extraction is only supported for spark joblets');
      }
      if (explicitPhysical && args.ports?.output?.replace !== true) {
        blockers.push('physical output port requires an explicit schema replacement');
      }
      if (sparkCut && !explicitPhysical) {
        blockers.push('physical output port is required for the spark cut');
      }
      if (sparkCut && explicitPhysical) {
        const keptNames = fragmentList.map((fragment) => String(fragment.node));
        const cutEdge = graph.connections.find((edge) => edge.from === keptNames[0] && edge.to === keptNames[1]);
        const upstreamNode = cutEdge
          ? graph.nodes.find((node) => node.id === cutEdge.from)
          : graph.nodes.find((node) => node.id === keptNames[0]);
        const upstreamTables = (upstreamNode?.metadata ?? [])
          .filter((table) => table.connector === 'FLOW')
          .map((table) => table.name);
        if (cutEdge?.metaname) {
          if (upstreamTables.filter((name) => name === cutEdge.metaname).length !== 1) {
            blockers.push(`upstream FLOW table ${cutEdge.metaname} must resolve to exactly one table on ${cutEdge.from}`);
          }
        } else if (upstreamTables.length !== 1) {
          blockers.push(`upstream FLOW table is ambiguous on ${upstreamNode?.id ?? 'unknown'}`);
        }
        const outputNodes = graph.nodes.filter((node) => node.component === 'OUTPUT');
        if (outputNodes.length !== 1) {
          blockers.push(`target joblet must have exactly one OUTPUT port, found ${outputNodes.length}`);
        }
        const physicalRequested = args.ports?.output?.physical;
        if (physicalRequested && outputNodes[0] && String(physicalRequested) !== outputNodes[0].id) {
          blockers.push(`physical output port ${physicalRequested} conflicts with ${outputNodes[0].id}`);
        }
      }
      const schemaSemanticsPending = 'SQL projection/view semantics are not checked here; run a Spark analysis on the saved final SQL';
      if (replaceOutputSchema) {
        const rawReason = args.ports?.output?.reason;
        const reason = typeof rawReason === 'string' ? rawReason.trim() : '';
        const outputNode = graph.nodes.find((node) => node.component === 'OUTPUT');
        const ends = fragmentList.map((fragment) => String(fragment.node));
        if (fragmentList.length !== 2 || new Set(ends).size !== 2) {
          blockers.push('schema replacement requires exactly two distinct fragments');
        } else {
          const cut = graph.connections.find((edge) => edge.from === ends[0] && edge.to === ends[1])
            ?? graph.connections.find((edge) => edge.from === ends[1] && edge.to === ends[0]);
          const validatorNode = cut?.to;
          const outgoing = validatorNode
            ? graph.connections.filter((edge) => edge.from === validatorNode && !ends.includes(edge.to))
            : [];
          if (!cut || cut.connector !== 'FLOW') {
            blockers.push('schema replacement requires one directed FLOW edge between the fragments');
          } else if (outgoing.length !== 1) {
            blockers.push(`schema replacement needs exactly one outgoing edge from ${validatorNode}`);
          } else if (!(base.boundary?.outputs ?? []).some((edge) =>
              String(edge.from) === String(outgoing[0].from)
              && String(edge.to) === String(outgoing[0].to))) {
            blockers.push('schema replacement edge must leave the extracted selection');
          } else if (!reason) {
            blockers.push('output schema replacement needs a non-empty string reason');
          } else {
            const outEdge = outgoing[0];
            const keptNode = graph.nodes.find((node) => node.id === validatorNode);
            const tableFilter = outEdge.metaname || outEdge.label;
            if (!tableFilter) {
              blockers.push(`schema replacement needs a named ${outEdge.connector} edge on ${validatorNode}`);
            }
            const tables = tableFilter ? (keptNode?.metadata ?? []).filter((table) =>
              table.connector === outEdge.connector && table.name === tableFilter) : [];
            const oldColumns = (tables[0]?.columns ?? []);
            if (tables.length !== 1 || !oldColumns.length) {
              blockers.push(`schema replacement needs exactly one ${outEdge.connector} table on ${validatorNode} matching ${outEdge.metaname ?? outEdge.label}`);
            }
            const flowTables = (keptNode?.metadata ?? []).filter((table) => table.connector === 'FLOW');
            if (outEdge.connector !== 'FLOW') {
              blockers.push('schema replacement only applies to a FLOW output edge');
            }
            if (flowTables.length !== 1 || flowTables[0].name !== tableFilter) {
              blockers.push(`schema replacement needs exactly one FLOW table named ${tableFilter} on ${validatorNode}`);
            }
            const normalized = [];
            for (const column of (args.ports?.output?.columns ?? [])) {
              if (typeof column?.name !== 'string' || !column.name) {
                blockers.push('output port column name must be a non-empty string');
                continue;
              }
              const name = String(column?.name ?? '');
              if (column && Object.prototype.hasOwnProperty.call(column, 'type')
                  && typeof column.type !== 'string') {
                blockers.push(`output port column ${name} type must be a string`);
                continue;
              }
              const known = oldColumns.find((entry) => entry.name === name);
              normalized.push({ name, type: column?.type ? column.type : (known?.type ?? null) });
            }
            const declared = normalized.map((column) => column.name);
            if (!declared.length) {
              blockers.push('schema replacement needs explicit output columns');
            }
            if (!declared.includes('outputs_json')) {
              blockers.push('validator must declare outputs_json');
            } else {
              const jsonColumn = normalized.find((column) => column.name === 'outputs_json');
              if (jsonColumn?.type !== 'id_String') {
                blockers.push('outputs_json must be declared id_String');
              }
            }
            const passthrough = oldColumns.filter((column) =>
              column.name !== 'outputs_json' && declared.includes(column.name));
            if (!passthrough.length) {
              blockers.push('validator must declare the passthrough columns from the old schema');
            }
            for (const column of normalized) {
              const old = oldColumns.find((entry) => entry.name === column.name);
              if (old && old.type && column.type && old.type !== column.type) {
                blockers.push(`output port column ${column.name} changes type ${old.type} -> ${column.type}`);
              }
              if (!column.type) {
                blockers.push(`output port column ${column.name} needs an explicit type`);
              }
            }
            if (!blockers.length) {
              schemaChange = {
                from: oldColumns.map((column) => `${column.name}:${column.type}`),
                to: normalized.map((column) => `${column.name}:${column.type ?? 'unknown'}`),
                physicalPort: outputNode?.id ?? null,
                flowLabel: args.ports?.output?.name ?? null,
                reason,
              };
              warnings.push(schemaSemanticsPending);
            }
          }
        }
      }
      const note = (message) => {
        if (fragmentList.length) warnings.push(message); else blockers.push(message);
      };
      const newName = String(args.newName ?? '').trim();
      if (!/^[A-Za-z0-9_.-]+$/.test(newName)) throw new Error(`unsafe joblet label: ${newName}`);
      const jobTypeMatch = String(model.xml).match(/jobType="([^"]+)"/);
      const jobType = jobTypeMatch ? jobTypeMatch[1] : '';
      const frameworkMatch = String(model.xml).match(/framework="([^"]+)"/);
      const framework = frameworkMatch ? frameworkMatch[1] : '';
      const isSpark = /spark/i.test(jobType) || /spark/i.test(framework);
      const selectedIds = new Set(base.selection.map((node) => node.id));
      const fragmentNodeIds = new Set((args.fragments ?? []).map((fragment) => fragment.node));
      const selectedNames = [...selectedIds];
      const removedNames = selectedNames.filter((name) => !fragmentNodeIds.has(name));
      const nodeById = new Map(graph.nodes.map((node) => [node.id, node]));
      const outside = graph.nodes.filter((node) => !selectedIds.has(node.id));
      if (!base.canExtract) blockers.push(base.limitation || 'boundary check failed');
      const details = base.split?.blockerDetails;
      if (Array.isArray(details)) {
        for (const entry of details) {
          if (entry.kind === 'unresolved' || entry.kind === 'semantic') note(entry.message);
          else blockers.push(entry.message);
        }
      } else {
        for (const message of base.split?.blockers ?? []) {
          if (/unresolved/.test(message)) note(message); else blockers.push(message);
        }
      }
      for (const problem of base.split?.problems ?? []) {
        if (problem.kind === 'fragment') {
          blockers.push(`${problem.node}: ${problem.detail}`);
        } else {
          note(problem.kind === 'sql-cte'
            ? `sql: ${problem.from} references ${problem.to} across the split`
            : `${problem.node}: ${problem.variable} crosses the split`);
        }
      }
      const escapeToken = (name) => name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
      const mentions = (value, name) =>
        new RegExp(`(?<![A-Za-z0-9])${escapeToken(name)}(?![A-Za-z0-9])`).test(String(value ?? ''));
      const outsideNames = outside.map((node) => node.id);
      for (const edge of graph.connections) {
        const fromInside = selectedIds.has(edge.from);
        const toInside = selectedIds.has(edge.to);
        if (!fromInside && !toInside) continue;
        for (const value of edge.values ?? []) {
          const candidates = fromInside && toInside
            ? outsideNames
            : [...removedNames, ...outsideNames];
          const hit = candidates.find((name) => mentions(value, name));
          if (hit) {
            blockers.push(`${fromInside && toInside ? 'internal' : 'boundary'} edge ${edge.from}->${edge.to} condition references ${hit}`);
          }
        }
      }
      for (const node of graph.nodes) {
        const inside = selectedIds.has(node.id);
        for (const value of node.values ?? []) {
          const hit = inside
            ? outsideNames.find((name) => name !== node.id && mentions(value, name))
            : removedNames.find((name) => mentions(value, name));
          if (hit) blockers.push(inside
            ? `selected ${node.id} references ${hit}, which stays in the source`
            : `unselected ${node.id} references selected ${hit}`);
        }
        for (const [parameter, value] of Object.entries(node.parameters ?? {})) {
          if (parameter === 'UNIQUE_NAME' || parameter === 'LABEL' || parameter === 'HELP' || parameter === 'HINT' || parameter === 'COMMENT') continue;
          const text = String(value ?? '');
          if (inside) {
            const hit = outsideNames.find((name) => name !== node.id && mentions(text, name));
            if (hit) blockers.push(`selected ${node.id}.${parameter} references ${hit}, which stays in the source`);
          } else {
            const hit = selectedNames.find((name) => mentions(text, name));
            if (hit) blockers.push(`unselected ${node.id}.${parameter} references selected ${hit}`);
          }
        }
      }
      for (const edge of graph.connections) {
        if (selectedIds.has(edge.from) || selectedIds.has(edge.to)) continue;
        for (const value of edge.values ?? []) {
          const hit = removedNames.find((name) => mentions(value, name));
          if (hit) blockers.push(`edge ${edge.from}->${edge.to} condition references selected ${hit}`);
        }
      }
      const adjacency = new Map();
      for (const edge of graph.connections) {
        if (selectedIds.has(edge.from) || selectedIds.has(edge.to)) continue;
        if (!adjacency.has(edge.from)) adjacency.set(edge.from, []);
        adjacency.get(edge.from).push(edge.to);
      }
      for (const node of outside) {
        const cache = node.parameters?.OUTPUT_CACHE;
        if (cache) {
          if (!adjacency.has(cache)) adjacency.set(cache, []);
          adjacency.get(cache).push(node.id);
        }
      }
      const reaches = (start, goal) => {
        const seen = new Set([start]);
        const queue = [start];
        while (queue.length) {
          const current = queue.shift();
          if (current === goal) return true;
          for (const next of adjacency.get(current) ?? []) {
            if (!seen.has(next)) {
              seen.add(next);
              queue.push(next);
            }
          }
        }
        return false;
      };
      const flowOnly = new Set(['FLOW']);
      for (const edge of base.boundary?.inputs ?? []) {
        if (!flowOnly.has(edge.connector) && !/^OUTPUT/i.test(edge.connector)) {
          blockers.push(`boundary input uses ${edge.connector || 'an unknown connector'}; a joblet port carries FLOW only`);
        }
      }
      for (const edge of base.boundary?.outputs ?? []) {
        if (!flowOnly.has(edge.connector) && !/^OUTPUT/i.test(edge.connector)) {
          blockers.push(`boundary output uses ${edge.connector || 'an unknown connector'}; a joblet port carries FLOW only`);
        }
      }
      const portNodes = graph.nodes.filter((node) => node.port);
      if (portNodes.length) {
        const touchesPort = [...(base.boundary?.inputs ?? []), ...(base.boundary?.outputs ?? [])]
          .some((edge) => edge.from === portNodes[0]?.id || edge.to === portNodes[0]?.id
            || portNodes.some((node) => node.id === edge.from || node.id === edge.to));
        if (touchesPort) blockers.push('selection borders an existing joblet port; moving a joblet port is not supported yet');
      }
      if ((base.boundary?.inputs?.length ?? 0) > 1) {
        blockers.push(`multiple incoming boundary edges (${base.boundary.inputs.length}); one INPUT port cannot carry them`);
      }
      const boundByNode = new Map();
      for (const fragment of base.split?.fragments ?? []) {
        const bound = boundByNode.get(fragment.node) ?? new Set();
        for (const [from, to] of Object.entries(fragment.bind ?? {})) {
          bound.add(String(from));
          bound.add(String(to));
        }
        boundByNode.set(fragment.node, bound);
      }
      for (const view of base.manualRebind?.sqlViews ?? []) {
        const symbol = view.view ?? view.node;
        const bound = boundByNode.get(view.node) ?? new Set();
        if (view.insideSelection && !bound.has(symbol)) {
          note(`SQL view ${symbol} in ${view.node} needs a manual rebind before extraction`);
        }
      }
      for (const ref of base.manualRebind ? [...(base.manualRebind.rdd ?? []), ...(base.manualRebind.recordOut ?? [])] : []) {
        const bound = boundByNode.get(ref.inNode) ?? new Set();
        if (ref.insideSelection && !bound.has(ref.symbol)) {
          note(`${ref.symbol} in ${ref.inNode} needs a manual rebind before extraction`);
        }
      }
      for (const output of base.boundary?.outputs ?? []) {
        for (const input of base.boundary?.inputs ?? []) {
          if (output.to === input.from || reaches(output.to, input.from)) {
            blockers.push(`cycle through the new joblet: ${output.to} reaches ${input.from} outside the selection`);
          }
        }
      }

      for (const fragment of fragmentList) {
        if (!selectedIds.has(fragment.node)) {
          blockers.push(`fragment node ${fragment.node} is not in the selection`);
        }
        if (fragmentList.length === 1) {
          const feeds = (base.boundary?.inputs ?? []).filter((edge) => edge.to === fragment.node);
          if (!feeds.length) {
            blockers.push(`the fragment ${fragment.node} has no INPUT edge; the joblet INPUT would be unconnected`);
          }
        }
        for (const edge of graph.connections) {
          if (edge.to === fragment.node && selectedIds.has(edge.from)
            && edge.from !== fragment.node && !fragmentNodeIds.has(edge.from)) {
            blockers.push(`${fragment.node} is fed by ${edge.from}, which is extracted whole; keep that producer or move the fragment`);
          }
        }
      }
      if ((base.boundary?.outputs?.length ?? 0) > 1) {
        blockers.push(`multiple outputs from the selection (${base.boundary.outputs.length}); one OUTPUT port cannot carry them`);
      }
      const schemaByName = (edges) => {
        const map = new Map();
        for (const edge of edges ?? []) {
          for (const column of edge.schema ?? []) {
            if (!map.has(column.name)) map.set(column.name, column);
          }
        }
        return map;
      };
      const userPort = (direction) => {
        const value = args.ports?.[direction];
        if (Array.isArray(value)) return { columns: value };
        return value && typeof value === 'object' ? value : null;
      };
      const portSpec = (direction) => {
        const user = userPort(direction);
        let schema = schemaByName(base.boundary?.[direction === 'input' ? 'inputs' : 'outputs']);
        if (direction === 'input' && fragmentList.length === 1) {
          const kept = nodeById.get(fragmentList[0].node);
          const table = kept?.metadata?.find((entry) => entry.connector === 'FLOW');
          if (table?.columns?.length) {
            schema = new Map(table.columns.map((column) => [column.name, column]));
          }
        }
        const defaults = { input: 'INPUT_1', output: 'OUTPUT_1' };
        if (user?.columns?.length && schema.size && user.replace !== true) {
          for (const known of schema.values()) {
            const given = user.columns.find((column) => column.name === known.name);
            if (!given) {
              blockers.push(`${direction} port drops known column ${known.name}`);
              continue;
            }
            const mergedType = given.type || known.type;
            if (known.type && mergedType !== known.type) {
              blockers.push(`${direction} port column ${known.name} changes type ${known.type} -> ${mergedType}`);
            }
          }
        }
        const columns = (user?.columns?.length ? user.columns : [...schema.values()]).map((column) => {
          const known = schema.get(column.name) ?? {};
          const merged = { ...known, ...column };
          if (!merged.type) merged.type = known.type;
          return merged;
        });
        const seen = new Set();
        for (const column of columns) {
          if (seen.has(column.name)) blockers.push(`duplicate ${direction} column: ${column.name}`);
          seen.add(column.name);
        }
        return { name: user?.name ?? defaults[direction], columns, replace: user?.replace === true };
      };
      if (fragmentList.length === 1 && !userPort('input')?.columns?.length) {
        const kept = nodeById.get(fragmentList[0].node);
        const table = kept?.metadata?.find((entry) => entry.connector === 'FLOW');
        if (!table?.columns?.length) {
          blockers.push('cannot derive the INPUT schema from the kept node; pass ports.input columns explicitly');
        }
      }
      const inputPort = portSpec('input');
      const outputPort = portSpec('output');
      if (args.ports?.output?.physical) {
        outputPort.physical = String(args.ports.output.physical);
      }
      if (base.kind !== 'job' && fragmentList.length > 1) {
        const graph = parseGraph(model.xml);
        const kept = new Set(fragmentList.map((fragment) => String(fragment.node)));
        const cut = graph.connections.find((edge) => kept.has(edge.from) && kept.has(edge.to));
        if (cut) {
          const sourceNode = graph.nodes.find((node) => node.id === cut.from);
          const table = sourceNode?.metadata?.[0];
          const taken = new Set(graph.nodes.map((node) => String(node.id)));
          let label = String(cut.label || '').trim();
          if (!label || taken.has(label)) label = 'manifestContents';
          if (taken.has(label)) label = 'VALIDATED_ROWS';
          const requestedLabel = String(args.ports?.output?.name ?? '').trim();
          if (sparkCut && requestedLabel && requestedLabel !== label) {
            blockers.push(`requested flow label ${requestedLabel} does not match the cut label ${label}`);
          }
          inputPort.name = `${label}Input`;
          outputPort.name = label;
          if (!inputPort.columns.length && Array.isArray(table?.columns)) inputPort.columns = table.columns;
          if (!outputPort.columns.length && Array.isArray(table?.columns)) outputPort.columns = table.columns;
        }
      } else if (base.kind !== 'job') {
        const reuse = (port, component) => {
          const node = graph.nodes.find((entry) => entry.component === component);
          const table = node?.metadata?.[0];
          if (!table) return;
          if (!args.ports?.[port === inputPort ? 'input' : 'output']?.name && table.name) {
            port.name = table.name;
          }
          if (!port.columns.length && Array.isArray(table.columns) && table.columns.length) {
            port.columns = table.columns;
          }
        };
        reuse(inputPort, 'INPUT');
        reuse(outputPort, 'OUTPUT');
      }
      if (!inputPort.columns.length && args.allowUnknownSchemas !== true) blockers.push('input port has no columns; pass ports.input or allowUnknownSchemas');
      if (!outputPort.columns.length && args.allowUnknownSchemas !== true) blockers.push('output port has no columns; pass ports.output or allowUnknownSchemas');
      const nodeText = (node) => [
        ...Object.values(node.parameters ?? {}),
        ...(node.values ?? []),
      ].map((value) => String(value ?? '')).join('\n');
      const inputRefs = (node) => new Set((node.tableRefs ?? [])
        .filter((entry) => /COLUMN/i.test(entry.ref) && !/^OUTPUT/i.test(entry.ref))
        .map((entry) => String(entry.value).toLowerCase()));
      const finalText = (nodeId) => {
        const fragment = (base.split?.fragments ?? []).find((entry) => entry.node === nodeId);
        return fragment && fragment.jobletCode ? fragment.jobletCode : nodeText(nodeById.get(nodeId) ?? {});
      };
      const escapeCol = (name) => String(name).replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
      const sqlBody = (value) => String(value ?? '').trim().replace(/^"([\s\S]*)"$/, '$1');
      const readsColumn = (node, text, name, aliases = []) => {
        const streams = ['inputRow', 'input', 'row', ...aliases].filter(Boolean).map(escapeCol);
        const javaText = maskCode(text);
        const access = new RegExp(`(?<![A-Za-z0-9_.])(?:${streams.join('|')})\\s*\\.\\s*${escapeCol(name)}(?![A-Za-z0-9_])(?![\\s]*\\()`).test(javaText);
        if (access) return true;
        const fragment = (base.split?.fragments ?? []).find((entry) => entry.node === node?.id);
        const rawSql = fragment?.parameter === 'SQL_QUERY' ? fragment.jobletCode : node?.parameters?.SQL_QUERY;
        if (rawSql !== undefined) {
          const sqlText = sqlBody(rawSql);
          const allowedRelations = new Set(['inputRow', 'input', 'row', ...aliases].map((value) => String(value).toLowerCase()));
          const maskedSqlForAliases = maskCode(sqlText, true);
          for (const match of maskedSqlForAliases.matchAll(/\b(?:FROM|JOIN)\s+([A-Za-z_][\w.`]*)(?:\s+(?:AS\s+)?([A-Za-z_]\w*))?/gi)) {
            if (match[2] && /^(JOIN|ON|WHERE|GROUP|ORDER|HAVING|UNION|LEFT|RIGHT|INNER|OUTER|CROSS|LIMIT)$/i.test(match[2])) continue;
            const relation = String(match[1]).replace(/`/g, '').toLowerCase();
            if (match[2] && allowedRelations.has(relation)) streams.push(escapeCol(match[2]));
          }
          const maskedSql = maskCode(sqlText, true);
          const qualified = new RegExp(`(?<![A-Za-z0-9_.])(?:${streams.join('|')})\\s*\\.\\s*${escapeCol(name)}(?![A-Za-z0-9_])`, 'i').test(maskedSql);
          const bare = new RegExp(`(?<![A-Za-z0-9_.])${escapeCol(name)}(?![A-Za-z0-9_])`, 'i').test(maskedSql);
          if (qualified || bare) return true;
        }
        return inputRefs(node).has(String(name).toLowerCase());
      };
      const keptSchema = (() => {
        if (fragmentList.length !== 1) return new Map();
        const kept = nodeById.get(fragmentList[0].node);
        const table = kept?.metadata?.find((entry) => entry.connector === 'FLOW');
        return new Map((table?.columns ?? []).map((column) => [column.name, column]));
      })();
      const outputNames = new Set(outputPort.columns.map((column) => column.name));
      for (const fragment of base.split?.fragments ?? []) {
        const producesBoundary = (base.boundary?.outputs ?? []).some((edge) => edge.from === fragment.node);
        const movedMasked = maskCode(fragment.jobletCode ?? '');
        const ownTable = nodeById.get(fragment.node)?.metadata?.find((entry) => entry.connector === 'FLOW');
        const ownNames = new Set((ownTable?.columns ?? []).map((column) => column.name));
        if (!producesBoundary) {
          const accesses = new Set([...fieldsWritten(movedMasked), ...fieldsRead(movedMasked)]);
          for (const field of accesses) {
            if (!ownNames.has(field)) {
              note(ownNames.size
                ? `moved code uses outputRow.${field}, but the node FLOW does not carry it`
                : `moved code uses outputRow.${field}, but the node has no FLOW schema`);
            }
          }
          continue;
        }
        for (const field of fieldsWritten(movedMasked)) {
          if (!outputNames.has(field)) {
            note(`moved code writes outputRow.${field}, which the OUTPUT port does not carry`);
          }
        }
        for (const field of fieldsRead(movedMasked)) {
          if (!outputNames.has(field)) {
            note(`moved code reads outputRow.${field}, which the OUTPUT port does not carry`);
          }
        }
      }
      if (outputPort.replace) {
        for (const edge of base.boundary?.outputs ?? []) {
          const producerFragment = fragmentNodeIds.has(edge.from);
          const knownNamesForEdge = new Set((edge.schema ?? []).map((column) => column.name));
          if (!producerFragment) {
            for (const column of outputPort.columns) {
              if (!knownNamesForEdge.has(column.name)) {
                note(`output schema adds ${column.name}, but the producer ${edge.from} is copied whole and cannot carry it`);
              }
            }
          }
          const consumer = nodeById.get(edge.to);
          if (!consumer) continue;
          const known = new Set((edge.schema ?? []).map((column) => column.name));
          const keptByName = new Map(outputPort.columns.map((column) => [column.name, column]));
          for (const known of edge.schema ?? []) {
            const replacement = keptByName.get(known.name);
            if (replacement && replacement.type && known.type && replacement.type !== known.type) {
              note(`output schema changes ${known.name} type ${known.type} -> ${replacement.type}`);
            }
          }
          const keptNames = new Set(outputPort.columns.map((column) => column.name));
          const text = selectedIds.has(consumer.id) ? finalText(consumer.id) : nodeText(consumer);
          for (const name of known) {
            if (!keptNames.has(name) && readsColumn(consumer, text, name, [edge.label, edge.metaname])) {
              note(`output schema drops ${name}, but ${consumer.id} reads it`);
            }
          }
        }
      }
      if (inputPort.replace) {
        for (const edge of base.boundary?.inputs ?? []) {
          const known = new Map((edge.schema ?? []).map((column) => [column.name, column.type]));
          for (const column of inputPort.columns) {
            const knownType = known.get(column.name);
            if (knownType && column.type && knownType !== column.type) {
              note(`input schema changes ${column.name} type ${knownType} -> ${column.type}`);
            }
          }
        }
        const knownNames = keptSchema.size
          ? [...keptSchema.keys()]
          : [...new Set((base.boundary?.inputs ?? []).flatMap((edge) => (edge.schema ?? []).map((column) => column.name)))];
        const keptNames = new Set(inputPort.columns.map((column) => column.name));
        const consumers = fragmentList.length === 1
          ? [nodeById.get(fragmentList[0].node)]
          : [...new Set((base.boundary?.inputs ?? []).map((edge) => edge.to))].map((id) => nodeById.get(id));
        const keptSource = fragmentList.length === 1
          ? maskCode((base.split?.fragments ?? []).find((entry) => entry.node === fragmentList[0].node)?.sourceCode ?? '')
          : '';
        for (const name of knownNames) {
          if (keptNames.has(name)) continue;
          const written = fieldsWritten(keptSource).has(name);
          const read = consumers.some((node) => node && readsColumn(node, finalText(node.id), name,
            (base.boundary?.inputs ?? []).filter((edge) => edge.to === node.id)
              .flatMap((edge) => [edge.label, edge.metaname])));
          if (read || written) {
            note(`input schema drops ${name}, but ${written ? 'the kept code writes it' : 'the moved code reads it'}`);
          }
        }
      }
      if (fragmentList.length === 1) {
        const node = nodeById.get(fragmentList[0].node);
        if (node) {
          const have = new Set(inputPort.columns.map((column) => column.name));
          const keptSource = maskCode((base.split?.fragments ?? []).find((entry) => entry.node === node.id)?.sourceCode ?? '');
          const keptFields = new Set([...fieldsWritten(keptSource), ...fieldsRead(keptSource)]);
          for (const field of keptFields) {
            if (!have.has(field)) {
              note(`kept code references outputRow.${field}, which the INPUT port does not carry`);
            }
          }
          const aliases = (base.boundary?.inputs ?? []).filter((edge) => edge.to === node.id)
            .flatMap((edge) => [edge.label, edge.metaname]).filter(Boolean).map((value) => String(value).replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
          const fragment = (base.split?.fragments ?? []).find((entry) => entry.node === node.id);
          const isSql = fragment?.parameter === 'SQL_QUERY' || node.parameterFields?.SQL_QUERY !== undefined;
          const sqlText = isSql ? sqlBody(fragment?.jobletCode ?? node.parameters?.SQL_QUERY ?? '') : '';
          if (isSql) {
            const allowedRelations = new Set(['inputRow', 'input', 'row', ...aliases]
              .map((value) => String(value).toLowerCase()));
            const maskedForAliases = maskCode(sqlText, true);
            for (const match of maskedForAliases.matchAll(/\b(?:FROM|JOIN)\s+([A-Za-z_][\w.`]*)(?:\s+(?:AS\s+)?([A-Za-z_]\w*))?/gi)) {
              if (match[2] && /^(JOIN|ON|WHERE|GROUP|ORDER|HAVING|UNION|LEFT|RIGHT|INNER|OUTER|CROSS|LIMIT)$/i.test(match[2])) continue;
              const relation = String(match[1]).replace(/`/g, '').toLowerCase();
              if (match[2] && allowedRelations.has(relation)) {
                aliases.push(String(match[2]).replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
              }
            }
          }
          const haveSql = new Set([...have].map((value) => String(value).toLowerCase()));
          const movedText = isSql ? maskCode(sqlText, true) : maskCode(finalText(node.id));
          const accessPattern = new RegExp(`(?<![A-Za-z0-9_.])(?:inputRow|input|row${aliases.length ? '|' + aliases.join('|') : ''})\\s*\\.\\s*([A-Za-z_]\\w*)(?![A-Za-z0-9_])(?![\\s]*\\()`, isSql ? 'gi' : 'g');
          for (const match of movedText.matchAll(accessPattern)) {
            const known = isSql ? haveSql.has(String(match[1]).toLowerCase()) : have.has(match[1]);
            if (!known) {
              blockers.push(`moved code reads ${match[1]}, but the INPUT port has no such column`);
            }
          }
        }
      }
      for (const [direction, port] of [['input', inputPort], ['output', outputPort]]) {
        for (const column of port.columns) {
          if (/ARRAY\s*<|STRUCT\s*<|id_(Record|Object|List)/i.test(String(column.type ?? ''))) {
            blockers.push(`nested type on the ${direction} port: ${column.name}`);
          }
        }
      }
      for (const requested of fragmentList) {
        const planned = (base.split?.fragments ?? []).find((entry) => entry.node === requested.node);
        if (!planned || !planned.sourceCode || !planned.jobletCode) {
          blockers.push(`fragment ${requested.node} was not split; refusing to move the whole node`);
        }
      }
      for (const selected of base.selection) {
        const node = nodeById.get(selected.id);
        const values = node?.parameterValues?.ACTIVATE
          ?? (node?.parameters?.ACTIVATE !== undefined ? [node.parameters.ACTIVATE] : []);
        if (values.length && values.some((value) => String(value) !== 'true')) {
          blockers.push(`node ${selected.id} is inactive; the build may skip its code`);
        }
      }
      const removedIds = [...selectedIds].filter((id) => !fragmentNodeIds.has(id));
      const outsideIds = graph.nodes.filter((node) => !selectedIds.has(node.id)).map((node) => node.id);
      for (const fragment of base.split?.fragments ?? []) {
        const sqlMode = fragment.parameter === 'SQL_QUERY';
        const sourceMasked = maskCode(sqlMode ? sqlBody(fragment.sourceCode ?? '') : (fragment.sourceCode ?? ''), sqlMode);
        const jobletMasked = maskCode(sqlMode ? sqlBody(fragment.jobletCode ?? '') : (fragment.jobletCode ?? ''), sqlMode);
        for (const id of removedIds) {
          if (id !== fragment.node && mentionsSymbol(sourceMasked, id, sqlMode)) {
            note(`kept code of ${fragment.node} references ${id}, which is extracted`);
          }
        }
        for (const id of outsideIds) {
          if (mentionsSymbol(jobletMasked, id, sqlMode)
            && !Object.keys(fragment.bind ?? {}).some((key) => key === id)) {
            note(`moved code of ${fragment.node} references ${id}, which stays in the source`);
          }
        }
      }
      const boundary = {
        inputs: (base.boundary?.inputs ?? []).map((edge) => ({ from: edge.from, to: edge.to, connector: edge.connector, label: edge.label })),
        outputs: (base.boundary?.outputs ?? []).map((edge) => ({ from: edge.from, to: edge.to, connector: edge.connector, label: edge.label })),
      };
      const plan = {
        dryRun: true,
        applied: false,
        tool: 'extract_subgraph',
        item: base.item,
        sourceId: model.id,
        label: model.label ?? base.label,
        source: model.source,
        note: model.note ?? base.note,
        revision: model.revision,
        jobletInstance: base.jobletInstance,
        jobType,
        newItem: { label: newName, kind: (isSpark || sparkJobletType) ? 'spark-joblet' : 'joblet', repositoryType: (isSpark || sparkJobletType) ? 'SPARK_JOBLET' : 'JOBLET' },
        selection: base.selection,
        boundary,
        ports: { input: inputPort, output: outputPort },
        nested: base.nested,
        moves: { nodes: base.selection.map((node) => node.id), fragments: base.split?.fragments?.map((fragment) => ({ ...fragment })) ?? [] },
        rebindings: base.manualRebind,
        rewire: base.rewire,
        blockers,
        warnings,
        schemaChange,
        portContract: explicitPhysical && sparkCut
          ? {
              physicalPort: outputPort.physical ?? args.ports?.output?.physical ?? null,
              flowLabel: outputPort.name,
              upstreamMeta: (() => {
                const kept = fragmentList.map((fragment) => String(fragment.node));
                const cutEdge = graph?.connections?.find
                  ? graph.connections.find((edge) => edge.from === kept[0] && edge.to === kept[1])
                  : null;
                return cutEdge?.metaname ?? null;
              })(),
            }
          : null,
        canApply: blockers.length === 0,
      };
      if (args.dryRun !== false) return plan;
      if (args.confirm !== true) throw new Error('apply refused: pass confirm:true explicitly');
      if (fragmentList.length) {
        const seen = new Set();
        for (const fragment of fragmentList) {
          const node = String(fragment.node ?? '');
          if (!node) {
            return { ...plan, ok: false, step: 'preflight', applied: false, error: 'fragment is missing node' };
          }
          if (seen.has(node)) {
            return { ...plan, ok: false, step: 'preflight', applied: false, error: `duplicate fragment node: ${node}` };
          }
          seen.add(node);
          const planned = (base.split?.fragments ?? []).find((entry) => entry.node === node);
          if (!planned) {
            return { ...plan, ok: false, step: 'preflight', applied: false, error: `fragment ${node} is missing from the plan` };
          }
          if (typeof planned.jobletCode !== 'string' || !planned.jobletCode.trim()) {
            return { ...plan, ok: false, step: 'preflight', applied: false, error: `fragment ${node} has no moved code` };
          }
          if (typeof planned.sourceCode !== 'string' || !planned.sourceCode.trim()) {
            return { ...plan, ok: false, step: 'preflight', applied: false, error: `fragment ${node} has no retained code` };
          }
          if (!planned.parameter) {
            return { ...plan, ok: false, step: 'preflight', applied: false, error: `fragment ${node} has no parameter` };
          }
        }
      }
      if (fragmentList.length > 1) {
        const graph = parseGraph(model.xml);
        for (let index = 0; index + 1 < fragmentList.length; index += 1) {
          const from = String(fragmentList[index].node);
          const to = String(fragmentList[index + 1].node);
          const linked = graph.connections.some((edge) => edge.from === from && edge.to === to);
          if (!linked) {
            return { ...plan, ok: false, step: 'preflight', applied: false,
              error: `fragments ${from} and ${to} are not on one line; multi-fragment extraction needs a direct kept edge` };
          }
        }
      }
      if (fragmentList.length && args.verify !== true) {
        return { ...plan, ok: false, error: 'fragment apply requires verify:true (build check of the joblet and the source)' };
      }
      if (fragmentList.length && base.kind !== 'job' && !args.parentJob) {
        return { ...plan, ok: false, error: 'the source is a joblet; pass parentJob so the build can verify the inlined code' };
      }
      if (blockers.length) return { ...plan, ok: false, error: 'blocked by plan blockers' };
      if (!plan.revision) return { ...plan, ok: false, error: 'no live revision for the source; reopen the item and retry' };
      const safeRequest = async (line, timeout) => {
        try {
          return await guiRequest(config, line, timeout);
        } catch (error) {
          return { ok: false, transport: true, error: String(error) };
        }
      };
      const sourceJobletLabel = model.label ?? base.label;
      const activeReference = (xml) => {
        const text = String(xml).replace(/<!--[\s\S]*?-->/g, '');
        const opens = (text.match(/<node\b/g) ?? []).length;
        const closes = (text.match(/<\/node>/g) ?? []).length;
        const cleanText = text.replace(/<!--[\s\S]*?-->/g, '');
        const qnameMatch = cleanText.match(/<([A-Za-z_][\w.:-]*)[\s/>]/);
        if (opens !== closes || !qnameMatch) {
          return false;
        }
        const rootClose = new RegExp(`</${qnameMatch[1].replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}>\\s*$`);
        if (!rootClose.test(text)) {
          return false;
        }
        let parentGraph;
        try {
          parentGraph = parseGraph(text);
        } catch (error) {
          return false;
        }
        return parentGraph.nodes.some((node) => {
          if (node.component !== sourceJobletLabel) return false;
          const activations = node.parameterValues?.ACTIVATE ?? [];
          if (activations.some((value) => String(value) !== 'true')) return false;
          const versions = node.parameterValues?.PROCESS_TYPE_VERSION ?? [];
          return versions.every((value) => value === 'Latest');
        });
      };
      let parentId = null;
      if (fragmentList.length && base.kind !== 'job') {
        if (!sourceJobletLabel) {
          return { ...plan, ok: false, error: 'the source joblet label is unknown; open it live and retry' };
        }
        const parent = await designFor(config, args.parentJob);
        if (parent.source !== 'editor') {
          return { ...plan, ok: false, error: `parent job ${args.parentJob} is not a live Studio model; open it and retry` };
        }
        if (rootElementName(parent.xml) === 'JobletProcess') {
          return { ...plan, ok: false, error: `parent ${args.parentJob} is a joblet, not a job` };
        }
        if (!activeReference(parent.xml)) {
          return { ...plan, ok: false, error: `parent job ${args.parentJob} has no active Latest reference to joblet ${sourceJobletLabel}` };
        }
        parentId = parent.id;
        plan.parentRevision = parent.revision;
      }
      const created = await safeRequest(`createJoblet ${newName} ${(isSpark || sparkJobletType) ? 'spark' : 'joblet'}`, 120_000);
      if (!created.ok) {
        return { ...plan, ok: false, dryRun: false, step: 'createJoblet',
          applied: created.transport === true ? 'unknown' : Boolean(created.id),
          transport: created.transport === true, error: created.error,
          newItem: { ...plan.newItem, id: created.id ?? null } };
      }
      const fill = {
        source: base.item,
        sourceId: model.id,
        target: newName,
        targetId: created.id,
        expectedVersion: created.version,
        jobletKind: (isSpark || sparkJobletType) ? 'spark' : 'joblet',
        expectedRevision: plan.revision,
        physicalPort: plan.portContract?.physicalPort ?? null,
        flowLabel: plan.portContract?.flowLabel ?? null,
        nodes: plan.moves.nodes,
        ports: { input: inputPort, output: outputPort },
        boundary,
        fragments: (plan.moves?.fragments ?? []).map((fragment) => ({
          node: fragment.node,
          parameter: fragment.parameter,
          jobletCode: fragment.jobletCode,
          sourceCode: fragment.sourceCode,
        })),
        confirm: true,
      };
      const filled = await safeRequest(`fillJoblet ${JSON.stringify(fill)}`, 300_000);
      if (!filled.ok) {
        return { ...plan, ok: false, dryRun: false, applied: true, transport: filled.transport === true,
          step: 'fillJoblet', newItem: { ...plan.newItem, id: created.id }, error: filled.error };
      }
      let jobletValidation = null;
      if (fragmentList.length) {
        jobletValidation = await toolMap.get('gui_open').handler(config, { item: created.id })
          .catch((error) => ({ ok: false, transport: true, error: String(error) }));
        if (!jobletValidation || jobletValidation.ok === false) {
          return {
            ...plan, ok: false, applied: true, dryRun: false, step: 'validateJoblet',
            newItem: { ...plan.newItem, id: created.id }, joblet: filled,
            error: jobletValidation?.error ?? 'joblet model did not load', validation: jobletValidation,
          };
        }
        const closed = await toolMap.get('gui_close').handler(config, { item: created.id, force: true })
          .catch((error) => ({ ok: false, transport: true, error: String(error) }));
        if (closed && closed.ok === false) {
          return {
            ...plan, ok: false, applied: true, dryRun: false, step: 'closeJoblet',
            newItem: { ...plan.newItem, id: created.id }, joblet: filled,
            transport: closed.transport === true,
            error: closed.error ?? 'the joblet editor did not close', validation: jobletValidation,
          };
        }
      }
      const source = {
        source: base.item,
        sourceId: model.id,
        joblet: newName,
        jobletId: created.id,
        jobletRevision: filled.revision,
        fillReceipt: filled.receipt,
        expectedRevision: plan.revision,
        nodes: plan.moves.nodes,
        boundary,
        portNames: { input: inputPort.name, output: outputPort.physical ?? outputPort.name },
        physicalPort: outputPort.physical ?? null,
        flowLabel: outputPort.name,
        sparkNative: sparkCut,
        upstreamMeta: plan.portContract?.upstreamMeta ?? null,
        fragments: (plan.moves?.fragments ?? []).map((fragment) => ({
          node: fragment.node,
          parameter: fragment.parameter,
          jobletCode: fragment.jobletCode,
          sourceCode: fragment.sourceCode,
        })),
        confirm: true,
      };
      const rewired = await safeRequest(`extractSource ${JSON.stringify(source)}`, 300_000);
      if (!rewired.ok) {
        return {
          ...plan,
          ok: false,
          dryRun: false,
          applied: true,
          step: 'extractSource',
          transport: rewired.transport === true,
          newItem: { ...plan.newItem, id: created.id },
          joblet: filled,
          error: rewired.error,
        };
      }
      let sourceBuild = null;
      if (fragmentList.length) {
        if (!rewired.revision) {
          return {
            ...plan, ok: false, applied: true, dryRun: false, step: 'buildSource',
            newItem: { ...plan.newItem, id: created.id }, joblet: filled, source: rewired,
            error: 'the source revision after extraction is unknown; build not attempted',
          };
        }
        if (parentId) {
          let liveParent = null;
          try {
            liveParent = await designFor(config, parentId);
          } catch (error) {
            liveParent = null;
          }
          if (!liveParent || liveParent.source === 'saved' || !activeReference(liveParent.xml)) {
            return {
              ...plan, ok: false, applied: true, dryRun: false, step: 'buildSource',
              newItem: { ...plan.newItem, id: created.id }, joblet: filled, source: rewired,
              error: `parent ${parentId} could not be re-validated live before the build`,
            };
          }
          plan.parentRevision = liveParent.revision;
        }
        sourceBuild = await toolMap.get('gui_build').handler(config, {
          item: fragmentList.length && base.kind !== 'job' ? parentId : model.id,
          source: 'editor', timeoutSec: 900,
          expectedRevision: fragmentList.length && base.kind !== 'job' ? plan.parentRevision : rewired.revision,
          pins: fragmentList.length
            ? [
              { id: created.id, revision: filled.revision },
              ...(base.kind !== 'job' ? [{ id: model.id, revision: rewired.revision }] : []),
            ]
            : undefined,
        }).catch((error) => ({ ok: false, transport: true, error: String(error) }));
        if (!sourceBuild || sourceBuild.ok === false) {
          return {
            ...plan, ok: false, applied: true, dryRun: false, step: 'buildSource',
            newItem: { ...plan.newItem, id: created.id }, joblet: filled, source: rewired,
            error: sourceBuild?.error ?? sourceBuild?.reason ?? 'source build failed',
            build: sourceBuild, validation: jobletValidation,
          };
        }
      }
      return {
        ...plan,
        ok: true,
        dryRun: false,
        applied: true,
        verified: fragmentList.length ? true : undefined,
        newItem: { ...plan.newItem, id: created.id, version: created.version },
        joblet: filled,
        source: rewired,
        builds: fragmentList.length ? { joblet: jobletValidation, source: sourceBuild } : undefined,
        canApply: true,
      };
    },
  },
  {
    name: 'engine_projects',
    description: 'Headless Talend CommandLine: init the local repository and list projects.',
    inputSchema: {
      type: 'object',
      properties: { project: { type: 'string', description: 'Project to log on before listing' } },
    },
    handler: (config, args) => engineProjects(config, args.project),
  },
  {
    name: 'engine_items',
    description: 'Headless Talend CommandLine: log on and list items. Needs a project with local credentials.',
    inputSchema: {
      type: 'object',
      properties: {
        project: { type: 'string' },
        filter: {
          type: 'string',
          description: 'Item filter: label="Exact", label%"J_Example*" for wildcard (percent is LIKE), path="Examples/*", type="Job"; combine with and/or/not',
        },
        metadata: { type: 'boolean', description: 'Include item metadata (-m)' },
      },
    },
    handler: (config, args) => engineItems(config, args),
  },
  {
    name: 'engine_build',
    description: 'Headless buildJob: log on, generate sources and build one job. Long-running.',
    inputSchema: {
      type: 'object',
      properties: {
        job: { type: 'string' },
        project: { type: 'string', description: 'Project to log on (defaults to --project)' },
        destination: { type: 'string' },
        context: { type: 'string' },
        timeoutSec: { type: 'number', default: 900 },
      },
      required: ['job'],
    },
    handler: (config, args) => engineBuild(config, args),
  },
  {
    name: 'engine_export',
    description: 'Headless exportJob: log on and export a job artifact to a directory. Needs a valid Studio licence.',
    inputSchema: {
      type: 'object',
      properties: {
        job: { type: 'string' },
        project: { type: 'string', description: 'Project to log on (defaults to --project)' },
        destination: { type: 'string' },
        context: { type: 'string' },
        timeoutSec: { type: 'number', default: 900 },
      },
      required: ['job', 'destination'],
    },
    handler: (config, args) => engineExport(config, args),
  },
  {
    name: 'engine_run',
    description: 'Headless executeJob: log on and run a job with its contexts. Requires VPN, Kerberos and reachable endpoints.',
    inputSchema: {
      type: 'object',
      properties: {
        job: { type: 'string' },
        project: { type: 'string', description: 'Project to log on (defaults to --project)' },
        context: { type: 'string' },
        timeoutSec: { type: 'number', default: 600 },
      },
      required: ['job'],
    },
    handler: (config, args) => engineRun(config, args),
  },
  {
    name: 'parameter_set',
    description: 'Set one scalar component parameter in a design. Refuses while Talend Studio is running.',
    inputSchema: {
      type: 'object',
      properties: {
        item: { type: 'string' },
        node: { type: 'string', description: 'Component UNIQUE_NAME, e.g. tJava_Dispatch' },
        parameter: { type: 'string', description: 'elementParameter name, e.g. CODE' },
        value: { type: 'string' },
      },
      required: ['item', 'node', 'parameter', 'value'],
    },
    handler: parameterSet,
  },
  {
    name: 'properties_set',
    description: 'Set label, purpose or description on an item sidecar .properties. Refuses while Talend Studio is running.',
    inputSchema: {
      type: 'object',
      properties: {
        item: { type: 'string' },
        label: { type: 'string' },
        purpose: { type: 'string' },
        description: { type: 'string' },
      },
      required: ['item'],
    },
    handler: propertiesSet,
  },
  {
    name: 'routine_write',
    description: 'Replace the Java source of a Routine item. Refuses while Talend Studio is running.',
    inputSchema: {
      type: 'object',
      properties: { item: { type: 'string' }, source: { type: 'string' } },
      required: ['item', 'source'],
    },
    handler: routineWrite,
  },
];

export const toolMap = new Map(tools.map((tool) => [tool.name, tool]));

function cleanLog(text) {
  return text
    .split('\n')
    .map((line) => line.trimEnd())
    .filter((line) => line.trim() !== '')
    .filter((line) => !/^!/.test(line))
    .filter((line) => !/^\s+(at |\.\.\.)/.test(line))
    .filter((line) => !/^(java\.|org\.|Caused by:|Framework arguments:|Command-line arguments:|eclipse\.buildId=|BootLoader constants:)/.test(line))
    .filter((line) => !/^(INFO|WARN|SEVERE):/.test(line))
    .filter((line) => !/^[A-Z][a-z]{2} \d+, \d{4} /.test(line))
    .filter((line) => !/\.java:\d+\)?$/.test(line))
    .join('\n')
    .trim();
}

export function render(result) {
  if (typeof result === 'string') return result;
  if (result && typeof result.stdout === 'string' && result.commands) {
    return [
      `commands: ${result.commands}`,
      `exit: ${result.exitCode} in ${result.durationMs} ms`,
      `completed: ${result.completed}`,
      '--- output ---',
      cleanLog(result.stdout) || '(no command output)',
      ...(result.exitCode === 0 && result.completed
        ? []
        : ['--- stderr tail ---', cleanLog(result.stderr)]),
    ].join('\n');
  }
  return text(result);
}
