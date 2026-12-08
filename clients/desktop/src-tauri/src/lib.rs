mod cache;

use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, RwLock,
};
use tauri::{
    webview::{Color, DownloadEvent, NewWindowResponse, WebviewWindow, WebviewWindowBuilder},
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

fn is_external_browser_url(url: &Url) -> bool {
    matches!(url.scheme().to_ascii_lowercase().as_str(), "https" | "http" | "mailto")
        && !is_trusted_nightcord_url(url)
        && !is_local_bootstrap_url(url)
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
) {
    if sync_in_flight
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return;
    }

    push_boot_progress(
        &window,
        cache::SyncProgress {
            status: cache::SyncStatus::Checking,
            completed: 0,
            total: 0,
            percent: -1,
        },
    );

    std::thread::spawn(move || {
        let outcome = cache::prepare_on_launch_with_progress(&cache_root, |progress| {
            push_boot_progress(&window, progress);
        });

        if let Some(active) = outcome.active {
            if let Ok(mut guard) = shared_active.write() {
                *guard = Some(active);
            }
            let pause_ms = if outcome.status == cache::SyncStatus::UsingLocal {
                150
            } else {
                600
            };
            std::thread::sleep(std::time::Duration::from_millis(pause_ms));
            if let Ok(target) = Url::parse(&format!("{}/", cache::TRUSTED_ORIGIN)) {
                let _ = window.navigate(target);
            }
        }

        sync_in_flight.store(false, Ordering::SeqCst);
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
                    "Content-Type: {content_type}\r\nCache-Control: no-store\r\nX-Nightcord-Cache: verified-local"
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
            let cache_root = app.path().app_local_data_dir()?.join("webcache");
            let shared_active: Arc<RwLock<Option<cache::ActiveBundle>>> = Arc::new(RwLock::new(None));
            let sync_in_flight = Arc::new(AtomicBool::new(false));

            let app_handle_nav = app.handle().clone();
            let cache_root_nav = cache_root.clone();
            let shared_active_nav = shared_active.clone();
            let sync_flag_nav = sync_in_flight.clone();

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
            .on_navigation(move |url| {
                if is_local_bootstrap_url(url) {
                    if url.query().map(|q| q.contains("nc_retry=")).unwrap_or(false) {
                        if let Some(win) = app_handle_nav.get_webview_window("main") {
                            spawn_cache_sync(
                                win,
                                cache_root_nav.clone(),
                                shared_active_nav.clone(),
                                sync_flag_nav.clone(),
                            );
                        }
                        return false;
                    }
                    return true;
                }
                if is_trusted_nightcord_url(url) {
                    return shared_active_nav
                        .read()
                        .map(|g| g.is_some())
                        .unwrap_or(false);
                }
                if url.scheme().eq_ignore_ascii_case("blob") || url.as_str() == "about:blank" {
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
                if is_external_browser_url(url) {
                    let _ = open::that_detached(url.as_str());
                }
                false
            })
            .on_new_window(|url, _features| {
                if is_external_browser_url(&url) {
                    let _ = open::that_detached(url.as_str());
                }
                NewWindowResponse::Deny
            })
            .on_download(|_webview, event| match event {
                DownloadEvent::Requested { url, .. } => {
                    url.scheme().eq_ignore_ascii_case("blob")
                        || url.scheme().eq_ignore_ascii_case("data")
                        || is_trusted_nightcord_url(&url)
                }
                DownloadEvent::Finished { .. } => true,
                _ => true,
            })
            .build()?;

            attach_webview2_offline_interceptor(&window, shared_active.clone())?;
            let _ = window.show();
            spawn_cache_sync(window, cache_root, shared_active, sync_in_flight);
            Ok(())
        })
        .run(tauri::generate_context!())
        .expect("error while running Nightcord desktop application");
}
