import crypto from 'node:crypto';
import { execSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import zlib from 'node:zlib';

const DEFAULT_BASE_URL =
  process.env.OTA_BASE_URL || 'https://raw.githubusercontent.com/nvlocpl/ClipAI-Studio/ota';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const ROOT_DIR = path.resolve(__dirname, '..');
const DIST_DIR = path.join(ROOT_DIR, 'dist');
const OTA_OUT_DIR = path.join(ROOT_DIR, 'ota-release');
const BUNDLES_OUT_DIR = path.join(OTA_OUT_DIR, 'bundles');
const PKG_PATH = path.join(ROOT_DIR, 'package.json');
const VERSION_TS_PATH = path.join(ROOT_DIR, 'src', 'constants', 'version.ts');

function parseCliArgs(argv) {
  let explicitVersion = null;
  let sameVersion = false;
  let notes = '';
  let baseUrl = DEFAULT_BASE_URL;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--same' || arg === '--no-bump') {
      sameVersion = true;
    } else if ((arg === '--version' || arg === '--ver') && argv[i + 1]) {
      explicitVersion = argv[++i];
    } else if (arg === '--notes' && argv[i + 1]) {
      notes = argv[++i];
    } else if (arg === '--base-url' && argv[i + 1]) {
      baseUrl = argv[++i].replace(/\/+$/, '');
    }
  }
  return { explicitVersion, sameVersion, notes: notes.trim(), baseUrl };
}

function bumpPatchVersion(version) {
  const parts = version.trim().replace(/^v/i, '').split('.').map((n) => Number.parseInt(n, 10));
  if (parts.length !== 3 || parts.some((n) => Number.isNaN(n) || n < 0)) {
    throw new Error(`Invalid version: "${version}"`);
  }
  return `${parts[0]}.${parts[1]}.${parts[2] + 1}`;
}

function makeCrc32Table() {
  const table = new Uint32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    table[n] = c >>> 0;
  }
  return table;
}

const CRC32_TABLE = makeCrc32Table();

function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) c = CRC32_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}

function toDosDateTime(date) {
  const year = Math.max(1980, date.getFullYear());
  const dosTime =
    ((date.getHours() & 0x1f) << 11) | ((date.getMinutes() & 0x3f) << 5) | ((date.getSeconds() >> 1) & 0x1f);
  const dosDate =
    (((year - 1980) & 0x7f) << 9) | (((date.getMonth() + 1) & 0x0f) << 5) | (date.getDate() & 0x1f);
  return { dosTime, dosDate };
}

function collectFilesRecursively(baseDir, currentDir = baseDir) {
  const results = [];
  const entries = fs.readdirSync(currentDir, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name));
  for (const entry of entries) {
    const fullPath = path.join(currentDir, entry.name);
    if (entry.isDirectory()) {
      results.push(...collectFilesRecursively(baseDir, fullPath));
    } else if (entry.isFile()) {
      results.push({ fullPath, relPosix: path.relative(baseDir, fullPath).split(path.sep).join('/') });
    }
  }
  return results;
}

function buildZipFromDirectory(sourceDir) {
  const files = collectFilesRecursively(sourceDir);
  if (files.length === 0) throw new Error('dist/ is empty.');

  const localParts = [];
  const centralParts = [];
  let offset = 0;
  const { dosTime, dosDate } = toDosDateTime(new Date());

  for (const file of files) {
    const raw = fs.readFileSync(file.fullPath);
    const deflated = zlib.deflateRawSync(raw, { level: 9 });
    const useDeflate = deflated.length < raw.length;
    const payload = useDeflate ? deflated : raw;
    const method = useDeflate ? 8 : 0;
    const fileCrc = crc32(raw);
    const nameBuf = Buffer.from(file.relPosix, 'utf8');

    const localHeader = Buffer.alloc(30);
    localHeader.writeUInt32LE(0x04034b50, 0);
    localHeader.writeUInt16LE(20, 4);
    localHeader.writeUInt16LE(0x0800, 6);
    localHeader.writeUInt16LE(method, 8);
    localHeader.writeUInt16LE(dosTime, 10);
    localHeader.writeUInt16LE(dosDate, 12);
    localHeader.writeUInt32LE(fileCrc, 14);
    localHeader.writeUInt32LE(payload.length, 18);
    localHeader.writeUInt32LE(raw.length, 22);
    localHeader.writeUInt16LE(nameBuf.length, 26);
    localHeader.writeUInt16LE(0, 28);

    const centralHeader = Buffer.alloc(46);
    centralHeader.writeUInt32LE(0x02014b50, 0);
    centralHeader.writeUInt16LE(20, 4);
    centralHeader.writeUInt16LE(20, 6);
    centralHeader.writeUInt16LE(0x0800, 8);
    centralHeader.writeUInt16LE(method, 10);
    centralHeader.writeUInt16LE(dosTime, 12);
    centralHeader.writeUInt16LE(dosDate, 14);
    centralHeader.writeUInt32LE(fileCrc, 16);
    centralHeader.writeUInt32LE(payload.length, 20);
    centralHeader.writeUInt32LE(raw.length, 24);
    centralHeader.writeUInt16LE(nameBuf.length, 28);
    centralHeader.writeUInt16LE(0, 30);
    centralHeader.writeUInt16LE(0, 32);
    centralHeader.writeUInt16LE(0, 34);
    centralHeader.writeUInt16LE(0, 36);
    centralHeader.writeUInt32LE(0, 38);
    centralHeader.writeUInt32LE(offset, 42);

    localParts.push(localHeader, nameBuf, payload);
    centralParts.push(centralHeader, nameBuf);
    offset += localHeader.length + nameBuf.length + payload.length;
  }

  const centralBuffer = Buffer.concat(centralParts);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(files.length, 8);
  eocd.writeUInt16LE(files.length, 10);
  eocd.writeUInt32LE(centralBuffer.length, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(0, 20);

  return { zipBuffer: Buffer.concat([...localParts, centralBuffer, eocd]), fileCount: files.length };
}

function main() {
  const args = parseCliArgs(process.argv.slice(2));
  const pkg = JSON.parse(fs.readFileSync(PKG_PATH, 'utf8'));
  const prevVersion = String(pkg.version || '1.0.0');

  let targetVersion = prevVersion;
  if (args.explicitVersion) targetVersion = args.explicitVersion.replace(/^v/i, '');
  else if (!args.sameVersion) targetVersion = bumpPatchVersion(prevVersion);

  if (targetVersion !== prevVersion) {
    pkg.version = targetVersion;
    fs.writeFileSync(PKG_PATH, `${JSON.stringify(pkg, null, 2)}\n`, 'utf8');
  }
  fs.mkdirSync(path.dirname(VERSION_TS_PATH), { recursive: true });
  fs.writeFileSync(VERSION_TS_PATH, `export const APP_WEB_VERSION = '${targetVersion}';\n`, 'utf8');

  execSync('npm run build', { cwd: ROOT_DIR, stdio: 'inherit', shell: true });
  fs.mkdirSync(BUNDLES_OUT_DIR, { recursive: true });

  const zipFileName = `${targetVersion}.zip`;
  const { zipBuffer, fileCount } = buildZipFromDirectory(DIST_DIR);
  fs.writeFileSync(path.join(BUNDLES_OUT_DIR, zipFileName), zipBuffer);

  const checksum = crypto.createHash('sha256').update(zipBuffer).digest('hex');
  const manifest = {
    version: targetVersion,
    url: `${args.baseUrl}/bundles/${zipFileName}`,
    checksum,
    ...(args.notes ? { notes: args.notes } : {}),
    releasedAt: new Date().toISOString(),
  };

  fs.writeFileSync(path.join(OTA_OUT_DIR, 'version.json'), `${JSON.stringify(manifest, null, 2)}\n`, 'utf8');
  fs.writeFileSync(path.join(OTA_OUT_DIR, '.nojekyll'), '', 'utf8');
  console.log(`[ClipAI OTA] Built v${targetVersion} (${fileCount} files, ${(zipBuffer.length / 1024).toFixed(1)} KB)`);
}

main();
