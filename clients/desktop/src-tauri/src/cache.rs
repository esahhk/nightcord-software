use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashMap, HashSet, VecDeque};
use std::fs;
use std::io::{Read, Write};
use std::path::{Component, Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use url::Url;

pub const TRUSTED_HOST: &str = "nightcord.esahhk.xyz";
pub const TRUSTED_ORIGIN: &str = "https://nightcord.esahhk.xyz";
pub const OFFICIAL_VERSION_MANIFEST_URL: &str = "https://nightcord.esahhk.xyz/version.json";
pub const GITHUB_VERSION_MANIFEST_URL: &str =
    "https://raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json";
pub const VERSION_MANIFEST_URL: &str = GITHUB_VERSION_MANIFEST_URL;
pub const VERSION_MANIFEST_URLS: &[&str] =
    &[OFFICIAL_VERSION_MANIFEST_URL, VERSION_MANIFEST_URL];
pub const GITHUB_WEB_RAW_BASE: &str =
    "https://raw.githubusercontent.com/esahhk/nightcord_fan/main";

const MAX_VERSION_MANIFEST_BYTES: usize = 64 * 1024;
const MAX_ASSET_BYTES: usize = 24 * 1024 * 1024;

#[cfg(target_os = "windows")]
const USER_AGENT: &str = concat!("NightcordClient/", env!("CARGO_PKG_VERSION"), " (Windows)");
#[cfg(target_os = "linux")]
const USER_AGENT: &str = concat!("NightcordClient/", env!("CARGO_PKG_VERSION"), " (Linux)");
#[cfg(all(not(target_os = "windows"), not(target_os = "linux")))]
const USER_AGENT: &str = concat!("NightcordClient/", env!("CARGO_PKG_VERSION"), " (Desktop)");

const CORE_PATHS: &[&str] = &[
    "/favicon.svg",
    "/favicon-32x32.png",
    "/apple-touch-icon.png",
    "/k-avatar-512.png",
    "/assets/avatars/enanan.png",
    "/assets/avatars/amia.png",
];

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum SyncStatus {
    Checking,
    Downloading,
    Verifying,
    Updated,
    UsingLocal,
    OfflineCached,
    FirstBootOffline,
    UpdateFailed,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SyncProgress {
    pub status: SyncStatus,
    pub completed: usize,
    pub total: usize,
    pub percent: i32,
    pub remote_version: Option<String>,
}

#[derive(Debug, Clone)]
pub struct ActiveBundle {
    pub version_id: String,
    pub version_dir: PathBuf,
    pub remote_version: Option<String>,
}

#[derive(Debug, Clone)]
pub struct SyncOutcome {
    pub status: SyncStatus,
    pub active: Option<ActiveBundle>,
    pub skipped_site_requests: bool,
}

#[derive(Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CurrentPointer {
    active_version_id: String,
    #[serde(default)]
    remote_version: Option<String>,
    updated_at: u64,
}

#[derive(Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct BundleManifest {
    version_id: String,
    #[serde(default)]
    remote_version: Option<String>,
    origin: String,
    created_at: u64,
    files: BTreeMap<String, String>,
}

#[derive(Debug)]
pub struct FetchError {
    pub message: String,
    pub is_network: bool,
}

impl std::fmt::Display for FetchError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.message)
    }
}

fn compute_download_percent(done: usize, total: usize) -> i32 {
    if total == 0 {
        return 5;
    }
    let pct = ((done as f64 * 84.0) / (total as f64)).round() as i32;
    pct.clamp(5, 84)
}

fn looks_like_html_payload(bytes: &[u8], content_type: Option<&str>) -> bool {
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
}

pub fn parse_remote_version_manifest(bytes: &[u8]) -> Result<String, String> {
    if looks_like_html_payload(bytes, None) {
        return Err("Unexpected HTML fallback payload for version.json".to_string());
    }
    let prefix_len = bytes.len().min(128);
    let prefix = String::from_utf8_lossy(&bytes[..prefix_len])
        .trim_start()
        .to_ascii_lowercase();
    if prefix.starts_with("<?xml") {
        return Err("Unexpected XML payload for version.json".to_string());
    }

    let val: serde_json::Value =
        serde_json::from_slice(bytes).map_err(|_| "Invalid version.json JSON payload".to_string())?;
    if val.get("platforms").is_some() {
        return Err("Rejected native app manifest passed to web version checker".to_string());
    }
    let raw = val
        .get("version")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .unwrap_or("");
    if raw.is_empty()
        || raw.len() > 64
        || has_unsafe_segments(raw)
        || raw.contains('/')
        || !raw.bytes().all(|b| (0x21..=0x7E).contains(&b))
    {
        return Err(format!("Invalid version field in version.json: {raw}"));
    }
    Ok(raw.to_string())
}

fn is_allowed_version_redirect(url: &Url) -> bool {
    url.scheme().eq_ignore_ascii_case("https")
        && url.username().is_empty()
        && url.password().is_none()
        && matches!(url.port(), None | Some(443))
        && url
            .host_str()
            .map(|h| {
                h.eq_ignore_ascii_case(TRUSTED_HOST)
                    || h.eq_ignore_ascii_case("raw.githubusercontent.com")
                    || h.eq_ignore_ascii_case("github.com")
            })
            .unwrap_or(false)
}

fn fetch_single_version_url_once(
    agent: &ureq::Agent,
    initial_url: &str,
) -> Result<(Option<String>, Vec<u8>), FetchError> {
    let mut current = Url::parse(initial_url).map_err(|e| FetchError {
        message: format!("Invalid version.json URL: {e}"),
        is_network: false,
    })?;

    for _ in 0..4 {
        if !is_allowed_version_redirect(&current) {
            return Err(FetchError {
                message: "Rejected untrusted host for version.json".to_string(),
                is_network: false,
            });
        }
        let response = agent
            .get(current.as_str())
            .set("User-Agent", USER_AGENT)
            .set("Cache-Control", "no-cache")
            .set("Pragma", "no-cache")
            .set("Accept", "application/json")
            .call();

        match response {
            Ok(resp) => {
                let code = resp.status();
                if matches!(code, 301 | 302 | 303 | 307 | 308) {
                    let loc = resp.header("Location").ok_or_else(|| FetchError {
                        message: "Redirect missing Location fetching version.json".to_string(),
                        is_network: false,
                    })?;
                    let next = current.join(loc).map_err(|e| FetchError {
                        message: format!("Invalid redirect URL: {e}"),
                        is_network: false,
                    })?;
                    if !is_allowed_version_redirect(&next) {
                        return Err(FetchError {
                            message: "Rejected untrusted redirect host for version.json".to_string(),
                            is_network: false,
                        });
                    }
                    current = next;
                    continue;
                }
                if code != 200 {
                    return Err(FetchError {
                        message: format!("HTTP {code} fetching version.json"),
                        is_network: false,
                    });
                }
                let content_type = resp.header("Content-Type").map(ToString::to_string);
                let mut reader = resp
                    .into_reader()
                    .take((MAX_VERSION_MANIFEST_BYTES + 1) as u64);
                let mut buf = Vec::new();
                reader.read_to_end(&mut buf).map_err(|e| FetchError {
                    message: format!("Read error fetching version.json: {e}"),
                    is_network: true,
                })?;
                if buf.len() > MAX_VERSION_MANIFEST_BYTES {
                    return Err(FetchError {
                        message: "version.json exceeds size cap".to_string(),
                        is_network: false,
                    });
                }
                return Ok((content_type, buf));
            }
            Err(ureq::Error::Transport(t)) => {
                return Err(FetchError {
                    message: format!("Transport error fetching version.json: {t}"),
                    is_network: true,
                });
            }
            Err(ureq::Error::Status(code, _)) => {
                return Err(FetchError {
                    message: format!("HTTP {code} fetching version.json"),
                    is_network: false,
                });
            }
        }
    }

    Err(FetchError {
        message: "Too many redirects fetching version.json".to_string(),
        is_network: false,
    })
}

fn build_cache_busted_version_url(base_url: &str, nonce: usize) -> String {
    let trimmed = base_url.trim_end_matches(&['?', '&'][..]);
    let sep = if trimmed.contains('?') { '&' } else { '?' };
    format!("{trimmed}{sep}_nc_ts={}&_nc_n={nonce}", epoch_millis())
}

fn is_hashed_vite_asset_path(asset_path: &str) -> bool {
    let trimmed = asset_path.split('?').next().unwrap_or(asset_path);
    if !trimmed.starts_with("/assets/") {
        return false;
    }
    let file_name = trimmed.rsplit('/').next().unwrap_or("");
    let Some((stem, _ext)) = file_name.rsplit_once('.') else {
        return false;
    };
    let Some((_, hash)) = stem.rsplit_once('-') else {
        return false;
    };
    hash.len() >= 6
        && hash
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

fn build_cache_busted_site_asset_url(asset_path: &str, nonce: usize) -> String {
    let base_url = format!("{TRUSTED_ORIGIN}{asset_path}");
    if asset_path == "/" || asset_path == "/index.html" || !is_hashed_vite_asset_path(asset_path) {
        build_cache_busted_version_url(&base_url, nonce)
    } else {
        base_url
    }
}

fn append_sync_log(cache_root: &Path, stage: &str, message: &str) {
    const MAX_LOG_BYTES: u64 = 128 * 1024;
    let log_path = cache_root.join("cache-sync.log");
    let truncate = fs::metadata(&log_path)
        .map(|m| m.len() >= MAX_LOG_BYTES)
        .unwrap_or(false);
    let mut opts = fs::OpenOptions::new();
    opts.create(true).write(true);
    if truncate {
        opts.truncate(true);
    } else {
        opts.append(true);
    }
    if let Ok(mut file) = opts.open(&log_path) {
        let line: String = format!("[{}] [{stage}] {message}\n", epoch_millis())
            .chars()
            .filter(|c| *c != '\r')
            .collect();
        let _ = file.write_all(line.as_bytes());
    }
}

pub fn fetch_version_manifest_from_urls<F>(
    urls: &[&str],
    mut get_once: F,
) -> Result<Vec<u8>, FetchError>
where
    F: FnMut(&str) -> Result<(Option<String>, Vec<u8>), FetchError>,
{
    let mut errors: Vec<String> = Vec::new();
    let mut any_network = false;

    for (idx, base_url) in urls.iter().enumerate() {
        let mut attempt_err: Option<FetchError> = None;
        for retry in 0..2 {
            let busted = build_cache_busted_version_url(base_url, idx * 10 + retry);
            match get_once(&busted) {
                Ok((content_type, buf)) => {
                    if looks_like_html_payload(&buf, content_type.as_deref()) {
                        attempt_err = Some(FetchError {
                            message: format!("HTML fallback returned by {base_url}"),
                            is_network: false,
                        });
                        break;
                    }
                    match parse_remote_version_manifest(&buf) {
                        Ok(_) => return Ok(buf),
                        Err(reason) => {
                            attempt_err = Some(FetchError {
                                message: format!("Invalid version.json from {base_url}: {reason}"),
                                is_network: false,
                            });
                            break;
                        }
                    }
                }
                Err(err) => {
                    let should_retry = err.is_network && retry == 0;
                    if err.is_network {
                        any_network = true;
                    }
                    attempt_err = Some(err);
                    if !should_retry {
                        break;
                    }
                }
            }
        }
        if let Some(err) = attempt_err {
            errors.push(format!("{base_url}: {}", err.message));
        }
    }

    Err(FetchError {
        message: if errors.is_empty() {
            "Failed to fetch version.json".to_string()
        } else {
            errors.join(" | ")
        },
        is_network: any_network,
    })
}

pub fn fetch_version_manifest_live(agent: &ureq::Agent) -> Result<Vec<u8>, FetchError> {
    fetch_version_manifest_from_urls(VERSION_MANIFEST_URLS, |url| {
        fetch_single_version_url_once(agent, url)
    })
}

pub fn build_static_github_fallback_urls(asset_path: &str) -> Vec<String> {
    if has_unsafe_segments(asset_path) {
        return Vec::new();
    }
    let trimmed = asset_path.split('?').next().unwrap_or("").trim();
    if trimmed.is_empty() || !trimmed.starts_with('/') {
        return Vec::new();
    }
    match trimmed {
        "/favicon.svg" | "/favicon-32x32.png" | "/apple-touch-icon.png" | "/k-avatar-512.png" => {
            vec![format!("{GITHUB_WEB_RAW_BASE}/public{trimmed}")]
        }
        p if p.starts_with("/assets/avatars/") => {
            vec![
                format!("{GITHUB_WEB_RAW_BASE}/public{p}"),
                format!("{GITHUB_WEB_RAW_BASE}/src{p}"),
            ]
        }
        p if p.starts_with("/src/assets/") => {
            vec![format!("{GITHUB_WEB_RAW_BASE}{p}")]
        }
        _ => Vec::new(),
    }
}

fn fetch_asset_url_bytes(
    agent: &ureq::Agent,
    full_url: &str,
    asset_path: &str,
) -> Result<Vec<u8>, FetchError> {
    let mut last_err: Option<FetchError> = None;
    for retry in 0..2 {
        let resp = match agent
            .get(full_url)
            .set("User-Agent", USER_AGENT)
            .set("Cache-Control", "no-cache")
            .call()
        {
            Ok(r) => r,
            Err(ureq::Error::Transport(t)) => {
                last_err = Some(FetchError {
                    message: format!("Transport error fetching {asset_path}: {t}"),
                    is_network: true,
                });
                if retry == 0 {
                    continue;
                }
                break;
            }
            Err(ureq::Error::Status(code, _)) => {
                return Err(FetchError {
                    message: format!("HTTP {code} fetching {asset_path}"),
                    is_network: false,
                });
            }
        };

        let content_type = resp.header("Content-Type").map(ToString::to_string);
        let mut reader = resp.into_reader().take((MAX_ASSET_BYTES + 1) as u64);
        let mut buf = Vec::new();
        if let Err(e) = reader.read_to_end(&mut buf) {
            last_err = Some(FetchError {
                message: format!("Read error fetching {asset_path}: {e}"),
                is_network: true,
            });
            if retry == 0 {
                continue;
            }
            break;
        }
        if buf.len() > MAX_ASSET_BYTES {
            return Err(FetchError {
                message: format!("Asset exceeds size cap: {asset_path}"),
                is_network: false,
            });
        }
        if asset_path != "/" && asset_path != "/index.html" && looks_like_html_payload(&buf, content_type.as_deref()) {
            return Err(FetchError {
                message: format!("Unexpected HTML fallback payload for {asset_path}"),
                is_network: false,
            });
        }
        if let Err(reason) = validate_artifact(asset_path, &buf) {
            return Err(FetchError {
                message: reason,
                is_network: false,
            });
        }
        return Ok(buf);
    }
    Err(last_err.unwrap_or_else(|| FetchError {
        message: format!("Failed fetching {asset_path}"),
        is_network: true,
    }))
}

pub fn prepare_on_launch<F>(cache_root: &Path, mut on_status: F) -> SyncOutcome
where
    F: FnMut(SyncStatus),
{
    prepare_on_launch_with_progress(cache_root, |progress| on_status(progress.status))
}

pub fn prepare_on_launch_with_progress<F>(cache_root: &Path, mut on_progress: F) -> SyncOutcome
where
    F: FnMut(SyncProgress),
{
    let version_agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(4))
        .timeout_read(Duration::from_secs(8))
        .redirects(0)
        .build();

    let agent = ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(5))
        .timeout_read(Duration::from_secs(15))
        .redirects(2)
        .build();

    let mut asset_nonce: usize = 0;
    prepare_with_version_and_site_fetchers(
        cache_root,
        &mut on_progress,
        Some(&|| fetch_version_manifest_live(&version_agent)),
        |asset_path| {
            asset_nonce = asset_nonce.wrapping_add(1);
            let primary_url = build_cache_busted_site_asset_url(asset_path, asset_nonce);
            match fetch_asset_url_bytes(&agent, &primary_url, asset_path) {
                Ok(buf) => Ok(buf),
                Err(primary_err) => {
                    for (fb_idx, fallback_url) in
                        build_static_github_fallback_urls(asset_path).into_iter().enumerate()
                    {
                        let busted_fb = build_cache_busted_version_url(&fallback_url, asset_nonce + fb_idx + 1);
                        if let Ok(buf) = fetch_asset_url_bytes(&agent, &busted_fb, asset_path) {
                            return Ok(buf);
                        }
                    }
                    Err(primary_err)
                }
            }
        },
    )
}

pub fn prepare_with_fetcher<F, Fetch>(
    cache_root: &Path,
    on_status: &mut F,
    fetcher: Fetch,
) -> SyncOutcome
where
    F: FnMut(SyncStatus),
    Fetch: FnMut(&str) -> Result<Vec<u8>, FetchError>,
{
    let mut progress_cb = |progress: SyncProgress| on_status(progress.status);
    prepare_with_progress_fetcher(cache_root, &mut progress_cb, fetcher)
}

pub fn prepare_with_progress_fetcher<F, Fetch>(
    cache_root: &Path,
    on_progress: &mut F,
    fetcher: Fetch,
) -> SyncOutcome
where
    F: FnMut(SyncProgress),
    Fetch: FnMut(&str) -> Result<Vec<u8>, FetchError>,
{
    prepare_with_version_and_site_fetchers(cache_root, on_progress, None, fetcher)
}

pub fn prepare_with_version_and_site_fetchers<F, Fetch>(
    cache_root: &Path,
    on_progress: &mut F,
    version_fetcher: Option<&dyn Fn() -> Result<Vec<u8>, FetchError>>,
    mut fetcher: Fetch,
) -> SyncOutcome
where
    F: FnMut(SyncProgress),
    Fetch: FnMut(&str) -> Result<Vec<u8>, FetchError>,
{
    let staging_dir = cache_root.join("staging");
    let versions_dir = cache_root.join("versions");
    let current_file = cache_root.join("current.json");

    let _ = fs::create_dir_all(&staging_dir);
    let _ = fs::create_dir_all(&versions_dir);

    let existing_active = read_verified_active(&versions_dir, &current_file);
    let existing_remote_version = existing_active
        .as_ref()
        .and_then(|a| a.remote_version.clone());

    on_progress(SyncProgress {
        status: SyncStatus::Checking,
        completed: 0,
        total: 0,
        percent: -1,
        remote_version: existing_remote_version.clone(),
    });

    let mut resolved_remote_version: Option<String> = None;
    if let Some(v_fetch) = version_fetcher {
        match v_fetch() {
            Ok(ver_bytes) => match parse_remote_version_manifest(&ver_bytes) {
                Ok(parsed) => resolved_remote_version = Some(parsed),
                Err(reason) => {
                    append_sync_log(
                        cache_root,
                        "version_manifest_parse",
                        &format!("Invalid version.json payload: {reason}"),
                    );
                    if let Some(cur) = existing_active {
                        on_progress(SyncProgress {
                            status: SyncStatus::UpdateFailed,
                            completed: 1,
                            total: 1,
                            percent: 100,
                            remote_version: existing_remote_version,
                        });
                        return SyncOutcome {
                            status: SyncStatus::UpdateFailed,
                            active: Some(cur),
                            skipped_site_requests: true,
                        };
                    }
                    resolved_remote_version = None;
                }
            },
            Err(err) => {
                append_sync_log(
                    cache_root,
                    "version_manifest_fetch",
                    &format!("is_network={} {}", err.is_network, err.message),
                );
                if let Some(cur) = existing_active {
                    let status = if err.is_network {
                        SyncStatus::OfflineCached
                    } else {
                        SyncStatus::UpdateFailed
                    };
                    on_progress(SyncProgress {
                        status,
                        completed: 1,
                        total: 1,
                        percent: 100,
                        remote_version: existing_remote_version,
                    });
                    return SyncOutcome {
                        status,
                        active: Some(cur),
                        skipped_site_requests: true,
                    };
                }
                if err.is_network {
                    on_progress(SyncProgress {
                        status: SyncStatus::FirstBootOffline,
                        completed: 0,
                        total: 0,
                        percent: -1,
                        remote_version: None,
                    });
                    return SyncOutcome {
                        status: SyncStatus::FirstBootOffline,
                        active: None,
                        skipped_site_requests: true,
                    };
                }
                resolved_remote_version = None;
            }
        }

        if let (Some(ref cur), Some(ref remote_ver)) = (&existing_active, &resolved_remote_version) {
            if cur.remote_version.as_deref() == Some(remote_ver.as_str()) {
                let _ = write_current_pointer(&current_file, &cur.version_id, Some(remote_ver.as_str()));
                on_progress(SyncProgress {
                    status: SyncStatus::UsingLocal,
                    completed: 1,
                    total: 1,
                    percent: 100,
                    remote_version: Some(remote_ver.clone()),
                });
                return SyncOutcome {
                    status: SyncStatus::UsingLocal,
                    active: Some(cur.clone()),
                    skipped_site_requests: true,
                };
            }
        }
    }

    let progress_ver = resolved_remote_version.clone().or_else(|| existing_remote_version.clone());

    let mut stage_subdir: Option<PathBuf> = None;
    let attempt: Result<SyncOutcome, (String, bool)> = (|| {
        let index_bytes = fetcher("/").map_err(|e| (e.message, e.is_network))?;
        validate_artifact("/index.html", &index_bytes).map_err(|m| (m, false))?;

        let html_text = String::from_utf8_lossy(&index_bytes);
        let index_sha = sha256_hex(&index_bytes);

        let initial_assets = extract_assets_from_html(&html_text);
        let mut queue: VecDeque<String> = initial_assets.iter().cloned().collect();
        let mut visited: HashSet<String> = HashSet::new();
        visited.insert("/index.html".to_string());

        let mut known_assets: HashSet<String> = initial_assets.into_iter().collect();
        known_assets.insert("/index.html".to_string());

        let mut downloaded: HashMap<String, Vec<u8>> = HashMap::new();
        downloaded.insert("/index.html".to_string(), index_bytes);

        on_progress(SyncProgress {
            status: SyncStatus::Downloading,
            completed: downloaded.len(),
            total: known_assets.len(),
            percent: compute_download_percent(downloaded.len(), known_assets.len()),
            remote_version: progress_ver.clone(),
        });

        while let Some(next_path) = queue.pop_front() {
            if !visited.insert(next_path.clone()) {
                continue;
            }
            let body = fetcher(&next_path).map_err(|e| (e.message, e.is_network))?;
            validate_artifact(&next_path, &body).map_err(|m| (m, false))?;

            let lower = next_path.to_ascii_lowercase();
            if lower.ends_with(".js") || lower.ends_with(".mjs") || lower.ends_with(".css") {
                let text = String::from_utf8_lossy(&body);
                for extra in extract_assets_from_code(&text, &next_path) {
                    known_assets.insert(extra.clone());
                    if !visited.contains(&extra) {
                        queue.push_back(extra);
                    }
                }
            }
            downloaded.insert(next_path, body);
            on_progress(SyncProgress {
                status: SyncStatus::Downloading,
                completed: downloaded.len(),
                total: known_assets.len(),
                percent: compute_download_percent(downloaded.len(), known_assets.len()),
                remote_version: progress_ver.clone(),
            });
        }

        let total_assets = downloaded.len();
        on_progress(SyncProgress {
            status: SyncStatus::Verifying,
            completed: 0,
            total: total_assets,
            percent: 85,
            remote_version: progress_ver.clone(),
        });

        let mut file_hashes = BTreeMap::new();
        for (idx, (asset_path, bytes)) in downloaded.iter().enumerate() {
            file_hashes.insert(asset_path.clone(), sha256_hex(bytes));
            let done = idx + 1;
            let pct = 85 + ((done as f64 * 5.0) / (total_assets.max(1) as f64)).round() as i32;
            on_progress(SyncProgress {
                status: SyncStatus::Verifying,
                completed: done,
                total: total_assets,
                percent: pct.clamp(85, 90),
                remote_version: progress_ver.clone(),
            });
        }

        let new_version_id = compute_version_id(&index_sha, &file_hashes);
        if let Some(ref cur) = existing_active {
            if cur.version_id == new_version_id && verify_version_dir(&cur.version_dir) {
                let stale_cdn_hit = match (&cur.remote_version, &resolved_remote_version) {
                    (Some(existing_ver), Some(remote_ver)) => existing_ver != remote_ver,
                    _ => false,
                };
                if stale_cdn_hit {
                    return Err((
                        format!(
                            "version.json reported {} but site HTML/assets matched cached {}",
                            resolved_remote_version.as_deref().unwrap_or(""),
                            cur.remote_version.as_deref().unwrap_or("")
                        ),
                        false,
                    ));
                }
                let effective_ver = resolved_remote_version.clone().or_else(|| cur.remote_version.clone());
                if let Some(ref rv) = resolved_remote_version {
                    update_manifest_remote_version(&cur.version_dir, rv);
                }
                let _ = write_current_pointer(&current_file, &new_version_id, effective_ver.as_deref());
                on_progress(SyncProgress {
                    status: SyncStatus::UsingLocal,
                    completed: total_assets,
                    total: total_assets,
                    percent: 100,
                    remote_version: effective_ver.clone(),
                });
                let mut updated_cur = cur.clone();
                updated_cur.remote_version = effective_ver;
                return Ok(SyncOutcome {
                    status: SyncStatus::UsingLocal,
                    active: Some(updated_cur),
                    skipped_site_requests: false,
                });
            }
        }

        let stage_path = staging_dir.join(format!("{new_version_id}-{}", epoch_millis()));
        fs::create_dir_all(&stage_path).map_err(|e| (format!("Create stage dir failed: {e}"), false))?;
        stage_subdir = Some(stage_path.clone());

        for (idx, (asset_path, bytes)) in downloaded.iter().enumerate() {
            let dest = safe_resolve_inside(&stage_path, asset_path)
                .ok_or_else(|| (format!("Unsafe asset path rejected: {asset_path}"), false))?;
            if let Some(parent) = dest.parent() {
                fs::create_dir_all(parent).map_err(|e| (format!("Create parent failed: {e}"), false))?;
            }
            fs::write(&dest, bytes).map_err(|e| (format!("Write staged file failed: {e}"), false))?;
            let done = idx + 1;
            let pct = 90 + ((done as f64 * 5.0) / (total_assets.max(1) as f64)).round() as i32;
            on_progress(SyncProgress {
                status: SyncStatus::Verifying,
                completed: done,
                total: total_assets,
                percent: pct.clamp(90, 95),
                remote_version: progress_ver.clone(),
            });
        }

        let manifest = BundleManifest {
            version_id: new_version_id.clone(),
            remote_version: resolved_remote_version.clone(),
            origin: TRUSTED_ORIGIN.to_string(),
            created_at: epoch_millis(),
            files: file_hashes,
        };
        let manifest_json = serde_json::to_vec_pretty(&manifest)
            .map_err(|e| (format!("Serialize manifest failed: {e}"), false))?;
        fs::write(stage_path.join("manifest.json"), manifest_json)
            .map_err(|e| (format!("Write manifest failed: {e}"), false))?;

        let final_version_dir = versions_dir.join(&new_version_id);
        if final_version_dir.exists() {
            let _ = fs::remove_dir_all(&final_version_dir);
        }
        fs::rename(&stage_path, &final_version_dir)
            .map_err(|e| (format!("Promote staged version failed: {e}"), false))?;
        stage_subdir = None;

        on_progress(SyncProgress {
            status: SyncStatus::Verifying,
            completed: total_assets,
            total: total_assets,
            percent: 97,
            remote_version: progress_ver.clone(),
        });

        if !verify_version_dir(&final_version_dir) {
            let _ = fs::remove_dir_all(&final_version_dir);
            return Err(("Promoted bundle failed SHA-256 verification".to_string(), false));
        }

        write_current_pointer(&current_file, &new_version_id, resolved_remote_version.as_deref())
            .map_err(|e| (format!("Commit current.json failed: {e}"), false))?;

        prune_old_versions(&versions_dir, &new_version_id);

        on_progress(SyncProgress {
            status: SyncStatus::Updated,
            completed: total_assets,
            total: total_assets,
            percent: 100,
            remote_version: resolved_remote_version.clone(),
        });
        Ok(SyncOutcome {
            status: SyncStatus::Updated,
            active: Some(ActiveBundle {
                version_id: new_version_id,
                version_dir: final_version_dir,
                remote_version: resolved_remote_version,
            }),
            skipped_site_requests: false,
        })
    })();

    match attempt {
        Ok(outcome) => outcome,
        Err((err_msg, is_network)) => {
            append_sync_log(
                cache_root,
                "bundle_sync",
                &format!("is_network={is_network} {err_msg}"),
            );
            if let Some(stage_path) = stage_subdir {
                let _ = fs::remove_dir_all(stage_path);
            }
            if let Some(cur) = existing_active {
                let status = if is_network {
                    SyncStatus::OfflineCached
                } else {
                    SyncStatus::UpdateFailed
                };
                let cur_ver = cur.remote_version.clone();
                on_progress(SyncProgress {
                    status,
                    completed: 1,
                    total: 1,
                    percent: 100,
                    remote_version: cur_ver,
                });
                SyncOutcome {
                    status,
                    active: Some(cur),
                    skipped_site_requests: false,
                }
            } else {
                on_progress(SyncProgress {
                    status: SyncStatus::FirstBootOffline,
                    completed: 0,
                    total: 0,
                    percent: -1,
                    remote_version: None,
                });
                SyncOutcome {
                    status: SyncStatus::FirstBootOffline,
                    active: None,
                    skipped_site_requests: false,
                }
            }
        }
    }
}

pub fn resolve_cached_file(active: &ActiveBundle, request_url: &str) -> Option<(Vec<u8>, &'static str)> {
    let parsed = Url::parse(request_url).ok()?;
    if !parsed.scheme().eq_ignore_ascii_case("https") {
        return None;
    }
    let host = parsed.host_str()?;
    if !host.eq_ignore_ascii_case(TRUSTED_HOST) {
        return None;
    }
    if !matches!(parsed.port(), None | Some(443)) {
        return None;
    }

    let raw_path = parsed.path();
    if is_excluded_web_path(raw_path) || has_unsafe_segments(raw_path) {
        return None;
    }

    let lookup_path = if raw_path.is_empty() || raw_path == "/" {
        "/index.html"
    } else {
        raw_path
    };

    if let Some(candidate) = safe_resolve_inside(&active.version_dir, lookup_path) {
        if candidate.is_file() {
            if let Ok(bytes) = fs::read(&candidate) {
                return Some((bytes, guess_mime_type(lookup_path)));
            }
        }
    }

    // SPA route fallback (e.g. /ai, /template) served cleanly under same trusted origin.
    let last_segment = raw_path.rsplit('/').next().unwrap_or("");
    if !last_segment.contains('.') {
        let index_file = safe_resolve_inside(&active.version_dir, "/index.html")?;
        if index_file.is_file() {
            let bytes = fs::read(&index_file).ok()?;
            return Some((bytes, "text/html; charset=utf-8"));
        }
    }

    None
}

fn read_verified_active(versions_dir: &Path, current_file: &Path) -> Option<ActiveBundle> {
    let raw = fs::read_to_string(current_file).ok()?;
    let ptr: CurrentPointer = serde_json::from_str(&raw).ok()?;
    if ptr.active_version_id.is_empty()
        || ptr.active_version_id.contains('/')
        || has_unsafe_segments(&ptr.active_version_id)
    {
        return None;
    }
    let version_dir = versions_dir.join(&ptr.active_version_id);
    if !verify_version_dir(&version_dir) {
        return None;
    }
    let remote_version = ptr
        .remote_version
        .filter(|s| !s.trim().is_empty())
        .or_else(|| {
            let manifest_raw = fs::read_to_string(version_dir.join("manifest.json")).ok()?;
            let manifest: BundleManifest = serde_json::from_str(&manifest_raw).ok()?;
            manifest.remote_version.filter(|s| !s.trim().is_empty())
        });
    Some(ActiveBundle {
        version_id: ptr.active_version_id,
        version_dir,
        remote_version,
    })
}

fn update_manifest_remote_version(version_dir: &Path, remote_version: &str) {
    let manifest_path = version_dir.join("manifest.json");
    let Ok(raw) = fs::read_to_string(&manifest_path) else {
        return;
    };
    let Ok(mut manifest) = serde_json::from_str::<BundleManifest>(&raw) else {
        return;
    };
    if manifest.remote_version.as_deref() == Some(remote_version) {
        return;
    }
    manifest.remote_version = Some(remote_version.to_string());
    if let Ok(payload) = serde_json::to_vec_pretty(&manifest) {
        let _ = fs::write(&manifest_path, payload);
    }
}

fn verify_version_dir(version_dir: &Path) -> bool {
    if !version_dir.is_dir() {
        return false;
    }
    let manifest_raw = match fs::read_to_string(version_dir.join("manifest.json")) {
        Ok(s) => s,
        Err(_) => return false,
    };
    let manifest: BundleManifest = match serde_json::from_str(&manifest_raw) {
        Ok(m) => m,
        Err(_) => return false,
    };
    if !manifest.files.contains_key("/index.html") {
        return false;
    }
    for (asset_path, expected_sha) in &manifest.files {
        let Some(disk_path) = safe_resolve_inside(version_dir, asset_path) else {
            return false;
        };
        let Ok(bytes) = fs::read(&disk_path) else {
            return false;
        };
        if !sha256_hex(&bytes).eq_ignore_ascii_case(expected_sha) {
            return false;
        }
    }
    true
}

fn write_current_pointer(
    current_file: &Path,
    version_id: &str,
    remote_version: Option<&str>,
) -> std::io::Result<()> {
    let ptr = CurrentPointer {
        active_version_id: version_id.to_string(),
        remote_version: remote_version.map(ToString::to_string),
        updated_at: epoch_millis(),
    };
    let payload = serde_json::to_vec_pretty(&ptr).map_err(std::io::Error::other)?;
    let tmp = current_file.with_extension(format!("json.tmp-{}", epoch_millis()));
    fs::write(&tmp, payload)?;
    if current_file.exists() {
        let _ = fs::remove_file(current_file);
    }
    if let Err(e) = fs::rename(&tmp, current_file) {
        let _ = fs::remove_file(&tmp);
        return Err(e);
    }
    Ok(())
}

fn prune_old_versions(versions_dir: &Path, keep_version_id: &str) {
    let Ok(entries) = fs::read_dir(versions_dir) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        if name.to_string_lossy() != keep_version_id {
            let _ = fs::remove_dir_all(entry.path());
        }
    }
}

fn validate_artifact(asset_path: &str, bytes: &[u8]) -> Result<(), String> {
    if bytes.is_empty() {
        return Err(format!("Empty response body for {asset_path}"));
    }
    if asset_path == "/index.html" || asset_path == "/" {
        let html = String::from_utf8_lossy(bytes);
        if !html.contains("id=\"root\"") && !html.contains("id='root'") {
            return Err("Remote index.html is missing Nightcord #root container".to_string());
        }
        if !html.to_ascii_lowercase().contains("<script") {
            return Err("Remote index.html is missing JavaScript bundle entry".to_string());
        }
    } else if has_static_ext(asset_path)
        || asset_path.to_ascii_lowercase().ends_with(".mp3")
        || asset_path.to_ascii_lowercase().ends_with(".wav")
        || asset_path.to_ascii_lowercase().ends_with(".ogg")
        || asset_path.to_ascii_lowercase().ends_with(".mp4")
        || asset_path.to_ascii_lowercase().ends_with(".wasm")
    {
        if looks_like_html_payload(bytes, None) {
            return Err(format!("Unexpected HTML fallback payload for {asset_path}"));
        }
    }
    Ok(())
}

fn extract_assets_from_html(html: &str) -> Vec<String> {
    let mut out: HashSet<String> = CORE_PATHS.iter().map(|s| (*s).to_string()).collect();
    for attr in ["src=", "href=", "content="] {
        let mut cursor = html;
        while let Some(pos) = find_ascii_case_insensitive(cursor, attr) {
            let after = cursor[pos + attr.len()..].trim_start();
            let quote = after.bytes().next();
            if quote == Some(b'"') || quote == Some(b'\'') {
                let q = quote.unwrap() as char;
                if let Some(end) = after[1..].find(q) {
                    let val = &after[1..1 + end];
                    if let Some(norm) = normalize_same_origin_path(val) {
                        if norm != "/" && (norm.starts_with("/assets/") || has_static_ext(&norm)) {
                            out.insert(norm);
                        }
                    }
                    cursor = &after[2 + end..];
                    continue;
                }
            }
            cursor = &cursor[pos + attr.len()..];
        }
    }
    let mut sorted: Vec<String> = out.into_iter().collect();
    sorted.sort();
    sorted
}

fn resolve_relative_asset_path(raw_ref: &str, source_path: &str) -> Option<String> {
    let trimmed = raw_ref.trim();
    if trimmed.is_empty() || trimmed.starts_with('#') || trimmed.starts_with('?') {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();
    if lower.contains("%2e") || lower.contains('\\') || lower.contains("%5c") {
        return None;
    }
    let clean_source = normalize_same_origin_path(source_path).unwrap_or_else(|| "/assets/index.js".to_string());
    if trimmed.starts_with("./") || trimmed.starts_with("../") {
        let parent_segments: Vec<&str> = clean_source
            .split('/')
            .filter(|s| !s.is_empty())
            .collect();
        let parent_len = parent_segments.len().saturating_sub(1);
        let ref_base = trimmed.split(['?', '#']).next().unwrap_or(trimmed);
        let mut depth = parent_len as isize;
        for seg in ref_base.split('/').filter(|s| !s.is_empty()) {
            if seg == "." {
                continue;
            } else if seg == ".." {
                depth -= 1;
                if depth < 0 {
                    return None;
                }
            } else {
                depth += 1;
            }
        }
        let base_url = Url::parse(&format!("{TRUSTED_ORIGIN}{clean_source}")).ok()?;
        let resolved = base_url.join(trimmed).ok()?;
        if !resolved.scheme().eq_ignore_ascii_case("https")
            || !resolved
                .host_str()
                .map(|h| h.eq_ignore_ascii_case(TRUSTED_HOST))
                .unwrap_or(false)
            || !matches!(resolved.port(), None | Some(443))
        {
            return None;
        }
        let path = resolved.path();
        if is_excluded_web_path(path) || has_unsafe_segments(path) {
            return None;
        }
        return Some(if path.is_empty() { "/".to_string() } else { path.to_string() });
    }
    normalize_same_origin_path(trimmed)
}

fn extract_assets_from_code(code: &str, source_path: &str) -> Vec<String> {
    let mut out: HashSet<String> = HashSet::new();
    for prefix in ["/assets/", "/src/assets/", "./", "../"] {
        let mut idx = 0;
        while let Some(found) = code[idx..].find(prefix) {
            let start = idx + found;
            let bytes = code.as_bytes();
            let prev_ok = start > 0 && matches!(bytes[start - 1], b'"' | b'\'' | b'`');
            if prev_ok {
                let quote = bytes[start - 1];
                if let Some(rel_end) = code[start..].bytes().position(|b| b == quote) {
                    let candidate = &code[start..start + rel_end];
                    if let Some(norm) = resolve_relative_asset_path(candidate, source_path) {
                        if has_static_ext(&norm) {
                            out.insert(norm);
                        }
                    }
                }
            }
            idx = start + prefix.len();
        }
    }

    // Extract CSS url(...) references
    let mut cursor = code;
    while let Some(pos) = find_ascii_case_insensitive(cursor, "url(") {
        let after = &cursor[pos + 4..];
        if let Some(close) = after.find(')') {
            let raw = after[..close].trim().trim_matches('"').trim_matches('\'');
            if let Some(norm) = resolve_relative_asset_path(raw, source_path) {
                if has_static_ext(&norm) {
                    out.insert(norm);
                }
            }
            cursor = &after[close + 1..];
        } else {
            break;
        }
    }

    let mut sorted: Vec<String> = out.into_iter().collect();
    sorted.sort();
    sorted
}

fn find_ascii_case_insensitive(haystack: &str, needle: &str) -> Option<usize> {
    if needle.is_empty() || haystack.len() < needle.len() {
        return None;
    }
    let h = haystack.as_bytes();
    let n = needle.as_bytes();
    h.windows(n.len()).position(|w| {
        w.iter()
            .zip(n.iter())
            .all(|(a, b)| a.to_ascii_lowercase() == b.to_ascii_lowercase())
    })
}

fn has_static_ext(path: &str) -> bool {
    let lower = path.to_ascii_lowercase();
    [
        ".js", ".mjs", ".css", ".svg", ".png", ".jpg", ".jpeg", ".webp", ".gif", ".ico", ".woff2",
        ".woff", ".ttf", ".otf", ".json", ".txt", ".mp3", ".wav", ".ogg", ".mp4", ".webm", ".wasm",
    ]
    .iter()
    .any(|ext| lower.ends_with(ext))
}

pub fn normalize_same_origin_path(raw_ref: &str) -> Option<String> {
    let trimmed = raw_ref.trim();
    if trimmed.is_empty() || trimmed.starts_with('#') || trimmed.starts_with('?') {
        return None;
    }
    if has_unsafe_segments(trimmed) {
        return None;
    }
    let lower = trimmed.to_ascii_lowercase();
    if lower.starts_with("data:")
        || lower.starts_with("blob:")
        || lower.starts_with("javascript:")
        || lower.starts_with("mailto:")
        || lower.starts_with("http://")
        || trimmed.starts_with("//")
    {
        return None;
    }

    let base = Url::parse(&format!("{TRUSTED_ORIGIN}/")).ok()?;
    let resolved = base.join(trimmed).ok()?;
    if !resolved.scheme().eq_ignore_ascii_case("https") {
        return None;
    }
    if !resolved
        .host_str()
        .map(|h| h.eq_ignore_ascii_case(TRUSTED_HOST))
        .unwrap_or(false)
    {
        return None;
    }
    if !matches!(resolved.port(), None | Some(443)) {
        return None;
    }
    let path = resolved.path();
    if is_excluded_web_path(path) || has_unsafe_segments(path) {
        return None;
    }
    Some(if path.is_empty() { "/".to_string() } else { path.to_string() })
}

fn is_excluded_web_path(path: &str) -> bool {
    let lower = path.to_ascii_lowercase();
    if lower == "/api"
        || lower.starts_with("/api/")
        || lower == "/app"
        || lower.starts_with("/app/")
        || lower == "/admin"
        || lower.starts_with("/admin/")
        || lower == "/cdn-cgi"
        || lower.starts_with("/cdn-cgi/")
    {
        return true;
    }
    [
        ".map", ".apk", ".aab", ".exe", ".msi", ".ipa", ".tar.gz", ".tgz", ".zip", ".dmg",
        ".deb", ".rpm", ".appimage", ".7z", ".pkg", ".tar", ".gz", ".bz2", ".xz",
    ]
    .iter()
    .any(|ext| lower.ends_with(ext))
}

fn has_unsafe_segments(value: &str) -> bool {
    let lower = value.to_ascii_lowercase();
    lower.contains("..") || lower.contains("%2e") || lower.contains('\\') || lower.contains("%5c")
}

fn safe_resolve_inside(root: &Path, request_path: &str) -> Option<PathBuf> {
    if has_unsafe_segments(request_path) {
        return None;
    }
    let trimmed = request_path.trim_start_matches('/');
    let rel = if trimmed.is_empty() { "index.html" } else { trimmed };
    let rel_path = Path::new(rel);
    for comp in rel_path.components() {
        if !matches!(comp, Component::Normal(_)) {
            return None;
        }
    }
    Some(root.join(rel_path))
}

fn compute_version_id(index_sha: &str, hashes: &BTreeMap<String, String>) -> String {
    let mut hasher = Sha256::new();
    hasher.update(format!("index:{index_sha}\n").as_bytes());
    for (k, v) in hashes {
        hasher.update(format!("{k}:{v}\n").as_bytes());
    }
    let hex = format!("{:x}", hasher.finalize());
    format!("v-{}", &hex[..16])
}

fn sha256_hex(bytes: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    format!("{:x}", hasher.finalize())
}

fn epoch_millis() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn guess_mime_type(asset_path: &str) -> &'static str {
    let lower = asset_path.to_ascii_lowercase();
    if lower.ends_with(".html") {
        "text/html; charset=utf-8"
    } else if lower.ends_with(".js") || lower.ends_with(".mjs") {
        "application/javascript; charset=utf-8"
    } else if lower.ends_with(".css") {
        "text/css; charset=utf-8"
    } else if lower.ends_with(".svg") {
        "image/svg+xml"
    } else if lower.ends_with(".png") {
        "image/png"
    } else if lower.ends_with(".jpg") || lower.ends_with(".jpeg") {
        "image/jpeg"
    } else if lower.ends_with(".webp") {
        "image/webp"
    } else if lower.ends_with(".gif") {
        "image/gif"
    } else if lower.ends_with(".ico") {
        "image/x-icon"
    } else if lower.ends_with(".json") {
        "application/json; charset=utf-8"
    } else if lower.ends_with(".txt") {
        "text/plain; charset=utf-8"
    } else if lower.ends_with(".woff2") {
        "font/woff2"
    } else if lower.ends_with(".woff") {
        "font/woff"
    } else if lower.ends_with(".ttf") {
        "font/ttf"
    } else if lower.ends_with(".otf") {
        "font/otf"
    } else if lower.ends_with(".mp3") {
        "audio/mpeg"
    } else if lower.ends_with(".wav") {
        "audio/wav"
    } else if lower.ends_with(".ogg") {
        "audio/ogg"
    } else if lower.ends_with(".mp4") {
        "video/mp4"
    } else if lower.ends_with(".webm") {
        "video/webm"
    } else if lower.ends_with(".wasm") {
        "application/wasm"
    } else {
        "application/octet-stream"
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mock_bundle_response(
        path: &str,
        js_name: &str,
        css_name: &str,
        fail_path: Option<&str>,
    ) -> Result<Vec<u8>, FetchError> {
        if let Some(fp) = fail_path {
            if path == fp {
                return Err(FetchError {
                    message: format!("Simulated failure on {path}"),
                    is_network: false,
                });
            }
        }
        match path {
            "/" => Ok(format!(
                r#"<!doctype html><html><head><script type="module" src="{js_name}"></script><link rel="stylesheet" href="{css_name}"></head><body><div id="root"></div></body></html>"#
            )
            .into_bytes()),
            p if p == js_name => Ok(
                br#"console.log("/assets/avatars/enanan.png", "/assets/avatars/amia.png");"#.to_vec(),
            ),
            p if p == css_name => Ok(b"body{background:#51476A;}".to_vec()),
            p => Ok(format!("asset:{p}:{js_name}").into_bytes()),
        }
    }

    #[test]
    fn offline_first_boot_is_blocked_and_partial_update_preserves_previous() {
        let tmp = std::env::temp_dir().join(format!("nc-rust-cache-{}", epoch_millis()));
        let _ = fs::remove_dir_all(&tmp);

        let mut statuses = Vec::new();
        let first_offline = prepare_with_fetcher(
            &tmp,
            &mut |s| statuses.push(s),
            |_p| {
                Err(FetchError {
                    message: "Offline".to_string(),
                    is_network: true,
                })
            },
        );
        assert_eq!(first_offline.status, SyncStatus::FirstBootOffline);
        assert!(first_offline.active.is_none());
        assert!(!tmp.join("current.json").exists());

        let online_v1 = prepare_with_fetcher(
            &tmp,
            &mut |_| {},
            |p| mock_bundle_response(p, "/assets/index-111.js", "/assets/index-111.css", None),
        );
        assert_eq!(online_v1.status, SyncStatus::Updated);
        let active_v1 = online_v1.active.expect("v1 active");

        let partial_fail_v2 = prepare_with_fetcher(
            &tmp,
            &mut |_| {},
            |p| {
                mock_bundle_response(
                    p,
                    "/assets/index-222.js",
                    "/assets/index-222.css",
                    Some("/assets/index-222.js"),
                )
            },
        );
        assert_eq!(partial_fail_v2.status, SyncStatus::UpdateFailed);
        assert_eq!(
            partial_fail_v2.active.as_ref().unwrap().version_id,
            active_v1.version_id
        );

        let offline_after = prepare_with_fetcher(
            &tmp,
            &mut |_| {},
            |_p| {
                Err(FetchError {
                    message: "No network".to_string(),
                    is_network: true,
                })
            },
        );
        assert_eq!(offline_after.status, SyncStatus::OfflineCached);
        let resolved = resolve_cached_file(&active_v1, "https://nightcord.esahhk.xyz/assets/index-111.js");
        assert!(resolved.is_some());
        assert!(resolve_cached_file(&active_v1, "https://nightcord.esahhk.xyz/api/hit").is_none());

        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn github_version_json_match_skips_site_and_mismatch_updates_atomically() {
        use std::cell::Cell;

        let tmp = std::env::temp_dir().join(format!("nc-rust-ver-{}", epoch_millis()));
        let _ = fs::remove_dir_all(&tmp);

        let v1_site_reqs = Cell::new(0usize);
        let first = prepare_with_version_and_site_fetchers(
            &tmp,
            &mut |_| {},
            Some(&|| Ok(br#"{"version":"2.7.1"}"#.to_vec())),
            |p| {
                v1_site_reqs.set(v1_site_reqs.get() + 1);
                mock_bundle_response(p, "/assets/index-111.js", "/assets/index-111.css", None)
            },
        );
        assert_eq!(first.status, SyncStatus::Updated);
        assert!(v1_site_reqs.get() > 0);
        assert_eq!(
            first.active.as_ref().unwrap().remote_version.as_deref(),
            Some("2.7.1")
        );

        let matched_site_reqs = Cell::new(0usize);
        let matched = prepare_with_version_and_site_fetchers(
            &tmp,
            &mut |_| {},
            Some(&|| Ok(br#"{"version":"2.7.1"}"#.to_vec())),
            |p| {
                matched_site_reqs.set(matched_site_reqs.get() + 1);
                mock_bundle_response(p, "/assets/index-111.js", "/assets/index-111.css", None)
            },
        );
        assert_eq!(matched.status, SyncStatus::UsingLocal);
        assert!(matched.skipped_site_requests);
        assert_eq!(matched_site_reqs.get(), 0);

        let failed_bump = prepare_with_version_and_site_fetchers(
            &tmp,
            &mut |_| {},
            Some(&|| Ok(br#"{"version":"2.7.2"}"#.to_vec())),
            |p| {
                mock_bundle_response(
                    p,
                    "/assets/index-222.js",
                    "/assets/index-222.css",
                    Some("/assets/index-222.js"),
                )
            },
        );
        assert_eq!(failed_bump.status, SyncStatus::UpdateFailed);
        assert_eq!(
            failed_bump.active.as_ref().unwrap().remote_version.as_deref(),
            Some("2.7.1")
        );

        let ok_bump = prepare_with_version_and_site_fetchers(
            &tmp,
            &mut |_| {},
            Some(&|| Ok(br#"{"version":"2.7.2"}"#.to_vec())),
            |p| mock_bundle_response(p, "/assets/index-222.js", "/assets/index-222.css", None),
        );
        assert_eq!(ok_bump.status, SyncStatus::Updated);
        assert_eq!(
            ok_bump.active.as_ref().unwrap().remote_version.as_deref(),
            Some("2.7.2")
        );

        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn website_version_json_falls_back_to_github_on_html_or_error_and_rejects_native_manifest() {
        assert!(parse_remote_version_manifest(b"<!doctype html><html><body>SPA</body></html>").is_err());
        assert!(parse_remote_version_manifest(br#"{"platforms":{"windows":{"latestVersion":"2.8.0"}}}"#).is_err());

        let mut requested = Vec::new();
        let res = fetch_version_manifest_from_urls(VERSION_MANIFEST_URLS, |url| {
            requested.push(url.to_string());
            if url.starts_with(OFFICIAL_VERSION_MANIFEST_URL) {
                Ok((Some("text/html; charset=utf-8".to_string()), b"<!doctype html><html></html>".to_vec()))
            } else {
                Ok((Some("application/json".to_string()), br#"{"version":"2.9.0"}"#.to_vec()))
            }
        })
        .expect("fallback should succeed");
        assert_eq!(parse_remote_version_manifest(&res).unwrap(), "2.9.0");
        assert_eq!(requested.len(), 2);
        assert!(requested[0].starts_with(OFFICIAL_VERSION_MANIFEST_URL));
        assert!(requested[1].starts_with(VERSION_MANIFEST_URL));

        let mut primary_only = Vec::new();
        let ok_primary = fetch_version_manifest_from_urls(VERSION_MANIFEST_URLS, |url| {
            primary_only.push(url.to_string());
            Ok((Some("application/json".to_string()), br#"{"version":"2.9.1"}"#.to_vec()))
        })
        .expect("primary should succeed");
        assert_eq!(parse_remote_version_manifest(&ok_primary).unwrap(), "2.9.1");
        assert_eq!(primary_only.len(), 1);
        assert!(primary_only[0].starts_with(OFFICIAL_VERSION_MANIFEST_URL));

        assert!(!build_static_github_fallback_urls("/favicon.svg").is_empty());
        assert!(build_static_github_fallback_urls("/assets/index-hash.js").is_empty());
        assert!(validate_artifact("/favicon.png", b"<!doctype html><html></html>").is_err());
        assert!(validate_artifact("/favicon.svg", b"<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>").is_ok());

        let with_query = build_cache_busted_version_url("https://nightcord.esahhk.xyz/version.json?channel=stable", 3);
        assert!(with_query.contains("?channel=stable&_nc_ts="));
        assert!(!with_query.contains("&?"));
        let without_query = build_cache_busted_version_url("https://nightcord.esahhk.xyz/version.json", 0);
        assert!(without_query.contains("/version.json?_nc_ts="));
    }

    #[test]
    fn stale_cdn_html_does_not_poison_cached_remote_version_and_resolves_relative_assets() {
        let tmp = std::env::temp_dir().join(format!("nc-rust-stale-{}", epoch_millis()));
        let _ = fs::remove_dir_all(&tmp);

        let initial = prepare_with_version_and_site_fetchers(
            &tmp,
            &mut |_| {},
            Some(&|| Ok(br#"{"version":"2.7.6"}"#.to_vec())),
            |p| mock_bundle_response(p, "/assets/index-111.js", "/assets/index-111.css", None),
        );
        assert_eq!(initial.status, SyncStatus::Updated);
        assert_eq!(
            initial.active.as_ref().unwrap().remote_version.as_deref(),
            Some("2.7.6")
        );

        let stale_hit = prepare_with_version_and_site_fetchers(
            &tmp,
            &mut |_| {},
            Some(&|| Ok(br#"{"version":"2.7.7.1"}"#.to_vec())),
            |p| mock_bundle_response(p, "/assets/index-111.js", "/assets/index-111.css", None),
        );
        assert_eq!(stale_hit.status, SyncStatus::UpdateFailed);
        assert_eq!(
            stale_hit.active.as_ref().unwrap().remote_version.as_deref(),
            Some("2.7.6")
        );

        let extracted = extract_assets_from_code(
            r#"@font-face{src:url("../fonts/nightcord.otf") format("opentype");}import"./chunk-xyz.js";"#,
            "/assets/css/main.css",
        );
        assert!(extracted.contains(&"/assets/fonts/nightcord.otf".to_string()));
        assert!(extracted.contains(&"/assets/css/chunk-xyz.js".to_string()));

        assert!(build_cache_busted_site_asset_url("/", 1).contains("_nc_ts="));
        assert!(!build_cache_busted_site_asset_url("/assets/index-abc12345.js", 1).contains("_nc_ts="));

        let _ = fs::remove_dir_all(&tmp);
    }
}
