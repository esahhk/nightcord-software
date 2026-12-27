use serde::Deserialize;
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use url::Url;

pub const OFFICIAL_SITE_HOST: &str = "nightcord.esahhk.xyz";
pub const OFFICIAL_SITE_ORIGIN: &str = "https://nightcord.esahhk.xyz";
pub const DOWNLOAD_SITE_HOST: &str = "download.esahhk.xyz";
pub const DOWNLOAD_SITE_ORIGIN: &str = "https://download.esahhk.xyz";
pub const OFFICIAL_APP_UPDATE_MANIFEST_URL: &str =
    "https://nightcord.esahhk.xyz/app/update.json";
pub const OFFICIAL_APP_VERSION_MANIFEST_URL: &str =
    "https://nightcord.esahhk.xyz/app/version.json";
pub const OFFICIAL_APP_CATALOG_URL: &str =
    "https://nightcord.esahhk.xyz/app/releases/catalog.json";
pub const GITHUB_APP_UPDATE_MANIFEST_URL: &str =
    "https://raw.githubusercontent.com/esahhk/nightcord-software/main/update.json";
pub const APP_UPDATE_MANIFEST_URL: &str = GITHUB_APP_UPDATE_MANIFEST_URL;
pub const APP_UPDATE_MANIFEST_URLS: &[&str] = &[
    OFFICIAL_APP_UPDATE_MANIFEST_URL,
    OFFICIAL_APP_VERSION_MANIFEST_URL,
    OFFICIAL_APP_CATALOG_URL,
    GITHUB_APP_UPDATE_MANIFEST_URL,
];

const MAX_MANIFEST_BYTES: usize = 512 * 1024;
const MAX_INSTALLER_BYTES: u64 = 512 * 1024 * 1024;

#[cfg(target_os = "windows")]
const UPDATER_USER_AGENT: &str = concat!(
    "NightcordAppUpdater/",
    env!("CARGO_PKG_VERSION"),
    " (Windows)"
);
#[cfg(not(target_os = "windows"))]
const UPDATER_USER_AGENT: &str = concat!(
    "NightcordAppUpdater/",
    env!("CARGO_PKG_VERSION"),
    " (Linux)"
);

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
    #[serde(default)]
    pub download_urls: Vec<String>,
    #[serde(default)]
    pub source_url: String,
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
        "download.esahhk.xyz"
            | "nightcord.esahhk.xyz"
            | "raw.githubusercontent.com"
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

pub fn looks_like_html_payload(bytes: &[u8], content_type: Option<&str>) -> bool {
    if let Some(ct) = content_type {
        let lower_ct = ct.to_ascii_lowercase();
        if lower_ct.contains("text/html") || lower_ct.contains("application/xhtml+xml") {
            return true;
        }
    }
    let prefix_len = bytes.len().min(256);
    let prefix = String::from_utf8_lossy(&bytes[..prefix_len])
        .trim_start()
        .to_ascii_lowercase();
    prefix.starts_with("<!doctype")
        || prefix.starts_with("<html")
        || prefix.starts_with("<head")
        || prefix.starts_with("<body")
        || prefix.starts_with("<?xml")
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

fn build_encoded_release_url(base_origin: &str, version: &str, file_name: &str) -> String {
    let clean_ver = version.trim().trim_start_matches(|c| c == 'v' || c == 'V');
    let clean_file = Path::new(file_name.trim())
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("")
        .trim();
    if clean_ver.is_empty()
        || clean_file.is_empty()
        || clean_ver.contains("..")
        || clean_ver.contains('/')
        || clean_ver.contains('\\')
        || clean_file.contains("..")
        || clean_file.contains('/')
        || clean_file.contains('\\')
    {
        return String::new();
    }
    let Ok(mut url) = Url::parse(base_origin) else {
        return String::new();
    };
    if let Ok(mut segments) = url.path_segments_mut() {
        segments.pop_if_empty();
        segments.push(clean_ver);
        segments.push(clean_file);
    } else {
        return String::new();
    }
    url.to_string()
}

pub fn build_primary_download_server_url(version: &str, file_name: &str) -> String {
    build_encoded_release_url(&format!("{DOWNLOAD_SITE_ORIGIN}/app/releases"), version, file_name)
}

pub fn is_installer_artifact_for_platform(platform: &str, raw: &str) -> bool {
    let clean = raw
        .trim()
        .split(['?', '#'])
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();
    if clean.is_empty() {
        return true;
    }
    match platform {
        "windows" => {
            !clean.ends_with(".apk")
                && !clean.ends_with(".ipa")
                && !clean.ends_with(".tar.gz")
                && !clean.ends_with(".tgz")
                && !clean.ends_with(".dmg")
                && !clean.ends_with(".deb")
                && !clean.ends_with(".rpm")
                && !clean.ends_with(".appimage")
                && (!clean.contains('.') || clean.ends_with(".exe") || clean.ends_with(".msi"))
        }
        "linux" => {
            !clean.ends_with(".apk")
                && !clean.ends_with(".exe")
                && !clean.ends_with(".msi")
                && !clean.ends_with(".ipa")
                && !clean.ends_with(".dmg")
                && (!clean.contains('.')
                    || clean.ends_with(".tar.gz")
                    || clean.ends_with(".tgz")
                    || clean.ends_with(".appimage")
                    || clean.ends_with(".deb")
                    || clean.ends_with(".rpm"))
        }
        "android" => {
            !clean.ends_with(".exe")
                && !clean.ends_with(".msi")
                && !clean.ends_with(".ipa")
                && !clean.ends_with(".tar.gz")
                && !clean.ends_with(".tgz")
                && (!clean.contains('.') || clean.ends_with(".apk"))
        }
        "ios" => {
            !clean.ends_with(".exe")
                && !clean.ends_with(".msi")
                && !clean.ends_with(".apk")
                && !clean.ends_with(".tar.gz")
                && !clean.ends_with(".tgz")
                && (!clean.contains('.') || clean.ends_with(".ipa"))
        }
        _ => false,
    }
}

pub fn build_installer_download_candidates(
    official_catalog_rel_path: Option<&str>,
    github_download_url: &str,
    platform: &str,
    latest_version: &str,
    file_name: &str,
) -> Vec<String> {
    let mut out = Vec::new();
    let mut push_unique = |candidate: &str| {
        let clean = candidate.trim();
        if !clean.is_empty()
            && is_trusted_update_url(clean)
            && is_installer_artifact_for_platform(platform, clean)
            && !out.iter().any(|existing| existing == clean)
        {
            out.push(clean.to_string());
        }
    };

    if let Some(rel_path) = official_catalog_rel_path {
        if rel_path.starts_with("https://") {
            push_unique(rel_path);
        } else if rel_path.starts_with("/app/releases/") {
            push_unique(&format!("{DOWNLOAD_SITE_ORIGIN}{rel_path}"));
        }
    }
    if platform != "ios" {
        push_unique(&build_primary_download_server_url(latest_version, file_name));
    }
    push_unique(github_download_url);
    out
}

fn extract_manifest_from_catalog(
    root: &serde_json::Value,
    platform: &str,
) -> Option<(serde_json::Value, Option<String>)> {
    let releases = root.get("releases")?.as_array()?;
    if releases.is_empty() {
        return None;
    }
    let latest_tag = root
        .get("latestVersion")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .unwrap_or("");
    let selected = if !latest_tag.is_empty() {
        releases
            .iter()
            .find(|rel| {
                rel.get("version")
                    .and_then(|v| v.as_str())
                    .map(str::trim)
                    == Some(latest_tag)
            })
            .or_else(|| releases.first())?
    } else {
        releases.first()?
    };

    let manifest = selected.get("manifest")?.clone();
    let expected_file = manifest
        .get("platforms")
        .and_then(|p| p.get(platform))
        .and_then(|e| e.get("fileName"))
        .and_then(|f| f.as_str())
        .map(str::trim)
        .unwrap_or("");

    let official_asset_rel_path = selected
        .get("assets")
        .and_then(|a| a.as_array())
        .and_then(|assets| {
            assets
                .iter()
                .find(|a| {
                    a.get("platform").and_then(|p| p.as_str()) == Some(platform)
                        && a.get("isPrimary").and_then(|p| p.as_bool()) == Some(true)
                })
                .or_else(|| {
                    assets.iter().find(|a| {
                        a.get("platform").and_then(|p| p.as_str()) == Some(platform)
                            && (expected_file.is_empty()
                                || a.get("name").and_then(|n| n.as_str()).map(str::trim)
                                    == Some(expected_file))
                    })
                })
        })
        .and_then(|asset| asset.get("path").and_then(|p| p.as_str()))
        .map(str::trim)
        .filter(|path| path.starts_with("/app/releases/") && !path.contains(".."))
        .map(ToString::to_string);

    Some((manifest, official_asset_rel_path))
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
    parse_and_evaluate_manifest_with_source(bytes, platform, current_version, "")
}

pub fn parse_and_evaluate_manifest_with_source(
    bytes: &[u8],
    platform: &str,
    current_version: &str,
    source_url: &str,
) -> Result<Option<AvailableAppUpdate>, String> {
    if looks_like_html_payload(bytes, None) {
        return Err("Expected JSON manifest, received HTML fallback".to_string());
    }
    let current = Semver::parse(current_version)
        .ok_or_else(|| format!("Invalid local app version: {current_version}"))?;
    let parsed_root: serde_json::Value =
        serde_json::from_slice(bytes).map_err(|e| format!("Malformed update.json: {e}"))?;

    let (root, official_catalog_url) =
        if parsed_root.get("platforms").is_none() && parsed_root.get("releases").is_some() {
            extract_manifest_from_catalog(&parsed_root, platform)
                .ok_or_else(|| "Catalog manifest missing valid release entry".to_string())?
        } else {
            (parsed_root, None)
        };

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
    let fallback_name = if platform == "windows" {
        format!("Nightcord-v{}-windows-x64-setup.exe", entry.latest_version.trim())
    } else {
        format!("Nightcord-v{}-linux-x64.tar.gz", entry.latest_version.trim())
    };
    let safe_file_name = sanitize_installer_filename(&entry.file_name, &fallback_name);
    if !is_installer_artifact_for_platform(platform, &safe_file_name)
        || (!entry.download_url.trim().is_empty()
            && !is_installer_artifact_for_platform(platform, &entry.download_url))
    {
        return Err(format!(
            "Mismatched installer artifact for {platform}: {} / {}",
            safe_file_name, entry.download_url
        ));
    }

    let download_urls = build_installer_download_candidates(
        official_catalog_url.as_deref(),
        &entry.download_url,
        platform,
        &entry.latest_version,
        &safe_file_name,
    );
    if download_urls.is_empty() {
        return Err(format!(
            "Untrusted or missing downloadUrl for {platform}: {}",
            entry.download_url
        ));
    }
    if !entry.download_url.trim().is_empty() && !is_trusted_update_url(&entry.download_url) {
        return Err(format!(
            "Untrusted or missing downloadUrl for {platform}: {}",
            entry.download_url
        ));
    }
    if (platform == "windows" || platform == "linux") && !is_valid_sha256_hex(&entry.sha256) {
        return Err(format!(
            "Missing or invalid SHA-256 checksum for {platform} update v{}",
            entry.latest_version
        ));
    }

    let primary_download_url = download_urls[0].clone();

    Ok(Some(AvailableAppUpdate {
        platform: platform.to_string(),
        current_version: current_version.trim().to_string(),
        latest_version: entry.latest_version.trim().to_string(),
        minimum_version: min_str.to_string(),
        mandatory,
        changelog: entry.changelog.trim().to_string(),
        download_url: primary_download_url,
        download_urls,
        source_url: source_url.trim().to_string(),
        release_url: entry.release_url.trim().to_string(),
        sha256: entry.sha256.trim().to_ascii_lowercase(),
        file_name: safe_file_name,
        expected_size: entry.size,
    }))
}

pub fn build_cache_busted_manifest_url_for(base_url: &str, attempt: usize) -> String {
    let ts = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis();
    let sep = if base_url.contains('?') { '&' } else { '?' };
    format!("{base_url}{sep}_nc_ts={ts}&_nc_n={attempt}")
}

pub fn build_cache_busted_manifest_url() -> String {
    build_cache_busted_manifest_url_for(OFFICIAL_APP_UPDATE_MANIFEST_URL, 0)
}

fn fetch_manifest_bytes_once(agent: &ureq::Agent, url: &str) -> Result<Vec<u8>, (String, bool)> {
    let resp = agent
        .get(url)
        .set("User-Agent", UPDATER_USER_AGENT)
        .set("Cache-Control", "no-cache")
        .set("Pragma", "no-cache")
        .set("Accept", "application/json")
        .call()
        .map_err(|err| match err {
            ureq::Error::Transport(t) => (format!("Transport error fetching {url}: {t}"), true),
            ureq::Error::Status(code, _) => (format!("HTTP {code} fetching {url}"), false),
        })?;

    let content_type = resp.header("Content-Type").map(ToString::to_string);
    if let Some(ref ct) = content_type {
        let lower_ct = ct.to_ascii_lowercase();
        if lower_ct.contains("text/html") || lower_ct.contains("application/xhtml+xml") {
            return Err((
                format!("HTML fallback Content-Type ({ct}) from {url}"),
                false,
            ));
        }
    }

    let mut body = Vec::new();
    resp.into_reader()
        .take((MAX_MANIFEST_BYTES + 1) as u64)
        .read_to_end(&mut body)
        .map_err(|e| (format!("Failed reading manifest body from {url}: {e}"), true))?;

    if body.len() > MAX_MANIFEST_BYTES {
        return Err((format!("Manifest exceeded size limit from {url}"), false));
    }
    if looks_like_html_payload(&body, content_type.as_deref()) {
        return Err((
            format!("HTML fallback payload received instead of JSON from {url}"),
            false,
        ));
    }
    Ok(body)
}

pub fn check_for_app_update(
    current_version: &str,
    platform: &str,
    diag_dir: &Path,
) -> Option<AvailableAppUpdate> {
    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(8))
        .timeout_read(Duration::from_secs(12))
        .redirects(3)
        .build();

    let mut attempt_errors: Vec<String> = Vec::new();
    for (idx, &base_url) in APP_UPDATE_MANIFEST_URLS.iter().enumerate() {
        let mut last_err: Option<String> = None;
        let mut body_opt: Option<Vec<u8>> = None;

        for retry in 0..2 {
            let busted = build_cache_busted_manifest_url_for(base_url, idx * 10 + retry);
            match fetch_manifest_bytes_once(&agent, &busted) {
                Ok(bytes) => {
                    body_opt = Some(bytes);
                    break;
                }
                Err((err_msg, is_transport)) => {
                    last_err = Some(err_msg);
                    if !is_transport {
                        break;
                    }
                }
            }
        }

        let Some(body) = body_opt else {
            attempt_errors.push(format!(
                "{base_url}: {}",
                last_err.unwrap_or_else(|| "unknown error".to_string())
            ));
            continue;
        };

        match parse_and_evaluate_manifest_with_source(&body, platform, current_version, base_url) {
            Ok(maybe_update) => {
                if !attempt_errors.is_empty() {
                    record_updater_diagnostic(
                        diag_dir,
                        "APP_UPDATE_FALLBACK_USED",
                        "INFO",
                        &format!(
                            "App manifest resolved via fallback {base_url}; prior errors: {}",
                            attempt_errors.join(" | ")
                        ),
                    );
                }
                return maybe_update;
            }
            Err(reason) => {
                attempt_errors.push(format!("{base_url}: {reason}"));
            }
        }
    }

    if !attempt_errors.is_empty() {
        let combined = attempt_errors.join(" | ");
        let code = if attempt_errors
            .iter()
            .any(|m| m.contains("Malformed") || m.contains("HTML fallback") || m.contains("Invalid"))
        {
            "APP_UPDATE_INVALID_MANIFEST"
        } else {
            "APP_UPDATE_CHECK_FAILED"
        };
        record_updater_diagnostic(diag_dir, code, "WARN", &combined);
    }
    None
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

fn parse_content_range_header(header: &str) -> Option<(u64, Option<u64>)> {
    let trimmed = header.trim();
    let rest = trimmed
        .strip_prefix("bytes ")
        .or_else(|| trimmed.strip_prefix("BYTES "))?;
    let (range_part, total_part) = rest.split_once('/')?;
    let (start_str, end_str) = range_part.split_once('-')?;
    let start = start_str.trim().parse::<u64>().ok()?;
    let end = end_str.trim().parse::<u64>().ok()?;
    if end < start {
        return None;
    }
    let total = if total_part.trim() == "*" {
        None
    } else {
        Some(total_part.trim().parse::<u64>().ok()?)
    };
    Some((start, total))
}

fn parse_content_range_total(header: &str) -> Option<u64> {
    let trimmed = header.trim();
    let rest = trimmed
        .strip_prefix("bytes */")
        .or_else(|| trimmed.strip_prefix("BYTES */"))?;
    rest.trim().parse::<u64>().ok()
}

fn meta_matches_update(meta_path: &Path, update: &AvailableAppUpdate) -> bool {
    let Ok(content) = fs::read_to_string(meta_path) else {
        return false;
    };
    let mut lines = content.lines();
    let ver = lines.next().unwrap_or("").trim();
    let sha = lines.next().unwrap_or("").trim();
    ver == update.latest_version.trim() && sha.eq_ignore_ascii_case(update.sha256.trim())
}

fn meta_matches_candidate_url(meta_path: &Path, candidate_url: &str) -> bool {
    let Ok(content) = fs::read_to_string(meta_path) else {
        return false;
    };
    let mut lines = content.lines();
    let _ver = lines.next();
    let _sha = lines.next();
    match lines.next().map(str::trim).filter(|s| !s.is_empty()) {
        Some(saved_url) => saved_url == candidate_url.trim(),
        None => true,
    }
}

fn write_part_meta(meta_path: &Path, update: &AvailableAppUpdate, candidate_url: &str) {
    let body = format!(
        "{}\n{}\n{}\n",
        update.latest_version.trim(),
        update.sha256.trim().to_ascii_lowercase(),
        candidate_url.trim(),
    );
    let _ = fs::write(meta_path, body);
}

fn download_candidate_to_part<F>(
    agent: &ureq::Agent,
    candidate_url: &str,
    tmp_path: &Path,
    meta_path: &Path,
    expected_size: u64,
    expected_sha256: &str,
    source_label: &str,
    on_progress: &mut F,
) -> Result<(), (String, &'static str, bool)>
where
    F: FnMut(&str, u32, &str),
{
    let mut existing_offset = fs::metadata(tmp_path)
        .ok()
        .map(|m| m.len())
        .filter(|&len| len > 0 && len < MAX_INSTALLER_BYTES)
        .unwrap_or(0);
    if existing_offset > 0 && expected_size > 0 && existing_offset > expected_size {
        let _ = fs::remove_file(tmp_path);
        existing_offset = 0;
    }

    for _range_pass in 0..2 {
        let mut current_url = Url::parse(candidate_url).map_err(|e| {
            (
                format!("安装包地址无效: {e}"),
                "APP_UPDATE_DOWNLOAD_FAILED",
                false,
            )
        })?;
        let mut final_resp = None;
        let mut reset_range_and_retry = false;

        for _ in 0..6 {
            if !is_trusted_update_url(current_url.as_str()) {
                return Err((
                    format!(
                        "重定向到不受信任的下载域名: {}",
                        current_url.host_str().unwrap_or("")
                    ),
                    "APP_UPDATE_DOWNLOAD_FAILED",
                    false,
                ));
            }
            let mut req = agent
                .get(current_url.as_str())
                .set("User-Agent", UPDATER_USER_AGENT)
                .set("Cache-Control", "no-cache");
            if existing_offset > 0 {
                req = req.set("Range", &format!("bytes={existing_offset}-"));
            }
            let resp = req.call().map_err(|err| match err {
                ureq::Error::Transport(t) => (
                    format!("下载安装包网络异常 ({source_label}): {t}"),
                    "APP_UPDATE_DOWNLOAD_FAILED",
                    true,
                ),
                ureq::Error::Status(code, resp) => {
                    if code == 416 && existing_offset > 0 {
                        if let Some(total) =
                            resp.header("Content-Range").and_then(parse_content_range_total)
                        {
                            if total == existing_offset {
                                return (
                                    "RANGE_ALREADY_COMPLETE".to_string(),
                                    "APP_UPDATE_DOWNLOAD_RESUME",
                                    false,
                                );
                            }
                        } else if expected_size > 0 && existing_offset == expected_size {
                            return (
                                "RANGE_ALREADY_COMPLETE".to_string(),
                                "APP_UPDATE_DOWNLOAD_RESUME",
                                false,
                            );
                        }
                        return (
                            "RANGE_416_RESET".to_string(),
                            "APP_UPDATE_DOWNLOAD_RESUME",
                            false,
                        );
                    }
                    (
                        format!("下载服务器返回 HTTP {code} ({source_label})"),
                        "APP_UPDATE_DOWNLOAD_FAILED",
                        code >= 500,
                    )
                }
            });

            let resp = match resp {
                Ok(r) => r,
                Err((ref msg, _, _)) if msg == "RANGE_ALREADY_COMPLETE" => {
                    on_progress("verifying", 94, "正在校验断点缓存安装包 SHA-256 完整性…");
                    match verify_file_sha256(tmp_path, expected_sha256) {
                        Ok(_) => return Ok(()),
                        Err(reason) => {
                            let _ = fs::remove_file(tmp_path);
                            let _ = fs::remove_file(meta_path);
                            return Err((
                                format!("断点安装包安全校验失败 ({source_label})：{reason}"),
                                "APP_UPDATE_SHA256_MISMATCH",
                                false,
                            ));
                        }
                    }
                }
                Err((ref msg, _, _)) if msg == "RANGE_416_RESET" => {
                    let _ = fs::remove_file(tmp_path);
                    existing_offset = 0;
                    reset_range_and_retry = true;
                    break;
                }
                Err(other) => return Err(other),
            };

            if matches!(resp.status(), 301 | 302 | 303 | 307 | 308) {
                let Some(loc) = resp.header("Location") else {
                    return Err((
                        "下载重定向缺少目标地址".to_string(),
                        "APP_UPDATE_DOWNLOAD_FAILED",
                        false,
                    ));
                };
                current_url = current_url.join(loc).map_err(|e| {
                    (
                        format!("下载重定向地址无效: {e}"),
                        "APP_UPDATE_DOWNLOAD_FAILED",
                        false,
                    )
                })?;
                continue;
            }
            if resp.status() != 200 && resp.status() != 206 {
                return Err((
                    format!("下载服务器返回 HTTP {} ({source_label})", resp.status()),
                    "APP_UPDATE_DOWNLOAD_FAILED",
                    resp.status() >= 500,
                ));
            }
            if let Some(ct) = resp.header("Content-Type") {
                let lower_ct = ct.to_ascii_lowercase();
                if lower_ct.contains("text/html") || lower_ct.contains("application/xhtml+xml") {
                    return Err((
                        format!("下载源返回 HTML 页面而非安装包 ({source_label})"),
                        "APP_UPDATE_DOWNLOAD_FAILED",
                        false,
                    ));
                }
            }
            final_resp = Some(resp);
            break;
        }

        if reset_range_and_retry {
            continue;
        }

        let resp = final_resp.ok_or((
            "下载重定向次数过多".to_string(),
            "APP_UPDATE_DOWNLOAD_FAILED",
            false,
        ))?;

        let status = resp.status();
        let header_len = resp
            .header("Content-Length")
            .and_then(|s| s.parse::<u64>().ok())
            .filter(|&v| v > 0);
        let content_range_hdr = resp.header("Content-Range").map(ToString::to_string);

        let (append_mode, start_offset, content_len) = if status == 206 && existing_offset > 0 {
            let parsed_range = content_range_hdr
                .as_deref()
                .and_then(parse_content_range_header);
            match parsed_range {
                Some((start, total_opt)) if start == existing_offset => {
                    let total = total_opt
                        .or_else(|| header_len.map(|h| start + h))
                        .unwrap_or(expected_size);
                    (true, start, total)
                }
                _ => {
                    let _ = fs::remove_file(tmp_path);
                    existing_offset = 0;
                    continue;
                }
            }
        } else {
            (false, 0u64, header_len.unwrap_or(expected_size))
        };

        if content_len > MAX_INSTALLER_BYTES {
            return Err((
                "远程安装包大小超出安全上限".to_string(),
                "APP_UPDATE_DOWNLOAD_FAILED",
                false,
            ));
        }

        let mut reader = resp.into_reader();
        let mut buf = [0u8; 64 * 1024];
        let mut downloaded = start_offset;
        let mut last_reported_pct = if content_len > 0 && start_offset > 0 {
            ((start_offset.saturating_mul(90)) / content_len).min(90) as u32
        } else {
            0u32
        };

        let first_chunk_len = if append_mode {
            0usize
        } else {
            let n = match reader.read(&mut buf) {
                Ok(0) => {
                    return Err((
                        format!("下载源返回空响应体 ({source_label})"),
                        "APP_UPDATE_DOWNLOAD_FAILED",
                        true,
                    ));
                }
                Ok(n) => n,
                Err(e) => {
                    return Err((
                        format!("读取安装包首包失败 ({source_label}): {e}"),
                        "APP_UPDATE_DOWNLOAD_FAILED",
                        true,
                    ));
                }
            };
            if looks_like_html_payload(&buf[..n], None) {
                return Err((
                    format!("下载内容为 HTML 兜底页面而非安装包 ({source_label})"),
                    "APP_UPDATE_DOWNLOAD_FAILED",
                    false,
                ));
            }
            n
        };

        let mut out_file = if append_mode {
            OpenOptions::new()
                .create(true)
                .append(true)
                .open(tmp_path)
                .map_err(|e| {
                    (
                        format!("无法追加写入本地断点文件: {e}"),
                        "APP_UPDATE_DOWNLOAD_FAILED",
                        false,
                    )
                })?
        } else {
            fs::File::create(tmp_path).map_err(|e| {
                (
                    format!("无法写入本地安装包文件: {e}"),
                    "APP_UPDATE_DOWNLOAD_FAILED",
                    false,
                )
            })?
        };

        if first_chunk_len > 0 {
            downloaded += first_chunk_len as u64;
            if downloaded > MAX_INSTALLER_BYTES {
                drop(out_file);
                let _ = fs::remove_file(tmp_path);
                let _ = fs::remove_file(meta_path);
                return Err((
                    "下载数据超过 512MB 上限，已中止".to_string(),
                    "APP_UPDATE_DOWNLOAD_FAILED",
                    false,
                ));
            }
            if let Err(e) = out_file.write_all(&buf[..first_chunk_len]) {
                let _ = out_file.flush();
                return Err((
                    format!("写入安装包失败: {e}"),
                    "APP_UPDATE_DOWNLOAD_FAILED",
                    false,
                ));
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
                        &format!("正在从{source_label}下载 ({mb_done:.1} / {mb_total:.1} MB)…"),
                    );
                }
            }
        }

        loop {
            let n = match reader.read(&mut buf) {
                Ok(0) => break,
                Ok(n) => n,
                Err(e) => {
                    let _ = out_file.flush();
                    drop(out_file);
                    // Preserve partial .part bytes for HTTP Range resume!
                    return Err((
                        format!("读取安装包流失败 ({source_label}，已保留断点 {downloaded} 字节): {e}"),
                        "APP_UPDATE_DOWNLOAD_FAILED",
                        true,
                    ));
                }
            };
            downloaded += n as u64;
            if downloaded > MAX_INSTALLER_BYTES {
                drop(out_file);
                let _ = fs::remove_file(tmp_path);
                let _ = fs::remove_file(meta_path);
                return Err((
                    "下载数据超过 512MB 上限，已中止".to_string(),
                    "APP_UPDATE_DOWNLOAD_FAILED",
                    false,
                ));
            }
            if let Err(e) = out_file.write_all(&buf[..n]) {
                let _ = out_file.flush();
                return Err((
                    format!("写入安装包失败: {e}"),
                    "APP_UPDATE_DOWNLOAD_FAILED",
                    false,
                ));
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
                        &format!("正在从{source_label}下载 ({mb_done:.1} / {mb_total:.1} MB)…"),
                    );
                }
            }
        }

        let _ = out_file.flush();
        drop(out_file);

        on_progress("verifying", 94, "正在校验安装包 SHA-256 完整性…");
        if let Err(reason) = verify_file_sha256(tmp_path, expected_sha256) {
            let _ = fs::remove_file(tmp_path);
            let _ = fs::remove_file(meta_path);
            return Err((
                format!("安装包安全校验失败 ({source_label})：{reason}"),
                "APP_UPDATE_SHA256_MISMATCH",
                false,
            ));
        }

        return Ok(());
    }

    Err((
        format!("安装包断点续传重试失败 ({source_label})"),
        "APP_UPDATE_DOWNLOAD_FAILED",
        false,
    ))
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
    if !is_valid_sha256_hex(&update.sha256) {
        let msg = "更新清单缺少有效的 SHA-256 校验值，已拒绝下载。".to_string();
        record_updater_diagnostic(diag_dir, "APP_UPDATE_SHA256_MISMATCH", "ERROR", &msg);
        return Err(msg);
    }

    let candidates = if !update.download_urls.is_empty() {
        update.download_urls.clone()
    } else {
        build_installer_download_candidates(
            None,
            &update.download_url,
            &update.platform,
            &update.latest_version,
            &update.file_name,
        )
    };
    if candidates.is_empty() {
        let msg = "安装包下载地址不在受信任的官网或 GitHub HTTPS 域名白名单内。".to_string();
        record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &msg);
        return Err(msg);
    }

    fs::create_dir_all(dest_dir).map_err(|e| format!("无法创建临时更新目录: {e}"))?;
    let default_fallback = if update.platform == "linux" {
        "Nightcord-update.tar.gz"
    } else {
        "Nightcord-update.exe"
    };
    let safe_name = sanitize_installer_filename(&update.file_name, default_fallback);
    let final_path = dest_dir.join(&safe_name);
    if final_path.is_file() && verify_file_sha256(&final_path, &update.sha256).is_ok() {
        on_progress("launching", 100, "检测到已校验的安装包，正在启动安装程序…");
        return Ok(final_path);
    }

    let tmp_path = dest_dir.join(format!("{safe_name}.part"));
    let meta_path = dest_dir.join(format!("{safe_name}.part.meta"));
    if tmp_path.is_file() {
        if !meta_matches_update(&meta_path, update) {
            let _ = fs::remove_file(&tmp_path);
            let _ = fs::remove_file(&meta_path);
        } else if verify_file_sha256(&tmp_path, &update.sha256).is_ok() {
            let _ = fs::remove_file(&meta_path);
            let _ = fs::remove_file(&final_path);
            if fs::rename(&tmp_path, &final_path).is_ok() {
                on_progress("launching", 100, "断点缓存校验通过，正在启动安装程序…");
                return Ok(final_path);
            }
        }
    }
    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(15))
        .timeout_read(Duration::from_secs(60))
        .redirects(0)
        .build();

    let mut errors: Vec<String> = Vec::new();
    let mut downloaded_ok = false;

    for (idx, candidate_url) in candidates.iter().enumerate() {
        if !is_trusted_update_url(candidate_url) {
            errors.push(format!("{candidate_url}: untrusted host"));
            continue;
        }
        if tmp_path.is_file() && !meta_matches_candidate_url(&meta_path, candidate_url) {
            let _ = fs::remove_file(&tmp_path);
        }
        write_part_meta(&meta_path, update, candidate_url);
        let source_label = if candidate_url.contains(DOWNLOAD_SITE_HOST) {
            "主下载源(download.esahhk.xyz)"
        } else {
            "GitHub Releases 备用源"
        };
        if idx == 0 {
            on_progress(
                "downloading",
                2,
                &format!("正在优先连接{source_label}下载安装包…"),
            );
        } else {
            on_progress(
                "downloading",
                2,
                &format!("当前下载源不可用，正在自动切换至{source_label}…"),
            );
        }

        let max_tries = 2;
        for retry in 0..max_tries {
            let before_len = fs::metadata(&tmp_path).ok().map(|m| m.len()).unwrap_or(0);
            match download_candidate_to_part(
                &agent,
                candidate_url,
                &tmp_path,
                &meta_path,
                update.expected_size,
                &update.sha256,
                source_label,
                &mut on_progress,
            ) {
                Ok(()) => {
                    if idx > 0 {
                        record_updater_diagnostic(
                            diag_dir,
                            "APP_UPDATE_FALLBACK_USED",
                            "INFO",
                            &format!(
                                "Installer downloaded via fallback {candidate_url}; prior errors: {}",
                                errors.join(" | ")
                            ),
                        );
                    }
                    downloaded_ok = true;
                    break;
                }
                Err((err_msg, code, is_transport)) => {
                    record_updater_diagnostic(
                        diag_dir,
                        code,
                        "WARN",
                        &format!("{candidate_url}: {err_msg}"),
                    );
                    let after_len = fs::metadata(&tmp_path).ok().map(|m| m.len()).unwrap_or(0);
                    if is_transport && retry + 1 < max_tries {
                        let msg = if after_len > before_len || after_len > 0 {
                            format!("{source_label}连接中断，正在断点续传重试…")
                        } else {
                            format!("{source_label}连接超时，正在重试…")
                        };
                        on_progress("downloading", 2, &msg);
                        continue;
                    }
                    errors.push(format!("{candidate_url}: {err_msg}"));
                    break;
                }
            }
        }
        if downloaded_ok {
            break;
        }
    }

    if !downloaded_ok {
        let summary = format!("所有下载源均失败：{}", errors.join(" | "));
        record_updater_diagnostic(diag_dir, "APP_UPDATE_DOWNLOAD_FAILED", "ERROR", &summary);
        return Err(summary);
    }

    let _ = fs::remove_file(&meta_path);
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
        assert_eq!(
            a.cmp_semver(&Semver::parse("v2.7.0").unwrap()),
            std::cmp::Ordering::Equal
        );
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
        assert_eq!(
            opt_res.download_urls,
            vec![
                "https://download.esahhk.xyz/app/releases/2.8.0/Nightcord-v2.8.0-windows-x64-setup.exe".to_string(),
                url.to_string(),
            ]
        );
        assert_eq!(opt_res.download_url, opt_res.download_urls[0]);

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
    fn parses_official_catalog_json_and_prioritizes_official_asset_path() {
        let sha = "c".repeat(64);
        let catalog = serde_json::json!({
            "schemaVersion": 1,
            "latestVersion": "2.8.1",
            "releases": [
                {
                    "version": "2.8.1",
                    "manifest": {
                        "schemaVersion": 1,
                        "platforms": {
                            "windows": {
                                "latestVersion": "2.8.1",
                                "minimumVersion": "2.7.0",
                                "forceUpdate": false,
                                "changelog": "Catalog mirror test",
                                "releaseUrl": "https://github.com/esahhk/nightcord-software/releases/tag/v2.8.1",
                                "downloadUrl": "https://github.com/esahhk/nightcord-software/releases/download/v2.8.1/Nightcord-v2.8.1-windows-x64-setup.exe",
                                "sha256": sha,
                                "size": 2048,
                                "fileName": "Nightcord-v2.8.1-windows-x64-setup.exe"
                            }
                        }
                    },
                    "assets": [
                        {
                            "name": "Nightcord-v2.8.1-windows-x64-setup.exe",
                            "path": "/app/releases/2.8.1/custom-mirror-setup.exe",
                            "platform": "windows",
                            "isPrimary": true
                        }
                    ]
                }
            ]
        })
        .to_string()
        .into_bytes();

        let res = parse_and_evaluate_manifest_with_source(
            &catalog,
            "windows",
            "2.7.0",
            OFFICIAL_APP_CATALOG_URL,
        )
        .unwrap()
        .unwrap();
        assert_eq!(res.latest_version, "2.8.1");
        assert_eq!(res.source_url, OFFICIAL_APP_CATALOG_URL);
        assert_eq!(
            res.download_urls,
            vec![
                "https://download.esahhk.xyz/app/releases/2.8.1/custom-mirror-setup.exe".to_string(),
                "https://download.esahhk.xyz/app/releases/2.8.1/Nightcord-v2.8.1-windows-x64-setup.exe".to_string(),
                "https://github.com/esahhk/nightcord-software/releases/download/v2.8.1/Nightcord-v2.8.1-windows-x64-setup.exe".to_string(),
            ]
        );
        assert!(!res
            .download_urls
            .iter()
            .any(|u| u.contains("nightcord.esahhk.xyz") || u.contains("raw.githubusercontent.com")));

        let dedup_catalog = serde_json::json!({
            "schemaVersion": 1,
            "latestVersion": "2.8.1",
            "releases": [
                {
                    "version": "2.8.1",
                    "manifest": {
                        "schemaVersion": 1,
                        "platforms": {
                            "windows": {
                                "latestVersion": "2.8.1",
                                "minimumVersion": "2.7.0",
                                "forceUpdate": false,
                                "changelog": "Catalog dedup test",
                                "releaseUrl": "https://github.com/esahhk/nightcord-software/releases/tag/v2.8.1",
                                "downloadUrl": "https://github.com/esahhk/nightcord-software/releases/download/v2.8.1/Nightcord-v2.8.1-windows-x64-setup.exe",
                                "sha256": sha,
                                "size": 2048,
                                "fileName": "Nightcord-v2.8.1-windows-x64-setup.exe"
                            }
                        }
                    },
                    "assets": [
                        {
                            "name": "Nightcord-v2.8.1-windows-x64-setup.exe",
                            "path": "/app/releases/2.8.1/Nightcord-v2.8.1-windows-x64-setup.exe",
                            "platform": "windows",
                            "isPrimary": true
                        }
                    ]
                }
            ]
        })
        .to_string()
        .into_bytes();
        let dedup_res = parse_and_evaluate_manifest_with_source(
            &dedup_catalog,
            "windows",
            "2.7.0",
            OFFICIAL_APP_CATALOG_URL,
        )
        .unwrap()
        .unwrap();
        assert_eq!(
            dedup_res.download_urls,
            vec![
                "https://download.esahhk.xyz/app/releases/2.8.1/Nightcord-v2.8.1-windows-x64-setup.exe".to_string(),
                "https://github.com/esahhk/nightcord-software/releases/download/v2.8.1/Nightcord-v2.8.1-windows-x64-setup.exe".to_string(),
            ]
        );
    }

    #[test]
    fn linux_requires_sha256_and_prioritizes_download_esahhk_then_github_releases() {
        let sha = "e".repeat(64);
        let linux_url = "https://github.com/esahhk/nightcord-software/releases/download/v2.8.0/Nightcord-v2.8.0-linux-x64.tar.gz";
        let valid = serde_json::json!({
            "schemaVersion": 1,
            "platforms": {
                "linux": {
                    "latestVersion": "2.8.0",
                    "minimumVersion": "2.7.0",
                    "forceUpdate": false,
                    "changelog": "Linux release",
                    "releaseUrl": "https://github.com/esahhk/nightcord-software/releases/tag/v2.8.0",
                    "downloadUrl": linux_url,
                    "sha256": sha,
                    "size": 4096,
                    "fileName": "Nightcord-v2.8.0-linux-x64.tar.gz"
                }
            }
        })
        .to_string()
        .into_bytes();

        let parsed = parse_and_evaluate_manifest(&valid, "linux", "2.7.0")
            .unwrap()
            .unwrap();
        assert_eq!(
            parsed.download_urls,
            vec![
                "https://download.esahhk.xyz/app/releases/2.8.0/Nightcord-v2.8.0-linux-x64.tar.gz".to_string(),
                linux_url.to_string(),
            ]
        );
        assert_eq!(parsed.download_url, parsed.download_urls[0]);

        let missing_sha = serde_json::json!({
            "schemaVersion": 1,
            "platforms": {
                "linux": {
                    "latestVersion": "2.8.0",
                    "minimumVersion": "2.7.0",
                    "forceUpdate": false,
                    "releaseUrl": "https://github.com/esahhk/nightcord-software/releases/tag/v2.8.0",
                    "downloadUrl": linux_url,
                    "sha256": "",
                    "size": 4096,
                    "fileName": "Nightcord-v2.8.0-linux-x64.tar.gz"
                }
            }
        })
        .to_string()
        .into_bytes();
        assert!(parse_and_evaluate_manifest(&missing_sha, "linux", "2.7.0").is_err());
    }

    #[test]
    fn rejects_html_fallback_untrusted_download_host_and_bad_sha256() {
        assert!(parse_and_evaluate_manifest(
            b"<!doctype html><html><body>SPA</body></html>",
            "windows",
            "2.7.0"
        )
        .is_err());

        assert!(is_trusted_update_url("https://download.esahhk.xyz/app/releases/2.7.7/Nightcord.exe"));
        assert!(!is_trusted_update_url("http://nightcord.esahhk.xyz/app/update.json"));
        assert!(!is_installer_artifact_for_platform("windows", "Nightcord-v2.7.7-android-release.apk"));
        assert!(is_installer_artifact_for_platform("linux", "Nightcord-v2.7.7-linux-x64.tar.gz"));
        assert!(parse_content_range_header("bytes 1024-2047/4096") == Some((1024, Some(4096))));
        assert!(parse_content_range_total("bytes */4096") == Some(4096));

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

    #[test]
    fn part_meta_tracks_candidate_url_for_safe_fallback_switching() {
        let dir = std::env::temp_dir().join(format!(
            "nc-updater-meta-{}",
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir_all(&dir).unwrap();
        let meta = dir.join("setup.exe.part.meta");
        let sha = "f".repeat(64);
        let upd = AvailableAppUpdate {
            platform: "windows".to_string(),
            current_version: "2.8.0".to_string(),
            latest_version: "2.8.1".to_string(),
            minimum_version: "2.7.0".to_string(),
            mandatory: false,
            changelog: String::new(),
            download_url: "https://download.esahhk.xyz/app/releases/2.8.1/Nightcord-v2.8.1-windows-x64-setup.exe".to_string(),
            download_urls: Vec::new(),
            source_url: String::new(),
            release_url: String::new(),
            sha256: sha,
            file_name: "Nightcord-v2.8.1-windows-x64-setup.exe".to_string(),
            expected_size: 1024,
        };
        write_part_meta(&meta, &upd, &upd.download_url);
        assert!(meta_matches_update(&meta, &upd));
        assert!(meta_matches_candidate_url(&meta, &upd.download_url));
        assert!(!meta_matches_candidate_url(
            &meta,
            "https://github.com/esahhk/nightcord-software/releases/download/v2.8.1/Nightcord-v2.8.1-windows-x64-setup.exe"
        ));
        let _ = fs::remove_dir_all(&dir);
    }
}
