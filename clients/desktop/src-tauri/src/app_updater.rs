use serde::Deserialize;
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use url::Url;

pub const APP_UPDATE_MANIFEST_URL: &str =
    "https://raw.githubusercontent.com/esahhk/nightcord-software/main/update.json";

const MAX_MANIFEST_BYTES: usize = 128 * 1024;
const MAX_INSTALLER_BYTES: u64 = 512 * 1024 * 1024;

#[cfg(target_os = "windows")]
const UPDATER_USER_AGENT: &str = "NightcordAppUpdater/2.7.0 (Windows)";
#[cfg(not(target_os = "windows"))]
const UPDATER_USER_AGENT: &str = "NightcordAppUpdater/2.7.0 (Linux)";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Semver {
    pub major: u64,
    pub minor: u64,
    pub patch: u64,
    pub prerelease: Vec<String>,
}

impl Semver {
    pub fn parse(raw: &str) -> Option<Self> {
        let trimmed = raw.trim().trim_start_matches(|c| c == 'v' || c == 'V');
        let without_build = trimmed.split('+').next()?;
        let (core, pre_opt) = match without_build.split_once('-') {
            Some((c, p)) => (c, Some(p)),
            None => (without_build, None),
        };
        let mut parts = core.split('.');
        let major = parts.next()?.parse::<u64>().ok()?;
        let minor = parts.next()?.parse::<u64>().ok()?;
        let patch = parts.next()?.parse::<u64>().ok()?;
        if parts.next().is_some() {
            return None;
        }
        let prerelease = match pre_opt {
            Some(p) if !p.is_empty() => p.split('.').map(|s| s.to_string()).collect(),
            Some(_) => return None,
            None => Vec::new(),
        };
        Some(Self {
            major,
            minor,
            patch,
            prerelease,
        })
    }

    pub fn cmp_semver(&self, other: &Self) -> std::cmp::Ordering {
        use std::cmp::Ordering;
        match self.major.cmp(&other.major) {
            Ordering::Equal => {}
            ord => return ord,
        }
        match self.minor.cmp(&other.minor) {
            Ordering::Equal => {}
            ord => return ord,
        }
        match self.patch.cmp(&other.patch) {
            Ordering::Equal => {}
            ord => return ord,
        }
        match (self.prerelease.is_empty(), other.prerelease.is_empty()) {
            (true, true) => Ordering::Equal,
            (true, false) => Ordering::Greater,
            (false, true) => Ordering::Less,
            (false, false) => {
                let len = self.prerelease.len().max(other.prerelease.len());
                for idx in 0..len {
                    match (self.prerelease.get(idx), other.prerelease.get(idx)) {
                        (None, Some(_)) => return Ordering::Less,
                        (Some(_), None) => return Ordering::Greater,
                        (Some(a), Some(b)) if a == b => continue,
                        (Some(a), Some(b)) => {
                            let na = a.parse::<u64>().ok();
                            let nb = b.parse::<u64>().ok();
                            match (na, nb) {
                                (Some(x), Some(y)) => return x.cmp(&y),
                                (Some(_), None) => return Ordering::Less,
                                (None, Some(_)) => return Ordering::Greater,
                                (None, None) => return a.cmp(b),
                            }
                        }
                        (None, None) => break,
                    }
                }
                Ordering::Equal
            }
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PlatformUpdateEntry {
    pub latest_version: String,
    #[serde(default)]
    pub minimum_version: String,
    #[serde(default)]
    pub force_update: bool,
    #[serde(default)]
    pub changelog: String,
    #[serde(default)]
    pub release_url: String,
    #[serde(default)]
    pub download_url: String,
    #[serde(default)]
    pub sha256: String,
    #[serde(default)]
    pub size: u64,
    #[serde(default)]
    pub file_name: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct UpdateManifest {
    #[serde(default)]
    pub schema_version: u32,
    pub platforms: serde_json::Value,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AvailableAppUpdate {
    pub platform: String,
    pub current_version: String,
    pub latest_version: String,
    pub minimum_version: String,
    pub mandatory: bool,
    pub changelog: String,
    pub download_url: String,
    pub release_url: String,
    pub sha256: String,
    pub file_name: String,
    pub expected_size: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum UpdateCheckOutcome {
    UpToDate,
    UpdateAvailable,
    CheckError(String),
}

pub fn current_platform_key() -> &'static str {
    #[cfg(target_os = "windows")]
    {
        "windows"
    }
    #[cfg(not(target_os = "windows"))]
    {
        "linux"
    }
}

pub fn is_trusted_update_url(raw: &str) -> bool {
    let Ok(url) = Url::parse(raw.trim()) else {
        return false;
    };
    if !url.scheme().eq_ignore_ascii_case("https") {
        return false;
    }
    if !url.username().is_empty() || url.password().is_some() {
        return false;
    }
    if !matches!(url.port(), None | Some(443)) {
        return false;
    }
    let Some(host) = url.host_str() else {
        return false;
    };
    matches!(
        host.to_ascii_lowercase().as_str(),
        "raw.githubusercontent.com"
            | "github.com"
            | "objects.githubusercontent.com"
            | "release-assets.githubusercontent.com"
            | "github-releases.githubusercontent.com"
    )
}

pub fn is_valid_sha256_hex(raw: &str) -> bool {
    let trimmed = raw.trim();
    trimmed.len() == 64 && trimmed.bytes().all(|b| b.is_ascii_hexdigit())
}

pub fn sanitize_installer_filename(raw: &str, fallback: &str) -> String {
    let cleaned: String = raw
        .trim()
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_') {
                c
            } else {
                '_'
            }
        })
        .collect();
    let trimmed = cleaned.trim_start_matches('.').to_string();
    if trimmed.is_empty() || trimmed.contains("..") {
        fallback.to_string()
    } else {
        trimmed
    }
}

pub fn record_updater_diagnostic(diag_dir: &Path, code: &str, severity: &str, detail: &str) {
    let _ = fs::create_dir_all(diag_dir);
    let log_path = diag_dir.join("app-updater.log");
    let ts = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs();
    let safe_detail = detail.replace('\r', " ").replace('\n', " ");
    let line = format!("[{ts}] [{severity}] [{code}] {safe_detail}\n");
    if let Ok(mut file) = OpenOptions::new().create(true).append(true).open(log_path) {
        let _ = file.write_all(line.as_bytes());
    }
}

pub fn parse_and_evaluate_manifest(
    bytes: &[u8],
    platform: &str,
    current_version: &str,
) -> Result<Option<AvailableAppUpdate>, String> {
    let current = Semver::parse(current_version)
        .ok_or_else(|| format!("Invalid local app version: {current_version}"))?;
    let root: serde_json::Value =
        serde_json::from_slice(bytes).map_err(|e| format!("Malformed update.json: {e}"))?;
    let platform_val = root
        .get("platforms")
        .and_then(|p| p.get(platform))
        .ok_or_else(|| format!("update.json missing platforms.{platform}"))?;

    let entry: PlatformUpdateEntry = serde_json::from_value(platform_val.clone())
        .map_err(|e| format!("Invalid platforms.{platform} entry: {e}"))?;

    let latest = Semver::parse(&entry.latest_version)
        .ok_or_else(|| format!("Invalid latestVersion in update.json: {}", entry.latest_version))?;

    let min_str = if entry.minimum_version.trim().is_empty() {
        "0.0.0"
    } else {
        entry.minimum_version.trim()
    };
    let minimum = Semver::parse(min_str)
        .ok_or_else(|| format!("Invalid minimumVersion in update.json: {min_str}"))?;

    let has_newer = latest.cmp_semver(&current) == std::cmp::Ordering::Greater;
    let below_minimum = current.cmp_semver(&minimum) == std::cmp::Ordering::Less;
    if !has_newer && !below_minimum {
        return Ok(None);
    }

    let mandatory = entry.force_update || below_minimum;
    if !is_trusted_update_url(&entry.download_url) {
        return Err(format!(
            "Untrusted or missing downloadUrl for {platform}: {}",
            entry.download_url
        ));
    }
    if platform == "windows" && !is_valid_sha256_hex(&entry.sha256) {
        return Err(format!(
            "Missing or invalid SHA-256 checksum for Windows update v{}",
            entry.latest_version
        ));
    }

    let fallback_name = if platform == "windows" {
        format!("Nightcord-v{}-windows-x64-setup.exe", entry.latest_version)
    } else {
        format!("Nightcord-v{}-linux-x64.tar.gz", entry.latest_version)
    };

    Ok(Some(AvailableAppUpdate {
        platform: platform.to_string(),
        current_version: current_version.trim().to_string(),
        latest_version: entry.latest_version.trim().to_string(),
        minimum_version: min_str.to_string(),
        mandatory,
        changelog: entry.changelog.trim().to_string(),
        download_url: entry.download_url.trim().to_string(),
        release_url: entry.release_url.trim().to_string(),
        sha256: entry.sha256.trim().to_ascii_lowercase(),
        file_name: sanitize_installer_filename(&entry.file_name, &fallback_name),
        expected_size: entry.size,
    }))
}

pub fn build_cache_busted_manifest_url() -> String {
    let ts = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis();
    format!("{APP_UPDATE_MANIFEST_URL}?_nc_ts={ts}")
}

pub fn check_for_app_update(
    current_version: &str,
    platform: &str,
    diag_dir: &Path,
) -> Option<AvailableAppUpdate> {
    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(5))
        .timeout_read(Duration::from_secs(8))
        .redirects(3)
        .build();

    let url = build_cache_busted_manifest_url();
    let resp = match agent
        .get(&url)
        .set("User-Agent", UPDATER_USER_AGENT)
        .set("Cache-Control", "no-cache")
        .set("Accept", "application/json")
        .call()
    {
        Ok(r) => r,
        Err(e) => {
            record_updater_diagnostic(
                diag_dir,
                "APP_UPDATE_CHECK_FAILED",
                "WARN",
                &format!("Failed to fetch update.json: {e}"),
            );
            return None;
        }
    };

    let mut body = Vec::new();
    if let Err(e) = resp
        .into_reader()
        .take((MAX_MANIFEST_BYTES + 1) as u64)
        .read_to_end(&mut body)
    {
        record_updater_diagnostic(
            diag_dir,
            "APP_UPDATE_CHECK_FAILED",
            "WARN",
            &format!("Failed to read update.json body: {e}"),
        );
        return None;
    }
    if body.len() > MAX_MANIFEST_BYTES {
        record_updater_diagnostic(
            diag_dir,
            "APP_UPDATE_INVALID_MANIFEST",
            "WARN",
            "update.json exceeded maximum allowed byte size",
        );
        return None;
    }

    match parse_and_evaluate_manifest(&body, platform, current_version) {
        Ok(maybe_update) => maybe_update,
        Err(reason) => {
            record_updater_diagnostic(diag_dir, "APP_UPDATE_INVALID_MANIFEST", "WARN", &reason);
            None
        }
    }
}

pub fn verify_file_sha256(path: &Path, expected_hex: &str) -> Result<String, String> {
    if !is_valid_sha256_hex(expected_hex) {
        return Err("Invalid expected SHA-256 digest".to_string());
    }
    let mut file = fs::File::open(path).map_err(|e| format!("Failed to open installer: {e}"))?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 64 * 1024];
    let mut total = 0u64;
    loop {
        let n = file
            .read(&mut buf)
            .map_err(|e| format!("Failed reading installer for SHA-256: {e}"))?;
        if n == 0 {
            break;
        }
        total += n as u64;
        if total > MAX_INSTALLER_BYTES {
            return Err("Installer exceeds maximum allowed size".to_string());
        }
        hasher.update(&buf[..n]);
    }
    if total == 0 {
        return Err("Downloaded installer file is empty".to_string());
    }
    let actual_bytes = hasher.finalize();
    let actual_hex: String = actual_bytes.iter().map(|b| format!("{b:02x}")).collect();
    if actual_hex.eq_ignore_ascii_case(expected_hex.trim()) {
        Ok(actual_hex)
    } else {
        Err(format!(
            "SHA-256 mismatch: expected {}, got {}",
            expected_hex.trim(),
            actual_hex
        ))
    }
}

pub fn download_and_verify_installer<F>(
    update: &AvailableAppUpdate,
    dest_dir: &Path,
    diag_dir: &Path,
    mut on_progress: F,
) -> Result<PathBuf, String>
where
    F: FnMut(&str, u32, &str),
{
    if !is_trusted_update_url(&update.download_url) {
        let msg = "安装包下载地址不在受信任的 GitHub HTTPS 域名白名单内。".to_string();
        record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &msg);
        return Err(msg);
    }
    if !is_valid_sha256_hex(&update.sha256) {
        let msg = "更新清单缺少有效的 SHA-256 校验值，已拒绝下载。".to_string();
        record_updater_diagnostic(diag_dir, "APP_UPDATE_SHA256_MISMATCH", "ERROR", &msg);
        return Err(msg);
    }

    fs::create_dir_all(dest_dir)
        .map_err(|e| format!("无法创建临时更新目录: {e}"))?;
    let safe_name = sanitize_installer_filename(&update.file_name, "Nightcord-update.exe");
    let final_path = dest_dir.join(&safe_name);
    let tmp_path = dest_dir.join(format!("{safe_name}.part"));
    let _ = fs::remove_file(&tmp_path);

    on_progress("downloading", 2, "正在连接安装包下载源…");

    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(10))
        .timeout_read(Duration::from_secs(45))
        .redirects(0)
        .build();

    let mut current_url = Url::parse(&update.download_url)
        .map_err(|e| format!("安装包地址无效: {e}"))?;
    let mut final_resp = None;

    for _ in 0..6 {
        if !is_trusted_update_url(current_url.as_str()) {
            let msg = format!("重定向到不受信任的下载域名: {}", current_url.host_str().unwrap_or(""));
            record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &msg);
            return Err(msg);
        }
        let resp = agent
            .get(current_url.as_str())
            .set("User-Agent", UPDATER_USER_AGENT)
            .call()
            .map_err(|e| {
                let msg = format!("下载安装包失败: {e}");
                record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &msg);
                msg
            })?;
        if matches!(resp.status(), 301 | 302 | 303 | 307 | 308) {
            let Some(loc) = resp.header("Location") else {
                let msg = "下载重定向缺少目标地址".to_string();
                record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &msg);
                return Err(msg);
            };
            current_url = current_url
                .join(loc)
                .map_err(|e| format!("下载重定向地址无效: {e}"))?;
            continue;
        }
        if resp.status() != 200 {
            let msg = format!("下载服务器返回 HTTP {}", resp.status());
            record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &msg);
            return Err(msg);
        }
        final_resp = Some(resp);
        break;
    }

    let resp = final_resp.ok_or_else(|| {
        let msg = "下载重定向次数过多".to_string();
        record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &msg);
        msg
    })?;

    let content_len = resp
        .header("Content-Length")
        .and_then(|s| s.parse::<u64>().ok())
        .filter(|&v| v > 0)
        .unwrap_or(update.expected_size);
    if content_len > MAX_INSTALLER_BYTES {
        let msg = "远程安装包大小超出安全上限".to_string();
        record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &msg);
        return Err(msg);
    }

    let mut out_file = fs::File::create(&tmp_path).map_err(|e| {
        let msg = format!("无法写入本地安装包文件: {e}");
        record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &msg);
        msg
    })?;

    let mut reader = resp.into_reader();
    let mut buf = [0u8; 64 * 1024];
    let mut downloaded = 0u64;
    let mut last_reported_pct = 0u32;

    loop {
        let n = match reader.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => n,
            Err(e) => {
                let _ = fs::remove_file(&tmp_path);
                let msg = format!("读取安装包流失败: {e}");
                record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &msg);
                return Err(msg);
            }
        };
        downloaded += n as u64;
        if downloaded > MAX_INSTALLER_BYTES {
            let _ = fs::remove_file(&tmp_path);
            let msg = "下载数据超过 512MB 上限，已中止".to_string();
            record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &msg);
            return Err(msg);
        }
        if let Err(e) = out_file.write_all(&buf[..n]) {
            let _ = fs::remove_file(&tmp_path);
            let msg = format!("写入安装包失败: {e}");
            record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &msg);
            return Err(msg);
        }
        if content_len > 0 {
            let pct = ((downloaded.saturating_mul(90)) / content_len).min(90) as u32;
            if pct > last_reported_pct {
                last_reported_pct = pct;
                let mb_done = downloaded as f64 / (1024.0 * 1024.0);
                let mb_total = content_len as f64 / (1024.0 * 1024.0);
                on_progress(
                    "downloading",
                    pct,
                    &format!("正在下载安装包 ({mb_done:.1} / {mb_total:.1} MB)…"),
                );
            }
        }
    }

    let _ = out_file.flush();
    drop(out_file);

    on_progress("verifying", 94, "正在校验安装包 SHA-256 完整性…");
    if let Err(reason) = verify_file_sha256(&tmp_path, &update.sha256) {
        let _ = fs::remove_file(&tmp_path);
        record_updater_diagnostic(diag_dir, "APP_UPDATE_SHA256_MISMATCH", "ERROR", &reason);
        return Err(format!("安装包安全校验失败：{reason}"));
    }

    let _ = fs::remove_file(&final_path);
    fs::rename(&tmp_path, &final_path).map_err(|e| {
        let _ = fs::remove_file(&tmp_path);
        let msg = format!("保存校验后的安装包失败: {e}");
        record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &msg);
        msg
    })?;

    on_progress("launching", 100, "校验通过，正在启动安装程序…");
    Ok(final_path)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_manifest(
        latest: &str,
        minimum: &str,
        force: bool,
        sha: &str,
        url: &str,
    ) -> Vec<u8> {
        serde_json::json!({
            "schemaVersion": 1,
            "platforms": {
                "windows": {
                    "latestVersion": latest,
                    "minimumVersion": minimum,
                    "forceUpdate": force,
                    "changelog": "Fix audio & update flow",
                    "releaseUrl": "https://github.com/esahhk/nightcord-software/releases/tag/v2.8.0",
                    "downloadUrl": url,
                    "sha256": sha,
                    "size": 1024,
                    "fileName": "Nightcord-v2.8.0-windows-x64-setup.exe"
                }
            }
        })
        .to_string()
        .into_bytes()
    }

    #[test]
    fn semver_ordering_handles_major_minor_patch_and_prerelease() {
        let a = Semver::parse("2.7.0").unwrap();
        let b = Semver::parse("2.8.0").unwrap();
        let c = Semver::parse("2.8.0-beta.1").unwrap();
        assert_eq!(b.cmp_semver(&a), std::cmp::Ordering::Greater);
        assert_eq!(c.cmp_semver(&b), std::cmp::Ordering::Less);
        assert_eq!(a.cmp_semver(&Semver::parse("v2.7.0").unwrap()), std::cmp::Ordering::Equal);
    }

    #[test]
    fn evaluates_up_to_date_optional_and_minimum_version_forced_updates() {
        let sha = "a".repeat(64);
        let url = "https://github.com/esahhk/nightcord-software/releases/download/v2.8.0/Nightcord-v2.8.0-windows-x64-setup.exe";

        let same = sample_manifest("2.7.0", "2.7.0", false, &sha, url);
        assert!(parse_and_evaluate_manifest(&same, "windows", "2.7.0")
            .unwrap()
            .is_none());

        let optional = sample_manifest("2.8.0", "2.7.0", false, &sha, url);
        let opt_res = parse_and_evaluate_manifest(&optional, "windows", "2.7.0")
            .unwrap()
            .unwrap();
        assert!(!opt_res.mandatory);
        assert_eq!(opt_res.latest_version, "2.8.0");

        let min_forced = sample_manifest("2.8.0", "2.7.5", false, &sha, url);
        let forced_res = parse_and_evaluate_manifest(&min_forced, "windows", "2.7.0")
            .unwrap()
            .unwrap();
        assert!(forced_res.mandatory);

        let flag_forced = sample_manifest("2.8.0", "2.7.0", true, &sha, url);
        let flag_res = parse_and_evaluate_manifest(&flag_forced, "windows", "2.7.0")
            .unwrap()
            .unwrap();
        assert!(flag_res.mandatory);
    }

    #[test]
    fn rejects_untrusted_download_host_and_bad_sha256() {
        let sha = "b".repeat(64);
        let evil = sample_manifest(
            "2.8.0",
            "2.7.0",
            false,
            &sha,
            "https://evil.example.com/setup.exe",
        );
        assert!(parse_and_evaluate_manifest(&evil, "windows", "2.7.0").is_err());

        let no_sha = sample_manifest(
            "2.8.0",
            "2.7.0",
            false,
            "invalid",
            "https://github.com/esahhk/nightcord-software/releases/download/v2.8.0/setup.exe",
        );
        assert!(parse_and_evaluate_manifest(&no_sha, "windows", "2.7.0").is_err());
    }

    #[test]
    fn verifies_file_sha256_strictly() {
        let dir = std::env::temp_dir().join(format!(
            "nc-updater-test-{}",
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir_all(&dir).unwrap();
        let file = dir.join("setup.exe");
        let payload = b"nightcord-installer-bytes";
        fs::write(&file, payload).unwrap();
        let digest = Sha256::digest(payload);
        let hex: String = digest.iter().map(|b| format!("{b:02x}")).collect();

        assert!(verify_file_sha256(&file, &hex).is_ok());
        assert!(verify_file_sha256(&file, &"0".repeat(64)).is_err());
        let _ = fs::remove_dir_all(&dir);
    }
}
