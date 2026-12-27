import crypto from 'node:crypto';
import fs from 'node:fs/promises';
import path from 'node:path';

export const TRUSTED_HOST = 'nightcord.esahhk.xyz';
export const TRUSTED_ORIGIN = 'https://nightcord.esahhk.xyz';
export const OFFICIAL_VERSION_MANIFEST_URL = 'https://nightcord.esahhk.xyz/version.json';
export const GITHUB_VERSION_MANIFEST_URL =
  'https://raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json';
export const VERSION_MANIFEST_URL = GITHUB_VERSION_MANIFEST_URL;
export const VERSION_MANIFEST_URLS = Object.freeze([
  OFFICIAL_VERSION_MANIFEST_URL,
  GITHUB_VERSION_MANIFEST_URL,
]);

export const CORE_NIGHTCORD_PATHS = [
  '/favicon.svg',
  '/favicon-32x32.png',
  '/apple-touch-icon.png',
  '/k-avatar-512.png',
  '/assets/avatars/enanan.png',
  '/assets/avatars/amia.png',
];

const STATIC_EXT_RE =
  /\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|gif|ico|woff2?|ttf|otf|json|txt|mp3|wav|ogg|mp4|webm|wasm)$/i;
const NON_WEB_ARCHIVE_EXT_RE =
  /\.(?:map|apk|aab|exe|msi|ipa|tar\.gz|tgz|zip|dmg|deb|rpm|appimage|7z|pkg|tar|gz|bz2|xz)$/i;

function isExcludedWebBundlePath(pathname) {
  if (typeof pathname !== 'string' || !pathname) return true;
  const lower = pathname.toLowerCase();
  return (
    lower === '/api' ||
    lower.startsWith('/api/') ||
    lower === '/app' ||
    lower.startsWith('/app/') ||
    lower === '/admin' ||
    lower.startsWith('/admin/') ||
    lower === '/cdn-cgi' ||
    lower.startsWith('/cdn-cgi/') ||
    NON_WEB_ARCHIVE_EXT_RE.test(lower)
  );
}

export function buildCacheBustedUrl(baseUrl, now = Date.now(), nonce = Math.random().toString(36).slice(2, 8)) {
  const url = new URL(baseUrl);
  url.searchParams.set('_nc_ts', String(now));
  url.searchParams.set('_nc_n', String(nonce));
  return url.toString();
}

export function looksLikeHtmlPayload(rawPayload, contentType = '') {
  const ct = String(contentType || '').toLowerCase();
  if (ct.includes('text/html') || ct.includes('application/xhtml+xml')) {
    return true;
  }
  const head = Buffer.isBuffer(rawPayload)
    ? rawPayload.subarray(0, 256).toString('utf8')
    : String(rawPayload || '').slice(0, 256);
  const trimmed = head.trimStart().toLowerCase();
  return (
    trimmed.startsWith('<!doctype') ||
    trimmed.startsWith('<html') ||
    trimmed.startsWith('<head') ||
    trimmed.startsWith('<body') ||
    trimmed.startsWith('<?xml')
  );
}

export function parseRemoteVersionManifest(rawPayload, contentType = '') {
  if (looksLikeHtmlPayload(rawPayload, contentType)) {
    throw new Error('Expected version.json JSON, received HTML fallback');
  }
  const text = Buffer.isBuffer(rawPayload)
    ? rawPayload.toString('utf8')
    : typeof rawPayload === 'string'
      ? rawPayload
      : '';
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch {
    throw new Error('Invalid remote version.json payload');
  }
  if (parsed && typeof parsed === 'object' && parsed.platforms && typeof parsed.platforms === 'object') {
    throw new Error('Native update manifest rejected when parsing web version.json');
  }
  const version = typeof parsed?.version === 'string' ? parsed.version.trim() : '';
  if (
    !version ||
    version.length > 64 ||
    /[\s/\\]/.test(version) ||
    version.includes('..') ||
    !/^[\x21-\x7E]+$/.test(version)
  ) {
    throw new Error(`Invalid version field in version.json: "${version}"`);
  }
  return version;
}

export async function fetchRemoteVersionManifestWithFallback({
  fetchImpl = globalThis.fetch,
  urls = VERSION_MANIFEST_URLS,
  now = Date.now(),
  nonce = Math.random().toString(36).slice(2, 8),
} = {}) {
  const errors = [];
  let sawOffline = false;
  for (const baseUrl of urls) {
    const busted = buildCacheBustedUrl(baseUrl, now, nonce);
    try {
      const response = await fetchImpl(busted, {
        headers: {
          Accept: 'application/json',
          'Cache-Control': 'no-cache, no-store, max-age=0',
        },
      });
      if (!response || !response.ok) {
        throw new Error(`HTTP ${response ? response.status : 0}`);
      }
      const ct = typeof response.headers?.get === 'function' ? response.headers.get('content-type') || '' : '';
      const text = await response.text();
      const version = parseRemoteVersionManifest(text, ct);
      return {
        version,
        sourceUrl: baseUrl,
        fallbackUsed: errors.length > 0,
        attemptErrors: errors,
      };
    } catch (err) {
      if (err?.isOffline) {
        sawOffline = true;
      }
      errors.push(`${baseUrl}: ${err instanceof Error ? err.message : String(err)}`);
    }
  }
  const finalErr = new Error(`All web version.json sources failed: ${errors.join(' | ')}`);
  if (sawOffline) {
    finalErr.isOffline = true;
  }
  throw finalErr;
}

export function buildWebAssetFallbackUrls(assetPath) {
  const normalized = normalizeSameOriginPath(assetPath);
  if (!normalized || normalized === '/' || normalized === '/index.html') {
    return normalized ? [`${TRUSTED_ORIGIN}${normalized === '/index.html' ? '/' : normalized}`] : [];
  }
  const urls = [`${TRUSTED_ORIGIN}${normalized}`];
  // Static unhashed public or /src/assets files in esahhk/nightcord_fan can safely fall back to GitHub raw.
  const isHashedViteAsset = /^\/assets\/[^/]+-[A-Za-z0-9_-]{6,}\./.test(normalized);
  if (!isHashedViteAsset) {
    if (normalized.startsWith('/src/assets/')) {
      urls.push(`https://raw.githubusercontent.com/esahhk/nightcord_fan/main${normalized}`);
    } else if (
      normalized === '/favicon.svg' ||
      normalized === '/favicon-32x32.png' ||
      normalized === '/apple-touch-icon.png' ||
      normalized === '/k-avatar-512.png' ||
      normalized.startsWith('/assets/avatars/')
    ) {
      urls.push(`https://raw.githubusercontent.com/esahhk/nightcord_fan/main/public${normalized}`);
    }
  }
  return urls;
}

export function sha256Hex(buffer) {
  return crypto.createHash('sha256').update(buffer).digest('hex');
}

export function normalizeSameOriginPath(rawRef, baseUrl = `${TRUSTED_ORIGIN}/`) {
  if (typeof rawRef !== 'string') return null;
  const trimmed = rawRef.trim();
  if (!trimmed || trimmed.startsWith('#') || trimmed.startsWith('?')) return null;

  const lower = trimmed.toLowerCase();
  if (
    lower.startsWith('data:') ||
    lower.startsWith('blob:') ||
    lower.startsWith('javascript:') ||
    lower.startsWith('mailto:') ||
    lower.startsWith('http://')
  ) {
    return null;
  }

  if (lower.startsWith('//')) return null;

  let resolved;
  try {
    resolved = new URL(trimmed, baseUrl);
  } catch {
    return null;
  }

  if (resolved.protocol !== 'https:') return null;
  if (resolved.hostname.toLowerCase() !== TRUSTED_HOST) return null;
  if (resolved.port && resolved.port !== '443') return null;

  // Reject raw traversal attempts outside trusted origin root or encoded dot/slash escapes.
  if (
    lower.includes('%2e') ||
    lower.includes('\\') ||
    lower.includes('%5c')
  ) {
    return null;
  }

  const pathname = resolved.pathname || '/';
  if (isExcludedWebBundlePath(pathname)) return null;
  if (pathname.includes('..') || pathname.includes('\\')) return null;

  // Reject explicit caller-supplied cross-directory traversal like /assets/../../etc/passwd
  // while permitting valid bundler-relative chunk references such as ../fonts/foo.woff2 resolved inside origin.
  if (trimmed.startsWith('/') && trimmed.includes('..')) {
    return null;
  }

  return pathname;
}

export function resolveRelativeAssetPath(rawRef, sourceFilePath = '/assets/index.js') {
  if (typeof rawRef !== 'string') return null;
  const trimmed = rawRef.trim();
  if (!trimmed) return null;
  const cleanSource = normalizeSameOriginPath(sourceFilePath, `${TRUSTED_ORIGIN}/`) || '/assets/index.js';
  const baseUrl = `${TRUSTED_ORIGIN}${cleanSource}`;
  if (trimmed.startsWith('./') || trimmed.startsWith('../')) {
    const parentSegments = cleanSource.split('/').filter(Boolean).slice(0, -1);
    const refSegments = trimmed.split('?')[0].split('#')[0].split('/').filter(Boolean);
    let depth = parentSegments.length;
    for (const seg of refSegments) {
      if (seg === '.') continue;
      if (seg === '..') {
        depth -= 1;
        if (depth < 0) return null;
      } else {
        depth += 1;
      }
    }
    try {
      const resolved = new URL(trimmed, baseUrl);
      if (resolved.origin !== TRUSTED_ORIGIN) return null;
      return normalizeSameOriginPath(resolved.pathname, `${TRUSTED_ORIGIN}/`);
    } catch {
      return null;
    }
  }
  return normalizeSameOriginPath(trimmed, baseUrl);
}

export function extractAssetsFromHtml(html) {
  if (typeof html !== 'string' || !html.trim()) return [];
  const found = new Set(CORE_NIGHTCORD_PATHS);

  const attrRe = /\b(?:src|href|content|poster)\s*=\s*["']([^"']+)["']/gi;
  let match;
  while ((match = attrRe.exec(html)) !== null) {
    const normalized = normalizeSameOriginPath(match[1]);
    if (!normalized || normalized === '/') continue;
    if (
      normalized.startsWith('/assets/') ||
      normalized.startsWith('/src/assets/') ||
      STATIC_EXT_RE.test(normalized)
    ) {
      found.add(normalized);
    }
  }
  return Array.from(found).sort();
}

export function extractAssetsFromCode(codeText, sourceFilePath = '/assets/index.js') {
  if (typeof codeText !== 'string' || !codeText) return [];
  const found = new Set();

  const patterns = [
    /["'`](\/(?:assets|src\/assets)\/[A-Za-z0-9_./-]+\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|gif|ico|woff2?|ttf|otf|json|mp3|wav|ogg|mp4|webm|wasm))["'`]/g,
    /["'`](\.\.?\/[A-Za-z0-9_./-]+\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|gif|ico|woff2?|ttf|otf|json|mp3|wav|ogg|mp4|webm|wasm))["'`]/g,
    /url\(\s*["']?([^)"']+)["']?\s*\)/gi,
  ];

  for (const re of patterns) {
    let m;
    while ((m = re.exec(codeText)) !== null) {
      const normalized = resolveRelativeAssetPath(m[1], sourceFilePath);
      if (normalized && STATIC_EXT_RE.test(normalized)) {
        found.add(normalized);
      }
    }
  }
  return Array.from(found).sort();
}

export function validateBundleArtifact(assetPath, buffer) {
  if (!Buffer.isBuffer(buffer) || buffer.byteLength === 0) {
    throw new Error(`Empty response body for ${assetPath}`);
  }

  if (assetPath === '/index.html' || assetPath === '/') {
    const html = buffer.toString('utf8');
    if (!html.includes('id="root"') && !html.includes("id='root'")) {
      throw new Error('Remote index.html is missing Nightcord #root mount container');
    }
    if (!/<script\b/i.test(html)) {
      throw new Error('Remote index.html is missing JavaScript bundle entry');
    }
  } else if (/\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|gif|ico|woff2?|ttf|otf|json|wasm|mp3|wav|ogg|mp4|webm)$/i.test(assetPath)) {
    const head = buffer.subarray(0, 256).toString('utf8').trimStart().toLowerCase();
    if (head.startsWith('<!doctype html') || head.startsWith('<html')) {
      throw new Error(`Expected static asset for ${assetPath}, received HTML fallback`);
    }
  }
}

export function buildVersionId(indexSha256, assetHashes) {
  const hash = crypto.createHash('sha256');
  hash.update(`index:${indexSha256}\n`);
  for (const key of Object.keys(assetHashes).sort()) {
    hash.update(`${key}:${assetHashes[key]}\n`);
  }
  return `v-${hash.digest('hex').slice(0, 16)}`;
}

export function safeResolveInVersionDir(versionDir, requestPathname) {
  let cleanPath = (requestPathname || '/').split('?')[0].split('#')[0];
  if (cleanPath === '/' || cleanPath === '') {
    cleanPath = '/index.html';
  }
  if (!cleanPath.startsWith('/')) {
    cleanPath = `/${cleanPath}`;
  }

  const rootResolved = path.resolve(versionDir);
  const candidate = path.resolve(rootResolved, `.${cleanPath}`);
  if (
    candidate !== rootResolved &&
    !candidate.startsWith(`${rootResolved}${path.sep}`)
  ) {
    return null;
  }
  return candidate;
}

export function guessContentType(assetPath) {
  const lower = assetPath.toLowerCase();
  if (lower.endsWith('.html')) return 'text/html; charset=utf-8';
  if (lower.endsWith('.js') || lower.endsWith('.mjs')) return 'application/javascript; charset=utf-8';
  if (lower.endsWith('.css')) return 'text/css; charset=utf-8';
  if (lower.endsWith('.svg')) return 'image/svg+xml';
  if (lower.endsWith('.png')) return 'image/png';
  if (lower.endsWith('.jpg') || lower.endsWith('.jpeg')) return 'image/jpeg';
  if (lower.endsWith('.webp')) return 'image/webp';
  if (lower.endsWith('.gif')) return 'image/gif';
  if (lower.endsWith('.ico')) return 'image/x-icon';
  if (lower.endsWith('.json')) return 'application/json; charset=utf-8';
  if (lower.endsWith('.woff2')) return 'font/woff2';
  if (lower.endsWith('.woff')) return 'font/woff';
  if (lower.endsWith('.ttf')) return 'font/ttf';
  if (lower.endsWith('.otf')) return 'font/otf';
  if (lower.endsWith('.mp3')) return 'audio/mpeg';
  if (lower.endsWith('.wav')) return 'audio/wav';
  if (lower.endsWith('.ogg')) return 'audio/ogg';
  if (lower.endsWith('.mp4')) return 'video/mp4';
  if (lower.endsWith('.webm')) return 'video/webm';
  if (lower.endsWith('.wasm')) return 'application/wasm';
  return 'application/octet-stream';
}

export async function verifyBuiltinSnapshotDir(builtinRootDir) {
  try {
    const metaPath = path.join(builtinRootDir, 'builtin-meta.json');
    const distDir = path.join(builtinRootDir, 'dist');
    const meta = JSON.parse(await fs.readFile(metaPath, 'utf8'));
    if (!meta || typeof meta.webVersion !== 'string' || !meta.files || typeof meta.files['/index.html'] !== 'string') {
      return { valid: false, reason: 'Invalid builtin-meta.json schema' };
    }
    for (const [assetPath, expectedSha] of Object.entries(meta.files)) {
      if (isExcludedWebBundlePath(assetPath)) {
        return { valid: false, reason: `Non-web artifact disallowed in builtin snapshot: ${assetPath}` };
      }
      const diskPath = safeResolveInVersionDir(distDir, assetPath);
      if (!diskPath) return { valid: false, reason: `Unsafe builtin path: ${assetPath}` };
      const bytes = await fs.readFile(diskPath);
      if (sha256Hex(bytes) !== expectedSha) {
        return { valid: false, reason: `SHA-256 mismatch on builtin asset ${assetPath}` };
      }
    }
    return { valid: true, meta };
  } catch (err) {
    return { valid: false, reason: String(err?.message || err) };
  }
}

export class VersionedBundleStore {
  constructor(cacheRootDir) {
    this.cacheRootDir = path.resolve(cacheRootDir);
    this.stagingDir = path.join(this.cacheRootDir, 'staging');
    this.versionsDir = path.join(this.cacheRootDir, 'versions');
    this.currentPointerFile = path.join(this.cacheRootDir, 'current.json');
  }

  async ensureLayout() {
    await fs.mkdir(this.stagingDir, { recursive: true });
    await fs.mkdir(this.versionsDir, { recursive: true });
  }

  async readCurrentPointer() {
    try {
      const raw = await fs.readFile(this.currentPointerFile, 'utf8');
      const parsed = JSON.parse(raw);
      if (!parsed || typeof parsed.activeVersionId !== 'string' || !parsed.activeVersionId) {
        return null;
      }
      return parsed;
    } catch {
      return null;
    }
  }

  async verifyVersionComplete(versionId) {
    if (!versionId || versionId.includes('..') || versionId.includes('/') || versionId.includes('\\')) {
      return false;
    }
    const vDir = path.join(this.versionsDir, versionId);
    try {
      const manifestRaw = await fs.readFile(path.join(vDir, 'manifest.json'), 'utf8');
      const manifest = JSON.parse(manifestRaw);
      if (!manifest || !manifest.files || typeof manifest.files['/index.html'] !== 'string') {
        return false;
      }
      for (const [assetPath, expectedSha] of Object.entries(manifest.files)) {
        const diskPath = safeResolveInVersionDir(vDir, assetPath);
        if (!diskPath) return false;
        const data = await fs.readFile(diskPath);
        if (sha256Hex(data) !== expectedSha) {
          return false;
        }
      }
      return true;
    } catch {
      return false;
    }
  }

  async readVersionManifest(versionId) {
    if (!versionId || versionId.includes('..') || versionId.includes('/') || versionId.includes('\\')) {
      return null;
    }
    try {
      const manifestRaw = await fs.readFile(path.join(this.versionsDir, versionId, 'manifest.json'), 'utf8');
      return JSON.parse(manifestRaw);
    } catch {
      return null;
    }
  }

  async listVerifiedHistoricalVersions(excludeVersionId = null) {
    await this.ensureLayout();
    const entries = await fs.readdir(this.versionsDir).catch(() => []);
    const records = [];
    for (const entry of entries) {
      if (entry === excludeVersionId) continue;
      if (await this.verifyVersionComplete(entry)) {
        const manifest = await this.readVersionManifest(entry);
        records.push({
          versionId: entry,
          remoteVersion: manifest?.remoteVersion || null,
          createdAt: manifest?.createdAt || '',
          fileCount: Object.keys(manifest?.files || {}).length,
        });
      }
    }
    records.sort((a, b) => String(b.createdAt).localeCompare(String(a.createdAt)));
    return records;
  }

  async writeJsonAtomic(targetPath, data) {
    const tmpPath = `${targetPath}.tmp-${process.pid}-${Date.now()}`;
    await fs.writeFile(tmpPath, JSON.stringify(data, null, 2), 'utf8');
    await fs.rename(tmpPath, targetPath);
  }

  async syncWithFetcher(fetcher, options = {}) {
    await this.ensureLayout();
    const log = typeof options.onLog === 'function' ? options.onLog : () => {};
    const maxHistoricalVersions =
      typeof options.maxHistoricalVersions === 'number' && options.maxHistoricalVersions >= 0
        ? Math.floor(options.maxHistoricalVersions)
        : 0;

    let builtinMeta = null;
    if (options.builtinRootDir) {
      const check = await verifyBuiltinSnapshotDir(options.builtinRootDir);
      if (check.valid) {
        builtinMeta = check.meta;
        log('builtin_check', { valid: true, webVersion: builtinMeta.webVersion, fileCount: builtinMeta.fileCount });
      } else {
        log('builtin_check', { valid: false, reason: check.reason });
      }
    }

    const current = await this.readCurrentPointer();
    const hasValidCurrent = current ? await this.verifyVersionComplete(current.activeVersionId) : false;
    let activeBefore = hasValidCurrent ? current.activeVersionId : null;
    let activeManifest = activeBefore ? await this.readVersionManifest(activeBefore) : null;
    let activeRemoteVersion =
      activeBefore
        ? (typeof current?.remoteVersion === 'string' && current.remoteVersion.trim()
            ? current.remoteVersion.trim()
            : typeof activeManifest?.remoteVersion === 'string' && activeManifest.remoteVersion.trim()
              ? activeManifest.remoteVersion.trim()
              : null)
        : null;

    if (!activeBefore) {
      const historical = await this.listVerifiedHistoricalVersions();
      if (historical.length > 0) {
        activeBefore = historical[0].versionId;
        activeManifest = await this.readVersionManifest(activeBefore);
        activeRemoteVersion = historical[0].remoteVersion;
        log('fallback_to_historical_cache', { versionId: activeBefore, remoteVersion: activeRemoteVersion });
      }
    }

    let resolvedRemoteVersion = null;
    if (typeof options.fetchVersionManifest === 'function') {
      try {
        const versionPayload = await options.fetchVersionManifest();
        resolvedRemoteVersion = parseRemoteVersionManifest(versionPayload);
        log('version_check_success', { remoteVersion: resolvedRemoteVersion });
      } catch (error) {
        log('version_check_failed', { error: String(error?.message || error), isOffline: Boolean(error?.isOffline) });
        if (activeBefore) {
          return {
            status: error?.isOffline ? 'offline_cached' : 'update_failed_fallback',
            canEnterApp: true,
            activeVersionId: activeBefore,
            remoteVersion: activeRemoteVersion,
            resourceSource: 'online_cache',
            skippedSiteRequests: true,
            errorMessage: String(error?.message || error),
          };
        }
        if (builtinMeta) {
          return {
            status: error?.isOffline ? 'offline_using_builtin' : 'update_failed_using_builtin',
            canEnterApp: true,
            activeVersionId: null,
            remoteVersion: builtinMeta.webVersion,
            resourceSource: 'apk_builtin',
            skippedSiteRequests: true,
            errorMessage: String(error?.message || error),
          };
        }
        if (error?.isOffline) {
          return {
            status: 'first_boot_offline',
            canEnterApp: false,
            activeVersionId: null,
            remoteVersion: null,
            resourceSource: 'none',
            errorMessage: String(error?.message || error),
          };
        }
        resolvedRemoteVersion = null;
      }

      if (activeBefore && resolvedRemoteVersion && activeRemoteVersion === resolvedRemoteVersion) {
        await this.writeJsonAtomic(this.currentPointerFile, {
          activeVersionId: activeBefore,
          remoteVersion: resolvedRemoteVersion,
          updatedAt: current?.updatedAt || new Date().toISOString(),
          lastCheckedAt: new Date().toISOString(),
        });
        log('version_up_to_date', { remoteVersion: resolvedRemoteVersion, source: 'online_cache' });
        return {
          status: 'up_to_date',
          canEnterApp: true,
          activeVersionId: activeBefore,
          remoteVersion: resolvedRemoteVersion,
          resourceSource: 'online_cache',
          skippedSiteRequests: true,
          fileCount: Object.keys(activeManifest?.files || {}).length,
        };
      }

      if (!activeBefore && builtinMeta && resolvedRemoteVersion && builtinMeta.webVersion === resolvedRemoteVersion) {
        log('version_up_to_date', { remoteVersion: resolvedRemoteVersion, source: 'apk_builtin' });
        return {
          status: 'using_builtin_version',
          canEnterApp: true,
          activeVersionId: null,
          remoteVersion: builtinMeta.webVersion,
          resourceSource: 'apk_builtin',
          skippedSiteRequests: true,
          fileCount: builtinMeta.fileCount,
        };
      }
    }

    let stagePath = null;
    try {
      log('download_started', { targetVersion: resolvedRemoteVersion || 'unknown' });
      const indexBytes = await fetcher('/');
      validateBundleArtifact('/index.html', indexBytes);
      const htmlText = indexBytes.toString('utf8');
      const indexSha = sha256Hex(indexBytes);

      const queue = extractAssetsFromHtml(htmlText);
      const downloaded = new Map();
      downloaded.set('/index.html', indexBytes);

      const visited = new Set(['/index.html']);
      while (queue.length > 0) {
        const nextPath = queue.shift();
        if (!nextPath || visited.has(nextPath)) continue;
        visited.add(nextPath);

        const body = await fetcher(nextPath);
        validateBundleArtifact(nextPath, body);
        downloaded.set(nextPath, body);

        if (/\.(?:js|mjs|css)$/i.test(nextPath)) {
          const extra = extractAssetsFromCode(body.toString('utf8'), nextPath);
          for (const extraPath of extra) {
            if (!visited.has(extraPath)) {
              queue.push(extraPath);
            }
          }
        }
      }

      const fileHashes = {};
      for (const [assetPath, bytes] of downloaded.entries()) {
        fileHashes[assetPath] = sha256Hex(bytes);
      }

      const versionId = buildVersionId(indexSha, fileHashes);
      if (activeBefore && activeBefore === versionId) {
        if (resolvedRemoteVersion && activeRemoteVersion && activeRemoteVersion !== resolvedRemoteVersion) {
          throw new Error(
            `Stale CDN content detected: remoteVersion bumped ${activeRemoteVersion} -> ${resolvedRemoteVersion} while site bundle hash (${versionId}) remained unchanged`,
          );
        }
        if (resolvedRemoteVersion && activeManifest && activeManifest.remoteVersion !== resolvedRemoteVersion) {
          await this.writeJsonAtomic(
            path.join(this.versionsDir, activeBefore, 'manifest.json'),
            { ...activeManifest, remoteVersion: resolvedRemoteVersion },
          );
        }
        await this.writeJsonAtomic(this.currentPointerFile, {
          activeVersionId: activeBefore,
          remoteVersion: resolvedRemoteVersion ?? activeRemoteVersion,
          updatedAt: current?.updatedAt || new Date().toISOString(),
          lastCheckedAt: new Date().toISOString(),
        });
        log('version_up_to_date', { remoteVersion: resolvedRemoteVersion ?? activeRemoteVersion, source: 'online_cache' });
        return {
          status: 'up_to_date',
          canEnterApp: true,
          activeVersionId: activeBefore,
          remoteVersion: resolvedRemoteVersion ?? activeRemoteVersion,
          resourceSource: 'online_cache',
          skippedSiteRequests: false,
          fileCount: downloaded.size,
        };
      }

      stagePath = path.join(this.stagingDir, `${versionId}-${Date.now()}`);
      await fs.mkdir(stagePath, { recursive: true });

      for (const [assetPath, bytes] of downloaded.entries()) {
        const dest = safeResolveInVersionDir(stagePath, assetPath);
        if (!dest) throw new Error(`Unsafe asset path rejected: ${assetPath}`);
        await fs.mkdir(path.dirname(dest), { recursive: true });
        await fs.writeFile(dest, bytes);
      }

      const manifest = {
        versionId,
        remoteVersion: resolvedRemoteVersion,
        origin: TRUSTED_ORIGIN,
        createdAt: new Date().toISOString(),
        files: fileHashes,
      };
      await this.writeJsonAtomic(path.join(stagePath, 'manifest.json'), manifest);

      const finalVersionDir = path.join(this.versionsDir, versionId);
      await fs.rm(finalVersionDir, { recursive: true, force: true });
      await fs.rename(stagePath, finalVersionDir);
      stagePath = null;

      const verified = await this.verifyVersionComplete(versionId);
      if (!verified) {
        await fs.rm(finalVersionDir, { recursive: true, force: true });
        throw new Error('Newly promoted bundle failed integrity verification');
      }

      await this.writeJsonAtomic(this.currentPointerFile, {
        activeVersionId: versionId,
        remoteVersion: resolvedRemoteVersion,
        updatedAt: new Date().toISOString(),
        lastCheckedAt: new Date().toISOString(),
      });

      const entries = await fs.readdir(this.versionsDir);
      const otherDirs = [];
      for (const entry of entries) {
        if (entry !== versionId) {
          const m = await this.readVersionManifest(entry);
          otherDirs.push({ entry, createdAt: m?.createdAt || '' });
        }
      }
      otherDirs.sort((a, b) => String(b.createdAt).localeCompare(String(a.createdAt)));
      for (let i = maxHistoricalVersions; i < otherDirs.length; i++) {
        await fs.rm(path.join(this.versionsDir, otherDirs[i].entry), { recursive: true, force: true });
      }

      log('update_success', { versionId, remoteVersion: resolvedRemoteVersion, fileCount: downloaded.size });
      return {
        status: 'updated',
        canEnterApp: true,
        activeVersionId: versionId,
        remoteVersion: resolvedRemoteVersion,
        resourceSource: 'online_cache',
        skippedSiteRequests: false,
        fileCount: downloaded.size,
      };
    } catch (error) {
      if (stagePath) {
        await fs.rm(stagePath, { recursive: true, force: true }).catch(() => {});
      }
      log('download_or_verify_failed', { error: String(error?.message || error) });
      if (activeBefore) {
        return {
          status: error?.isOffline ? 'offline_cached' : 'update_failed_fallback',
          canEnterApp: true,
          activeVersionId: activeBefore,
          remoteVersion: activeRemoteVersion,
          resourceSource: 'online_cache',
          errorMessage: String(error?.message || error),
        };
      }
      if (builtinMeta) {
        return {
          status: error?.isOffline ? 'offline_using_builtin' : 'update_failed_using_builtin',
          canEnterApp: true,
          activeVersionId: null,
          remoteVersion: builtinMeta.webVersion,
          resourceSource: 'apk_builtin',
          errorMessage: String(error?.message || error),
        };
      }
      return {
        status: 'first_boot_offline',
        canEnterApp: false,
        activeVersionId: null,
        remoteVersion: null,
        resourceSource: 'none',
        errorMessage: String(error?.message || error),
      };
    }
  }
}
