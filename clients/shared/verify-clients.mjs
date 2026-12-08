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

// 2. Ensure required dual-platform client project files exist.
const requiredPaths = [
  'clients/android/package.json',
  'clients/android/capacitor.config.ts',
  'clients/android/android/app/build.gradle',
  'clients/android/android/keystore.properties.example',
  'clients/android/android/app/src/main/AndroidManifest.xml',
  'clients/android/android/app/src/main/java/xyz/esahhk/nightcord/MainActivity.java',
  'clients/android/android/app/src/main/java/xyz/esahhk/nightcord/NightcordWebCacheManager.java',
  'clients/desktop/package.json',
  'clients/desktop/dist/index.html',
  'clients/desktop/src-tauri/Cargo.toml',
  'clients/desktop/src-tauri/tauri.conf.json',
  'clients/desktop/src-tauri/capabilities/default.json',
  'clients/desktop/src-tauri/src/lib.rs',
  'clients/desktop/src-tauri/src/cache.rs',
  'clients/shared/dev-preview.mjs',
  '.github/workflows/release-clients.yml',
];
for (const rel of requiredPaths) {
  assert(fs.existsSync(path.join(ROOT, rel)), `Missing required client file: ${rel}`);
}

// 3. Validate JSON configs & manifest security baseline.
const tauriConf = JSON.parse(fs.readFileSync(path.join(ROOT, 'clients/desktop/src-tauri/tauri.conf.json'), 'utf8'));
assert(tauriConf.productName === 'Nightcord', 'Tauri productName must be Nightcord');
assert(tauriConf.identifier === 'xyz.esahhk.nightcord', 'Tauri identifier mismatch');
assert(tauriConf.app?.withGlobalTauri === false, 'withGlobalTauri must be false');

const capFile = JSON.parse(fs.readFileSync(path.join(ROOT, 'clients/desktop/src-tauri/capabilities/default.json'), 'utf8'));
assert(Array.isArray(capFile.permissions) && capFile.permissions.length === 0, 'Tauri capabilities must stay minimal empty permissions');

const manifestXml = fs.readFileSync(path.join(ROOT, 'clients/android/android/app/src/main/AndroidManifest.xml'), 'utf8');
assert(manifestXml.includes('android:allowBackup="false"'), 'AndroidManifest must disable allowBackup');
assert(manifestXml.includes('android:usesCleartextTraffic="false"'), 'AndroidManifest must disable cleartext traffic');

const mainActivity = fs.readFileSync(
  path.join(ROOT, 'clients/android/android/app/src/main/java/xyz/esahhk/nightcord/MainActivity.java'),
  'utf8',
);
assert(mainActivity.includes('shouldInterceptRequest'), 'MainActivity must intercept same-origin requests for offline cache');
assert(mainActivity.includes('NightcordWebCacheManager'), 'MainActivity must wire NightcordWebCacheManager');
assert(mainActivity.includes('WebView.setWebContentsDebuggingEnabled(false)'), 'WebView remote debugging must stay disabled');
assert(mainActivity.includes('ACTION_CREATE_DOCUMENT'), 'MainActivity must use Storage Access Framework ACTION_CREATE_DOCUMENT for file exports');
assert(mainActivity.includes('injectAndroidInputCompatShim'), 'MainActivity must inject Android soft keyboard/IME input compat shim');
assert(mainActivity.includes('R.drawable.nightcord_boot_icon'), 'MainActivity boot overlay must render unified rounded Nightcord vector icon');
assert(mainActivity.includes('ProgressInfo'), 'MainActivity must bind real cache sync ProgressInfo to boot UI');

const capSynced = JSON.parse(
  fs.readFileSync(path.join(ROOT, 'clients/android/android/app/src/main/assets/capacitor.config.json'), 'utf8'),
);
assert(capSynced.android?.captureInput === false, 'Synced Android capacitor.config.json must keep captureInput=false for full IME support');
assert(
  fs.existsSync(path.join(ROOT, 'clients/android/android/app/src/main/res/drawable/nightcord_boot_icon.xml')),
  'Missing unified rounded boot icon VectorDrawable',
);

const rustLib = fs.readFileSync(path.join(ROOT, 'clients/desktop/src-tauri/src/lib.rs'), 'utf8');
assert(rustLib.includes('AddWebResourceRequestedFilter'), 'Windows client must register WebView2 WebResourceRequested filter');
assert(rustLib.includes('cache::'), 'Windows client must wire cache module');
assert(rustLib.includes('prepare_on_launch_with_progress'), 'Windows client must emit real SyncProgress');

console.log('verify-clients: all static structure and security invariants passed.');
