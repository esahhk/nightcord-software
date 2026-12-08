# Nightcord Clients (Android & Windows x64)

Independent native client wrappers for [Nightcord](https://nightcord.esahhk.xyz/) (upstream web repository: [`esahhk/nightcord_fan`](https://github.com/esahhk/nightcord_fan)).

- **Android**: Capacitor 8 (`clients/android/`, Application ID `xyz.esahhk.nightcord`) -> Signed Release `.apk` & `.aab`
- **Windows x64**: Tauri 2 + WebView2 (`clients/desktop/`, Identifier `xyz.esahhk.nightcord`) -> `.exe` (NSIS) & `.msi` (WiX)

## Core Behavior

1. **Same-Origin Remote + Versioned Offline Cache**:
   - Both clients always execute under Origin `https://nightcord.esahhk.xyz` so `localStorage`, `sessionStorage`, `IndexedDB` (`nightcord_local_media_v1`), user chat logs, and local AI API keys stay unified across online/offline sessions and web updates.
   - Startup checks `https://nightcord.esahhk.xyz/` for new HTML/JS/CSS/static assets, downloads updates into `staging/`, validates SHA-256 checksums in `manifest.json`, and atomically promotes to `versions/<id>/` + `current.json`.
   - Incomplete/corrupted updates are discarded automatically while leaving the last verified version intact. First launch requires network connectivity to populate the initial verified bundle.
2. **File Exports & Media**:
   - Android streams large `blob:` exports in 512 KB chunks directly to `MediaStore.Downloads/Nightcord` (`android.permission.RECORD_AUDIO` granted only on trusted origin).
   - Windows handles `blob:` / `data:` downloads via WebView2 without extra Tauri IPC permissions (`permissions: []`, `withGlobalTauri: false`).

## Android Release Signing (GitHub Secrets)

On Windows PowerShell (with JDK installed):

```powershell
keytool -genkeypair -v `
  -keystore nightcord-release.jks `
  -alias nightcord `
  -keyalg RSA `
  -keysize 4096 `
  -validity 10000

[Convert]::ToBase64String([IO.File]::ReadAllBytes("nightcord-release.jks")) | Set-Clipboard
```

Configure these four GitHub Repository Secrets before triggering `.github/workflows/release-clients.yml`:
- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

Keep `.jks` and `keystore.properties` out of Git at all times (use `clients/android/android/keystore.properties.example` as a local template only).
