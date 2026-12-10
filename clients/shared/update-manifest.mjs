import crypto from 'node:crypto';
import fs from 'node:fs/promises';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { parseSemver } from './app-updater-core.mjs';

const DEFAULT_REPO = 'esahhk/nightcord-software';

export async function computeFileDigest(filePath) {
  const bytes = await fs.readFile(filePath);
  const sha256 = crypto.createHash('sha256').update(bytes).digest('hex');
  return {
    fileName: path.basename(filePath),
    size: bytes.byteLength,
    sha256,
  };
}

export async function buildUpdatedManifest({
  existingManifest = null,
  version,
  tag,
  repo = DEFAULT_REPO,
  assetsDir,
  minimumVersion = '',
  forceUpdate = false,
  changelog = '',
  publishedAt = new Date().toISOString(),
  appStoreUrl = '',
}) {
  const cleanVer = String(version || '').trim().replace(/^v/i, '');
  if (!parseSemver(cleanVer)) {
    throw new Error(`Invalid release semver version: "${version}"`);
  }
  const cleanTag = String(tag || `v${cleanVer}`).trim();
  const minVerRaw = String(minimumVersion || '').trim().replace(/^v/i, '');
  if (minVerRaw && !parseSemver(minVerRaw)) {
    throw new Error(`Invalid minimumVersion: "${minimumVersion}"`);
  }

  const prevPlatforms = (existingManifest && existingManifest.platforms) || {};
  const assetEntries = assetsDir ? await fs.readdir(assetsDir) : [];

  async function findDigest(suffix) {
    const match = assetEntries.find((name) => name.endsWith(suffix));
    if (!match) {
      return null;
    }
    return computeFileDigest(path.join(assetsDir, match));
  }

  const apkDigest = await findDigest('-android-release.apk');
  const aabDigest = await findDigest('-android-release.aab');
  const exeDigest = await findDigest('-windows-x64-setup.exe');
  const msiDigest = await findDigest('-windows-x64.msi');
  const ipaDigest = await findDigest('-ios.ipa');
  const linuxDigest = await findDigest('-linux-x64.tar.gz');

  const releaseUrl = `https://github.com/${repo}/releases/tag/${cleanTag}`;
  const downloadBase = `https://github.com/${repo}/releases/download/${cleanTag}`;
  const cleanChangelog =
    String(changelog || '').trim() || `Nightcord v${cleanVer} release (${cleanTag}).`;

  function resolveMinimum(platformKey) {
    if (minVerRaw) {
      return minVerRaw;
    }
    const prevMin = prevPlatforms[platformKey]?.minimumVersion;
    if (typeof prevMin === 'string' && parseSemver(prevMin)) {
      return prevMin;
    }
    return cleanVer;
  }

  const androidFile = apkDigest?.fileName || `Nightcord-v${cleanVer}-android-release.apk`;
  const aabFile = aabDigest?.fileName || `Nightcord-v${cleanVer}-android-release.aab`;
  const exeFile = exeDigest?.fileName || `Nightcord-v${cleanVer}-windows-x64-setup.exe`;
  const msiFile = msiDigest?.fileName || `Nightcord-v${cleanVer}-windows-x64.msi`;
  const ipaFile = ipaDigest?.fileName || `Nightcord-v${cleanVer}-ios.ipa`;
  const linuxFile = linuxDigest?.fileName || `Nightcord-v${cleanVer}-linux-x64.tar.gz`;

  return {
    schemaVersion: 1,
    updatedAt: publishedAt,
    platforms: {
      android: {
        latestVersion: cleanVer,
        minimumVersion: resolveMinimum('android'),
        forceUpdate: Boolean(forceUpdate),
        changelog: cleanChangelog,
        releaseUrl,
        downloadUrl: `${downloadBase}/${androidFile}`,
        sha256: apkDigest?.sha256 || '',
        size: apkDigest?.size || 0,
        fileName: androidFile,
        aabFileName: aabFile,
        aabSha256: aabDigest?.sha256 || '',
        publishedAt,
      },
      windows: {
        latestVersion: cleanVer,
        minimumVersion: resolveMinimum('windows'),
        forceUpdate: Boolean(forceUpdate),
        changelog: cleanChangelog,
        releaseUrl,
        downloadUrl: `${downloadBase}/${exeFile}`,
        sha256: exeDigest?.sha256 || '',
        size: exeDigest?.size || 0,
        fileName: exeFile,
        msiUrl: `${downloadBase}/${msiFile}`,
        msiSha256: msiDigest?.sha256 || '',
        msiSize: msiDigest?.size || 0,
        publishedAt,
      },
      ios: {
        latestVersion: cleanVer,
        minimumVersion: resolveMinimum('ios'),
        forceUpdate: Boolean(forceUpdate),
        changelog: cleanChangelog,
        releaseUrl,
        downloadUrl: `${downloadBase}/${ipaFile}`,
        appStoreUrl:
          String(appStoreUrl || '').trim() ||
          String(prevPlatforms.ios?.appStoreUrl || '').trim(),
        sha256: ipaDigest?.sha256 || '',
        size: ipaDigest?.size || 0,
        fileName: ipaFile,
        publishedAt,
      },
      linux: {
        latestVersion: cleanVer,
        minimumVersion: resolveMinimum('linux'),
        forceUpdate: Boolean(forceUpdate),
        changelog: cleanChangelog,
        releaseUrl,
        downloadUrl: `${downloadBase}/${linuxFile}`,
        sha256: linuxDigest?.sha256 || '',
        size: linuxDigest?.size || 0,
        fileName: linuxFile,
        publishedAt,
      },
    },
  };
}

function parseCliArgs(argv) {
  const args = {};
  for (let i = 0; i < argv.length; i++) {
    const key = argv[i];
    if (!key.startsWith('--')) continue;
    const name = key.slice(2);
    const val = argv[i + 1];
    if (val === undefined || val.startsWith('--')) {
      args[name] = 'true';
    } else {
      args[name] = val;
      i++;
    }
  }
  return args;
}

async function runCli() {
  const args = parseCliArgs(process.argv.slice(2));
  const outPath = path.resolve(args.out || 'update.json');
  const existingPath = args.in ? path.resolve(args.in) : outPath;
  let existingManifest = null;
  try {
    const raw = await fs.readFile(existingPath, 'utf8');
    existingManifest = JSON.parse(raw);
  } catch {
    existingManifest = null;
  }

  const nextManifest = await buildUpdatedManifest({
    existingManifest,
    version: args.version,
    tag: args.tag,
    repo: args.repo || DEFAULT_REPO,
    assetsDir: args['assets-dir'] ? path.resolve(args['assets-dir']) : '',
    minimumVersion: args['minimum-version'] || '',
    forceUpdate: String(args['force-update'] || '').toLowerCase() === 'true',
    changelog: args.changelog || '',
    publishedAt: args['published-at'] || new Date().toISOString(),
    appStoreUrl: args['app-store-url'] || '',
  });

  const tmpPath = `${outPath}.tmp`;
  await fs.writeFile(tmpPath, `${JSON.stringify(nextManifest, null, 2)}\n`, 'utf8');
  await fs.rename(tmpPath, outPath);
  console.log(`Updated native app update manifest at ${outPath} (v${nextManifest.platforms.android.latestVersion})`);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  runCli().catch((err) => {
    console.error(err);
    process.exit(1);
  });
}
