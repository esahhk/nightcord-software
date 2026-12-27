import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {
  CORE_NIGHTCORD_PATHS,
  OFFICIAL_VERSION_MANIFEST_URL,
  VERSION_MANIFEST_URL,
  VersionedBundleStore,
  buildWebAssetFallbackUrls,
  extractAssetsFromCode,
  extractAssetsFromHtml,
  fetchRemoteVersionManifestWithFallback,
  normalizeSameOriginPath,
  parseRemoteVersionManifest,
  safeResolveInVersionDir,
  validateBundleArtifact,
} from './offline-bundle-core.mjs';

function makeMockSite({ jsName = '/assets/index-111.js', cssName = '/assets/index-111.css', failPath = null, corruptPath = null, onRequest = null } = {}) {
  const files = new Map([
    [
      '/',
      Buffer.from(
        `<!doctype html><html lang="ja"><head><link rel="icon" href="/favicon.svg"><script type="module" src="${jsName}"></script><link rel="stylesheet" href="${cssName}"></head><body><div id="root"></div></body></html>`,
        'utf8',
      ),
    ],
    [
      jsName,
      Buffer.from(`console.log("nightcord", "/assets/avatars/enanan.png", "/assets/avatars/amia.png");`, 'utf8'),
    ],
    [cssName, Buffer.from(`body{background:#51476A;}`, 'utf8')],
  ]);
  for (const corePath of CORE_NIGHTCORD_PATHS) {
    if (!files.has(corePath)) {
      files.set(corePath, Buffer.from(`asset:${corePath}:${jsName}`, 'utf8'));
    }
  }

  return async (reqPath) => {
    if (onRequest) onRequest(reqPath);
    if (failPath && reqPath === failPath) {
      throw new Error(`Simulated download failure on ${reqPath}`);
    }
    if (corruptPath && reqPath === corruptPath) {
      return Buffer.from('<!doctype html><html><body>404</body></html>', 'utf8');
    }
    const item = files.get(reqPath);
    if (!item) {
      throw new Error(`Missing mock asset ${reqPath}`);
    }
    return item;
  };
}

test('normalizeSameOriginPath enforces strict nightcord origin and excludes /api & traversal', () => {
  assert.equal(normalizeSameOriginPath('/assets/index-abc.js'), '/assets/index-abc.js');
  assert.equal(normalizeSameOriginPath('https://nightcord.esahhk.xyz/favicon.svg'), '/favicon.svg');
  assert.equal(normalizeSameOriginPath('http://nightcord.esahhk.xyz/favicon.svg'), null);
  assert.equal(normalizeSameOriginPath('https://evil.example/app.js'), null);
  assert.equal(normalizeSameOriginPath('/api/hit'), null);
  assert.equal(normalizeSameOriginPath('/api/count'), null);
  assert.equal(normalizeSameOriginPath('https://nightcord.esahhk.xyz/api/count'), null);
  assert.equal(normalizeSameOriginPath('/app/version.json'), null);
  assert.equal(normalizeSameOriginPath('/admin/panel'), null);
  assert.equal(normalizeSameOriginPath('/cdn-cgi/rum'), null);
  assert.equal(normalizeSameOriginPath('/Nightcord.apk'), null);
  assert.equal(normalizeSameOriginPath('/Nightcord.tar.gz'), null);
  assert.equal(normalizeSameOriginPath('/assets/../../etc/passwd'), null);
  assert.equal(normalizeSameOriginPath('javascript:alert(1)'), null);
});

test('parseRemoteVersionManifest validates web version.json and rejects HTML/native manifests', () => {
  assert.equal(OFFICIAL_VERSION_MANIFEST_URL, 'https://nightcord.esahhk.xyz/version.json');
  assert.equal(VERSION_MANIFEST_URL, 'https://raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json');
  assert.equal(parseRemoteVersionManifest(Buffer.from('{"version":"2.7.1"}')), '2.7.1');
  assert.equal(parseRemoteVersionManifest('{"version":" 2.8.0-beta.1 "}'), '2.8.0-beta.1');
  assert.throws(() => parseRemoteVersionManifest('{"version":""}'));
  assert.throws(() => parseRemoteVersionManifest('{"version":"../2.7.1"}'));
  assert.throws(() => parseRemoteVersionManifest('<html>not json</html>'));
  assert.throws(() => parseRemoteVersionManifest('{"platforms":{"android":{"latestVersion":"2.8.0"}},"version":"2.8.0"}'));
});

test('fetchRemoteVersionManifestWithFallback prefers official website and falls back to GitHub on HTML/HTTP error', async () => {
  const okCalls = [];
  const primaryRes = await fetchRemoteVersionManifestWithFallback({
    now: 100,
    nonce: 'abc',
    fetchImpl: async (url) => {
      okCalls.push(url);
      return {
        ok: true,
        status: 200,
        headers: { get: () => 'application/json' },
        text: async () => '{"version":"2.9.0"}',
      };
    },
  });
  assert.equal(primaryRes.version, '2.9.0');
  assert.equal(primaryRes.sourceUrl, OFFICIAL_VERSION_MANIFEST_URL);
  assert.equal(primaryRes.fallbackUsed, false);
  assert.equal(okCalls.length, 1);

  const fallbackCalls = [];
  const fallbackRes = await fetchRemoteVersionManifestWithFallback({
    now: 200,
    nonce: 'def',
    fetchImpl: async (url) => {
      fallbackCalls.push(url);
      if (url.startsWith(OFFICIAL_VERSION_MANIFEST_URL)) {
        return {
          ok: true,
          status: 200,
          headers: { get: () => 'text/html; charset=utf-8' },
          text: async () => '<!doctype html><html><body>SPA</body></html>',
        };
      }
      return {
        ok: true,
        status: 200,
        headers: { get: () => 'application/json' },
        text: async () => '{"version":"2.9.1"}',
      };
    },
  });
  assert.equal(fallbackRes.version, '2.9.1');
  assert.equal(fallbackRes.sourceUrl, VERSION_MANIFEST_URL);
  assert.equal(fallbackRes.fallbackUsed, true);
  assert.equal(fallbackCalls.length, 2);
});

test('buildWebAssetFallbackUrls & validateBundleArtifact protect static assets against HTML fallback', () => {
  assert.deepEqual(buildWebAssetFallbackUrls('/favicon.svg'), [
    'https://nightcord.esahhk.xyz/favicon.svg',
    'https://raw.githubusercontent.com/esahhk/nightcord_fan/main/public/favicon.svg',
  ]);
  assert.deepEqual(buildWebAssetFallbackUrls('/assets/index-Ab12Cd34.js'), [
    'https://nightcord.esahhk.xyz/assets/index-Ab12Cd34.js',
  ]);
  assert.throws(() =>
    validateBundleArtifact('/favicon-32x32.png', Buffer.from('<!doctype html><html><body>404</body></html>')),
  );
  assert.doesNotThrow(() =>
    validateBundleArtifact('/favicon.svg', Buffer.from('<svg xmlns="http://www.w3.org/2000/svg"></svg>')),
  );
});

test('extractAssetsFromHtml & extractAssetsFromCode discover script, css, and avatar assets', () => {
  const html = `<html><link rel="stylesheet" href="/assets/index-aa.css"><script src="/assets/index-bb.js"></script></html>`;
  const htmlAssets = extractAssetsFromHtml(html);
  assert.ok(htmlAssets.includes('/assets/index-aa.css'));
  assert.ok(htmlAssets.includes('/assets/index-bb.js'));
  assert.ok(htmlAssets.includes('/k-avatar-512.png'));

  const codeAssets = extractAssetsFromCode(`const img="/assets/avatars/enanan.png"; import "./chunk-xyz.js";`);
  assert.deepEqual(codeAssets, ['/assets/avatars/enanan.png', '/assets/chunk-xyz.js']);
});

test('safeResolveInVersionDir blocks path traversal outside version directory', () => {
  const root = '/tmp/nc-version-test';
  assert.equal(safeResolveInVersionDir(root, '/'), path.resolve(root, 'index.html'));
  assert.equal(safeResolveInVersionDir(root, '/assets/index.js'), path.resolve(root, 'assets/index.js'));
  assert.equal(safeResolveInVersionDir(root, '/../../secret.txt'), null);
});

test('VersionedBundleStore blocks first-boot offline and commits complete verified version online', async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), 'nc-store-'));
  try {
    const store = new VersionedBundleStore(tmpDir);

    // 1. First boot offline -> MUST block app entry & leave no current.json
    const offlineFirst = await store.syncWithFetcher(async () => {
      const err = new Error('Network unreachable');
      err.isOffline = true;
      throw err;
    });
    assert.equal(offlineFirst.status, 'first_boot_offline');
    assert.equal(offlineFirst.canEnterApp, false);
    assert.equal(offlineFirst.activeVersionId, null);
    assert.equal(await store.readCurrentPointer(), null);

    // 2. Online first boot -> downloads & verifies version A
    const firstOnline = await store.syncWithFetcher(makeMockSite());
    assert.equal(firstOnline.status, 'updated');
    assert.equal(firstOnline.canEnterApp, true);
    assert.ok(firstOnline.activeVersionId?.startsWith('v-'));
    const versionA = firstOnline.activeVersionId;

    // 3. Subsequent unchanged launch -> reuses version A without extra version
    const unchanged = await store.syncWithFetcher(makeMockSite());
    assert.equal(unchanged.status, 'up_to_date');
    assert.equal(unchanged.activeVersionId, versionA);

    // 4. Subsequent offline launch -> loads verified version A cleanly
    const offlineCached = await store.syncWithFetcher(async () => {
      const err = new Error('Offline');
      err.isOffline = true;
      throw err;
    });
    assert.equal(offlineCached.status, 'offline_cached');
    assert.equal(offlineCached.canEnterApp, true);
    assert.equal(offlineCached.activeVersionId, versionA);

    // 5. Partial/corrupt B download -> MUST discard staging & preserve intact version A
    const failedUpdate = await store.syncWithFetcher(
      makeMockSite({ jsName: '/assets/index-222.js', failPath: '/assets/index-222.js' }),
    );
    assert.equal(failedUpdate.status, 'update_failed_fallback');
    assert.equal(failedUpdate.canEnterApp, true);
    assert.equal(failedUpdate.activeVersionId, versionA);

    const corruptUpdate = await store.syncWithFetcher(
      makeMockSite({ jsName: '/assets/index-333.js', corruptPath: '/assets/index-333.js' }),
    );
    assert.equal(corruptUpdate.status, 'update_failed_fallback');
    assert.equal(corruptUpdate.activeVersionId, versionA);
    assert.equal(await store.verifyVersionComplete(versionA), true);

    // 6. Clean version B update -> replaces A atomically and prunes old A
    const updatedB = await store.syncWithFetcher(
      makeMockSite({ jsName: '/assets/index-444.js', cssName: '/assets/index-444.css' }),
    );
    assert.equal(updatedB.status, 'updated');
    assert.equal(updatedB.canEnterApp, true);
    assert.notEqual(updatedB.activeVersionId, versionA);
    const versionDirs = await fs.readdir(store.versionsDir);
    assert.deepEqual(versionDirs, [updatedB.activeVersionId]);
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test('VersionedBundleStore checks GitHub version.json first and skips site requests when matching', async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), 'nc-ver-first-'));
  try {
    const store = new VersionedBundleStore(tmpDir);

    // 1. First boot with version 2.7.1 -> fetches site & stores remoteVersion 2.7.1
    let siteRequests = 0;
    const firstBoot = await store.syncWithFetcher(
      makeMockSite({ onRequest: () => { siteRequests += 1; } }),
      { fetchVersionManifest: async () => Buffer.from('{"version":"2.7.1"}') },
    );
    assert.equal(firstBoot.status, 'updated');
    assert.equal(firstBoot.remoteVersion, '2.7.1');
    assert.ok(siteRequests > 0);
    assert.equal((await store.readCurrentPointer())?.remoteVersion, '2.7.1');

    // 2. Subsequent boot with same version 2.7.1 -> ZERO site requests!
    let siteRequestsWhenMatching = 0;
    const matchedBoot = await store.syncWithFetcher(
      makeMockSite({ onRequest: () => { siteRequestsWhenMatching += 1; } }),
      { fetchVersionManifest: async () => Buffer.from('{"version":"2.7.1"}') },
    );
    assert.equal(matchedBoot.status, 'up_to_date');
    assert.equal(matchedBoot.canEnterApp, true);
    assert.equal(matchedBoot.remoteVersion, '2.7.1');
    assert.equal(matchedBoot.skippedSiteRequests, true);
    assert.equal(siteRequestsWhenMatching, 0);

    // 3. New version 2.7.2 whose download fails -> MUST preserve old remoteVersion 2.7.1
    const failedBump = await store.syncWithFetcher(
      makeMockSite({ jsName: '/assets/index-272.js', failPath: '/assets/index-272.js' }),
      { fetchVersionManifest: async () => Buffer.from('{"version":"2.7.2"}') },
    );
    assert.equal(failedBump.status, 'update_failed_fallback');
    assert.equal(failedBump.remoteVersion, '2.7.1');
    assert.equal((await store.readCurrentPointer())?.remoteVersion, '2.7.1');

    // 4. Retry 2.7.2 succeeds -> promotes & stores 2.7.2, next launch skips again
    const succeededBump = await store.syncWithFetcher(
      makeMockSite({ jsName: '/assets/index-272.js', cssName: '/assets/index-272.css' }),
      { fetchVersionManifest: async () => Buffer.from('{"version":"2.7.2"}') },
    );
    assert.equal(succeededBump.status, 'updated');
    assert.equal(succeededBump.remoteVersion, '2.7.2');

    let siteRequestsAfterUpdate = 0;
    const matchedAfterUpdate = await store.syncWithFetcher(
      makeMockSite({ onRequest: () => { siteRequestsAfterUpdate += 1; } }),
      { fetchVersionManifest: async () => Buffer.from('{"version":"2.7.2"}') },
    );
    assert.equal(matchedAfterUpdate.status, 'up_to_date');
    assert.equal(matchedAfterUpdate.skippedSiteRequests, true);
    assert.equal(siteRequestsAfterUpdate, 0);

    // 5. Offline version.json fetch -> enters cached version without requesting site
    const offlineFallback = await store.syncWithFetcher(
      makeMockSite({ onRequest: () => { throw new Error('Should not request site while offline'); } }),
      {
        fetchVersionManifest: async () => {
          const err = new Error('Offline');
          err.isOffline = true;
          throw err;
        },
      },
    );
    assert.equal(offlineFallback.status, 'offline_cached');
    assert.equal(offlineFallback.canEnterApp, true);
    assert.equal(offlineFallback.remoteVersion, '2.7.2');

    // 6. Stale CDN hit (version.json bumped to 2.7.7.1, but CDN still serves 2.7.2 HTML/assets) ->
    //    MUST NOT overwrite current.json remoteVersion with 2.7.7.1, so next launch retries cleanly!
    const staleCdnAttempt = await store.syncWithFetcher(
      makeMockSite({ jsName: '/assets/index-272.js', cssName: '/assets/index-272.css' }),
      { fetchVersionManifest: async () => Buffer.from('{"version":"2.7.7.1"}') },
    );
    assert.equal(staleCdnAttempt.status, 'update_failed_fallback');
    assert.equal(staleCdnAttempt.canEnterApp, true);
    assert.equal(staleCdnAttempt.remoteVersion, '2.7.2');
    assert.equal((await store.readCurrentPointer())?.remoteVersion, '2.7.2');

    const freshAfterPurge = await store.syncWithFetcher(
      makeMockSite({ jsName: '/assets/index-2771.js', cssName: '/assets/index-2771.css' }),
      { fetchVersionManifest: async () => Buffer.from('{"version":"2.7.7.1"}') },
    );
    assert.equal(freshAfterPurge.status, 'updated');
    assert.equal(freshAfterPurge.remoteVersion, '2.7.7.1');
    assert.equal((await store.readCurrentPointer())?.remoteVersion, '2.7.7.1');
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});
