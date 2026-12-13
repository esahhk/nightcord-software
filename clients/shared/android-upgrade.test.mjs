import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {
  CORE_NIGHTCORD_PATHS,
  VersionedBundleStore,
  buildCacheBustedUrl,
  extractAssetsFromCode,
  resolveRelativeAssetPath,
  verifyBuiltinSnapshotDir,
} from './offline-bundle-core.mjs';
import { prepareAndroidBuiltinSnapshot } from './prepare-android-builtin.mjs';

function makeVersionedMockSite(verTag, overrides = {}) {
  const jsMain = overrides.jsMain || `/assets/index-${verTag}.js`;
  const jsSub = `/assets/sub/chunk-${verTag}.js`;
  const cssMain = `/assets/index-${verTag}.css`;
  const files = new Map([
    [
      '/',
      Buffer.from(
        `<!doctype html><html><head><link rel="stylesheet" href="${cssMain}"><script type="module" src="${jsMain}"></script></head><body><div id="root"></div></body></html>`,
        'utf8',
      ),
    ],
    [
      jsMain,
      Buffer.from(
        `import "./sub/chunk-${verTag}.js"; export const a="/src/assets/sticker.png";`,
        'utf8',
      ),
    ],
    [
      jsSub,
      Buffer.from(`import "../shared-${verTag}.js"; export const w="/assets/audio-${verTag}.wasm";`, 'utf8'),
    ],
    [`/assets/shared-${verTag}.js`, Buffer.from(`console.log("${verTag}");`, 'utf8')],
    [cssMain, Buffer.from(`@font-face{src:url(../assets/fonts-${verTag}.woff2)}`, 'utf8')],
    [`/assets/fonts-${verTag}.woff2`, Buffer.from(`font-${verTag}`, 'utf8')],
    ['/src/assets/sticker.png', Buffer.from(`sticker-${verTag}`, 'utf8')],
    [`/assets/audio-${verTag}.wasm`, Buffer.from(`wasm-${verTag}`, 'utf8')],
  ]);
  for (const p of CORE_NIGHTCORD_PATHS) {
    if (!files.has(p)) {
      files.set(p, Buffer.from(`core-${verTag}-${p}`, 'utf8'));
    }
  }
  return async (reqPath) => {
    if (overrides.onRequest) overrides.onRequest(reqPath);
    if (overrides.failPath && reqPath === overrides.failPath) {
      throw new Error(`HTTP 500 on ${reqPath}`);
    }
    const item = files.get(reqPath);
    if (!item) throw new Error(`Missing mock asset ${reqPath}`);
    return item;
  };
}

test('buildCacheBustedUrl appends unique cache-busting parameters without mutating base path', () => {
  const u1 = buildCacheBustedUrl('https://raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json', 1700000001000, 'abc');
  const u2 = buildCacheBustedUrl('https://raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json', 1700000002000, 'def');
  assert.notEqual(u1, u2);
  assert.ok(u1.includes('_nc_ts=1700000001000'));
  assert.ok(u1.includes('_nc_n=abc'));
});

test('extractAssetsFromCode & resolveRelativeAssetPath handle nested ./ ../ and /src/assets paths cleanly', () => {
  assert.equal(resolveRelativeAssetPath('./sub/chunk.js', '/assets/index.js'), '/assets/sub/chunk.js');
  assert.equal(resolveRelativeAssetPath('../shared/lib.js', '/assets/sub/chunk.js'), '/assets/shared/lib.js');
  assert.equal(resolveRelativeAssetPath('../../../etc/passwd', '/assets/sub/chunk.js'), null);
  assert.equal(resolveRelativeAssetPath('../../etc/passwd', '/assets/chunk.js'), null);

  const discovered = extractAssetsFromCode(
    `import "./chunk-a.js"; import "../shared.js"; const a="/src/assets/k.png"; const b="/assets/dsp.wasm";`,
    '/assets/nested/entry.js',
  );
  assert.deepEqual(discovered, [
    '/assets/dsp.wasm',
    '/assets/nested/chunk-a.js',
    '/assets/shared.js',
    '/src/assets/k.png',
  ]);
});

test('prepareAndroidBuiltinSnapshot packages dist, computes SHA-256 manifest, excludes maps/node_modules, and detects tampering', async () => {
  const tmpRoot = await fs.mkdtemp(path.join(os.tmpdir(), 'nc-builtin-pkg-'));
  try {
    const distDir = path.join(tmpRoot, 'web-dist');
    const outDir = path.join(tmpRoot, 'nightcord-builtin');
    const versionFile = path.join(tmpRoot, 'version.json');

    await fs.mkdir(path.join(distDir, 'assets'), { recursive: true });
    await fs.mkdir(path.join(distDir, 'src', 'assets'), { recursive: true });
    await fs.mkdir(path.join(distDir, 'node_modules', 'bad'), { recursive: true });
    await fs.mkdir(path.join(distDir, 'app', 'releases', '2.7.7'), { recursive: true });
    await fs.mkdir(path.join(distDir, 'cdn-cgi', 'rum'), { recursive: true });
    await fs.writeFile(versionFile, JSON.stringify({ version: '2.7.2' }), 'utf8');
    await fs.writeFile(
      path.join(distDir, 'index.html'),
      '<!doctype html><html><head><script type="module" src="/assets/index.js"></script></head><body><div id="root"></div></body></html>',
      'utf8',
    );
    await fs.writeFile(path.join(distDir, 'assets', 'index.js'), 'console.log("ok");', 'utf8');
    await fs.writeFile(path.join(distDir, 'assets', 'index.js.map'), '{}', 'utf8');
    await fs.writeFile(path.join(distDir, 'src', 'assets', 'avatar.png'), 'pngbytes', 'utf8');
    await fs.writeFile(path.join(distDir, 'node_modules', 'bad', 'leak.js'), 'bad', 'utf8');
    await fs.writeFile(path.join(distDir, 'app', 'releases', '2.7.7', 'Nightcord-v2.7.7-android-release.apk'), 'apk', 'utf8');
    await fs.writeFile(path.join(distDir, 'cdn-cgi', 'rum', 'beacon.js'), 'rum', 'utf8');
    await fs.writeFile(path.join(distDir, 'Nightcord-v2.7.7-linux-x64.tar.gz'), 'tgz', 'utf8');

    const meta = await prepareAndroidBuiltinSnapshot({
      distDir,
      versionFile,
      commitSha: 'deadbeef1234',
      buildTime: '2026-12-10T00:00:00Z',
      androidVersionName: '2.7.2',
      androidVersionCode: 12,
      outputDir: outDir,
    });

    assert.equal(meta.webVersion, '2.7.2');
    assert.equal(meta.commitSha, 'deadbeef1234');
    assert.equal(meta.fileCount, 3);
    assert.ok(meta.files['/index.html']);
    assert.ok(meta.files['/assets/index.js']);
    assert.ok(meta.files['/src/assets/avatar.png']);
    assert.equal(meta.files['/assets/index.js.map'], undefined);
    assert.equal(meta.files['/node_modules/bad/leak.js'], undefined);
    assert.equal(meta.files['/app/releases/2.7.7/Nightcord-v2.7.7-android-release.apk'], undefined);
    assert.equal(meta.files['/cdn-cgi/rum/beacon.js'], undefined);
    assert.equal(meta.files['/Nightcord-v2.7.7-linux-x64.tar.gz'], undefined);

    const checkValid = await verifyBuiltinSnapshotDir(outDir);
    assert.equal(checkValid.valid, true);

    // Tamper with a built-in file -> verification MUST detect mismatch
    await fs.writeFile(path.join(outDir, 'dist', 'assets', 'index.js'), 'tampered();', 'utf8');
    const checkTampered = await verifyBuiltinSnapshotDir(outDir);
    assert.equal(checkTampered.valid, false);
    assert.match(checkTampered.reason, /SHA-256 mismatch/);

    // Missing dist -> MUST throw cleanly
    await assert.rejects(() =>
      prepareAndroidBuiltinSnapshot({
        distDir: path.join(tmpRoot, 'does-not-exist'),
        versionFile,
        outputDir: outDir,
      }),
    );
  } finally {
    await fs.rm(tmpRoot, { recursive: true, force: true });
  }
});

test('VersionedBundleStore supports 3-tier fallback (Tier 1 online cache -> Tier 3 historical cache -> Tier 2 APK built-in)', async () => {
  const tmpRoot = await fs.mkdtemp(path.join(os.tmpdir(), 'nc-3tier-'));
  try {
    const cacheDir = path.join(tmpRoot, 'webcache');
    const webDist = path.join(tmpRoot, 'web-dist');
    const builtinDir = path.join(tmpRoot, 'builtin');
    const versionFile = path.join(tmpRoot, 'version.json');

    await fs.mkdir(path.join(webDist, 'assets'), { recursive: true });
    await fs.writeFile(versionFile, JSON.stringify({ version: '2.7.0' }), 'utf8');
    await fs.writeFile(
      path.join(webDist, 'index.html'),
      '<!doctype html><html><head><script type="module" src="/assets/app.js"></script></head><body><div id="root"></div></body></html>',
      'utf8',
    );
    await fs.writeFile(path.join(webDist, 'assets', 'app.js'), 'console.log("builtin-2.7.0");', 'utf8');

    await prepareAndroidBuiltinSnapshot({
      distDir: webDist,
      versionFile,
      commitSha: 'builtinsha0',
      outputDir: builtinDir,
    });

    const store = new VersionedBundleStore(cacheDir);
    const logs = [];

    // 1. Offline first launch with valid built-in -> immediate success via Tier 2 apk_builtin
    const firstOffline = await store.syncWithFetcher(
      async () => {
        throw new Error('Should not fetch while offline');
      },
      {
        builtinRootDir: builtinDir,
        maxHistoricalVersions: 1,
        onLog: (stage, data) => logs.push({ stage, data }),
        fetchVersionManifest: async () => {
          const err = new Error('Offline');
          err.isOffline = true;
          throw err;
        },
      },
    );
    assert.equal(firstOffline.status, 'offline_using_builtin');
    assert.equal(firstOffline.canEnterApp, true);
    assert.equal(firstOffline.resourceSource, 'apk_builtin');
    assert.equal(firstOffline.remoteVersion, '2.7.0');

    // 2. Online launch when remote version matches built-in -> uses built-in with ZERO site downloads
    let fetchedSiteCount = 0;
    const onlineMatchBuiltin = await store.syncWithFetcher(
      makeVersionedMockSite('270', { onRequest: () => { fetchedSiteCount += 1; } }),
      {
        builtinRootDir: builtinDir,
        maxHistoricalVersions: 1,
        fetchVersionManifest: async () => '{"version":"2.7.0"}',
      },
    );
    assert.equal(onlineMatchBuiltin.status, 'using_builtin_version');
    assert.equal(onlineMatchBuiltin.resourceSource, 'apk_builtin');
    assert.equal(fetchedSiteCount, 0);

    // 3. Remote bumps to 2.7.1 -> downloads Tier 1 online cache (including nested ./ and ../ assets)
    const bump271 = await store.syncWithFetcher(makeVersionedMockSite('271'), {
      builtinRootDir: builtinDir,
      maxHistoricalVersions: 1,
      fetchVersionManifest: async () => '{"version":"2.7.1"}',
    });
    assert.equal(bump271.status, 'updated');
    assert.equal(bump271.resourceSource, 'online_cache');
    assert.equal(bump271.remoteVersion, '2.7.1');
    const v271Id = bump271.activeVersionId;

    // 4. Remote bumps to 2.7.2 -> updates Tier 1 & retains 2.7.1 as Tier 3 historical backup
    const bump272 = await store.syncWithFetcher(makeVersionedMockSite('272'), {
      builtinRootDir: builtinDir,
      maxHistoricalVersions: 1,
      fetchVersionManifest: async () => '{"version":"2.7.2"}',
    });
    assert.equal(bump272.status, 'updated');
    assert.equal(bump272.remoteVersion, '2.7.2');
    const v272Id = bump272.activeVersionId;
    const diskVersions = await fs.readdir(store.versionsDir);
    assert.equal(diskVersions.length, 2);
    assert.ok(diskVersions.includes(v271Id));
    assert.ok(diskVersions.includes(v272Id));

    // 5. Simulate active Tier 1 (2.7.2) corruption on disk + offline -> falls back cleanly to Tier 3 (2.7.1)
    await fs.writeFile(path.join(store.versionsDir, v272Id, 'assets', 'index-272.js'), 'corrupted', 'utf8');
    const tier3Fallback = await store.syncWithFetcher(
      async () => { throw new Error('offline'); },
      {
        builtinRootDir: builtinDir,
        maxHistoricalVersions: 1,
        fetchVersionManifest: async () => {
          const err = new Error('Offline');
          err.isOffline = true;
          throw err;
        },
      },
    );
    assert.equal(tier3Fallback.status, 'offline_cached');
    assert.equal(tier3Fallback.activeVersionId, v271Id);
    assert.equal(tier3Fallback.remoteVersion, '2.7.1');

    // 6. Corrupt Tier 3 (2.7.1) too + offline -> falls back cleanly to Tier 2 APK built-in (2.7.0)
    await fs.writeFile(path.join(store.versionsDir, v271Id, 'assets', 'index-271.js'), 'corrupted', 'utf8');
    const tier2Fallback = await store.syncWithFetcher(
      async () => { throw new Error('offline'); },
      {
        builtinRootDir: builtinDir,
        maxHistoricalVersions: 1,
        fetchVersionManifest: async () => {
          const err = new Error('Offline');
          err.isOffline = true;
          throw err;
        },
      },
    );
    assert.equal(tier2Fallback.status, 'offline_using_builtin');
    assert.equal(tier2Fallback.resourceSource, 'apk_builtin');
    assert.equal(tier2Fallback.remoteVersion, '2.7.0');
    assert.ok(logs.length > 0);
  } finally {
    await fs.rm(tmpRoot, { recursive: true, force: true });
  }
});
