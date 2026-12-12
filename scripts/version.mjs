import { readFileSync, writeFileSync } from 'node:fs';

const versionFile = new URL('../VERSION', import.meta.url);
const packageFile = new URL('../talend-mcp/package.json', import.meta.url);
const manifestFile = new URL('../talend-studio-bridge/META-INF/MANIFEST.MF', import.meta.url);
const semver = /^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$/;
const bundleVersion = /^Bundle-Version:([^\r\n]*)$/gm;

try {
  const [next, ...extra] = process.argv.slice(2);
  if (extra.length || (next !== undefined && !semver.test(next))) {
    throw new Error('Usage: node scripts/version.mjs [X.Y.Z] (numeric SemVer without leading zeros)');
  }

  const pkg = JSON.parse(readFileSync(packageFile, 'utf8'));
  const manifest = readFileSync(manifestFile, 'utf8');
  const headers = [...manifest.matchAll(bundleVersion)];
  if (headers.length !== 1) throw new Error('Expected exactly one Bundle-Version header in MANIFEST.MF');
  if (!pkg || !Object.hasOwn(pkg, 'version')) throw new Error('Missing version in package.json');

  if (next !== undefined) {
    writeFileSync(versionFile, `${next}\n`);
    writeFileSync(packageFile, `${JSON.stringify({ ...pkg, version: next }, null, 2)}\n`);
    writeFileSync(manifestFile, manifest.replace(bundleVersion, `Bundle-Version: ${next}`));
    console.log(next);
  } else {
    const version = readFileSync(versionFile, 'utf8').replace(/\r?\n$/, '');
    const header = headers[0][1];
    if (!semver.test(version) || pkg.version !== version || header !== ` ${version}`) {
      throw new Error(`Invalid or mismatched versions: VERSION=${JSON.stringify(version)}, package.json=${JSON.stringify(pkg.version)}, MANIFEST.MF=${JSON.stringify(header)}`);
    }
    console.log(version);
  }
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
