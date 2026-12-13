import fs from 'node:fs/promises';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import {
  TRUSTED_ORIGIN,
  parseRemoteVersionManifest,
  sha256Hex,
  validateBundleArtifact,
  verifyBuiltinSnapshotDir,
} from './offline-bundle-core.mjs';

const EXCLUDED_NAMES = new Set([
  'node_modules',
  '.git',
  '.github',
  '.DS_Store',
  'Thumbs.db',
  'package.json',
  'package-lock.json',
]);

const EXCLUDED_DIR_PREFIXES = ['/app', '/admin', '/cdn-cgi'];
const EXCLUDED_FILE_EXT_RE =
  /\.(?:map|apk|aab|exe|msi|ipa|tar\.gz|tgz|zip|dmg|deb|rpm|appimage|7z|pkg|tar|gz|bz2|xz|sig|asc)$/i;

export function isExcludedBuiltinPath(relPosix) {
  if (typeof relPosix !== 'string' || !relPosix) {
    return true;
  }
  const lower = relPosix.toLowerCase();
  if (EXCLUDED_DIR_PREFIXES.some((prefix) => lower === prefix || lower.startsWith(`${prefix}/`))) {
    return true;
  }
  return EXCLUDED_FILE_EXT_RE.test(lower);
}

async function collectFiles(dir, rootDir, results = []) {
  const entries = await fs.readdir(dir, { withFileTypes: true });
  for (const entry of entries) {
    if (EXCLUDED_NAMES.has(entry.name)) {
      continue;
    }
    const full = path.join(dir, entry.name);
    const relPosix = '/' + path.relative(rootDir, full).split(path.sep).join('/');
    if (entry.isDirectory()) {
      if (isExcludedBuiltinPath(relPosix)) {
        continue;
      }
      await collectFiles(full, rootDir, results);
    } else if (entry.isFile()) {
      if (isExcludedBuiltinPath(relPosix)) {
        continue;
      }
      results.push({ full, relPosix });
    }
  }
  return results;
}

export async function prepareAndroidBuiltinSnapshot({
  distDir,
  versionFile,
  commitSha = 'unknown',
  buildTime = new Date().toISOString(),
  androidVersionName = '2.7.0',
  androidVersionCode = 1,
  outputDir,
}) {
  if (!distDir || !outputDir) {
    throw new Error('distDir and outputDir are required');
  }
  const absDist = path.resolve(distDir);
  const absOut = path.resolve(outputDir);
  const outDist = path.join(absOut, 'dist');

  const distStat = await fs.stat(absDist).catch(() => null);
  if (!distStat || !distStat.isDirectory()) {
    throw new Error(`Web build dist directory does not exist: ${absDist}`);
  }

  let webVersion = '0.0.0';
  if (versionFile) {
    const versionRaw = await fs.readFile(path.resolve(versionFile), 'utf8');
    webVersion = parseRemoteVersionManifest(versionRaw);
  }

  const indexBytes = await fs.readFile(path.join(absDist, 'index.html')).catch(() => null);
  if (!indexBytes) {
    throw new Error(`Built dist/index.html is missing in ${absDist}`);
  }
  validateBundleArtifact('/index.html', indexBytes);

  const collected = await collectFiles(absDist, absDist);
  if (collected.length < 2) {
    throw new Error(`Built dist directory looks empty or incomplete (${collected.length} files found)`);
  }

  const hasJsAsset = collected.some((item) => /\.(?:js|mjs)$/i.test(item.relPosix));
  if (!hasJsAsset) {
    throw new Error('Built dist directory contains no JS/MJS runtime bundle');
  }

  // Stage to a temporary folder before replacing outputDir cleanly
  const stageDir = path.join(path.dirname(absOut), `${path.basename(absOut)}.tmp-${process.pid}-${Date.now()}`);
  const stageDistDir = path.join(stageDir, 'dist');
  await fs.mkdir(stageDistDir, { recursive: true });

  try {
    const fileHashes = {};
    let totalBytes = 0;

    for (const item of collected.sort((a, b) => a.relPosix.localeCompare(b.relPosix))) {
      const data = await fs.readFile(item.full);
      validateBundleArtifact(item.relPosix, data);
      const dest = path.join(stageDistDir, item.relPosix.slice(1));
      await fs.mkdir(path.dirname(dest), { recursive: true });
      await fs.writeFile(dest, data);
      fileHashes[item.relPosix] = sha256Hex(data);
      totalBytes += data.byteLength;
    }

    const meta = {
      schemaVersion: 1,
      webVersion,
      commitSha: String(commitSha || 'unknown').trim() || 'unknown',
      buildTime: String(buildTime || new Date().toISOString()),
      androidVersionName: String(androidVersionName || '2.7.0'),
      androidVersionCode: Number(androidVersionCode) || 1,
      origin: TRUSTED_ORIGIN,
      fileCount: Object.keys(fileHashes).length,
      totalBytes,
      files: fileHashes,
    };

    await fs.writeFile(path.join(stageDir, 'builtin-meta.json'), JSON.stringify(meta, null, 2), 'utf8');

    const verification = await verifyBuiltinSnapshotDir(stageDir);
    if (!verification.valid) {
      throw new Error(`Staged Android built-in snapshot failed verification: ${verification.reason}`);
    }

    await fs.rm(absOut, { recursive: true, force: true });
    await fs.mkdir(path.dirname(absOut), { recursive: true });
    await fs.rename(stageDir, absOut);

    return meta;
  } catch (err) {
    await fs.rm(stageDir, { recursive: true, force: true }).catch(() => {});
    throw err;
  }
}

function parseCliArgs(argv) {
  const opts = {};
  for (let i = 0; i < argv.length; i += 1) {
    const key = argv[i];
    if (!key.startsWith('--')) continue;
    const name = key.slice(2);
    const val = argv[i + 1];
    if (val === undefined || val.startsWith('--')) {
      opts[name] = 'true';
    } else {
      opts[name] = val;
      i += 1;
    }
  }
  return opts;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const args = parseCliArgs(process.argv.slice(2));
  const meta = await prepareAndroidBuiltinSnapshot({
    distDir: args.dist,
    versionFile: args['version-file'],
    commitSha: args.commit || 'unknown',
    buildTime: args['build-time'] || new Date().toISOString(),
    androidVersionName: args['app-version'] || '2.7.0',
    androidVersionCode: Number(args['app-code'] || 1),
    outputDir: args.out || 'clients/android/android/app/src/main/assets/nightcord-builtin',
  });

  if (args['summary-json']) {
    await fs.writeFile(path.resolve(args['summary-json']), JSON.stringify(meta, null, 2), 'utf8');
  }
  console.log(
    `Prepared Android built-in Nightcord snapshot: webVersion=${meta.webVersion}, commit=${meta.commitSha}, files=${meta.fileCount}, bytes=${meta.totalBytes}`,
  );
}
