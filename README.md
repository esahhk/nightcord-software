# Nightcord Clients (Android, iOS, Windows x64 & Linux x64)

Independent native client wrappers for [Nightcord](https://nightcord.esahhk.xyz/) (upstream web repository: [`esahhk/nightcord_fan`](https://github.com/esahhk/nightcord_fan)).

Original source code, UI template implementations, and the Style Skill in this repository are licensed under CC BY-NC-SA 4.0 (Attribution-NonCommercial-ShareAlike 4.0 International), without affecting SEGA's rights over the original IP.

- **Android**: Capacitor 8 (`clients/android/`, Application ID `xyz.esahhk.nightcord`) -> Signed Release `.apk` & `.aab`
- **iOS**: Capacitor 8 (`clients/ios/`, Bundle ID `xyz.esahhk.nightcord`) -> `.ipa`
- **Windows x64**: Tauri 2 + WebView2 (`clients/desktop/`, Identifier `xyz.esahhk.nightcord`) -> `.exe` (NSIS) & `.msi` (WiX)
- **Linux x64**: Tauri 2 + WebKitGTK (`clients/desktop/`, Identifier `xyz.esahhk.nightcord`) -> Portable `.tar.gz`

## Core Behavior

1. **Priority GitHub `version.json` Check + Versioned SHA-256 Offline Cache**:
   - Every launch first checks [`https://raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json`](https://raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json).
   - If the remote version matches the verified local `manifest.json` / `current.json` `remoteVersion`, clients skip requesting site HTML/static assets and boot straight from the verified local cache while keeping `/api/*` passthrough live.
   - If the version changed (or no local bundle exists yet), clients show the Nightcord rounded squircle icon and real-time progress bar while downloading into `staging/`, verifying SHA-256 checksums, and atomically promoting to `versions/<id>/` + `current.json`. Incomplete updates roll back cleanly to the last working version.
2. **Permissions & File Exports**:
   - Microphone capture is scoped strictly to trusted Nightcord/loopback origins across all four platforms (`android.permission.RECORD_AUDIO`, `NSMicrophoneUsageDescription`, WebView2/WebKitGTK `on_permission_request`).
   - File exports stream cleanly via Android SAF (`ACTION_CREATE_DOCUMENT`), iOS `UIDocumentPickerViewController`, and desktop WebView downloads without exposing arbitrary local APIs.

## Release Signing (GitHub Secrets)

### Android (Required for Release APK & AAB)
- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

### iOS (Optional — Unsigned IPA Fallback Included)
When these three secrets are set, GitHub Actions exports a signed `.ipa`; when omitted, CI generates an unsigned sideloadable `Nightcord-v<VER>-ios.ipa`:
- `IOS_CERTIFICATE_BASE64`
- `IOS_CERTIFICATE_PASSWORD`
- `IOS_PROVISION_PROFILE_BASE64`

Keep `.jks`, `keystore.properties`, `.p12`, and `.mobileprovision` files out of Git at all times.
