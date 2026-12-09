import crypto from 'node:crypto';
import fs from 'node:fs/promises';
import path from 'node:path';

export const TRUSTED_HOST = 'nightcord.esahhk.xyz';
export const TRUSTED_ORIGIN = `https://${TRUSTED_HOST}`;
export const VERSION_MANIFEST_URL =
  'https://raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json';

export const CORE_NIGHTCORD_PATHS = [
  '/favicon.svg',
  '/favicon-32x32.png',
  '/apple-touch-icon.png',
  '/k-avatar-512.png',
  '/assets/avatars/enanan.png',
  '/assets/avatars/amia.png',
];

const STATIC_EXT_RE = /\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|gif|ico|woff2?|ttf|json|txt)$/i;

export function parseRemoteVersionManifest(rawPayload) {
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

  if (
    lower.includes('..') ||
    lower.includes('%2e') ||
    lower.includes('\\') ||
    lower.includes('%5c')
  ) {
    return null;
  }

  let resolved;
  try {
    resolved = new URL(trimmed, baseUrl);
  } catch {
    return null;
  }

  if (resolved.protocol !== 'https:') return null;
  if (resolved.hostname.toLowerCase() !== TRUSTED_HOST) return null;
  if (resolved.port && resolved.port !== '443') return null;

  const pathname = resolved.pathname || '/';
  if (pathname.startsWith('/api/') || pathname === '/api') return null;
  if (pathname.includes('..') || pathname.includes('\\')) return null;

  return pathname;
}

export function extractAssetsFromHtml(html) {
  if (typeof html !== 'string' || !html.trim()) return [];
  const found = new Set(CORE_NIGHTCORD_PATHS);

  const attrRe = /\b(?:src|href|content)\s*=\s*["']([^"']+)["']/gi;
  let match;
  while ((match = attrRe.exec(html)) !== null) {
    const normalized = normalizeSameOriginPath(match[1]);
    if (!normalized || normalized === '/') continue;
    if (
      normalized.startsWith('/assets/') ||
      STATIC_EXT_RE.test(normalized)
    ) {
      found.add(normalized);
    }
  }
  return Array.from(found).sort();
}

export function extractAssetsFromCode(codeText) {
  if (typeof codeText !== 'string' || !codeText) return [];
  const found = new Set();

  const patterns = [
    /["'`](\/assets\/[A-Za-z0-9_./-]+\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|ico|woff2?|ttf|json))["'`]/g,
    /["'`](\.\/[A-Za-z0-9_.-]+\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|ico|woff2?|ttf))["'`]/g,
    /url\(\s*["']?([^)"']+)["']?\s*\)/gi,
  ];

  for (const re of patterns) {
    let m;
    while ((m = re.exec(codeText)) !== null) {
      const candidate = m[1].startsWith('./')
        ? `/assets/${m[1].slice(2)}`
        : m[1];
      const normalized = normalizeSameOriginPath(candidate);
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
  } else if (/\.(?:js|mjs|css)$/i.test(assetPath)) {
    const head = buffer.subarray(0, 256).toString('utf8').trimStart().toLowerCase();
    if (head.startsWith('<!doctype html') || head.startsWith('<html')) {
      throw new Error(`Expected script/style asset for ${assetPath}, received HTML fallback`);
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
  if (lower.endsWith('.ico')) return 'image/x-icon';
  if (lower.endsWith('.json')) return 'application/json; charset=utf-8';
  if (lower.endsWith('.woff2')) return 'font/woff2';
  if (lower.endsWith('.woff')) return 'font/woff';
  return 'application/octet-stream';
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

  async writeJsonAtomic(targetPath, data) {
    const tmpPath = `${targetPath}.tmp-${process.pid}-${Date.now()}`;
    await fs.writeFile(tmpPath, JSON.stringify(data, null, 2), 'utf8');
    await fs.rename(tmpPath, targetPath);
  }

  async syncWithFetcher(fetcher, options = {}) {
    await this.ensureLayout();
    const current = await this.readCurrentPointer();
    const hasValidCurrent = current ? await this.verifyVersionComplete(current.activeVersionId) : false;
    const activeBefore = hasValidCurrent ? current.activeVersionId : null;
    const activeManifest = activeBefore ? await this.readVersionManifest(activeBefore) : null;
    const activeRemoteVersion =
      activeBefore
        ? (typeof current?.remoteVersion === 'string' && current.remoteVersion.trim()
            ? current.remoteVersion.trim()
            : typeof activeManifest?.remoteVersion === 'string' && activeManifest.remoteVersion.trim()
              ? activeManifest.remoteVersion.trim()
              : null)
        : null;

    let resolvedRemoteVersion = null;
    if (typeof options.fetchVersionManifest === 'function') {
      try {
        const versionPayload = await options.fetchVersionManifest();
        resolvedRemoteVersion = parseRemoteVersionManifest(versionPayload);
      } catch (error) {
        if (activeBefore) {
          return {
            status: error?.isOffline ? 'offline_cached' : 'update_failed_fallback',
            canEnterApp: true,
            activeVersionId: activeBefore,
            remoteVersion: activeRemoteVersion,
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
            errorMessage: String(error?.message || error),
          };
        }
        // First boot only: if version.json endpoint returns non-network error (e.g. HTTP 503), fall through to full bundle sync.
        resolvedRemoteVersion = null;
      }

      if (activeBefore && resolvedRemoteVersion && activeRemoteVersion === resolvedRemoteVersion) {
        await this.writeJsonAtomic(this.currentPointerFile, {
          activeVersionId: activeBefore,
          remoteVersion: resolvedRemoteVersion,
          updatedAt: current?.updatedAt || new Date().toISOString(),
          lastCheckedAt: new Date().toISOString(),
        });
        return {
          status: 'up_to_date',
          canEnterApp: true,
          activeVersionId: activeBefore,
          remoteVersion: resolvedRemoteVersion,
          skippedSiteRequests: true,
          fileCount: Object.keys(activeManifest?.files || {}).length,
        };
      }
    }

    let stagePath = null;
    try {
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
          const extra = extractAssetsFromCode(body.toString('utf8'));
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
        return {
          status: 'up_to_date',
          canEnterApp: true,
          activeVersionId: activeBefore,
          remoteVersion: resolvedRemoteVersion ?? activeRemoteVersion,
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

      // Prune previous versions strictly after current.json points cleanly to the new verified version.
      const entries = await fs.readdir(this.versionsDir);
      for (const entry of entries) {
        if (entry !== versionId) {
          await fs.rm(path.join(this.versionsDir, entry), { recursive: true, force: true });
        }
      }

      return {
        status: 'updated',
        canEnterApp: true,
        activeVersionId: versionId,
        remoteVersion: resolvedRemoteVersion,
        skippedSiteRequests: false,
        fileCount: downloaded.size,
      };
    } catch (error) {
      if (stagePath) {
        await fs.rm(stagePath, { recursive: true, force: true }).catch(() => {});
      }
      if (activeBefore) {
        return {
          status: error?.isOffline ? 'offline_cached' : 'update_failed_fallback',
          canEnterApp: true,
          activeVersionId: activeBefore,
          remoteVersion: activeRemoteVersion,
          errorMessage: String(error?.message || error),
        };
      }
      return {
        status: 'first_boot_offline',
        canEnterApp: false,
        activeVersionId: null,
        remoteVersion: null,
        errorMessage: String(error?.message || error),
      };
    }
  }
}
