import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {
  APP_UPDATE_MANIFEST_URL,
  DOWNLOAD_SITE_ORIGIN,
  OFFICIAL_APP_CATALOG_URL,
  OFFICIAL_APP_UPDATE_MANIFEST_URL,
  OFFICIAL_APP_VERSION_MANIFEST_URL,
  buildPrimaryDownloadServerUrl,
  checkAppUpdateOnLaunch,
  compareSemver,
  downloadAndVerifyInstallerWithFallback,
  evaluateAppUpdate,
  isTrustedAppUpdateUrl,
  parseAppUpdateManifest,
  parseSemver,
  runDecoupledStartupChecks,
  verifyDownloadedInstallerBytes,
} from './app-updater-core.mjs';
import {
  CORE_NIGHTCORD_PATHS,
  VersionedBundleStore,
} from './offline-bundle-core.mjs';
import { buildUpdatedManifest } from './update-manifest.mjs';

function makeMockSiteFetcher({ jsName = '/assets/index-111.js', onRequest = null } = {}) {
  const files = new Map([
    [
      '/',
      Buffer.from(
        `<!doctype html><html lang="ja"><head><link rel="icon" href="/favicon.svg"><script type="module" src="${jsName}"></script></head><body><div id="root"></div></body></html>`,
        'utf8',
      ),
    ],
    [jsName, Buffer.from(`console.log("nightcord", "/assets/avatars/enanan.png", "/assets/avatars/amia.png");`, 'utf8')],
  ]);
  for (const corePath of CORE_NIGHTCORD_PATHS) {
    if (!files.has(corePath)) {
      files.set(corePath, Buffer.from(`asset:${corePath}:${jsName}`, 'utf8'));
    }
  }
  return async (reqPath) => {
    if (onRequest) onRequest(reqPath);
    const item = files.get(reqPath);
    if (!item) {
      throw new Error(`Missing mock asset ${reqPath}`);
    }
    return item;
  };
}

function makeAppUpdateJson({
  android = {},
  windows = {},
  ios = {},
  linux = {},
} = {}) {
  const sha = 'a'.repeat(64);
  const base = (platform, ext, overrides) => ({
    latestVersion: '2.7.0',
    minimumVersion: '2.7.0',
    forceUpdate: false,
    changelog: `${platform} release`,
    releaseUrl: 'https://github.com/esahhk/nightcord-software/releases/tag/v2.7.0',
    downloadUrl: `https://github.com/esahhk/nightcord-software/releases/download/v2.7.0/Nightcord-v2.7.0-${ext}`,
    sha256: sha,
    size: 1024,
    fileName: `Nightcord-v2.7.0-${ext}`,
    ...overrides,
  });
  return JSON.stringify({
    schemaVersion: 1,
    platforms: {
      android: base('android', 'android-release.apk', android),
      windows: base('windows', 'windows-x64-setup.exe', windows),
      ios: {
        ...base('ios', 'ios.ipa', ios),
        appStoreUrl: ios.appStoreUrl || '',
      },
      linux: base('linux', 'linux-x64.tar.gz', linux),
    },
  });
}

test('Requirement 13: web version.json changes NEVER trigger native App update', async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), 'nc-decouple-web-'));
  try {
    const store = new VersionedBundleStore(tmpDir);
    await store.syncWithFetcher(makeMockSiteFetcher({ jsName: '/assets/v270.js' }), {
      fetchVersionManifest: async () => Buffer.from('{"version":"2.7.0"}'),
    });

    const requestedUrls = [];
    const mockFetch = async (url) => {
      const u = String(url);
      requestedUrls.push(u);
      if (u.startsWith(APP_UPDATE_MANIFEST_URL)) {
        return { ok: true, status: 200, text: async () => makeAppUpdateJson() };
      }
      throw new Error(`Unexpected URL in app updater: ${u}`);
    };

    const { appUpdate, webBundle } = await runDecoupledStartupChecks({
      platform: 'android',
      nativeAppVersion: '2.7.0',
      webStoreRoot: tmpDir,
      siteFetcher: makeMockSiteFetcher({ jsName: '/assets/v299.js' }),
      fetchWebVersionManifest: async () => Buffer.from('{"version":"2.9.9"}'),
      fetchImpl: mockFetch,
      nowMs: 12345,
    });

    assert.equal(webBundle.status, 'updated');
    assert.equal(webBundle.remoteVersion, '2.9.9');
    assert.equal(appUpdate.status, 'up_to_date');
    assert.equal(appUpdate.updateAvailable, false);
    assert.equal(appUpdate.webManifestTouched, false);
    assert.ok(requestedUrls.some((u) => u.includes('esahhk/nightcord-software/main/update.json?_nc_ts=12345')));
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test('Requirement 13: App update.json changes NEVER trigger web resource download', async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), 'nc-decouple-app-'));
  try {
    const store = new VersionedBundleStore(tmpDir);
    await store.syncWithFetcher(makeMockSiteFetcher({ jsName: '/assets/v270.js' }), {
      fetchVersionManifest: async () => Buffer.from('{"version":"2.7.0"}'),
    });

    let siteDownloadCount = 0;
    const mockFetch = async (url) => {
      const u = String(url);
      if (u.startsWith(APP_UPDATE_MANIFEST_URL)) {
        return {
          ok: true,
          status: 200,
          text: async () =>
            makeAppUpdateJson({
              windows: {
                latestVersion: '3.0.0',
                minimumVersion: '2.7.0',
                forceUpdate: false,
                changelog: 'Major desktop update 3.0.0',
              },
            }),
        };
      }
      throw new Error(`Unexpected URL: ${u}`);
    };

    const { appUpdate, webBundle } = await runDecoupledStartupChecks({
      platform: 'windows',
      nativeAppVersion: '2.7.0',
      webStoreRoot: tmpDir,
      siteFetcher: makeMockSiteFetcher({
        jsName: '/assets/v270.js',
        onRequest: () => { siteDownloadCount += 1; },
      }),
      fetchWebVersionManifest: async () => Buffer.from('{"version":"2.7.0"}'),
      fetchImpl: mockFetch,
      nowMs: 99999,
    });

    assert.equal(siteDownloadCount, 0);
    assert.equal(webBundle.status, 'up_to_date');
    assert.equal(webBundle.skippedSiteRequests, true);
    assert.equal(appUpdate.status, 'optional_update');
    assert.equal(appUpdate.updateAvailable, true);
    assert.equal(appUpdate.latestVersion, '3.0.0');
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test('Semver comparison handles versions, prereleases, and v-prefixes cleanly', () => {
  assert.equal(compareSemver('2.7.0', 'v2.7.0'), 0);
  assert.equal(compareSemver('2.8.0-beta.1', '2.8.0'), -1);
  assert.equal(compareSemver('2.10.0', '2.9.9'), 1);
});

test('minimumVersion triggers forced update even when forceUpdate is false', () => {
  const json = makeAppUpdateJson({
    android: {
      latestVersion: '2.9.0',
      minimumVersion: '2.8.0',
      forceUpdate: false,
    },
    ios: {
      latestVersion: '2.9.0',
      minimumVersion: '2.7.0',
      forceUpdate: true,
      appStoreUrl: 'https://apps.apple.com/app/nightcord/id123456',
    },
  });

  const androidRes = evaluateAppUpdate('2.7.0', parseAppUpdateManifest(json, 'android'));
  assert.equal(androidRes.status, 'forced_update');
  assert.equal(androidRes.mandatory, true);
  assert.equal(androidRes.allowLater, false);

  const iosRes = evaluateAppUpdate('2.7.0', parseAppUpdateManifest(json, 'ios'));
  assert.equal(iosRes.status, 'forced_update');
  assert.equal(iosRes.mandatory, true);
  assert.equal(iosRes.actionUrl, 'https://apps.apple.com/app/nightcord/id123456');
});

test('Network and malformed manifest errors log diagnostics without blocking startup', async () => {
  const diagEvents = [];
  const resNet = await checkAppUpdateOnLaunch({
    platform: 'android',
    currentVersion: '2.7.0',
    fetchImpl: async () => {
      throw new Error('ECONNREFUSED');
    },
    onDiagnosticError: (ev) => diagEvents.push(ev),
  });
  assert.equal(resNet.status, 'check_failed_continue');
  assert.equal(resNet.canContinueStartup, true);
  assert.equal(diagEvents[0].type, 'APP_UPDATE_CHECK_FAILED');

  const resBadJson = await checkAppUpdateOnLaunch({
    platform: 'windows',
    currentVersion: '2.7.0',
    fetchImpl: async () => ({ ok: true, status: 200, text: async () => '{bad json' }),
    onDiagnosticError: (ev) => diagEvents.push(ev),
  });
  assert.equal(resBadJson.status, 'check_failed_continue');
  assert.equal(resBadJson.canContinueStartup, true);
  assert.equal(diagEvents[1].type, 'APP_UPDATE_INVALID_MANIFEST');
});

test('Installer SHA-256 verification and trusted download host whitelist', () => {
  const payload = Buffer.from('nightcord-release-installer');
  const sha = crypto.createHash('sha256').update(payload).digest('hex');

  assert.equal(verifyDownloadedInstallerBytes(payload, sha).ok, true);
  assert.equal(verifyDownloadedInstallerBytes(Buffer.from('corrupt'), sha).ok, false);
  assert.equal(verifyDownloadedInstallerBytes(payload, '').ok, false);

  assert.equal(
    isTrustedAppUpdateUrl('https://github.com/esahhk/nightcord-software/releases/download/v2.7.1/Nightcord-v2.7.1-android-release.apk'),
    true,
  );
  assert.equal(isTrustedAppUpdateUrl('https://evil.example.com/Nightcord.apk'), false);
  assert.equal(isTrustedAppUpdateUrl('http://github.com/esahhk/nightcord-software/Nightcord.apk'), false);
  assert.equal(isTrustedAppUpdateUrl('https://apps.apple.com/app/id123', { allowAppleStore: false }), false);
  assert.equal(isTrustedAppUpdateUrl('https://apps.apple.com/app/id123', { allowAppleStore: true }), true);
});

test('CI update-manifest builder computes exact artifact SHA-256 digests and sizes', async () => {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), 'nc-upd-ci-'));
  try {
    const apk = Buffer.from('apk-bytes');
    const aab = Buffer.from('aab-bytes');
    const exe = Buffer.from('exe-bytes');
    const msi = Buffer.from('msi-bytes');
    const ipa = Buffer.from('ipa-bytes');
    const tgz = Buffer.from('tgz-bytes');

    await fs.writeFile(path.join(tmpDir, 'Nightcord-v2.8.0-android-release.apk'), apk);
    await fs.writeFile(path.join(tmpDir, 'Nightcord-v2.8.0-android-release.aab'), aab);
    await fs.writeFile(path.join(tmpDir, 'Nightcord-v2.8.0-windows-x64-setup.exe'), exe);
    await fs.writeFile(path.join(tmpDir, 'Nightcord-v2.8.0-windows-x64.msi'), msi);
    await fs.writeFile(path.join(tmpDir, 'Nightcord-v2.8.0-ios.ipa'), ipa);
    await fs.writeFile(path.join(tmpDir, 'Nightcord-v2.8.0-linux-x64.tar.gz'), tgz);

    const out = await buildUpdatedManifest({
      version: '2.8.0',
      tag: 'v2.8.0',
      assetsDir: tmpDir,
      minimumVersion: '2.7.5',
      forceUpdate: true,
      changelog: 'v2.8.0 fixes and security improvements',
      publishedAt: '2026-12-10T07:00:00Z',
    });

    assert.equal(out.platforms.android.latestVersion, '2.8.0');
    assert.equal(out.platforms.android.minimumVersion, '2.7.5');
    assert.equal(out.platforms.android.forceUpdate, true);
    assert.equal(out.platforms.android.size, apk.byteLength);
    assert.equal(out.platforms.android.sha256, crypto.createHash('sha256').update(apk).digest('hex'));
    assert.equal(out.platforms.windows.sha256, crypto.createHash('sha256').update(exe).digest('hex'));
    assert.equal(out.platforms.windows.msiSha256, crypto.createHash('sha256').update(msi).digest('hex'));
    assert.equal(out.platforms.ios.sha256, crypto.createHash('sha256').update(ipa).digest('hex'));
    assert.equal(out.platforms.linux.sha256, crypto.createHash('sha256').update(tgz).digest('hex'));
  } finally {
    await fs.rm(tmpDir, { recursive: true, force: true });
  }
});

test('Root update.json is well-formed and strictly points to esahhk/nightcord-software', async () => {
  const rootRaw = await fs.readFile(path.resolve('update.json'), 'utf8');
  assert.equal(rootRaw.includes('nightcord_fan'), false);
  for (const p of ['android', 'windows', 'ios', 'linux']) {
    const entry = parseAppUpdateManifest(rootRaw, p);
    assert.ok(parseSemver(entry.latestVersion), `Invalid semver for ${p}: ${entry.latestVersion}`);
    assert.ok(entry.downloadUrl.startsWith('https://github.com/esahhk/nightcord-software/'));
    if (p === 'ios') {
      const action = evaluateAppUpdate('2.7.0', entry).actionUrl;
      assert.ok(action.startsWith(`${DOWNLOAD_SITE_ORIGIN}/app/releases/`));
    } else {
      assert.deepEqual(entry.downloadUrls, [
        `${DOWNLOAD_SITE_ORIGIN}/app/releases/${entry.latestVersion}/${entry.fileName}`,
        entry.downloadUrl,
      ]);
    }
    assert.equal(
      entry.downloadUrls.some(
        (u) =>
          u.startsWith('https://nightcord.esahhk.xyz/app/releases/') ||
          u.startsWith('https://raw.githubusercontent.com/esahhk/nightcord-software/main/app/releases/'),
      ),
      false,
    );
  }
});

test('App manifest checks official website (/app/update.json -> /app/version.json -> catalog.json) before GitHub update.json', async () => {
  const sha = 'd'.repeat(64);
  const visited = [];
  const res = await checkAppUpdateOnLaunch({
    platform: 'android',
    currentVersion: '2.7.0',
    nowMs: 555,
    fetchImpl: async (url) => {
      const s = String(url);
      visited.push(s);
      if (s.startsWith(OFFICIAL_APP_UPDATE_MANIFEST_URL)) {
        return {
          ok: true,
          status: 200,
          headers: { get: () => 'text/html; charset=utf-8' },
          text: async () => '<!doctype html><html><body>SPA fallback</body></html>',
        };
      }
      if (s.startsWith(OFFICIAL_APP_VERSION_MANIFEST_URL)) {
        return { ok: false, status: 502, text: async () => 'bad gateway' };
      }
      if (s.startsWith(OFFICIAL_APP_CATALOG_URL)) {
        return {
          ok: true,
          status: 200,
          headers: { get: () => 'application/json' },
          text: async () =>
            JSON.stringify({
              schemaVersion: 1,
              latestVersion: '2.8.2',
              releases: [
                {
                  version: '2.8.2',
                  manifest: {
                    schemaVersion: 1,
                    platforms: {
                      android: {
                        latestVersion: '2.8.2',
                        minimumVersion: '2.7.0',
                        forceUpdate: false,
                        changelog: 'Catalog release',
                        releaseUrl: 'https://github.com/esahhk/nightcord-software/releases/tag/v2.8.2',
                        downloadUrl:
                          'https://github.com/esahhk/nightcord-software/releases/download/v2.8.2/Nightcord-v2.8.2-android-release.apk',
                        sha256: sha,
                        size: 4096,
                        fileName: 'Nightcord-v2.8.2-android-release.apk',
                      },
                    },
                  },
                  assets: [
                    {
                      name: 'Nightcord-v2.8.2-android-release.apk',
                      path: '/app/releases/2.8.2/Nightcord-v2.8.2-android-release.apk',
                      platform: 'android',
                      isPrimary: true,
                    },
                  ],
                },
              ],
            }),
        };
      }
      throw new Error(`Should not hit GitHub when catalog succeeds: ${s}`);
    },
  });

  assert.equal(res.status, 'optional_update');
  assert.equal(res.latestVersion, '2.8.2');
  assert.equal(res.sourceUrl, OFFICIAL_APP_CATALOG_URL);
  assert.equal(visited.length, 3);
  assert.ok(visited[0].startsWith(OFFICIAL_APP_UPDATE_MANIFEST_URL));
  assert.ok(visited[1].startsWith(OFFICIAL_APP_VERSION_MANIFEST_URL));
  assert.ok(visited[2].startsWith(OFFICIAL_APP_CATALOG_URL));
  assert.deepEqual(res.downloadUrls, [
    'https://download.esahhk.xyz/app/releases/2.8.2/Nightcord-v2.8.2-android-release.apk',
    'https://github.com/esahhk/nightcord-software/releases/download/v2.8.2/Nightcord-v2.8.2-android-release.apk',
  ]);

  const customCatalogEntry = parseAppUpdateManifest(
    JSON.stringify({
      schemaVersion: 1,
      latestVersion: '2.8.2',
      releases: [
        {
          version: '2.8.2',
          manifest: {
            schemaVersion: 1,
            platforms: {
              windows: {
                latestVersion: '2.8.2',
                minimumVersion: '2.7.0',
                forceUpdate: false,
                changelog: 'Custom catalog mirror',
                releaseUrl: 'https://github.com/esahhk/nightcord-software/releases/tag/v2.8.2',
                downloadUrl:
                  'https://github.com/esahhk/nightcord-software/releases/download/v2.8.2/Nightcord-v2.8.2-windows-x64-setup.exe',
                sha256: sha,
                size: 4096,
                fileName: 'Nightcord-v2.8.2-windows-x64-setup.exe',
              },
            },
          },
          assets: [
            {
              name: 'Nightcord-v2.8.2-windows-x64-setup.exe',
              path: '/app/releases/2.8.2/custom-mirror-setup.exe',
              platform: 'windows',
              isPrimary: true,
            },
          ],
        },
      ],
    }),
    'windows',
  );
  assert.deepEqual(customCatalogEntry.downloadUrls, [
    'https://download.esahhk.xyz/app/releases/2.8.2/custom-mirror-setup.exe',
    'https://download.esahhk.xyz/app/releases/2.8.2/Nightcord-v2.8.2-windows-x64-setup.exe',
    'https://github.com/esahhk/nightcord-software/releases/download/v2.8.2/Nightcord-v2.8.2-windows-x64-setup.exe',
  ]);
});

test('Installer download tries download.esahhk.xyz first and falls back to GitHub Releases', async () => {
  const validBytes = Buffer.from('REAL-APK-BINARY-PAYLOAD');
  const validSha = crypto.createHash('sha256').update(validBytes).digest('hex');
  const downloadServerUrl =
    'https://download.esahhk.xyz/app/releases/2.8.3/Nightcord-v2.8.3-android-release.apk';
  const githubUrl =
    'https://github.com/esahhk/nightcord-software/releases/download/v2.8.3/Nightcord-v2.8.3-android-release.apk';

  const attempts = [];
  const diag = [];
  const result = await downloadAndVerifyInstallerWithFallback({
    update: {
      sha256: validSha,
      downloadUrls: [downloadServerUrl, githubUrl],
    },
    onDiagnosticError: (ev) => diag.push(ev),
    fetchImpl: async (url) => {
      attempts.push(url);
      if (url === downloadServerUrl) {
        const corrupted = Buffer.from('corrupt-download-server-bytes');
        return {
          ok: true,
          status: 200,
          headers: { get: () => 'application/vnd.android.package-archive' },
          arrayBuffer: async () => corrupted,
        };
      }
      if (url === githubUrl) {
        return {
          ok: true,
          status: 200,
          headers: { get: () => 'application/octet-stream' },
          arrayBuffer: async () => validBytes,
        };
      }
      throw new Error(`Unexpected URL ${url}`);
    },
  });

  assert.deepEqual(attempts, [downloadServerUrl, githubUrl]);
  assert.equal(result.sourceUrl, githubUrl);
  assert.equal(result.fallbackUsed, true);
  assert.equal(result.sha256, validSha);
  assert.equal(diag[0].type, 'APP_UPDATE_SHA256_MISMATCH');
  assert.equal(isTrustedAppUpdateUrl(downloadServerUrl), true);
  assert.equal(isTrustedAppUpdateUrl(githubUrl), true);
});

test('Linux enforces SHA-256 validation, URL builders encode filenames, and mismatched artifacts are rejected', () => {
  assert.equal(
    buildPrimaryDownloadServerUrl('v2.7.7', 'Nightcord 2.7.7.apk'),
    'https://download.esahhk.xyz/app/releases/2.7.7/Nightcord%202.7.7.apk',
  );

  const linuxValid = makeAppUpdateJson({
    linux: {
      latestVersion: '2.8.0',
      fileName: 'Nightcord-v2.8.0-linux-x64.tar.gz',
      downloadUrl:
        'https://github.com/esahhk/nightcord-software/releases/download/v2.8.0/Nightcord-v2.8.0-linux-x64.tar.gz',
    },
  });
  const linuxEval = evaluateAppUpdate('2.7.0', parseAppUpdateManifest(linuxValid, 'linux'));
  assert.deepEqual(linuxEval.downloadUrls, [
    'https://download.esahhk.xyz/app/releases/2.8.0/Nightcord-v2.8.0-linux-x64.tar.gz',
    'https://github.com/esahhk/nightcord-software/releases/download/v2.8.0/Nightcord-v2.8.0-linux-x64.tar.gz',
  ]);
  assert.equal(linuxEval.actionUrl, linuxEval.downloadUrls[0]);

  const linuxMissingSha = makeAppUpdateJson({
    linux: {
      latestVersion: '2.8.0',
      sha256: '',
      fileName: 'Nightcord-v2.8.0-linux-x64.tar.gz',
    },
  });
  assert.throws(
    () => evaluateAppUpdate('2.7.0', parseAppUpdateManifest(linuxMissingSha, 'linux')),
    /SHA-256/,
  );

  const mismatchedAndroid = makeAppUpdateJson({
    android: {
      fileName: 'Nightcord-v2.8.0-windows-x64-setup.exe',
      downloadUrl:
        'https://github.com/esahhk/nightcord-software/releases/download/v2.8.0/Nightcord-v2.8.0-windows-x64-setup.exe',
    },
  });
  assert.throws(() => parseAppUpdateManifest(mismatchedAndroid, 'android'), /Mismatched/);

  const mismatchedLinux = makeAppUpdateJson({
    linux: {
      fileName: 'Nightcord-v2.8.0-android-release.apk',
    },
  });
  assert.throws(() => parseAppUpdateManifest(mismatchedLinux, 'linux'), /Mismatched/);
});
