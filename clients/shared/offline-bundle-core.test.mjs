import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {
  CORE_NIGHTCORD_PATHS,
  VersionedBundleStore,
  extractAssetsFromCode,
  extractAssetsFromHtml,
  normalizeSameOriginPath,
  safeResolveInVersionDir,
} from './offline-bundle-core.mjs';

function makeMockSite({ jsName = '/assets/index-111.js', cssName = '/assets/index-111.css', failPath = null, corruptPath = null } = {}) {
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
  assert.equal(normalizeSameOriginPath('/assets/../../etc/passwd'), null);
  assert.equal(normalizeSameOriginPath('javascript:alert(1)'), null);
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
