import fs from 'node:fs';
import path from 'node:path';

const ROOT = process.cwd();

function assert(cond, message) {
  if (!cond) {
    console.error(`CHECK FAILED: ${message}`);
    process.exit(1);
  }
}

// 1. Ensure upstream web/admin source is completely removed from standalone client workspace.
const forbiddenPaths = [
  'src',
  'public',
  'functions',
  'vite.config.ts',
  'tsconfig.json',
  'wrangler.jsonc',
  'oldcolor.skill',
  'bun.lock',
  '.env.example',
];
for (const rel of forbiddenPaths) {
  assert(!fs.existsSync(path.join(ROOT, rel)), `Forbidden web artifact still exists: ${rel}`);
}

// 2. Ensure required multi-platform client project files exist (Android, iOS, Windows, Linux).
const requiredPaths = [
  'clients/android/package.json',
  'clients/android/capacitor.config.ts',
  'clients/android/android/app/build.gradle',
  'clients/android/android/keystore.properties.example',
  'clients/android/android/app/src/main/AndroidManifest.xml',
  'clients/android/android/app/src/main/java/xyz/esahhk/nightcord/MainActivity.java',
  'clients/android/android/app/src/main/java/xyz/esahhk/nightcord/NightcordAppUpdater.java',
  'clients/android/android/app/src/main/java/xyz/esahhk/nightcord/NightcordWebCacheManager.java',
  'clients/android/android/app/src/main/java/xyz/esahhk/nightcord/NightcordDiagnostics.java',
  'clients/android/android/app/src/main/java/xyz/esahhk/nightcord/NightcordDiagnosticsActivity.java',
  'clients/android/android/app/src/main/res/xml/shortcuts.xml',
  'clients/android/android/app/src/test/java/xyz/esahhk/nightcord/NightcordAppUpdaterTest.java',
  'clients/android/android/app/src/test/java/xyz/esahhk/nightcord/NightcordDiagnosticsTest.java',
  'clients/android/android/app/src/test/java/xyz/esahhk/nightcord/NightcordWebCacheManagerTest.java',
  'clients/ios/package.json',
  'clients/ios/capacitor.config.ts',
  'clients/ios/tsconfig.json',
  'clients/ios/www/index.html',
  'clients/ios/ios/App/App.xcodeproj/project.pbxproj',
  'clients/ios/ios/App/App/Info.plist',
  'clients/ios/ios/App/App/SceneDelegate.swift',
  'clients/ios/ios/App/App/MainViewController.swift',
  'clients/ios/ios/App/App/NightcordAppUpdater.swift',
  'clients/ios/ios/App/App/NightcordWebCacheManager.swift',
  'clients/ios/ios/App/App/Base.lproj/Main.storyboard',
  'clients/ios/ios/App/App/Base.lproj/LaunchScreen.storyboard',
  'clients/ios/ios/App/App/Assets.xcassets/AppIcon.appiconset/AppIcon-512@2x.png',
  'clients/desktop/package.json',
  'clients/desktop/dist/index.html',
  'clients/desktop/dist/update.html',
  'clients/desktop/src-tauri/Cargo.toml',
  'clients/desktop/src-tauri/tauri.conf.json',
  'clients/desktop/src-tauri/capabilities/default.json',
  'clients/desktop/src-tauri/src/lib.rs',
  'clients/desktop/src-tauri/src/app_updater.rs',
  'clients/desktop/src-tauri/src/cache.rs',
  'clients/shared/offline-bundle-core.mjs',
  'clients/shared/offline-bundle-core.test.mjs',
  'clients/shared/android-upgrade.test.mjs',
  'clients/shared/app-updater-core.mjs',
  'clients/shared/app-updater-core.test.mjs',
  'clients/shared/update-manifest.mjs',
  'clients/shared/prepare-android-builtin.mjs',
  'clients/shared/dev-preview.mjs',
  'update.json',
  '.github/workflows/release-clients.yml',
];
for (const rel of requiredPaths) {
  assert(fs.existsSync(path.join(ROOT, rel)), `Missing required client file: ${rel}`);
}

const EXPECTED_OFFICIAL_VERSION_URL = 'https://nightcord.esahhk.xyz/version.json';
const EXPECTED_VERSION_URL = 'https://raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json';

// 3. Validate shared offline bundle core + desktop config & security invariants.
const sharedCore = fs.readFileSync(path.join(ROOT, 'clients/shared/offline-bundle-core.mjs'), 'utf8');
assert(sharedCore.includes(EXPECTED_OFFICIAL_VERSION_URL), 'Shared offline core must prefer official nightcord.esahhk.xyz/version.json');
assert(sharedCore.includes(EXPECTED_VERSION_URL), 'Shared offline core must keep GitHub version.json fallback');

const cargoToml = fs.readFileSync(path.join(ROOT, 'clients/desktop/src-tauri/Cargo.toml'), 'utf8');
assert(/tauri\s*=\s*\{[^}]*version\s*=\s*"2\.1[2-9]/.test(cargoToml), 'Cargo.toml must pin tauri >= 2.12 for on_permission_request');

const tauriConf = JSON.parse(fs.readFileSync(path.join(ROOT, 'clients/desktop/src-tauri/tauri.conf.json'), 'utf8'));
assert(tauriConf.productName === 'Nightcord', 'Tauri productName must be Nightcord');
assert(tauriConf.identifier === 'xyz.esahhk.nightcord', 'Tauri identifier mismatch');
assert(tauriConf.app?.withGlobalTauri === false, 'withGlobalTauri must be false');

const capFile = JSON.parse(fs.readFileSync(path.join(ROOT, 'clients/desktop/src-tauri/capabilities/default.json'), 'utf8'));
assert(Array.isArray(capFile.permissions) && capFile.permissions.length === 0, 'Tauri capabilities must stay minimal empty permissions');

const rustCache = fs.readFileSync(path.join(ROOT, 'clients/desktop/src-tauri/src/cache.rs'), 'utf8');
assert(rustCache.includes(EXPECTED_OFFICIAL_VERSION_URL), 'Desktop cache.rs must check official website /version.json first');
assert(rustCache.includes(EXPECTED_VERSION_URL), 'Desktop cache.rs must keep GitHub version.json fallback');
assert(rustCache.includes('UsingLocal'), 'Desktop cache.rs must support zero-download UsingLocal state');

const rustLib = fs.readFileSync(path.join(ROOT, 'clients/desktop/src-tauri/src/lib.rs'), 'utf8');
assert(rustLib.includes('AddWebResourceRequestedFilter'), 'Windows client must register WebView2 WebResourceRequested filter');
assert(rustLib.includes('mod linux_loopback'), 'Desktop client must implement Linux loopback cache & API proxy server');
assert(rustLib.includes('on_permission_request'), 'Desktop client must restrict microphone permissions cleanly');
assert(rustLib.includes('prepare_on_launch_with_progress'), 'Desktop client must emit real SyncProgress');
assert(rustLib.includes('download_dir()'), 'Desktop client must normalize relative download destinations into downloads directory');

// 4. Validate Android client invariants.
const manifestXml = fs.readFileSync(path.join(ROOT, 'clients/android/android/app/src/main/AndroidManifest.xml'), 'utf8');
assert(manifestXml.includes('android:allowBackup="false"'), 'AndroidManifest must disable allowBackup');
assert(manifestXml.includes('android:usesCleartextTraffic="false"'), 'AndroidManifest must disable cleartext traffic');
assert(manifestXml.includes('NightcordDiagnosticsActivity'), 'AndroidManifest must declare NightcordDiagnosticsActivity');

const androidStyles = fs.readFileSync(
  path.join(ROOT, 'clients/android/android/app/src/main/res/values/styles.xml'),
  'utf8',
);
assert(androidStyles.includes('NightcordPlatformAlertDialog'), 'Android styles.xml must define dark AlertDialog theme for select popups');
assert(!androidStyles.includes('Theme.AppCompat.DayNight'), 'Android styles.xml must not use DayNight theme that breaks dark AlertDialogs');
const appThemeBlock = androidStyles.match(/<style name="AppTheme"[\s\S]*?<\/style>/)?.[0] || '';
const noActionBarBlock = androidStyles.match(/<style name="AppTheme\.NoActionBar"[\s\S]*?<\/style>/)?.[0] || '';
assert(
  appThemeBlock.includes('NightcordPlatformAlertDialog') &&
    noActionBarBlock.includes('NightcordPlatformAlertDialog') &&
    !appThemeBlock.includes('android:windowBackground') &&
    !noActionBarBlock.includes('android:windowBackground'),
  'Android AppTheme and AppTheme.NoActionBar must set dark alertDialogTheme without flat windowBackground',
);

const androidCache = fs.readFileSync(
  path.join(ROOT, 'clients/android/android/app/src/main/java/xyz/esahhk/nightcord/NightcordWebCacheManager.java'),
  'utf8',
);
assert(androidCache.includes(EXPECTED_OFFICIAL_VERSION_URL), 'Android NightcordWebCacheManager must check official website /version.json first');
assert(androidCache.includes(EXPECTED_VERSION_URL), 'Android NightcordWebCacheManager must keep GitHub version.json fallback');
assert(androidCache.includes('USING_LOCAL_VERSION'), 'Android cache manager must skip downloads when version matches');
assert(androidCache.includes('SOURCE_APK_BUILTIN'), 'Android cache manager must support APK built-in Tier 2 fallback');
assert(androidCache.includes('SOURCE_HISTORICAL_CACHE'), 'Android cache manager must support historical cache Tier 3 fallback');
assert(androidCache.includes('buildCacheBustedVersionUrl'), 'Android cache manager must defeat CDN caching on version.json');

const mainActivity = fs.readFileSync(
  path.join(ROOT, 'clients/android/android/app/src/main/java/xyz/esahhk/nightcord/MainActivity.java'),
  'utf8',
);
assert(mainActivity.includes('shouldInterceptRequest'), 'MainActivity must intercept same-origin requests for offline cache');
assert(mainActivity.includes('NightcordWebCacheManager'), 'MainActivity must wire NightcordWebCacheManager');
assert(mainActivity.includes('NightcordDiagnostics'), 'MainActivity must wire NightcordDiagnostics');
assert(mainActivity.includes('WebView.setWebContentsDebuggingEnabled(false)'), 'WebView remote debugging must stay disabled');
assert(mainActivity.includes('ACTION_CREATE_DOCUMENT'), 'MainActivity must use Storage Access Framework ACTION_CREATE_DOCUMENT for non-media exports');
assert(mainActivity.includes('saveMediaToGalleryOrFallback'), 'MainActivity must save exported images/MP4 directly to Gallery via MediaStore');
assert(mainActivity.includes('onShowFileChooser'), 'MainActivity must override onShowFileChooser for Photo Picker/Gallery routing');
assert(mainActivity.includes('ACTION_PICK_IMAGES'), 'MainActivity must use Android Photo Picker for image/video selection');
assert(mainActivity.includes('setSupportZoom(false)'), 'MainActivity must lock WebView zoom and textZoom for fixed viewport layout stability');
assert(mainActivity.includes('injectAndroidInputCompatShim'), 'MainActivity must inject Android soft keyboard/IME input compat shim');
assert(mainActivity.includes('waitForWebUiPaintedAndHide'), 'MainActivity must keep boot overlay until web root renders');
assert(mainActivity.includes('onRenderProcessGone'), 'MainActivity must handle WebView renderer crashes safely');
assert(mainActivity.includes('onReceivedError'), 'MainActivity must capture WebView load errors');
assert(mainActivity.includes('R.drawable.nightcord_boot_icon'), 'MainActivity boot overlay must render unified rounded Nightcord vector icon');
assert(mainActivity.includes('ProgressInfo'), 'MainActivity must bind real cache sync ProgressInfo to boot UI');

const capSyncedAndroid = JSON.parse(
  fs.readFileSync(path.join(ROOT, 'clients/android/android/app/src/main/assets/capacitor.config.json'), 'utf8'),
);
assert(capSyncedAndroid.android?.captureInput === false, 'Synced Android capacitor.config.json must keep captureInput=false for full IME support');
assert(capSyncedAndroid.plugins?.SplashScreen?.launchShowDuration === 0, 'Android SplashScreen launchShowDuration must be 0 so native progress overlay shows immediately');
assert(
  fs.existsSync(path.join(ROOT, 'clients/android/android/app/src/main/res/drawable/nightcord_boot_icon.xml')),
  'Missing unified rounded boot icon VectorDrawable',
);

// 5. Validate iOS client invariants.
const iosPlist = fs.readFileSync(path.join(ROOT, 'clients/ios/ios/App/App/Info.plist'), 'utf8');
assert(iosPlist.includes('NSMicrophoneUsageDescription'), 'iOS Info.plist must declare NSMicrophoneUsageDescription');
assert(iosPlist.includes('NSAllowsLocalNetworking'), 'iOS Info.plist must allow local loopback networking for verified cache server');
assert(!iosPlist.includes('<key>NSAllowsArbitraryLoads</key>\n\t\t<true/>'), 'iOS Info.plist must not enable NSAllowsArbitraryLoads');

const iosCacheSwift = fs.readFileSync(path.join(ROOT, 'clients/ios/ios/App/App/NightcordWebCacheManager.swift'), 'utf8');
assert(iosCacheSwift.includes(EXPECTED_OFFICIAL_VERSION_URL), 'iOS NightcordWebCacheManager.swift must check official website /version.json first');
assert(iosCacheSwift.includes(EXPECTED_VERSION_URL), 'iOS NightcordWebCacheManager.swift must keep GitHub version.json fallback');
assert(iosCacheSwift.includes('usingLocalVersion'), 'iOS cache manager must support zero-download version match skip');
assert(iosCacheSwift.includes('SHA256.hash'), 'iOS cache manager must verify SHA-256 checksums');

const iosMainVC = fs.readFileSync(path.join(ROOT, 'clients/ios/ios/App/App/MainViewController.swift'), 'utf8');
assert(iosMainVC.includes('installBootOverlay'), 'iOS MainViewController must render native boot overlay + progress bar');
assert(iosMainVC.includes('waitForWebUiPaintedAndHide'), 'iOS MainViewController must wait for web #root paint to eliminate blank screen');
assert(iosMainVC.includes('requestMediaCapturePermissionFor'), 'iOS MainViewController must gate microphone permission to trusted origins');
assert(iosMainVC.includes('UIDocumentPickerViewController'), 'iOS MainViewController must wire UIDocumentPickerViewController for exports');

const iosPbxproj = fs.readFileSync(path.join(ROOT, 'clients/ios/ios/App/App.xcodeproj/project.pbxproj'), 'utf8');
assert(iosPbxproj.includes('MainViewController.swift in Sources'), 'Xcode project must compile MainViewController.swift');
assert(iosPbxproj.includes('NightcordWebCacheManager.swift in Sources'), 'Xcode project must compile NightcordWebCacheManager.swift');

const iosScene = fs.readFileSync(path.join(ROOT, 'clients/ios/ios/App/App/SceneDelegate.swift'), 'utf8');
assert(iosScene.includes('MainViewController()'), 'iOS SceneDelegate must instantiate MainViewController');

// 6. Validate CI release workflow covers all 4 platforms, APK built-in snapshot, and update.json maintenance.
const releaseWorkflow = fs.readFileSync(path.join(ROOT, '.github/workflows/release-clients.yml'), 'utf8');
for (const marker of [
  'build-android:',
  'build-windows:',
  'build-linux:',
  'build-ios:',
  'prepare-android-builtin.mjs',
  'update-manifest.mjs',
  'testReleaseUnitTest',
  'NIGHTCORD_KEYSTORE_FILE=',
  'NIGHTCORD_KEYSTORE_PASSWORD<<',
  'NIGHTCORD_KEY_ALIAS<<',
  'NIGHTCORD_KEY_PASSWORD<<',
  'GITHUB_ENV',
  'keytool -list',
  'GITHUB_STEP_SUMMARY',
  '*.apk',
  '*.aab',
  '*.exe',
  '*.msi',
  '*.tar.gz',
  '*.ipa',
  'release-assets/update.json',
  'actions/checkout@v7',
  'actions/setup-node@v7',
  'actions/upload-artifact@v7',
  'actions/download-artifact@v8',
  'actions/setup-java@v6',
  'gradle/actions/setup-gradle@v6',
  'android-actions/setup-android@v4',
  'softprops/action-gh-release@v3',
]) {
  assert(releaseWorkflow.includes(marker), `Release workflow missing expected target marker: ${marker}`);
}
assert(!releaseWorkflow.includes('actions/checkout@v4'), 'Workflow must not use deprecated Node 20 actions/checkout@v4');
assert(!releaseWorkflow.includes('actions/setup-node@v4'), 'Workflow must not use deprecated Node 20 actions/setup-node@v4');
assert(!releaseWorkflow.includes('actions/upload-artifact@v4'), 'Workflow must not use deprecated Node 20 actions/upload-artifact@v4');
assert(!releaseWorkflow.includes('actions/download-artifact@v4'), 'Workflow must not use deprecated Node 20 actions/download-artifact@v4');
assert(!releaseWorkflow.includes('actions/setup-java@v4'), 'Workflow must not use deprecated Node 20 actions/setup-java@v4');
assert(!releaseWorkflow.includes('gradle/actions/setup-gradle@v4'), 'Workflow must not use deprecated Node 20 gradle/actions/setup-gradle@v4');

const androidAppGradle = fs.readFileSync(
  path.join(ROOT, 'clients/android/android/app/build.gradle'),
  'utf8',
);
for (const envName of [
  'NIGHTCORD_KEYSTORE_FILE',
  'NIGHTCORD_KEYSTORE_PASSWORD',
  'NIGHTCORD_KEY_ALIAS',
  'NIGHTCORD_KEY_PASSWORD',
]) {
  assert(androidAppGradle.includes(envName), `Android app/build.gradle missing expected signing env var: ${envName}`);
  assert(releaseWorkflow.includes(envName), `Release workflow missing expected signing env var: ${envName}`);
}

// 7. Validate strict decoupling and website-first -> GitHub fallback across App updater and Web cache updater.
const EXPECTED_OFFICIAL_APP_UPDATE_URL = 'https://nightcord.esahhk.xyz/app/update.json';
const EXPECTED_OFFICIAL_APP_VERSION_URL = 'https://nightcord.esahhk.xyz/app/version.json';
const EXPECTED_OFFICIAL_APP_CATALOG_URL = 'https://nightcord.esahhk.xyz/app/releases/catalog.json';
const EXPECTED_APP_UPDATE_URL = 'https://raw.githubusercontent.com/esahhk/nightcord-software/main/update.json';
for (const [label, src] of [
  ['Desktop cache.rs', rustCache],
  ['Android NightcordWebCacheManager.java', androidCache],
  ['iOS NightcordWebCacheManager.swift', iosCacheSwift],
  ['Shared offline-bundle-core.mjs', sharedCore],
]) {
  assert(!src.includes('update.json'), `${label} must never reference update.json`);
  assert(!src.includes('/app/update'), `${label} must never reference /app/update`);
  assert(!src.includes('/app/version'), `${label} must never reference /app/version`);
  assert(!src.includes('/app/releases'), `${label} must never reference /app/releases`);
  assert(!src.includes('nightcord-software'), `${label} must never reference nightcord-software`);
}

const EXPECTED_DOWNLOAD_SERVER_HOST = 'download.esahhk.xyz';
const DEAD_GITHUB_RAW_RELEASE_BASE =
  'https://raw.githubusercontent.com/esahhk/nightcord-software/main/app/releases';
const DEAD_OFFICIAL_RELEASE_PREFIX = 'https://nightcord.esahhk.xyz/app/releases/';

assert(
  iosCacheSwift.includes('isExcludedWebPath') &&
    iosCacheSwift.includes('"/app"') &&
    iosCacheSwift.includes('"/admin"') &&
    iosCacheSwift.includes('"/cdn-cgi"') &&
    iosCacheSwift.includes('".apk"'),
  'iOS NightcordWebCacheManager.swift must exclude /app, /admin, /cdn-cgi, and installer extensions',
);

const sharedAppUpdater = fs.readFileSync(
  path.join(ROOT, 'clients/shared/app-updater-core.mjs'),
  'utf8',
);
assert(
  sharedAppUpdater.includes("entry.platform === 'linux'") &&
    !sharedAppUpdater.includes('officialSiteMirrorUrl') &&
    !sharedAppUpdater.includes('buildGithubRawReleaseUrl(entry.latestVersion'),
  'Shared app-updater-core.mjs must enforce Linux SHA-256 and exclude dead installer mirrors from candidates',
);

const androidAppUpdater = fs.readFileSync(
  path.join(ROOT, 'clients/android/android/app/src/main/java/xyz/esahhk/nightcord/NightcordAppUpdater.java'),
  'utf8',
);
assert(androidAppUpdater.includes(EXPECTED_OFFICIAL_APP_UPDATE_URL), 'Android NightcordAppUpdater must check official /app/update.json first');
assert(androidAppUpdater.includes(EXPECTED_OFFICIAL_APP_VERSION_URL), 'Android NightcordAppUpdater must support official /app/version.json');
assert(androidAppUpdater.includes(EXPECTED_OFFICIAL_APP_CATALOG_URL), 'Android NightcordAppUpdater must support official /app/releases/catalog.json');
assert(androidAppUpdater.includes(EXPECTED_APP_UPDATE_URL), 'Android NightcordAppUpdater must fall back to esahhk/nightcord-software/main/update.json');
assert(androidAppUpdater.includes(EXPECTED_DOWNLOAD_SERVER_HOST), 'Android NightcordAppUpdater must prefer download.esahhk.xyz');
assert(!androidAppUpdater.includes(DEAD_GITHUB_RAW_RELEASE_BASE), 'Android NightcordAppUpdater must remove dead GitHub raw /app/releases candidate');
assert(!androidAppUpdater.includes('buildOfficialReleaseUrl'), 'Android NightcordAppUpdater must remove dead official /app/releases candidate');
assert(!androidAppUpdater.includes('nightcord_fan'), 'Android NightcordAppUpdater must never reference nightcord_fan');
assert(!androidAppUpdater.includes(EXPECTED_OFFICIAL_VERSION_URL), 'Android NightcordAppUpdater must never reference web /version.json');
assert(manifestXml.includes('REQUEST_INSTALL_PACKAGES'), 'AndroidManifest must declare REQUEST_INSTALL_PACKAGES for APK self-update');
assert(mainActivity.includes('NightcordAppUpdater'), 'MainActivity must wire NightcordAppUpdater');
assert(mainActivity.includes('OFFLINE_USING_CACHED'), 'MainActivity must handle OFFLINE_USING_CACHED cleanly');
assert(mainActivity.includes('isCloudflareAnalyticsNoiseUrl'), 'MainActivity must silence Cloudflare Insights RUM 404 noise');
assert(androidCache.includes('adaptCssForLegacyChromium'), 'Android cache manager must adapt Tailwind v4 @layer CSS for older WebView kernels');

const rustAppUpdater = fs.readFileSync(
  path.join(ROOT, 'clients/desktop/src-tauri/src/app_updater.rs'),
  'utf8',
);
assert(rustAppUpdater.includes(EXPECTED_OFFICIAL_APP_UPDATE_URL), 'Desktop app_updater.rs must check official /app/update.json first');
assert(rustAppUpdater.includes(EXPECTED_OFFICIAL_APP_VERSION_URL), 'Desktop app_updater.rs must support official /app/version.json');
assert(rustAppUpdater.includes(EXPECTED_OFFICIAL_APP_CATALOG_URL), 'Desktop app_updater.rs must support official /app/releases/catalog.json');
assert(rustAppUpdater.includes(EXPECTED_APP_UPDATE_URL), 'Desktop app_updater.rs must fall back to esahhk/nightcord-software/main/update.json');
assert(rustAppUpdater.includes(EXPECTED_DOWNLOAD_SERVER_HOST), 'Desktop app_updater.rs must prefer download.esahhk.xyz');
assert(!rustAppUpdater.includes(DEAD_GITHUB_RAW_RELEASE_BASE), 'Desktop app_updater.rs must remove dead GitHub raw /app/releases candidate');
assert(!rustAppUpdater.includes('build_official_release_url'), 'Desktop app_updater.rs must remove dead official /app/releases candidate');
assert(rustAppUpdater.includes('platform == "linux"'), 'Desktop app_updater.rs must enforce SHA-256 for Linux installers');
assert(!rustAppUpdater.includes('nightcord_fan'), 'Desktop app_updater.rs must never reference nightcord_fan');
assert(!rustAppUpdater.includes(EXPECTED_OFFICIAL_VERSION_URL), 'Desktop app_updater.rs must never reference web /version.json');
assert(rustLib.includes('mod app_updater'), 'Desktop lib.rs must wire app_updater');
assert(
  rustLib.includes('app_updater::download_and_verify_installer') && !rustLib.includes('upd_info.release_url'),
  'Desktop lib.rs must download & SHA-256 verify Linux installers via download.esahhk.xyz -> GitHub Releases instead of opening release_url',
);

const iosAppUpdater = fs.readFileSync(
  path.join(ROOT, 'clients/ios/ios/App/App/NightcordAppUpdater.swift'),
  'utf8',
);
assert(iosAppUpdater.includes(EXPECTED_OFFICIAL_APP_UPDATE_URL), 'iOS NightcordAppUpdater.swift must check official /app/update.json first');
assert(iosAppUpdater.includes(EXPECTED_OFFICIAL_APP_VERSION_URL), 'iOS NightcordAppUpdater.swift must support official /app/version.json');
assert(iosAppUpdater.includes(EXPECTED_OFFICIAL_APP_CATALOG_URL), 'iOS NightcordAppUpdater.swift must support official /app/releases/catalog.json');
assert(iosAppUpdater.includes(EXPECTED_APP_UPDATE_URL), 'iOS NightcordAppUpdater.swift must fall back to esahhk/nightcord-software/main/update.json');
assert(iosAppUpdater.includes(EXPECTED_DOWNLOAD_SERVER_HOST), 'iOS NightcordAppUpdater.swift must include download.esahhk.xyz');
assert(!iosAppUpdater.includes(DEAD_GITHUB_RAW_RELEASE_BASE) && !iosAppUpdater.includes('githubRawReleaseBase'), 'iOS NightcordAppUpdater.swift must remove dead GitHub raw /app/releases candidate');
assert(!iosAppUpdater.includes('officialSiteOrigin') && iosAppUpdater.includes('buildEncodedReleaseURL(prefix: "\\(downloadSiteOrigin)/app/releases"'), 'iOS NightcordAppUpdater.swift must remove dead official /app/releases candidate');
assert(!iosAppUpdater.includes('nightcord_fan'), 'iOS NightcordAppUpdater.swift must never reference nightcord_fan');
assert(!iosAppUpdater.includes(EXPECTED_OFFICIAL_VERSION_URL), 'iOS NightcordAppUpdater.swift must never reference web /version.json');
assert(iosPbxproj.includes('NightcordAppUpdater.swift in Sources'), 'Xcode project must compile NightcordAppUpdater.swift');

const updateManifest = JSON.parse(fs.readFileSync(path.join(ROOT, 'update.json'), 'utf8'));
for (const platformKey of ['android', 'windows', 'ios', 'linux']) {
  assert(
    updateManifest.platforms?.[platformKey]?.latestVersion,
    `Root update.json must include platforms.${platformKey}.latestVersion`,
  );
}

console.log('verify-clients: all multi-platform client checks and security invariants passed.');
