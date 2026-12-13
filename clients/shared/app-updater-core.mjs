import crypto from 'node:crypto';
import path from 'node:path';
import {
  VERSION_MANIFEST_URL as WEB_VERSION_MANIFEST_URL,
  VersionedBundleStore,
} from './offline-bundle-core.mjs';

export const OFFICIAL_SITE_HOST = 'nightcord.esahhk.xyz';
export const OFFICIAL_SITE_ORIGIN = 'https://nightcord.esahhk.xyz';
export const DOWNLOAD_SITE_HOST = 'download.esahhk.xyz';
export const DOWNLOAD_SITE_ORIGIN = 'https://download.esahhk.xyz';
export const GITHUB_RAW_RELEASE_BASE =
  'https://raw.githubusercontent.com/esahhk/nightcord-software/main/app/releases';
export const OFFICIAL_APP_UPDATE_MANIFEST_URL = 'https://nightcord.esahhk.xyz/app/update.json';
export const OFFICIAL_APP_VERSION_MANIFEST_URL = 'https://nightcord.esahhk.xyz/app/version.json';
export const OFFICIAL_APP_CATALOG_URL = 'https://nightcord.esahhk.xyz/app/releases/catalog.json';
export const GITHUB_APP_UPDATE_MANIFEST_URL =
  'https://raw.githubusercontent.com/esahhk/nightcord-software/main/update.json';
export const APP_UPDATE_MANIFEST_URL = GITHUB_APP_UPDATE_MANIFEST_URL;
export const APP_UPDATE_MANIFEST_URLS = Object.freeze([
  OFFICIAL_APP_UPDATE_MANIFEST_URL,
  OFFICIAL_APP_VERSION_MANIFEST_URL,
  OFFICIAL_APP_CATALOG_URL,
  GITHUB_APP_UPDATE_MANIFEST_URL,
]);

export const ALLOWED_APP_UPDATE_HOSTS = Object.freeze([
  DOWNLOAD_SITE_HOST,
  OFFICIAL_SITE_HOST,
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

export const MAX_UPDATE_MANIFEST_BYTES = 512 * 1024;
export const MAX_INSTALLER_DOWNLOAD_BYTES = 512 * 1024 * 1024;

export function buildAppUpdateCheckUrl(baseUrl = OFFICIAL_APP_UPDATE_MANIFEST_URL, nowMs = Date.now()) {
  const parsed = new URL(baseUrl);
  const host = parsed.hostname.toLowerCase();
  if (
    parsed.protocol !== 'https:' ||
    (host !== OFFICIAL_SITE_HOST && host !== 'raw.githubusercontent.com' && host !== 'github.com')
  ) {
    throw new Error(`Untrusted app update manifest URL: ${baseUrl}`);
  }
  parsed.searchParams.set('_nc_ts', String(Math.floor(Number(nowMs) || 0)));
  return parsed.toString();
}

export function getAppUpdateManifestUrls(overrideManifestUrl = null) {
  if (overrideManifestUrl && typeof overrideManifestUrl === 'string' && overrideManifestUrl.trim()) {
    const trimmed = overrideManifestUrl.trim();
    if (!isTrustedAppUpdateUrl(trimmed)) {
      throw new Error(`Untrusted app update manifest URL: ${trimmed}`);
    }
    return [trimmed];
  }
  return [...APP_UPDATE_MANIFEST_URLS];
}

export function looksLikeHtmlPayload(textOrBuffer, contentType = '') {
  const ct = String(contentType || '').toLowerCase();
  if (ct.includes('text/html') || ct.includes('application/xhtml+xml')) {
    return true;
  }
  const head = Buffer.isBuffer(textOrBuffer)
    ? textOrBuffer.subarray(0, 256).toString('utf8')
    : String(textOrBuffer || '').slice(0, 256);
  const trimmed = head.trimStart().toLowerCase();
  return (
    trimmed.startsWith('<!doctype') ||
    trimmed.startsWith('<html') ||
    trimmed.startsWith('<head') ||
    trimmed.startsWith('<body') ||
    trimmed.startsWith('<?xml')
  );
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

function defaultInstallerFileName(platform, latestVersion) {
  switch (platform) {
    case 'android':
      return `Nightcord-v${latestVersion}-android-release.apk`;
    case 'windows':
      return `Nightcord-v${latestVersion}-windows-x64-setup.exe`;
    case 'ios':
      return `Nightcord-v${latestVersion}-ios.ipa`;
    case 'linux':
      return `Nightcord-v${latestVersion}-linux-x64.tar.gz`;
    default:
      return '';
  }
}

function normalizeReleaseParts(version, fileName) {
  const cleanVer = String(version || '').trim().replace(/^v/i, '');
  const cleanFile = path.posix.basename(String(fileName || '').trim());
  if (!cleanVer || !cleanFile || cleanFile.includes('..') || cleanVer.includes('..')) {
    return null;
  }
  return {
    encodedVer: encodeURIComponent(cleanVer),
    encodedFile: encodeURIComponent(cleanFile),
  };
}

export function buildPrimaryDownloadServerUrl(version, fileName) {
  const parts = normalizeReleaseParts(version, fileName);
  if (!parts) {
    return '';
  }
  return `${DOWNLOAD_SITE_ORIGIN}/app/releases/${parts.encodedVer}/${parts.encodedFile}`;
}

export function buildOfficialReleaseUrl(version, fileName) {
  const parts = normalizeReleaseParts(version, fileName);
  if (!parts) {
    return '';
  }
  return `${OFFICIAL_SITE_ORIGIN}/app/releases/${parts.encodedVer}/${parts.encodedFile}`;
}

export function buildGithubRawReleaseUrl(version, fileName) {
  const parts = normalizeReleaseParts(version, fileName);
  if (!parts) {
    return '';
  }
  return `${GITHUB_RAW_RELEASE_BASE}/${parts.encodedVer}/${parts.encodedFile}`;
}

function extractManifestFromCatalog(parsed, platform) {
  if (!parsed || typeof parsed !== 'object' || !Array.isArray(parsed.releases) || parsed.releases.length === 0) {
    return null;
  }
  const latestTag = typeof parsed.latestVersion === 'string' ? parsed.latestVersion.trim() : '';
  const selected =
    (latestTag &&
      parsed.releases.find((rel) => rel && String(rel.version || '').trim() === latestTag)) ||
    parsed.releases[0];
  if (!selected || !selected.manifest || typeof selected.manifest !== 'object') {
    return null;
  }
  const cloned = structuredClone(selected.manifest);
  const entry = cloned?.platforms?.[platform];
  if (!entry || typeof entry !== 'object') {
    return cloned;
  }
  if (Array.isArray(selected.assets)) {
    const matchedAsset =
      selected.assets.find((a) => a && a.platform === platform && a.isPrimary) ||
      selected.assets.find((a) => a && a.platform === platform && (!entry.fileName || a.name === entry.fileName));
    if (matchedAsset && typeof matchedAsset.path === 'string' && matchedAsset.path.startsWith('/app/releases/')) {
      entry.catalogDownloadPath = matchedAsset.path;
      entry.officialDownloadUrl = `${DOWNLOAD_SITE_ORIGIN}${matchedAsset.path}`;
      entry.officialSiteMirrorUrl = `${OFFICIAL_SITE_ORIGIN}${matchedAsset.path}`;
    }
  }
  return cloned;
}

export function isInstallerArtifactForPlatform(platform, fileNameOrUrl) {
  const lower = String(fileNameOrUrl || '').trim().toLowerCase().split('?')[0].split('#')[0];
  if (!lower) {
    return true;
  }
  switch (platform) {
    case 'android':
      return !/\.(exe|msi|ipa|tar\.gz|tgz|dmg|deb|rpm|appimage)$/.test(lower) &&
        (!lower.includes('.') || lower.endsWith('.apk'));
    case 'windows':
      return !/\.(apk|ipa|tar\.gz|tgz|dmg|deb|rpm|appimage)$/.test(lower) &&
        (!lower.includes('.') || lower.endsWith('.exe') || lower.endsWith('.msi'));
    case 'linux':
      return !/\.(apk|exe|msi|ipa|dmg)$/.test(lower) &&
        (!lower.includes('.') ||
          lower.endsWith('.tar.gz') ||
          lower.endsWith('.tgz') ||
          lower.endsWith('.appimage') ||
          lower.endsWith('.deb') ||
          lower.endsWith('.rpm'));
    case 'ios':
      return !/\.(apk|exe|msi|tar\.gz|tgz|dmg|deb|rpm|appimage)$/.test(lower) &&
        (!lower.includes('.') || lower.endsWith('.ipa'));
    default:
      return false;
  }
}

export function buildInstallerDownloadCandidates(entry) {
  if (!entry || typeof entry !== 'object') {
    return [];
  }
  const candidates = [];
  const pushIfTrusted = (url) => {
    const clean = typeof url === 'string' ? url.trim() : '';
    if (
      clean &&
      isTrustedAppUpdateUrl(clean) &&
      isInstallerArtifactForPlatform(entry.platform, clean) &&
      !candidates.includes(clean)
    ) {
      candidates.push(clean);
    }
  };

  const fileName = entry.fileName || defaultInstallerFileName(entry.platform, entry.latestVersion);
  if (entry.catalogDownloadPath && typeof entry.catalogDownloadPath === 'string' && entry.catalogDownloadPath.startsWith('/app/releases/')) {
    pushIfTrusted(`${DOWNLOAD_SITE_ORIGIN}${entry.catalogDownloadPath}`);
  }
  pushIfTrusted(entry.officialDownloadUrl);
  pushIfTrusted(buildPrimaryDownloadServerUrl(entry.latestVersion, fileName));
  pushIfTrusted(entry.officialSiteMirrorUrl);
  pushIfTrusted(buildOfficialReleaseUrl(entry.latestVersion, fileName));
  pushIfTrusted(buildGithubRawReleaseUrl(entry.latestVersion, fileName));
  pushIfTrusted(entry.downloadUrl);
  return candidates;
}

export function parseAppUpdateManifest(manifestJsonText, platform) {
  if (typeof platform !== 'string' || !SUPPORTED_APP_PLATFORMS.includes(platform)) {
    throw new Error(`Unsupported platform: ${platform}`);
  }
  if (typeof manifestJsonText === 'string' && looksLikeHtmlPayload(manifestJsonText)) {
    throw new Error('Expected JSON manifest, received HTML fallback');
  }
  let parsed;
  try {
    parsed = typeof manifestJsonText === 'string' ? JSON.parse(manifestJsonText) : manifestJsonText;
  } catch {
    throw new Error('Malformed update.json payload');
  }

  if (parsed && typeof parsed === 'object' && !parsed.platforms && Array.isArray(parsed.releases)) {
    parsed = extractManifestFromCatalog(parsed, platform);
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
  const officialDownloadUrl =
    typeof entry.officialDownloadUrl === 'string' && entry.officialDownloadUrl.trim()
      ? entry.officialDownloadUrl.trim()
      : '';
  const releaseUrl = typeof entry.releaseUrl === 'string' ? entry.releaseUrl.trim() : '';
  const appStoreUrl = typeof entry.appStoreUrl === 'string' ? entry.appStoreUrl.trim() : '';
  const sha256 = typeof entry.sha256 === 'string' ? entry.sha256.trim().toLowerCase() : '';
  const changelog = typeof entry.changelog === 'string' ? entry.changelog.trim() : '';
  const size = Number.isFinite(Number(entry.size)) ? Math.max(0, Number(entry.size)) : 0;
  const fileName =
    typeof entry.fileName === 'string' && entry.fileName.trim()
      ? entry.fileName.trim()
      : defaultInstallerFileName(platform, latestVersion);
  if (!isInstallerArtifactForPlatform(platform, fileName)) {
    throw new Error(`Mismatched installer fileName for ${platform}: ${fileName}`);
  }

  const normalized = {
    platform,
    latestVersion,
    minimumVersion: minimumRaw,
    forceUpdate: Boolean(entry.forceUpdate),
    changelog,
    downloadUrl,
    catalogDownloadPath:
      typeof entry.catalogDownloadPath === 'string' ? entry.catalogDownloadPath.trim() : '',
    officialDownloadUrl:
      officialDownloadUrl ||
      (platform !== 'ios' ? buildPrimaryDownloadServerUrl(latestVersion, fileName) : ''),
    officialSiteMirrorUrl:
      typeof entry.officialSiteMirrorUrl === 'string' ? entry.officialSiteMirrorUrl.trim() : '',
    releaseUrl,
    appStoreUrl,
    sha256,
    size,
    fileName,
    publishedAt: typeof entry.publishedAt === 'string' ? entry.publishedAt.trim() : '',
  };
  normalized.downloadUrls = buildInstallerDownloadCandidates(normalized);
  return normalized;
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
      downloadUrls: [],
      entry,
    };
  }

  const mandatory = Boolean(entry.forceUpdate || belowMinimum);
  const actionUrl = pickPlatformActionUrl(entry);
  const downloadUrls =
    entry.platform === 'ios'
      ? [actionUrl].filter(Boolean)
      : buildInstallerDownloadCandidates(entry);
  if (!actionUrl && downloadUrls.length === 0) {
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
    actionUrl: actionUrl || downloadUrls[0],
    downloadUrls,
    entry,
  };
}

export function pickPlatformActionUrl(entry) {
  if (entry.platform === 'ios') {
    const fileName = entry.fileName || defaultInstallerFileName('ios', entry.latestVersion);
    for (const candidate of [
      entry.appStoreUrl,
      buildPrimaryDownloadServerUrl(entry.latestVersion, fileName),
      entry.officialDownloadUrl,
      buildOfficialReleaseUrl(entry.latestVersion, fileName),
      buildGithubRawReleaseUrl(entry.latestVersion, fileName),
      entry.releaseUrl,
      entry.downloadUrl,
    ]) {
      if (isTrustedAppUpdateUrl(candidate, { allowAppleStore: true })) {
        return candidate;
      }
    }
    return '';
  }
  const candidates = buildInstallerDownloadCandidates(entry);
  return candidates[0] || '';
}

/**
 * Checks native app updates preferring the official website (/app/update.json, /app/version.json,
 * /app/releases/catalog.json) and automatically falling back to esahhk/nightcord-software update.json.
 * Never reads esahhk/nightcord_fan version.json and never blocks app startup on network errors.
 */
export async function checkAppUpdateOnLaunch({
  platform,
  currentVersion,
  fetchImpl = globalThis.fetch,
  manifestUrl = null,
  manifestUrls = null,
  nowMs = Date.now(),
  onDiagnosticError = null,
}) {
  const candidates = Array.isArray(manifestUrls) && manifestUrls.length > 0
    ? manifestUrls
    : getAppUpdateManifestUrls(manifestUrl);

  const attemptErrors = [];
  for (const candidateUrl of candidates) {
    const checkedUrl = buildAppUpdateCheckUrl(candidateUrl, nowMs);
    try {
      const response = await fetchImpl(checkedUrl, {
        headers: {
          Accept: 'application/json',
          'Cache-Control': 'no-cache',
        },
      });
      if (!response || !response.ok) {
        const code = response ? response.status : 0;
        throw new Error(`HTTP ${code} checking ${candidateUrl}`);
      }
      const contentType =
        typeof response.headers?.get === 'function' ? response.headers.get('content-type') || '' : '';
      const bodyText = await response.text();
      if (Buffer.byteLength(bodyText, 'utf8') > MAX_UPDATE_MANIFEST_BYTES) {
        throw new Error(`Manifest exceeds max size limit from ${candidateUrl}`);
      }
      if (looksLikeHtmlPayload(bodyText, contentType)) {
        throw new Error(`HTML fallback received instead of JSON from ${candidateUrl}`);
      }
      const entry = parseAppUpdateManifest(bodyText, platform);
      const evaluation = evaluateAppUpdate(currentVersion, entry);
      return {
        ...evaluation,
        canContinueStartup: !evaluation.mandatory,
        checkedUrl,
        sourceUrl: candidateUrl,
        fallbackUsed: attemptErrors.length > 0,
        attemptErrors,
        webManifestTouched: false,
      };
    } catch (err) {
      attemptErrors.push(`${candidateUrl}: ${err instanceof Error ? err.message : String(err)}`);
    }
  }

  const combinedError = attemptErrors.join(' | ');
  const isInvalidManifest = attemptErrors.some(
    (msg) => msg.includes('Malformed') || msg.includes('HTML fallback') || msg.includes('Invalid'),
  );
  if (typeof onDiagnosticError === 'function') {
    onDiagnosticError({
      type: isInvalidManifest ? 'APP_UPDATE_INVALID_MANIFEST' : 'APP_UPDATE_CHECK_FAILED',
      severity: 'WARN',
      url: candidates[candidates.length - 1] || APP_UPDATE_MANIFEST_URL,
      message: combinedError,
    });
  }
  return {
    status: 'check_failed_continue',
    updateAvailable: false,
    mandatory: false,
    allowLater: true,
    canContinueStartup: true,
    checkedUrl: buildAppUpdateCheckUrl(candidates[0], nowMs),
    fallbackUsed: attemptErrors.length > 1,
    attemptErrors,
    webManifestTouched: false,
    error: combinedError,
  };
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

export async function downloadAndVerifyInstallerWithFallback({
  update,
  fetchImpl = globalThis.fetch,
  onDiagnosticError = null,
}) {
  const candidates =
    Array.isArray(update?.downloadUrls) && update.downloadUrls.length > 0
      ? update.downloadUrls
      : buildInstallerDownloadCandidates(update?.entry || update);
  const expectedSha256 = update?.entry?.sha256 || update?.sha256 || '';
  if (!isValidSha256Hex(expectedSha256)) {
    throw new Error('Missing expected SHA-256 digest');
  }
  if (candidates.length === 0) {
    throw new Error('No trusted installer download URL available');
  }

  const errors = [];
  for (const url of candidates) {
    if (!isTrustedAppUpdateUrl(url)) {
      errors.push(`${url}: untrusted host`);
      continue;
    }
    try {
      const response = await fetchImpl(url);
      if (!response || !response.ok) {
        throw new Error(`HTTP ${response ? response.status : 0}`);
      }
      const contentType =
        typeof response.headers?.get === 'function' ? response.headers.get('content-type') || '' : '';
      const arr = await response.arrayBuffer();
      const buf = Buffer.from(arr);
      if (looksLikeHtmlPayload(buf, contentType)) {
        throw new Error('Received HTML fallback instead of binary installer');
      }
      const check = verifyDownloadedInstallerBytes(buf, expectedSha256);
      if (!check.ok) {
        throw new Error(check.reason || `SHA-256 mismatch (got ${check.actualSha256})`);
      }
      return {
        bytes: buf,
        sha256: check.actualSha256,
        sourceUrl: url,
        fallbackUsed: errors.length > 0,
        attemptErrors: errors,
      };
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      errors.push(`${url}: ${msg}`);
      if (typeof onDiagnosticError === 'function') {
        onDiagnosticError({
          type: msg.includes('SHA-256') ? 'APP_UPDATE_SHA256_MISMATCH' : 'APP_UPDATE_DOWNLOAD_FAILED',
          severity: 'WARN',
          url,
          message: msg,
        });
      }
    }
  }
  throw new Error(`All installer download sources failed: ${errors.join(' | ')}`);
}

/**
 * Coordinator proving web bundle updates (version.json) and native App updates (update.json / /app/version.json)
 * stay strictly independent when both run at startup.
 */
export async function runDecoupledStartupChecks({
  platform,
  nativeAppVersion,
  webStoreRoot,
  siteFetcher,
  fetchWebVersionManifest,
  fetchImpl,
  appManifestUrl = null,
  appManifestUrls = null,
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
      manifestUrls: appManifestUrls,
      nowMs,
    }),
    webStore.syncWithFetcher(siteFetcher, {
      fetchVersionManifest: fetchWebVersionManifest,
    }),
  ]);
  return { appUpdate, webBundle };
}
