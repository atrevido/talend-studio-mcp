const NAMED = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" };

export function decode(value) {
  return value.replace(/&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);/g, (match, entity) => {
    if (entity[0] === '#') {
      const code = entity[1] === 'x' || entity[1] === 'X'
        ? parseInt(entity.slice(2), 16)
        : parseInt(entity.slice(1), 10);
      return Number.isFinite(code) ? String.fromCodePoint(code) : match;
    }
    return NAMED[entity] ?? match;
  });
}

export function encode(value) {
  return value
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/\r?\n/g, '&#xA;');
}

// Minimal tag scanner for EMF-serialized Talend files. Plain regex would
// break on attribute order and escaped quotes; a real DOM parser adds nothing
// here because every read and write needs raw offsets, not a tree.
export function scan(text) {
  const tags = [];
  let i = 0;
  while ((i = text.indexOf('<', i)) >= 0) {
    if (text.startsWith('<!--', i)) {
      const end = text.indexOf('-->', i + 4);
      i = end < 0 ? text.length : end + 3;
      continue;
    }
    if (text.startsWith('<![CDATA[', i)) {
      const end = text.indexOf(']]>', i + 9);
      i = end < 0 ? text.length : end + 3;
      continue;
    }
    if (text.startsWith('<?', i)) {
      const end = text.indexOf('?>', i + 2);
      i = end < 0 ? text.length : end + 2;
      continue;
    }
    if (text.startsWith('<!', i)) {
      const end = text.indexOf('>', i + 2);
      i = end < 0 ? text.length : end + 1;
      continue;
    }

    const close = text[i + 1] === '/';
    let p = i + (close ? 2 : 1);
    const nameStart = p;
    while (p < text.length && !/[\s/>]/.test(text[p])) p++;
    const name = text.slice(nameStart, p);
    const attrs = Object.create(null);
    const spans = Object.create(null);

    while (p < text.length) {
      while (p < text.length && /\s/.test(text[p])) p++;
      if (text[p] === '>') { p++; break; }
      if (text[p] === '/') { p++; continue; }
      const attrStart = p;
      while (p < text.length && !/[\s=/>]/.test(text[p])) p++;
      const attrName = text.slice(attrStart, p);
      while (p < text.length && /\s/.test(text[p])) p++;
      if (text[p] !== '=') {
        if (attrName) attrs[attrName] = '';
        continue;
      }
      p++;
      while (p < text.length && /\s/.test(text[p])) p++;
      const quote = text[p];
      if (quote === '"' || quote === "'") {
        const valueStart = p + 1;
        const valueEnd = text.indexOf(quote, valueStart);
        const stop = valueEnd < 0 ? text.length : valueEnd;
        attrs[attrName] = decode(text.slice(valueStart, stop));
        spans[attrName] = [valueStart, stop];
        p = valueEnd < 0 ? text.length : valueEnd + 1;
      } else {
        const valueStart = p;
        while (p < text.length && !/[\s>]/.test(text[p])) p++;
        attrs[attrName] = decode(text.slice(valueStart, p));
        spans[attrName] = [valueStart, p];
      }
    }

    tags.push({
      name,
      attrs,
      spans,
      close,
      selfClosing: text.slice(i, p).trimEnd().endsWith('/>'),
      start: i,
      end: p,
    });
    i = p;
  }
  return tags;
}
