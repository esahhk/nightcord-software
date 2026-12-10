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

const EXPECTED_VERSION_URL = 'https://raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json';

// 3. Validate shared offline bundle core + desktop config & security invariants.
const sharedCore = fs.readFileSync(path.join(ROOT, 'clients/shared/offline-bundle-core.mjs'), 'utf8');
assert(sharedCore.includes(EXPECTED_VERSION_URL), 'Shared offline core must point to GitHub version.json');

const cargoToml = fs.readFileSync(path.join(ROOT, 'clients/desktop/src-tauri/Cargo.toml'), 'utf8');
assert(/tauri\s*=\s*\{[^}]*version\s*=\s*"2\.1[2-9]/.test(cargoToml), 'Cargo.toml must pin tauri >= 2.12 for on_permission_request');

const tauriConf = JSON.parse(fs.readFileSync(path.join(ROOT, 'clients/desktop/src-tauri/tauri.conf.json'), 'utf8'));
assert(tauriConf.productName === 'Nightcord', 'Tauri productName must be Nightcord');
assert(tauriConf.identifier === 'xyz.esahhk.nightcord', 'Tauri identifier mismatch');
assert(tauriConf.app?.withGlobalTauri === false, 'withGlobalTauri must be false');

const capFile = JSON.parse(fs.readFileSync(path.join(ROOT, 'clients/desktop/src-tauri/capabilities/default.json'), 'utf8'));
assert(Array.isArray(capFile.permissions) && capFile.permissions.length === 0, 'Tauri capabilities must stay minimal empty permissions');

const rustCache = fs.readFileSync(path.join(ROOT, 'clients/desktop/src-tauri/src/cache.rs'), 'utf8');
assert(rustCache.includes(EXPECTED_VERSION_URL), 'Desktop cache.rs must check GitHub version.json first');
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
assert(androidCache.includes(EXPECTED_VERSION_URL), 'Android NightcordWebCacheManager must check GitHub version.json first');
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
assert(iosCacheSwift.includes(EXPECTED_VERSION_URL), 'iOS NightcordWebCacheManager.swift must check GitHub version.json first');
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
]) {
  assert(releaseWorkflow.includes(marker), `Release workflow missing expected target marker: ${marker}`);
}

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

// 7. Validate strict decoupling between native App updater (update.json) and Web cache updater (version.json).
const EXPECTED_APP_UPDATE_URL = 'https://raw.githubusercontent.com/esahhk/nightcord-software/main/update.json';
assert(!rustCache.includes('update.json'), 'Desktop web cache.rs must never reference update.json');
assert(!androidCache.includes('update.json'), 'Android web cache manager must never reference update.json');
assert(!iosCacheSwift.includes('update.json'), 'iOS web cache manager must never reference update.json');
assert(!sharedCore.includes('update.json'), 'Shared web offline core must never reference update.json');

const androidAppUpdater = fs.readFileSync(
  path.join(ROOT, 'clients/android/android/app/src/main/java/xyz/esahhk/nightcord/NightcordAppUpdater.java'),
  'utf8',
);
assert(androidAppUpdater.includes(EXPECTED_APP_UPDATE_URL), 'Android NightcordAppUpdater must point to esahhk/nightcord-software/main/update.json');
assert(!androidAppUpdater.includes('nightcord_fan'), 'Android NightcordAppUpdater must never reference nightcord_fan');
assert(manifestXml.includes('REQUEST_INSTALL_PACKAGES'), 'AndroidManifest must declare REQUEST_INSTALL_PACKAGES for APK self-update');
assert(mainActivity.includes('NightcordAppUpdater'), 'MainActivity must wire NightcordAppUpdater');
assert(mainActivity.includes('OFFLINE_USING_CACHED'), 'MainActivity must handle OFFLINE_USING_CACHED cleanly');

const rustAppUpdater = fs.readFileSync(
  path.join(ROOT, 'clients/desktop/src-tauri/src/app_updater.rs'),
  'utf8',
);
assert(rustAppUpdater.includes(EXPECTED_APP_UPDATE_URL), 'Desktop app_updater.rs must point to esahhk/nightcord-software/main/update.json');
assert(!rustAppUpdater.includes('nightcord_fan'), 'Desktop app_updater.rs must never reference nightcord_fan');
assert(rustLib.includes('mod app_updater'), 'Desktop lib.rs must wire app_updater');

const iosAppUpdater = fs.readFileSync(
  path.join(ROOT, 'clients/ios/ios/App/App/NightcordAppUpdater.swift'),
  'utf8',
);
assert(iosAppUpdater.includes(EXPECTED_APP_UPDATE_URL), 'iOS NightcordAppUpdater.swift must point to esahhk/nightcord-software/main/update.json');
assert(!iosAppUpdater.includes('nightcord_fan'), 'iOS NightcordAppUpdater.swift must never reference nightcord_fan');
assert(iosPbxproj.includes('NightcordAppUpdater.swift in Sources'), 'Xcode project must compile NightcordAppUpdater.swift');

const updateManifest = JSON.parse(fs.readFileSync(path.join(ROOT, 'update.json'), 'utf8'));
for (const platformKey of ['android', 'windows', 'ios']) {
  assert(
    updateManifest.platforms?.[platformKey]?.latestVersion,
    `Root update.json must include platforms.${platformKey}.latestVersion`,
  );
}

console.log('verify-clients: all multi-platform client checks and security invariants passed.');
