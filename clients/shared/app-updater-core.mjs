import crypto from 'node:crypto';
import {
  VERSION_MANIFEST_URL as WEB_VERSION_MANIFEST_URL,
  VersionedBundleStore,
} from './offline-bundle-core.mjs';

export const APP_UPDATE_MANIFEST_URL =
  'https://raw.githubusercontent.com/esahhk/nightcord-software/main/update.json';

export const ALLOWED_APP_UPDATE_HOSTS = Object.freeze([
  'raw.githubusercontent.com',
  'github.com',
  'objects.githubusercontent.com',
  'release-assets.githubusercontent.com',
  'github-releases.githubusercontent.com',
  'apps.apple.com',
]);

export const SUPPORTED_APP_PLATFORMS = Object.freeze([
  'android',
  'windows',
  'ios',
  'linux',
]);

export const MAX_UPDATE_MANIFEST_BYTES = 128 * 1024;
export const MAX_INSTALLER_DOWNLOAD_BYTES = 512 * 1024 * 1024;

export function buildAppUpdateCheckUrl(baseUrl = APP_UPDATE_MANIFEST_URL, nowMs = Date.now()) {
  const parsed = new URL(baseUrl);
  if (parsed.protocol !== 'https:' || parsed.hostname.toLowerCase() !== 'raw.githubusercontent.com') {
    throw new Error(`Untrusted app update manifest URL: ${baseUrl}`);
  }
  parsed.searchParams.set('_nc_ts', String(Math.floor(Number(nowMs) || 0)));
  return parsed.toString();
}

export function isTrustedAppUpdateUrl(rawUrl, options = {}) {
  if (!rawUrl || typeof rawUrl !== 'string') {
    return false;
  }
  const allowAppleStore = Boolean(options.allowAppleStore);
  let parsed;
  try {
    parsed = new URL(rawUrl.trim());
  } catch {
    return false;
  }
  if (parsed.protocol !== 'https:') {
    return false;
  }
  if (parsed.username || parsed.password) {
    return false;
  }
  if (parsed.port && parsed.port !== '443') {
    return false;
  }
  const host = parsed.hostname.toLowerCase();
  if (host === 'apps.apple.com') {
    return allowAppleStore;
  }
  return ALLOWED_APP_UPDATE_HOSTS.includes(host) && host !== 'apps.apple.com';
}

export function parseSemver(raw) {
  if (typeof raw !== 'string') {
    return null;
  }
  const trimmed = raw.trim().replace(/^v/i, '');
  const match = /^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$/.exec(trimmed);
  if (!match) {
    return null;
  }
  const major = Number(match[1]);
  const minor = Number(match[2]);
  const patch = Number(match[3]);
  if (!Number.isSafeInteger(major) || !Number.isSafeInteger(minor) || !Number.isSafeInteger(patch)) {
    return null;
  }
  const prerelease = match[4] ? match[4].split('.') : [];
  return {
    raw: trimmed,
    major,
    minor,
    patch,
    prerelease,
  };
}

export function compareSemver(aRaw, bRaw) {
  const a = typeof aRaw === 'string' ? parseSemver(aRaw) : aRaw;
  const b = typeof bRaw === 'string' ? parseSemver(bRaw) : bRaw;
  if (!a || !b) {
    throw new Error(`Invalid semantic version comparison: "${aRaw}" vs "${bRaw}"`);
  }
  if (a.major !== b.major) return a.major > b.major ? 1 : -1;
  if (a.minor !== b.minor) return a.minor > b.minor ? 1 : -1;
  if (a.patch !== b.patch) return a.patch > b.patch ? 1 : -1;

  if (a.prerelease.length === 0 && b.prerelease.length === 0) return 0;
  if (a.prerelease.length === 0) return 1;
  if (b.prerelease.length === 0) return -1;

  const len = Math.max(a.prerelease.length, b.prerelease.length);
  for (let i = 0; i < len; i++) {
    const segA = a.prerelease[i];
    const segB = b.prerelease[i];
    if (segA === undefined) return -1;
    if (segB === undefined) return 1;
    if (segA === segB) continue;

    const numA = /^\d+$/.test(segA) ? Number(segA) : null;
    const numB = /^\d+$/.test(segB) ? Number(segB) : null;
    if (numA !== null && numB !== null) {
      return numA > numB ? 1 : -1;
    }
    if (numA !== null) return -1;
    if (numB !== null) return 1;
    return segA > segB ? 1 : -1;
  }
  return 0;
}

export function isValidSha256Hex(raw) {
  return typeof raw === 'string' && /^[0-9a-f]{64}$/i.test(raw.trim());
}

export function sha256Hex(data) {
  return crypto.createHash('sha256').update(data).digest('hex');
}

export function parseAppUpdateManifest(manifestJsonText, platform) {
  if (typeof platform !== 'string' || !SUPPORTED_APP_PLATFORMS.includes(platform)) {
    throw new Error(`Unsupported platform: ${platform}`);
  }
  let parsed;
  try {
    parsed = typeof manifestJsonText === 'string' ? JSON.parse(manifestJsonText) : manifestJsonText;
  } catch {
    throw new Error('Malformed update.json payload');
  }
  if (!parsed || typeof parsed !== 'object' || !parsed.platforms || typeof parsed.platforms !== 'object') {
    throw new Error('update.json missing platforms object');
  }

  const entry = parsed.platforms[platform];
  if (!entry || typeof entry !== 'object') {
    throw new Error(`update.json missing platform entry for ${platform}`);
  }

  const latestVersion = typeof entry.latestVersion === 'string' ? entry.latestVersion.trim() : '';
  if (!parseSemver(latestVersion)) {
    throw new Error(`Invalid latestVersion for ${platform}: ${latestVersion}`);
  }

  const minimumRaw =
    typeof entry.minimumVersion === 'string' && entry.minimumVersion.trim()
      ? entry.minimumVersion.trim()
      : '0.0.0';
  if (!parseSemver(minimumRaw)) {
    throw new Error(`Invalid minimumVersion for ${platform}: ${minimumRaw}`);
  }

  const downloadUrl = typeof entry.downloadUrl === 'string' ? entry.downloadUrl.trim() : '';
  const releaseUrl = typeof entry.releaseUrl === 'string' ? entry.releaseUrl.trim() : '';
  const appStoreUrl = typeof entry.appStoreUrl === 'string' ? entry.appStoreUrl.trim() : '';
  const sha256 = typeof entry.sha256 === 'string' ? entry.sha256.trim().toLowerCase() : '';
  const changelog = typeof entry.changelog === 'string' ? entry.changelog.trim() : '';
  const size = Number.isFinite(Number(entry.size)) ? Math.max(0, Number(entry.size)) : 0;

  return {
    platform,
    latestVersion,
    minimumVersion: minimumRaw,
    forceUpdate: Boolean(entry.forceUpdate),
    changelog,
    downloadUrl,
    releaseUrl,
    appStoreUrl,
    sha256,
    size,
    fileName: typeof entry.fileName === 'string' ? entry.fileName.trim() : '',
    publishedAt: typeof entry.publishedAt === 'string' ? entry.publishedAt.trim() : '',
  };
}

export function evaluateAppUpdate(currentVersion, entry) {
  if (!parseSemver(currentVersion)) {
    throw new Error(`Invalid currentVersion: ${currentVersion}`);
  }
  const hasNewer = compareSemver(entry.latestVersion, currentVersion) > 0;
  const belowMinimum = compareSemver(currentVersion, entry.minimumVersion) < 0;

  if (!hasNewer && !belowMinimum) {
    return {
      status: 'up_to_date',
      updateAvailable: false,
      mandatory: false,
      allowLater: true,
      currentVersion,
      latestVersion: entry.latestVersion,
      minimumVersion: entry.minimumVersion,
      entry,
    };
  }

  const mandatory = Boolean(entry.forceUpdate || belowMinimum);
  const actionUrl = pickPlatformActionUrl(entry);
  if (!actionUrl) {
    throw new Error(`No trusted HTTPS update URL available for ${entry.platform}`);
  }
  if ((entry.platform === 'android' || entry.platform === 'windows') && !isValidSha256Hex(entry.sha256)) {
    throw new Error(`Missing or invalid SHA-256 digest for ${entry.platform} update v${entry.latestVersion}`);
  }

  return {
    status: mandatory ? 'forced_update' : 'optional_update',
    updateAvailable: true,
    mandatory,
    allowLater: !mandatory,
    currentVersion,
    latestVersion: entry.latestVersion,
    minimumVersion: entry.minimumVersion,
    belowMinimum,
    actionUrl,
    entry,
  };
}

export function pickPlatformActionUrl(entry) {
  if (entry.platform === 'ios') {
    for (const candidate of [entry.appStoreUrl, entry.releaseUrl, entry.downloadUrl]) {
      if (isTrustedAppUpdateUrl(candidate, { allowAppleStore: true })) {
        return candidate;
      }
    }
    return '';
  }
  if (isTrustedAppUpdateUrl(entry.downloadUrl)) {
    return entry.downloadUrl;
  }
  return '';
}

/**
 * Checks native app updates strictly via esahhk/nightcord-software update.json.
 * Never reads esahhk/nightcord_fan version.json and never blocks app startup on network errors.
 */
export async function checkAppUpdateOnLaunch({
  platform,
  currentVersion,
  fetchImpl = globalThis.fetch,
  manifestUrl = APP_UPDATE_MANIFEST_URL,
  nowMs = Date.now(),
  onDiagnosticError = null,
}) {
  const checkedUrl = buildAppUpdateCheckUrl(manifestUrl, nowMs);
  let bodyText = '';
  try {
    const response = await fetchImpl(checkedUrl, {
      headers: {
        Accept: 'application/json',
        'Cache-Control': 'no-cache',
      },
    });
    if (!response || !response.ok) {
      const code = response ? response.status : 0;
      throw new Error(`HTTP ${code} checking native update.json`);
    }
    bodyText = await response.text();
    if (Buffer.byteLength(bodyText, 'utf8') > MAX_UPDATE_MANIFEST_BYTES) {
      throw new Error('update.json exceeds max size limit');
    }
  } catch (err) {
    if (typeof onDiagnosticError === 'function') {
      onDiagnosticError({
        type: 'APP_UPDATE_CHECK_FAILED',
        severity: 'WARN',
        url: checkedUrl,
        message: err instanceof Error ? err.message : String(err),
      });
    }
    return {
      status: 'check_failed_continue',
      updateAvailable: false,
      mandatory: false,
      allowLater: true,
      canContinueStartup: true,
      checkedUrl,
      webManifestTouched: false,
      error: err instanceof Error ? err.message : String(err),
    };
  }

  try {
    const entry = parseAppUpdateManifest(bodyText, platform);
    const evaluation = evaluateAppUpdate(currentVersion, entry);
    return {
      ...evaluation,
      canContinueStartup: !evaluation.mandatory,
      checkedUrl,
      webManifestTouched: false,
    };
  } catch (err) {
    if (typeof onDiagnosticError === 'function') {
      onDiagnosticError({
        type: 'APP_UPDATE_INVALID_MANIFEST',
        severity: 'WARN',
        url: checkedUrl,
        message: err instanceof Error ? err.message : String(err),
      });
    }
    return {
      status: 'check_failed_continue',
      updateAvailable: false,
      mandatory: false,
      allowLater: true,
      canContinueStartup: true,
      checkedUrl,
      webManifestTouched: false,
      error: err instanceof Error ? err.message : String(err),
    };
  }
}

export function verifyDownloadedInstallerBytes(bytes, expectedSha256) {
  if (!isValidSha256Hex(expectedSha256)) {
    return { ok: false, reason: 'Missing expected SHA-256 digest' };
  }
  const buf = Buffer.isBuffer(bytes) ? bytes : Buffer.from(bytes);
  if (buf.byteLength === 0 || buf.byteLength > MAX_INSTALLER_DOWNLOAD_BYTES) {
    return { ok: false, reason: `Installer size out of bounds: ${buf.byteLength}` };
  }
  const actual = sha256Hex(buf);
  const ok = crypto.timingSafeEqual(
    Buffer.from(actual, 'hex'),
    Buffer.from(expectedSha256.trim().toLowerCase(), 'hex'),
  );
  return { ok, actualSha256: actual, expectedSha256: expectedSha256.trim().toLowerCase() };
}

/**
 * Coordinator proving web bundle updates (version.json) and native App updates (update.json)
 * stay strictly independent when both run at startup.
 */
export async function runDecoupledStartupChecks({
  platform,
  nativeAppVersion,
  webStoreRoot,
  siteFetcher,
  fetchWebVersionManifest,
  fetchImpl,
  appManifestUrl = APP_UPDATE_MANIFEST_URL,
  nowMs = Date.now(),
}) {
  if (appManifestUrl === WEB_VERSION_MANIFEST_URL) {
    throw new Error('App updater must never read web version.json');
  }
  const webStore = new VersionedBundleStore(webStoreRoot);
  const [appUpdate, webBundle] = await Promise.all([
    checkAppUpdateOnLaunch({
      platform,
      currentVersion: nativeAppVersion,
      fetchImpl,
      manifestUrl: appManifestUrl,
      nowMs,
    }),
    webStore.syncWithFetcher(siteFetcher, {
      fetchVersionManifest: fetchWebVersionManifest,
    }),
  ]);
  return { appUpdate, webBundle };
}
