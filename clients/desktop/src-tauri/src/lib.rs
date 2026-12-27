mod app_updater;
mod cache;

#[cfg(not(target_os = "windows"))]
mod linux_loopback {
    use crate::cache;
    use std::io::{BufRead, BufReader, Read, Write};
    use std::net::{TcpListener, TcpStream};
    use std::sync::{Arc, RwLock};
    use std::time::Duration;

    const PREFERRED_PORT: u16 = 25250;
    const MAX_HEADER_BYTES: usize = 32 * 1024;
    const MAX_REQ_BODY_BYTES: usize = 2 * 1024 * 1024;
    const MAX_API_RESP_BYTES: u64 = 4 * 1024 * 1024;

    pub fn start_server(
        shared_active: Arc<RwLock<Option<cache::ActiveBundle>>>,
    ) -> std::io::Result<u16> {
        let listener = TcpListener::bind(("127.0.0.1", PREFERRED_PORT))
            .or_else(|_| TcpListener::bind(("127.0.0.1", 0)))?;
        let port = listener.local_addr()?.port();

        std::thread::spawn(move || {
            let agent = ureq::AgentBuilder::new()
                .timeout_connect(Duration::from_secs(4))
                .timeout_read(Duration::from_secs(12))
                .redirects(0)
                .build();

            for stream in listener.incoming() {
                let Ok(stream) = stream else {
                    continue;
                };
                let active_ref = shared_active.clone();
                let agent_ref = agent.clone();
                std::thread::spawn(move || {
                    handle_connection(stream, &active_ref, &agent_ref);
                });
            }
        });

        Ok(port)
    }

    fn sanitize_header_value(raw: &str) -> String {
        raw.chars().filter(|c| *c != '\r' && *c != '\n').collect()
    }

    fn is_loopback_origin(raw: &str) -> bool {
        let lower = raw.trim().to_ascii_lowercase();
        lower.starts_with("http://127.0.0.1") || lower.starts_with("http://localhost")
    }

    fn write_response_with_headers(
        stream: &mut TcpStream,
        status: u16,
        reason: &str,
        content_type: &str,
        extra_headers: &[(String, String)],
        local_cache_headers: bool,
        body: &[u8],
        head_only: bool,
    ) {
        let mut header = format!(
            "HTTP/1.1 {status} {reason}\r\n\
             Content-Type: {content_type}\r\n\
             Content-Length: {}\r\n\
             X-Content-Type-Options: nosniff\r\n",
            body.len()
        );
        if local_cache_headers {
            header.push_str("Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n");
            header.push_str("Pragma: no-cache\r\n");
            header.push_str("Expires: 0\r\n");
            header.push_str("X-Nightcord-Cache: verified-local\r\n");
        }
        for (name, val) in extra_headers {
            let safe_name = sanitize_header_value(name);
            let safe_val = sanitize_header_value(val);
            if !safe_name.is_empty() && !safe_val.is_empty() {
                header.push_str(&format!("{safe_name}: {safe_val}\r\n"));
            }
        }
        header.push_str("Connection: close\r\n\r\n");
        let _ = stream.write_all(header.as_bytes());
        if !head_only && !body.is_empty() {
            let _ = stream.write_all(body);
        }
        let _ = stream.flush();
    }

    fn write_response(
        stream: &mut TcpStream,
        status: u16,
        reason: &str,
        content_type: &str,
        body: &[u8],
        head_only: bool,
    ) {
        write_response_with_headers(
            stream,
            status,
            reason,
            content_type,
            &[],
            true,
            body,
            head_only,
        );
    }

    fn handle_connection(
        stream: TcpStream,
        shared_active: &Arc<RwLock<Option<cache::ActiveBundle>>>,
        agent: &ureq::Agent,
    ) {
        let _ = stream.set_read_timeout(Some(Duration::from_secs(10)));
        let _ = stream.set_write_timeout(Some(Duration::from_secs(10)));

        let Ok(mut write_stream) = stream.try_clone() else {
            return;
        };
        let mut reader = BufReader::new(stream);

        let mut req_line = String::new();
        if reader.read_line(&mut req_line).unwrap_or(0) == 0 {
            return;
        }
        let mut parts = req_line.trim_end_matches(&['\r', '\n'][..]).split_whitespace();
        let Some(method) = parts.next().map(|m| m.to_ascii_uppercase()) else {
            write_response(&mut write_stream, 400, "Bad Request", "text/plain", b"Bad Request", false);
            return;
        };
        let Some(target) = parts.next() else {
            write_response(&mut write_stream, 400, "Bad Request", "text/plain", b"Bad Request", false);
            return;
        };
        if !target.starts_with('/') {
            write_response(&mut write_stream, 400, "Bad Request", "text/plain", b"Bad Request", false);
            return;
        }

        let mut total_hdr_bytes = req_line.len();
        let mut content_length: usize = 0;
        let mut is_chunked = false;
        let mut req_content_type: Option<String> = None;
        let mut req_accept: Option<String> = None;
        let mut req_user_agent: Option<String> = None;
        let mut req_cookie: Option<String> = None;
        let mut req_authorization: Option<String> = None;
        let mut req_accept_language: Option<String> = None;
        let mut req_origin: Option<String> = None;
        let mut req_referer: Option<String> = None;

        loop {
            let mut line = String::new();
            let n = reader.read_line(&mut line).unwrap_or(0);
            if n == 0 {
                break;
            }
            total_hdr_bytes += n;
            if total_hdr_bytes > MAX_HEADER_BYTES {
                write_response(
                    &mut write_stream,
                    431,
                    "Request Header Fields Too Large",
                    "text/plain",
                    b"Headers too large",
                    false,
                );
                return;
            }
            let trimmed = line.trim_end_matches(&['\r', '\n'][..]);
            if trimmed.is_empty() {
                break;
            }
            if let Some((k, v)) = trimmed.split_once(':') {
                let key_lower = k.trim().to_ascii_lowercase();
                let val = v.trim();
                match key_lower.as_str() {
                    "content-length" => content_length = val.parse::<usize>().unwrap_or(0),
                    "transfer-encoding" => {
                        if val.to_ascii_lowercase().contains("chunked") {
                            is_chunked = true;
                        }
                    }
                    "content-type" => req_content_type = Some(val.to_string()),
                    "accept" => req_accept = Some(val.to_string()),
                    "user-agent" => req_user_agent = Some(val.to_string()),
                    "cookie" => req_cookie = Some(val.to_string()),
                    "authorization" => req_authorization = Some(val.to_string()),
                    "accept-language" => req_accept_language = Some(val.to_string()),
                    "origin" => req_origin = Some(val.to_string()),
                    "referer" => req_referer = Some(val.to_string()),
                    _ => {}
                }
            }
        }

        if is_chunked {
            write_response(
                &mut write_stream,
                501,
                "Not Implemented",
                "text/plain",
                b"Chunked request body not supported",
                false,
            );
            return;
        }

        if content_length > MAX_REQ_BODY_BYTES {
            write_response(
                &mut write_stream,
                413,
                "Payload Too Large",
                "text/plain",
                b"Payload Too Large",
                false,
            );
            return;
        }

        let mut req_body = Vec::new();
        if content_length > 0 {
            req_body.resize(content_length, 0);
            if reader.read_exact(&mut req_body).is_err() {
                write_response(&mut write_stream, 400, "Bad Request", "text/plain", b"Incomplete body", false);
                return;
            }
        }

        fn is_read_only_upstream_manifest_path(path: &str) -> bool {
            matches!(
                path,
                "/version.json"
                    | "/app/version.json"
                    | "/app/update.json"
                    | "/app/releases/catalog.json"
            )
        }

        let path_only = target.split('?').next().unwrap_or("/");
        if path_only == "/api"
            || path_only.starts_with("/api/")
            || (is_read_only_upstream_manifest_path(path_only)
                && (method == "GET" || method == "HEAD"))
        {
            if !matches!(
                method.as_str(),
                "GET" | "HEAD" | "POST" | "PUT" | "PATCH" | "DELETE" | "OPTIONS"
            ) {
                write_response(
                    &mut write_stream,
                    405,
                    "Method Not Allowed",
                    "text/plain",
                    b"Method Not Allowed",
                    false,
                );
                return;
            }
            let upstream_url = format!("{}{}", cache::TRUSTED_ORIGIN, target);
            let mut req = agent
                .request(&method, &upstream_url)
                .set("Cache-Control", "no-cache");
            if let Some(ref ct) = req_content_type {
                req = req.set("Content-Type", ct);
            }
            if let Some(ref acc) = req_accept {
                req = req.set("Accept", acc);
            }
            if let Some(ref ua) = req_user_agent {
                req = req.set("User-Agent", ua);
            }
            if let Some(ref cookie) = req_cookie {
                req = req.set("Cookie", cookie);
            }
            if let Some(ref auth) = req_authorization {
                req = req.set("Authorization", auth);
            }
            if let Some(ref lang) = req_accept_language {
                req = req.set("Accept-Language", lang);
            }
            if let Some(ref origin) = req_origin {
                if !is_loopback_origin(origin) {
                    req = req.set("Origin", origin);
                }
            }
            if let Some(ref referer) = req_referer {
                if !is_loopback_origin(referer) {
                    req = req.set("Referer", referer);
                }
            }
            let upstream_result = if !req_body.is_empty() {
                req.send_bytes(&req_body)
            } else {
                req.call()
            };
            match upstream_result {
                Ok(resp) | Err(ureq::Error::Status(_, resp)) => {
                    let status = resp.status();
                    let status_text = sanitize_header_value(resp.status_text());
                    let safe_reason = if status_text.is_empty() {
                        "OK".to_string()
                    } else {
                        status_text
                    };
                    let resp_ct = sanitize_header_value(
                        resp.header("Content-Type")
                            .unwrap_or("application/json; charset=utf-8"),
                    );
                    let mut extra_headers: Vec<(String, String)> = Vec::new();
                    for header_name in [
                        "Cache-Control",
                        "Set-Cookie",
                        "Vary",
                        "ETag",
                        "Location",
                        "Content-Disposition",
                        "Access-Control-Allow-Origin",
                        "Access-Control-Allow-Methods",
                        "Access-Control-Allow-Headers",
                        "Access-Control-Allow-Credentials",
                    ] {
                        for val in resp.all(header_name) {
                            let safe_val = sanitize_header_value(val);
                            if !safe_val.is_empty() {
                                extra_headers.push((header_name.to_string(), safe_val));
                            }
                        }
                    }
                    let mut resp_body = Vec::new();
                    let _ = resp
                        .into_reader()
                        .take(MAX_API_RESP_BYTES)
                        .read_to_end(&mut resp_body);
                    write_response_with_headers(
                        &mut write_stream,
                        status,
                        &safe_reason,
                        &resp_ct,
                        &extra_headers,
                        false,
                        &resp_body,
                        method == "HEAD",
                    );
                }
                Err(ureq::Error::Transport(err)) => {
                    eprintln!("[nightcord-loopback] /api proxy transport error ({target}): {err}");
                    write_response(
                        &mut write_stream,
                        503,
                        "Service Unavailable",
                        "application/json; charset=utf-8",
                        br#"{"offline":true}"#,
                        method == "HEAD",
                    );
                }
            }
            return;
        }

        if method != "GET" && method != "HEAD" {
            write_response(
                &mut write_stream,
                405,
                "Method Not Allowed",
                "text/plain",
                b"Method Not Allowed",
                false,
            );
            return;
        }

        let maybe_active = shared_active.read().ok().and_then(|g| g.clone());
        let Some(active) = maybe_active else {
            write_response(
                &mut write_stream,
                503,
                "Service Unavailable",
                "text/plain",
                b"Offline cache not ready",
                method == "HEAD",
            );
            return;
        };

        let synthetic_url = format!("{}{}", cache::TRUSTED_ORIGIN, path_only);
        if let Some((bytes, content_type)) = cache::resolve_cached_file(&active, &synthetic_url) {
            write_response(
                &mut write_stream,
                200,
                "OK",
                content_type,
                &bytes,
                method == "HEAD",
            );
        } else {
            write_response(
                &mut write_stream,
                404,
                "Not Found",
                "text/plain",
                b"Not Found",
                method == "HEAD",
            );
        }
    }
}

use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, RwLock,
};
use tauri::{
    webview::{
        Color, DownloadEvent, NewWindowResponse, PermissionKind, PermissionResponse, WebviewWindow,
        WebviewWindowBuilder,
    },
    Manager, Theme, WebviewUrl,
};
use url::Url;

const TRUSTED_HOST: &str = cache::TRUSTED_HOST;

fn is_trusted_nightcord_url(url: &Url) -> bool {
    url.scheme().eq_ignore_ascii_case("https")
        && url
            .host_str()
            .map(|h| h.eq_ignore_ascii_case(TRUSTED_HOST))
            .unwrap_or(false)
        && matches!(url.port(), None | Some(443))
}

fn is_loopback_bundle_url(url: &Url, loopback_port: u16) -> bool {
    loopback_port > 0
        && url.scheme().eq_ignore_ascii_case("http")
        && url.host_str() == Some("127.0.0.1")
        && url.port() == Some(loopback_port)
}

fn is_local_bootstrap_url(url: &Url) -> bool {
    let is_tauri_scheme = url.scheme().eq_ignore_ascii_case("tauri")
        || url.scheme().eq_ignore_ascii_case("http")
        || url.scheme().eq_ignore_ascii_case("https");
    let is_localhost = url
        .host_str()
        .map(|h| h.eq_ignore_ascii_case("tauri.localhost") || h.eq_ignore_ascii_case("localhost"))
        .unwrap_or(false);
    is_tauri_scheme && is_localhost && (url.path() == "/" || url.path() == "/index.html")
}

fn is_external_browser_url(url: &Url, loopback_port: u16) -> bool {
    matches!(url.scheme().to_ascii_lowercase().as_str(), "https" | "http" | "mailto")
        && !is_trusted_nightcord_url(url)
        && !is_loopback_bundle_url(url, loopback_port)
        && !is_local_bootstrap_url(url)
}

fn is_external_download_or_manifest_path(path: &str) -> bool {
    let lower = path.to_ascii_lowercase();
    if lower == "/app"
        || lower.starts_with("/app/")
        || lower == "/version.json"
        || lower == "/app/version.json"
        || lower == "/app/update.json"
    {
        return true;
    }
    [
        ".apk", ".aab", ".exe", ".msi", ".ipa", ".tar.gz", ".tgz", ".zip", ".dmg", ".deb", ".rpm",
        ".appimage",
    ]
    .iter()
    .any(|ext| lower.ends_with(ext))
}

fn resolve_external_nightcord_target(url: &Url, loopback_port: u16) -> Option<String> {
    if is_loopback_bundle_url(url, loopback_port) {
        if is_external_download_or_manifest_path(url.path()) {
            let mut out = format!("{}{}", cache::TRUSTED_ORIGIN, url.path());
            if let Some(q) = url.query() {
                out.push('?');
                out.push_str(q);
            }
            return Some(out);
        }
        return None;
    }
    if is_trusted_nightcord_url(url) {
        if is_external_download_or_manifest_path(url.path()) {
            return Some(url.as_str().to_string());
        }
        return None;
    }
    if is_external_browser_url(url, loopback_port) {
        return Some(url.as_str().to_string());
    }
    None
}

fn sanitize_export_filename(raw: &str) -> std::ffi::OsString {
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
        std::ffi::OsString::from("nightcord-export")
    } else {
        std::ffi::OsString::from(trimmed)
    }
}

fn push_boot_progress(window: &WebviewWindow, progress: cache::SyncProgress) {
    if let Ok(cur) = window.url() {
        if is_local_bootstrap_url(&cur) {
            if let (Ok(json_status), Ok(json_progress)) =
                (serde_json::to_string(&progress.status), serde_json::to_string(&progress))
            {
                let _ = window.eval(&format!(
                    "window.__ncSetBootStatus && window.__ncSetBootStatus({json_status}, {json_progress});"
                ));
            }
        }
    }
}

fn spawn_cache_sync(
    window: WebviewWindow,
    cache_root: std::path::PathBuf,
    shared_active: Arc<RwLock<Option<cache::ActiveBundle>>>,
    sync_in_flight: Arc<AtomicBool>,
    loopback_port: u16,
) {
    if sync_in_flight
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return;
    }

    std::thread::spawn(move || {
        // When triggered from live app via win.navigate(boot_url), give the WebView a moment to settle on index.html.
        for _ in 0..8 {
            if window.url().map(|u| is_local_bootstrap_url(&u)).unwrap_or(false) {
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(35));
        }
        push_boot_progress(
            &window,
            cache::SyncProgress {
                status: cache::SyncStatus::Checking,
                completed: 0,
                total: 0,
                percent: -1,
                remote_version: None,
            },
        );
        let outcome = cache::prepare_on_launch_with_progress(&cache_root, |progress| {
            push_boot_progress(&window, progress);
        });

        if let Some(active) = outcome.active {
            if let Ok(mut guard) = shared_active.write() {
                *guard = Some(active);
            }
            let pause_ms = if outcome.status == cache::SyncStatus::UsingLocal {
                120
            } else {
                450
            };
            std::thread::sleep(std::time::Duration::from_millis(pause_ms));
            let cache_bust_q = if outcome.status == cache::SyncStatus::Updated {
                let ts = std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .map(|d| d.as_millis())
                    .unwrap_or(0);
                format!("?_nc_boot={ts}")
            } else {
                String::new()
            };
            #[cfg(target_os = "windows")]
            let target_str = format!("{}/{cache_bust_q}", cache::TRUSTED_ORIGIN);
            #[cfg(not(target_os = "windows"))]
            let target_str = if loopback_port > 0 {
                format!("http://127.0.0.1:{loopback_port}/{cache_bust_q}")
            } else {
                format!("{}/{cache_bust_q}", cache::TRUSTED_ORIGIN)
            };
            if let Ok(target) = Url::parse(&target_str) {
                let _ = window.navigate(target);
            }
        }

        sync_in_flight.store(false, Ordering::SeqCst);
    });
}

fn push_updater_progress(
    window: &WebviewWindow,
    phase: &str,
    percent: u32,
    message: &str,
) {
    let payload = serde_json::json!({
        "phase": phase,
        "percent": percent,
        "message": message,
    });
    if let Ok(json_str) = serde_json::to_string(&payload) {
        let _ = window.eval(&format!(
            "window.__ncUpdateProgress && window.__ncUpdateProgress({json_str});"
        ));
    }
}

fn is_local_updater_url(url: &Url) -> bool {
    let is_tauri_scheme = url.scheme().eq_ignore_ascii_case("tauri")
        || url.scheme().eq_ignore_ascii_case("http")
        || url.scheme().eq_ignore_ascii_case("https");
    let is_localhost = url
        .host_str()
        .map(|h| h.eq_ignore_ascii_case("tauri.localhost") || h.eq_ignore_ascii_case("localhost"))
        .unwrap_or(false);
    is_tauri_scheme && is_localhost && url.path() == "/update.html"
}

fn present_app_update_window(
    app_handle: tauri::AppHandle,
    update: app_updater::AvailableAppUpdate,
    diag_dir: std::path::PathBuf,
) {
    if app_handle.get_webview_window("updater").is_some() {
        return;
    }
    if update.mandatory {
        if let Some(main_win) = app_handle.get_webview_window("main") {
            let _ = main_win.hide();
        }
    }

    let payload_json = serde_json::to_string(&update).unwrap_or_else(|_| "{}".to_string());
    let downloading = Arc::new(AtomicBool::new(false));
    let completed_install_launch = Arc::new(AtomicBool::new(false));
    let mandatory = update.mandatory;

    let app_for_nav = app_handle.clone();
    let app_for_close = app_handle.clone();
    let dl_for_nav = downloading.clone();
    let launch_for_close = completed_install_launch.clone();
    let launch_for_nav = completed_install_launch.clone();
    let update_for_nav = update.clone();
    let diag_for_nav = diag_dir.clone();

    let builder = WebviewWindowBuilder::new(
        &app_handle,
        "updater",
        WebviewUrl::App("update.html".into()),
    )
    .title("Nightcord 更新")
    .inner_size(480.0, 560.0)
    .min_inner_size(400.0, 440.0)
    .resizable(true)
    .decorations(true)
    .theme(Some(Theme::Dark))
    .background_color(Color(0x3E, 0x36, 0x5B, 0xFF))
    .center()
    .on_navigation(move |url| {
        if !is_local_updater_url(url) {
            return false;
        }
        let Some(query) = url.query() else {
            return true;
        };
        if query.contains("nc_action=ready") {
            if let Some(upd_win) = app_for_nav.get_webview_window("updater") {
                let _ = upd_win.eval(&format!(
                    "window.__ncInitAppUpdate && window.__ncInitAppUpdate({payload_json});"
                ));
            }
            return false;
        }
        if query.contains("nc_action=later") {
            if !mandatory {
                if let Some(upd_win) = app_for_nav.get_webview_window("updater") {
                    let _ = upd_win.close();
                }
            }
            return false;
        }
        if query.contains("nc_action=start") {
            if dl_for_nav
                .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
                .is_err()
            {
                return false;
            }
            let app_bg = app_for_nav.clone();
            let dl_flag = dl_for_nav.clone();
            let launched_flag = launch_for_nav.clone();
            let upd_info = update_for_nav.clone();
            let diag_bg = diag_for_nav.clone();

            std::thread::spawn(move || {
                let is_windows = upd_info.platform == "windows";
                let dest_dir = if is_windows {
                    app_bg
                        .path()
                        .app_local_data_dir()
                        .unwrap_or_else(|_| std::env::temp_dir())
                        .join("app-updates")
                } else {
                    app_bg
                        .path()
                        .download_dir()
                        .or_else(|_| {
                            app_bg
                                .path()
                                .app_local_data_dir()
                                .map(|d| d.join("app-updates"))
                        })
                        .unwrap_or_else(|_| std::env::temp_dir())
                };
                let res = app_updater::download_and_verify_installer(
                    &upd_info,
                    &dest_dir,
                    &diag_bg,
                    |phase, pct, msg| {
                        if let Some(upd_win) = app_bg.get_webview_window("updater") {
                            push_updater_progress(&upd_win, phase, pct, msg);
                        }
                    },
                );

                match res {
                    Ok(installer_path) => {
                        if let Err(reason) =
                            app_updater::verify_file_sha256(&installer_path, &upd_info.sha256)
                        {
                            let _ = std::fs::remove_file(&installer_path);
                            let msg = format!("安装前复检 SHA-256 失败，已清理损坏安装包：{reason}");
                            app_updater::record_updater_diagnostic(
                                &diag_bg,
                                "APP_UPDATE_SHA256_MISMATCH",
                                "ERROR",
                                &msg,
                            );
                            if let Some(upd_win) = app_bg.get_webview_window("updater") {
                                push_updater_progress(&upd_win, "error", 0, &msg);
                            }
                            dl_flag.store(false, Ordering::SeqCst);
                            return;
                        }
                        if !is_windows {
                            launched_flag.store(true, Ordering::SeqCst);
                            let open_target = installer_path
                                .parent()
                                .unwrap_or(installer_path.as_path());
                            let _ = open::that_detached(open_target);
                            let msg = format!(
                                "已完成 SHA-256 校验，安装包已保存至：{}",
                                installer_path.display()
                            );
                            if let Some(upd_win) = app_bg.get_webview_window("updater") {
                                push_updater_progress(&upd_win, "launching", 100, &msg);
                            }
                            dl_flag.store(false, Ordering::SeqCst);
                            return;
                        }
                        match std::process::Command::new(&installer_path).spawn() {
                            Ok(_) => {
                                launched_flag.store(true, Ordering::SeqCst);
                                std::thread::sleep(std::time::Duration::from_millis(350));
                                app_bg.exit(0);
                            }
                            Err(err) => {
                                let _ = std::fs::remove_file(&installer_path);
                                let msg = format!("无法启动安装程序（请重试更新，旧版本保持不变）: {err}");
                                app_updater::record_updater_diagnostic(
                                    &diag_bg,
                                    "APP_UPDATE_INSTALL_FAILED",
                                    "ERROR",
                                    &msg,
                                );
                                if let Some(upd_win) = app_bg.get_webview_window("updater") {
                                    push_updater_progress(&upd_win, "error", 0, &msg);
                                }
                            }
                        }
                    }
                    Err(err_msg) => {
                        if let Some(upd_win) = app_bg.get_webview_window("updater") {
                            push_updater_progress(&upd_win, "error", 0, &err_msg);
                        }
                    }
                }
                dl_flag.store(false, Ordering::SeqCst);
            });
            return false;
        }
        true
    });

    if let Ok(upd_win) = builder.build() {
        upd_win.on_window_event(move |event| {
            if let tauri::WindowEvent::CloseRequested { .. } = event {
                if mandatory && !launch_for_close.load(Ordering::SeqCst) {
                    app_for_close.exit(0);
                }
            }
        });
        let _ = upd_win.show();
        let _ = upd_win.set_focus();
    }
}

fn spawn_app_update_check_once(
    app_handle: tauri::AppHandle,
    diag_dir: std::path::PathBuf,
    checked_once: Arc<AtomicBool>,
) {
    if checked_once
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return;
    }
    let current_ver = app_handle.package_info().version.to_string();
    let platform = app_updater::current_platform_key().to_string();
    std::thread::spawn(move || {
        if let Some(update) = app_updater::check_for_app_update(&current_ver, &platform, &diag_dir) {
            let app_ui = app_handle.clone();
            let diag_ui = diag_dir.clone();
            let _ = app_handle.run_on_main_thread(move || {
                present_app_update_window(app_ui, update, diag_ui);
            });
        }
    });
}

#[cfg(target_os = "windows")]
fn attach_webview2_offline_interceptor(
    window: &WebviewWindow,
    shared_active: Arc<RwLock<Option<cache::ActiveBundle>>>,
) -> tauri::Result<()> {
    use webview2_com::{take_pwstr, Microsoft::Web::WebView2::Win32::*, WebResourceRequestedEventHandler};
    use windows::{
        core::{HSTRING, Interface, PWSTR},
        Win32::UI::Shell::SHCreateMemStream,
    };

    window.with_webview(move |platform_webview| unsafe {
        let controller = platform_webview.controller();
        let env = platform_webview.environment();
        let Ok(core_webview) = controller.CoreWebView2() else {
            return;
        };

        let filter = HSTRING::from(format!("{}/*", cache::TRUSTED_ORIGIN));
        let filter_ok = match core_webview.cast::<ICoreWebView2_22>() {
            Ok(webview22) => webview22
                .AddWebResourceRequestedFilterWithRequestSourceKinds(
                    &filter,
                    COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL,
                    COREWEBVIEW2_WEB_RESOURCE_REQUEST_SOURCE_KINDS_ALL,
                )
                .is_ok(),
            Err(_) => core_webview
                .AddWebResourceRequestedFilter(&filter, COREWEBVIEW2_WEB_RESOURCE_CONTEXT_ALL)
                .is_ok(),
        };
        if !filter_ok {
            return;
        }

        let mut token: i64 = 0;
        let handler = WebResourceRequestedEventHandler::create(Box::new(move |_, args| {
            let Some(args) = args else {
                return Ok(());
            };
            let request = args.Request()?;

            let mut method_pwstr = PWSTR::null();
            request.Method(&mut method_pwstr)?;
            let method = take_pwstr(method_pwstr);
            if !method.eq_ignore_ascii_case("GET") && !method.eq_ignore_ascii_case("HEAD") {
                return Ok(());
            }

            let mut uri_pwstr = PWSTR::null();
            request.Uri(&mut uri_pwstr)?;
            let uri = take_pwstr(uri_pwstr);

            let maybe_active = shared_active.read().ok().and_then(|guard| guard.clone());
            let Some(active) = maybe_active else {
                return Ok(());
            };

            if let Some((bytes, content_type)) = cache::resolve_cached_file(&active, &uri) {
                let headers = HSTRING::from(format!(
                    "Content-Type: {content_type}\r\nCache-Control: no-store, no-cache, must-revalidate, max-age=0\r\nPragma: no-cache\r\nExpires: 0\r\nX-Nightcord-Cache: verified-local"
                ));
                let stream = if method.eq_ignore_ascii_case("HEAD") || bytes.is_empty() {
                    None
                } else {
                    SHCreateMemStream(Some(&bytes))
                };
                if let Ok(response) = env.CreateWebResourceResponse(
                    stream.as_ref(),
                    200,
                    &HSTRING::from("OK"),
                    &headers,
                ) {
                    let _ = args.SetResponse(&response);
                }
            }

            Ok(())
        }));

        let _ = core_webview.add_WebResourceRequested(&handler, &mut token);
    })
}

#[cfg(not(target_os = "windows"))]
fn attach_webview2_offline_interceptor(
    _window: &WebviewWindow,
    _shared_active: Arc<RwLock<Option<cache::ActiveBundle>>>,
) -> tauri::Result<()> {
    Ok(())
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .setup(|app| {
            let local_data_dir = app.path().app_local_data_dir()?;
            let cache_root = local_data_dir.join("webcache");
            let diag_dir = local_data_dir.join("diagnostics");
            let shared_active: Arc<RwLock<Option<cache::ActiveBundle>>> = Arc::new(RwLock::new(None));
            let sync_in_flight = Arc::new(AtomicBool::new(false));
            let app_update_checked_once = Arc::new(AtomicBool::new(false));

            #[cfg(not(target_os = "windows"))]
            let loopback_port = linux_loopback::start_server(shared_active.clone()).unwrap_or(0);
            #[cfg(target_os = "windows")]
            let loopback_port: u16 = 0;

            let app_handle_nav = app.handle().clone();
            let app_handle_dl = app.handle().clone();
            let cache_root_nav = cache_root.clone();
            let shared_active_nav = shared_active.clone();
            let sync_flag_nav = sync_in_flight.clone();

            let bootstrap_url: Arc<RwLock<Option<Url>>> = Arc::new(RwLock::new(None));
            let bootstrap_url_nav = bootstrap_url.clone();
            let bootstrap_url_init = bootstrap_url.clone();

            let web_sync_shim_js = r#"(function(){
  if(window.__ncDesktopWebSyncShimInstalled){return;}
  var host=(window.location&&window.location.hostname||'').toLowerCase();
  if(host!=='nightcord.esahhk.xyz'&&host!=='127.0.0.1'){return;}
  window.__ncDesktopWebSyncShimInstalled=true;
  function installDesktopLayoutCompat(){
    try{
      if(document.getElementById('nc-desktop-layout-compat')){return;}
      var st=document.createElement('style');
      st.id='nc-desktop-layout-compat';
      st.textContent=
        '[role="dialog"]>form,[role="dialog"]>div{max-height:calc(var(--nc-app-height,100vh) - 24px)!important;}'+
        '[data-testid="stage-guide-modal"]>div{display:flex!important;flex-direction:column!important;overflow-y:auto!important;}'+
        '[role="dialog"] .overflow-y-auto,[role="dialog"] .nc-scroll{min-height:0!important;overscroll-behavior:contain;}';
      (document.head||document.documentElement).appendChild(st);
    }catch(e){}
  }
  function updateDesktopAppHeight(){
    try{
      var h=(window.visualViewport&&window.visualViewport.height)||window.innerHeight;
      if(h&&h>0){document.documentElement.style.setProperty('--nc-app-height',h+'px');}
    }catch(e){}
  }
  if(document.readyState==='loading'){
    document.addEventListener('DOMContentLoaded',function(){
      installDesktopLayoutCompat();
      updateDesktopAppHeight();
    },{once:true});
  }else{
    installDesktopLayoutCompat();
    updateDesktopAppHeight();
  }
  window.addEventListener('resize',updateDesktopAppHeight,{passive:true});
  if(window.visualViewport&&window.visualViewport.addEventListener){
    window.visualViewport.addEventListener('resize',updateDesktopAppHeight,{passive:true});
  }
  document.addEventListener('click',function(ev){
    try{
      var btn=ev.target&&ev.target.closest?ev.target.closest('button[data-action="dropdown-version-upgrade"]'):null;
      if(!btn){return;}
      var now=Date.now();
      if(window.__ncLastWebSyncAt&&(now-window.__ncLastWebSyncAt)<1000){
        ev.preventDefault();
        ev.stopPropagation();
        if(typeof ev.stopImmediatePropagation==='function'){ev.stopImmediatePropagation();}
        return;
      }
      window.__ncLastWebSyncAt=now;
      ev.preventDefault();
      ev.stopPropagation();
      if(typeof ev.stopImmediatePropagation==='function'){ev.stopImmediatePropagation();}
      window.location.href=window.location.origin+'/?__nc_sync_web='+now;
    }catch(e){}
  },true);
})();"#;

            let window = WebviewWindowBuilder::new(
                app,
                "main",
                WebviewUrl::App("index.html".into()),
            )
            .title("Nightcord")
            .inner_size(1220.0, 820.0)
            .min_inner_size(390.0, 640.0)
            .resizable(true)
            .decorations(true)
            .theme(Some(Theme::Dark))
            .background_color(Color(0x3E, 0x36, 0x5B, 0xFF))
            .initialization_script(web_sync_shim_js)
            .on_navigation(move |url| {
                if is_local_bootstrap_url(url) {
                    if let Ok(mut saved) = bootstrap_url_nav.write() {
                        if saved.is_none() {
                            let mut clean = url.clone();
                            clean.set_query(None);
                            clean.set_fragment(None);
                            *saved = Some(clean);
                        }
                    }
                    if url.query().map(|q| q.contains("nc_retry=")).unwrap_or(false) {
                        if let Some(win) = app_handle_nav.get_webview_window("main") {
                            spawn_cache_sync(
                                win,
                                cache_root_nav.clone(),
                                shared_active_nav.clone(),
                                sync_flag_nav.clone(),
                                loopback_port,
                            );
                        }
                        return false;
                    }
                    return true;
                }
                if let Some(external_url) = resolve_external_nightcord_target(url, loopback_port) {
                    let _ = open::that_detached(external_url);
                    return false;
                }
                if is_trusted_nightcord_url(url) || is_loopback_bundle_url(url, loopback_port) {
                    if url.query().map(|q| q.contains("__nc_sync_web=")).unwrap_or(false) {
                        if !sync_flag_nav.load(Ordering::SeqCst) {
                            if let Some(win) = app_handle_nav.get_webview_window("main") {
                                #[cfg(target_os = "windows")]
                                let fallback_boot = "http://tauri.localhost/index.html";
                                #[cfg(not(target_os = "windows"))]
                                let fallback_boot = "tauri://localhost/index.html";
                                let boot_target = bootstrap_url_nav
                                    .read()
                                    .ok()
                                    .and_then(|g| g.clone())
                                    .or_else(|| Url::parse(fallback_boot).ok());
                                if let Some(target) = boot_target {
                                    let _ = win.navigate(target);
                                }
                                spawn_cache_sync(
                                    win,
                                    cache_root_nav.clone(),
                                    shared_active_nav.clone(),
                                    sync_flag_nav.clone(),
                                    loopback_port,
                                );
                            }
                        }
                        return false;
                    }
                    return shared_active_nav
                        .read()
                        .map(|g| g.is_some())
                        .unwrap_or(false);
                }
                if url.scheme().eq_ignore_ascii_case("blob")
                    || url.as_str() == "about:blank"
                    || url.as_str() == "about:srcdoc"
                {
                    return true;
                }
                if url.scheme().eq_ignore_ascii_case("http")
                    && url
                        .host_str()
                        .map(|h| h.eq_ignore_ascii_case(TRUSTED_HOST))
                        .unwrap_or(false)
                {
                    return false;
                }
                if is_external_browser_url(url, loopback_port) {
                    let _ = open::that_detached(url.as_str());
                }
                false
            })
            .on_new_window(move |url, _features| {
                if let Some(external_url) = resolve_external_nightcord_target(&url, loopback_port) {
                    let _ = open::that_detached(external_url);
                }
                NewWindowResponse::Deny
            })
            .on_download(move |_webview, event| match event {
                DownloadEvent::Requested { url, destination } => {
                    if let Some(external_url) = resolve_external_nightcord_target(&url, loopback_port) {
                        let _ = open::that_detached(external_url);
                        return false;
                    }
                    let allowed = url.scheme().eq_ignore_ascii_case("blob")
                        || url.scheme().eq_ignore_ascii_case("data")
                        || is_trusted_nightcord_url(&url)
                        || is_loopback_bundle_url(&url, loopback_port);
                    if !allowed {
                        return false;
                    }
                    let raw_name = destination
                        .file_name()
                        .and_then(|n| n.to_str())
                        .unwrap_or("nightcord-export");
                    let safe_file_name = sanitize_export_filename(raw_name);
                    if !destination.is_absolute() {
                        if let Ok(dl_dir) = app_handle_dl.path().download_dir() {
                            *destination = dl_dir.join(safe_file_name);
                        }
                    } else if let Some(parent) = destination.parent() {
                        *destination = parent.join(safe_file_name);
                    }
                    if let Some(parent) = destination.parent() {
                        let _ = std::fs::create_dir_all(parent);
                    }
                    true
                }
                DownloadEvent::Finished { .. } => true,
                _ => true,
            })
            .on_permission_request(move |webview, kind| {
                let trusted = webview
                    .url()
                    .map(|u| is_trusted_nightcord_url(&u) || is_loopback_bundle_url(&u, loopback_port))
                    .unwrap_or(false);
                if !trusted {
                    return PermissionResponse::Deny;
                }
                match kind {
                    PermissionKind::Microphone => PermissionResponse::Allow,
                    _ => PermissionResponse::Deny,
                }
            })
            .build()?;

            attach_webview2_offline_interceptor(&window, shared_active.clone())?;
            if let Ok(cur_url) = window.url() {
                if is_local_bootstrap_url(&cur_url) {
                    if let Ok(mut saved) = bootstrap_url_init.write() {
                        if saved.is_none() {
                            let mut clean = cur_url;
                            clean.set_query(None);
                            clean.set_fragment(None);
                            *saved = Some(clean);
                        }
                    }
                }
            }
            let _ = window.show();
            spawn_app_update_check_once(
                app.handle().clone(),
                diag_dir,
                app_update_checked_once,
            );
            spawn_cache_sync(window, cache_root, shared_active, sync_in_flight, loopback_port);
            Ok(())
        })
        .run(tauri::generate_context!())
        .expect("error while running Nightcord desktop application");
}
