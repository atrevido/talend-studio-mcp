import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';

export function guiPort(config) {
  if (config.guiPort) return Number(config.guiPort);
  try {
    return Number(fs.readFileSync(path.join(os.homedir(), '.talend-mcp', 'port'), 'utf8').trim());
  } catch {
    return 47531;
  }
}

// One line in, one JSON line out. The bridge lives inside the Studio JVM, so
// no JSON parser is needed on the Java side and the wire stays debuggable.
export function guiRequest(config, line, timeoutMs = 15_000) {
  const port = guiPort(config);
  return new Promise((resolve, reject) => {
    const socket = net.connect({ host: '127.0.0.1', port });
    socket.setEncoding('utf8');
    let buffer = '';
    const fail = (error) => {
      socket.destroy();
      reject(new Error(`Studio bridge on 127.0.0.1:${port} unavailable: ${error.message}`));
    };
    socket.setTimeout(timeoutMs, () => fail(new Error('timeout')));
    socket.on('error', fail);
    socket.on('end', () => fail(new Error('closed before a complete response')));
    socket.on('connect', () => socket.write(`${line}\n`));
    socket.on('data', (chunk) => {
      buffer += chunk;
      const newline = buffer.indexOf('\n');
      if (newline < 0) return;
      const payload = buffer.slice(0, newline);
      socket.destroy();
      try {
        resolve(JSON.parse(payload));
      } catch (error) {
        reject(new Error(`invalid bridge response: ${payload.slice(0, 200)}`));
      }
    });
  });
}
