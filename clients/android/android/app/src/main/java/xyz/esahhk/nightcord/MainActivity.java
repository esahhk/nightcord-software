package xyz.esahhk.nightcord;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebChromeClient;
import com.getcapacitor.BridgeWebViewClient;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends BridgeActivity {

    private static final String TRUSTED_HOST = NightcordWebCacheManager.TRUSTED_HOST;
    private static final String TRUSTED_ORIGIN = NightcordWebCacheManager.TRUSTED_ORIGIN;
    private static final String START_URL = TRUSTED_ORIGIN + "/";
    private static final long MAX_DOWNLOAD_BYTES = 512L * 1024L * 1024L;
    private static final int MAX_CHUNK_BASE64_LEN = 2 * 1024 * 1024;
    private static final int MAX_ACTIVE_DOWNLOADS = 4;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService cacheExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean syncInFlight = new AtomicBoolean(false);
    private final AtomicBoolean appPageLoaded = new AtomicBoolean(false);

    private NightcordWebCacheManager cacheManager;
    private String bridgeToken;
    private NightcordDownloadBridge downloadBridge;
    private ActivityResultLauncher<String> legacyWritePermissionLauncher;

    private FrameLayout bootOverlay;
    private TextView bootTitleView;
    private TextView bootDetailView;
    private Button bootRetryButton;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        cacheManager = new NightcordWebCacheManager(this);
        bridgeToken = generateBridgeToken();
        legacyWritePermissionLauncher = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(),
            granted -> {
                if (!granted) {
                    Toast.makeText(this, "Storage permission is needed to save downloads.", Toast.LENGTH_SHORT).show();
                }
            }
        );

        setupSystemBarsAndInsets();
        setupBackNavigation();

        if (this.bridge == null || this.bridge.getWebView() == null) {
            return;
        }

        WebView webView = this.bridge.getWebView();
        WebView.setWebContentsDebuggingEnabled(false);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setGeolocationEnabled(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);

        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        cookieManager.setAcceptThirdPartyCookies(webView, false);

        downloadBridge = new NightcordDownloadBridge();
        webView.addJavascriptInterface(downloadBridge, "__nightcordNativeDownload");

        // Detach initial Capacitor load before first event loop tick so unverified online/offline states never flash.
        webView.stopLoading();
        this.bridge.setWebViewClient(new NightcordWebViewClient(this.bridge));
        webView.setWebChromeClient(new NightcordWebChromeClient(this.bridge));
        webView.setDownloadListener(createFallbackDownloadListener());
        webView.loadUrl("about:blank");

        installBootOverlay();
        startCacheSync();
    }

    @Override
    public void onDestroy() {
        cacheExecutor.shutdownNow();
        if (downloadBridge != null) {
            downloadBridge.cleanupAll();
        }
        super.onDestroy();
    }

    private void installBootOverlay() {
        ViewGroup contentRoot = findViewById(android.R.id.content);
        if (contentRoot == null) {
            return;
        }

        bootOverlay = new FrameLayout(this);
        bootOverlay.setBackgroundColor(Color.parseColor("#51476A"));
        bootOverlay.setClickable(true);
        bootOverlay.setFocusable(true);

        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);

        // Top Nightcord bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(Color.parseColor("#3E365B"));
        int padH = dp(14);
        topBar.setPadding(padH, 0, padH, 0);
        topBar.addView(makeDotView("#45DDFD", 0));
        topBar.addView(makeDotView("#FFDD57", dp(8)));
        topBar.addView(makeDotView("#FE55A8", dp(8)));

        View topDivider = new View(this);
        topDivider.setBackgroundColor(Color.parseColor("#29203B"));

        FrameLayout centerWrap = new FrameLayout(this);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(22), dp(24), dp(22), dp(24));

        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#3E365B"));
        cardBg.setStroke(dp(1), Color.parseColor("#6B6483"));
        cardBg.setCornerRadius(dp(12));
        card.setBackground(cardBg);

        ImageView iconView = new ImageView(this);
        iconView.setImageResource(R.mipmap.ic_launcher);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(56), dp(56));
        card.addView(iconView, iconLp);

        bootTitleView = new TextView(this);
        bootTitleView.setTextColor(Color.WHITE);
        bootTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        bootTitleView.setGravity(Gravity.CENTER);
        bootTitleView.getPaint().setFakeBoldText(true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        titleLp.topMargin = dp(14);
        card.addView(bootTitleView, titleLp);

        bootDetailView = new TextView(this);
        bootDetailView.setTextColor(Color.parseColor("#DCD7E5"));
        bootDetailView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        bootDetailView.setGravity(Gravity.CENTER);
        bootDetailView.setLineSpacing(0f, 1.4f);
        LinearLayout.LayoutParams detailLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        detailLp.topMargin = dp(8);
        card.addView(bootDetailView, detailLp);

        bootRetryButton = new Button(this);
        bootRetryButton.setAllCaps(false);
        bootRetryButton.setTextColor(Color.WHITE);
        bootRetryButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        bootRetryButton.setText(getLocalizedRetryLabel());
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setColor(Color.parseColor("#51476A"));
        btnBg.setStroke(dp(1), Color.parseColor("#7D7694"));
        btnBg.setCornerRadius(dp(6));
        bootRetryButton.setBackground(btnBg);
        bootRetryButton.setPadding(dp(20), 0, dp(20), 0);
        bootRetryButton.setVisibility(View.GONE);
        bootRetryButton.setOnClickListener(v -> startCacheSync());

        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(40)
        );
        btnLp.topMargin = dp(16);
        card.addView(bootRetryButton, btnLp);

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
            dp(340),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        );
        int marginH = dp(20);
        cardLp.leftMargin = marginH;
        cardLp.rightMargin = marginH;
        centerWrap.addView(card, cardLp);

        shell.addView(topBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28)));
        shell.addView(topDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        shell.addView(
            centerWrap,
            new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f)
        );

        bootOverlay.addView(
            shell,
            new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        );
        contentRoot.addView(
            bootOverlay,
            new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        );
        applyBootStatusUi(NightcordWebCacheManager.Status.CHECKING_UPDATE);
    }

    private View makeDotView(String hexColor, int marginStartPx) {
        View dot = new View(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(Color.parseColor(hexColor));
        dot.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(10), dp(10));
        lp.leftMargin = marginStartPx;
        dot.setLayoutParams(lp);
        return dot;
    }

    private int dp(int value) {
        return Math.round(
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                getResources().getDisplayMetrics()
            )
        );
    }

    private void startCacheSync() {
        if (!syncInFlight.compareAndSet(false, true)) {
            return;
        }
        mainHandler.post(() -> {
            if (bootOverlay != null) {
                bootOverlay.setVisibility(View.VISIBLE);
            }
            if (bootRetryButton != null) {
                bootRetryButton.setVisibility(View.GONE);
            }
            applyBootStatusUi(NightcordWebCacheManager.Status.CHECKING_UPDATE);
        });

        cacheExecutor.execute(() -> {
            try {
                NightcordWebCacheManager.SyncResult result = cacheManager.prepareOnLaunch(status ->
                    mainHandler.post(() -> applyBootStatusUi(status))
                );
                mainHandler.post(() -> onCacheSyncFinished(result));
            } finally {
                syncInFlight.set(false);
            }
        });
    }

    private void onCacheSyncFinished(NightcordWebCacheManager.SyncResult result) {
        applyBootStatusUi(result.status);
        if (!result.canEnterApp) {
            if (bootRetryButton != null) {
                bootRetryButton.setVisibility(View.VISIBLE);
            }
            return;
        }

        long delayMs = result.status == NightcordWebCacheManager.Status.USING_LOCAL_VERSION ? 120L : 550L;
        mainHandler.postDelayed(() -> {
            WebView webView = bridge != null ? bridge.getWebView() : null;
            if (webView == null || isFinishing() || isDestroyed()) {
                return;
            }
            appPageLoaded.set(false);
            webView.loadUrl(START_URL);
            mainHandler.postDelayed(this::hideBootOverlayIfReady, 1500L);
        }, delayMs);
    }

    private void hideBootOverlayIfReady() {
        if (bootOverlay != null && appPageLoaded.compareAndSet(false, true)) {
            bootOverlay.setVisibility(View.GONE);
        }
    }

    private String getLanguageCode() {
        return Locale.getDefault().getLanguage().toLowerCase(Locale.US);
    }

    private String getLocalizedRetryLabel() {
        String lang = getLanguageCode();
        if ("zh".equals(lang)) {
            return "重新连接";
        }
        if ("ja".equals(lang)) {
            return "再試行";
        }
        return "Retry";
    }

    private void applyBootStatusUi(NightcordWebCacheManager.Status status) {
        if (bootTitleView == null || bootDetailView == null) {
            return;
        }
        String lang = getLanguageCode();
        String title;
        String detail;

        if ("zh".equals(lang)) {
            switch (status) {
                case CHECKING_UPDATE:
                    title = "正在检查更新";
                    detail = "25時、ナイトコードで。正在核对最新网页版本…";
                    break;
                case DOWNLOADING_UPDATE:
                    title = "正在下载更新";
                    detail = "正在获取 Nightcord 完整网页资源并建立本地离线缓存…";
                    break;
                case VERIFYING_RESOURCES:
                    title = "正在验证网页资源";
                    detail = "正在校验资源完整性（SHA-256），完成后自动切换…";
                    break;
                case UPDATE_COMPLETE:
                    title = "更新完成";
                    detail = "已完成最新版缓存校验，正在进入 Nightcord…";
                    break;
                case USING_LOCAL_VERSION:
                    title = "正在使用本地版本";
                    detail = "当前本地离线版本已是最新，正在打开 Nightcord…";
                    break;
                case OFFLINE_USING_CACHED:
                    title = "当前离线，正在使用本地版本";
                    detail = "离线状态下已安全载入上次完整校验通过的版本。";
                    break;
                case UPDATE_FAILED_FALLBACK:
                    title = "更新失败，继续使用上次版本";
                    detail = "新版本未完整获取，已自动回退到上次可用缓存。";
                    break;
                case FIRST_BOOT_OFFLINE:
                default:
                    title = "首次启动需要联网";
                    detail = "尚未保存完整离线网页版本。请连接网络完成首次资源下载与校验后重试。";
                    break;
            }
        } else if ("ja".equals(lang)) {
            switch (status) {
                case CHECKING_UPDATE:
                    title = "アップデートを確認中";
                    detail = "最新の Nightcord Web バージョンを確認しています…";
                    break;
                case DOWNLOADING_UPDATE:
                    title = "アップデートをダウンロード中";
                    detail = "完全な Web リソースを取得してローカルに保存しています…";
                    break;
                case VERIFYING_RESOURCES:
                    title = "リソースを検証中";
                    detail = "SHA-256 整合性を検証しています…";
                    break;
                case UPDATE_COMPLETE:
                    title = "アップデート完了";
                    detail = "検証済みの最新バージョンを開いています…";
                    break;
                case USING_LOCAL_VERSION:
                    title = "ローカル版を使用中";
                    detail = "保存済みバージョンが最新です。Nightcord を開いています…";
                    break;
                case OFFLINE_USING_CACHED:
                    title = "オフライン・保存済みバージョンを使用";
                    detail = "前回の検証済みバージョンをローカルから読み込みます。";
                    break;
                case UPDATE_FAILED_FALLBACK:
                    title = "更新失敗・前回のバージョンで続行";
                    detail = "新バージョンの取得に失敗したため、前回のキャッシュを維持します。";
                    break;
                case FIRST_BOOT_OFFLINE:
                default:
                    title = "初回起動時はインターネット接続が必要です";
                    detail = "完全なオフラインデータ未保存のため起動できません。接続後に再試行してください。";
                    break;
            }
        } else {
            switch (status) {
                case CHECKING_UPDATE:
                    title = "Checking for updates";
                    detail = "Checking Nightcord for a newer web bundle…";
                    break;
                case DOWNLOADING_UPDATE:
                    title = "Downloading update";
                    detail = "Saving complete web assets for offline availability…";
                    break;
                case VERIFYING_RESOURCES:
                    title = "Verifying web assets";
                    detail = "Checking bundle integrity before switching versions…";
                    break;
                case UPDATE_COMPLETE:
                    title = "Update complete";
                    detail = "Opening the verified Nightcord bundle…";
                    break;
                case USING_LOCAL_VERSION:
                    title = "Using local version";
                    detail = "Local verified bundle is already up to date…";
                    break;
                case OFFLINE_USING_CACHED:
                    title = "Offline — using local version";
                    detail = "Loading your last complete verified Nightcord bundle.";
                    break;
                case UPDATE_FAILED_FALLBACK:
                    title = "Update failed — using previous version";
                    detail = "Incomplete update discarded; keeping your last working version.";
                    break;
                case FIRST_BOOT_OFFLINE:
                default:
                    title = "Internet Required on First Launch";
                    detail = "Connect to download and verify Nightcord once before using offline mode.";
                    break;
            }
        }

        bootTitleView.setText(title);
        bootDetailView.setText(detail);
        if (bootRetryButton != null) {
            bootRetryButton.setVisibility(
                status == NightcordWebCacheManager.Status.FIRST_BOOT_OFFLINE ? View.VISIBLE : View.GONE
            );
        }
    }

    private void setupSystemBarsAndInsets() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        View contentView = findViewById(android.R.id.content);
        if (contentView != null) {
            contentView.setBackgroundColor(0xFF3E365B);
            ViewCompat.setOnApplyWindowInsetsListener(contentView, (view, windowInsets) -> {
                Insets sys = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout()
                );
                Insets ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime());
                int bottomPadding = Math.max(sys.bottom, ime.bottom);
                view.setPadding(sys.left, sys.top, sys.right, bottomPadding);
                return WindowInsetsCompat.CONSUMED;
            });
            ViewCompat.requestApplyInsets(contentView);
        }

        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(
            getWindow(),
            getWindow().getDecorView()
        );
        if (controller != null) {
            controller.setAppearanceLightStatusBars(false);
            controller.setAppearanceLightNavigationBars(false);
        }
    }

    private void setupBackNavigation() {
        getOnBackPressedDispatcher().addCallback(
            this,
            new OnBackPressedCallback(true) {
                @Override
                public void handleOnBackPressed() {
                    WebView webView = bridge != null ? bridge.getWebView() : null;
                    if (webView != null && webView.canGoBack() && cacheManager.hasVerifiedLocalVersion()) {
                        webView.goBack();
                    } else {
                        setEnabled(false);
                        getOnBackPressedDispatcher().onBackPressed();
                    }
                }
            }
        );
    }

    private static String generateBridgeToken() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    private static boolean isTrustedNightcordUri(Uri uri) {
        if (uri == null) {
            return false;
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        int port = uri.getPort();
        return (
            "https".equalsIgnoreCase(scheme) &&
            TRUSTED_HOST.equalsIgnoreCase(host) &&
            (port == -1 || port == 443)
        );
    }

    private boolean isWebViewCurrentlyOnTrustedOrigin() {
        WebView webView = this.bridge != null ? this.bridge.getWebView() : null;
        if (webView == null) {
            return false;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            String currentUrl = webView.getUrl();
            return currentUrl != null && isTrustedNightcordUri(Uri.parse(currentUrl));
        }
        final AtomicBoolean trusted = new AtomicBoolean(false);
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            try {
                String currentUrl = webView.getUrl();
                trusted.set(currentUrl != null && isTrustedNightcordUri(Uri.parse(currentUrl)));
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return trusted.get();
    }

    private void openInExternalBrowser(Uri uri) {
        if (uri == null) {
            return;
        }
        String scheme = uri.getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme) && !"mailto".equalsIgnoreCase(scheme)) {
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            startActivity(intent);
        } catch (ActivityNotFoundException ignored) {
            Toast.makeText(this, "No application found to open this link.", Toast.LENGTH_SHORT).show();
        }
    }

    private DownloadListener createFallbackDownloadListener() {
        return (url, userAgent, contentDisposition, mimetype, contentLength) -> {
            if (url == null || !isWebViewCurrentlyOnTrustedOrigin()) {
                return;
            }
            if (url.startsWith("blob:")) {
                String guessed = URLUtil.guessFileName(url, contentDisposition, mimetype);
                String safeFilename = sanitizeFilename(guessed);
                WebView webView = bridge != null ? bridge.getWebView() : null;
                if (webView != null) {
                    String escapedUrl = org.json.JSONObject.quote(url);
                    String escapedName = org.json.JSONObject.quote(safeFilename);
                    String escapedMime = org.json.JSONObject.quote(mimetype != null ? mimetype : "application/octet-stream");
                    webView.evaluateJavascript(
                        "(function(){if(window.__ncStreamBlobUrl){window.__ncStreamBlobUrl(" +
                        escapedUrl +
                        "," +
                        escapedName +
                        "," +
                        escapedMime +
                        ");}})();",
                        null
                    );
                }
                return;
            }
            Uri parsed = Uri.parse(url);
            if (isTrustedNightcordUri(parsed)) {
                openInExternalBrowser(parsed);
            }
        };
    }

    private class NightcordWebViewClient extends BridgeWebViewClient {

        NightcordWebViewClient(Bridge bridge) {
            super(bridge);
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            if (request != null && "GET".equalsIgnoreCase(request.getMethod())) {
                WebResourceResponse cached = cacheManager.resolveCachedResponse(
                    request.getUrl(),
                    request.getRequestHeaders()
                );
                if (cached != null) {
                    return cached;
                }
            }
            return super.shouldInterceptRequest(view, request);
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri uri = request != null ? request.getUrl() : null;
            if (uri == null) {
                return true;
            }
            if ("about:blank".equals(uri.toString()) || isTrustedNightcordUri(uri)) {
                return false;
            }

            if ("http".equalsIgnoreCase(uri.getScheme()) && TRUSTED_HOST.equalsIgnoreCase(uri.getHost())) {
                Uri upgraded = uri.buildUpon().scheme("https").build();
                view.loadUrl(upgraded.toString());
                return true;
            }

            String scheme = uri.getScheme();
            if ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme) || "mailto".equalsIgnoreCase(scheme)) {
                if (request.isForMainFrame()) {
                    openInExternalBrowser(uri);
                }
                return true;
            }

            return true;
        }

        @Override
        public void onPageCommitVisible(WebView view, String url) {
            super.onPageCommitVisible(view, url);
            if (url != null && isTrustedNightcordUri(Uri.parse(url))) {
                injectBlobDownloadShim(view);
                mainHandler.post(MainActivity.this::hideBootOverlayIfReady);
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            if (url != null && isTrustedNightcordUri(Uri.parse(url))) {
                injectBlobDownloadShim(view);
                mainHandler.post(MainActivity.this::hideBootOverlayIfReady);
            }
        }
    }

    private class NightcordWebChromeClient extends BridgeWebChromeClient {

        NightcordWebChromeClient(Bridge bridge) {
            super(bridge);
        }

        @Override
        public void onPermissionRequest(PermissionRequest request) {
            if (request == null) {
                return;
            }
            Uri origin = request.getOrigin();
            if (!isTrustedNightcordUri(origin)) {
                request.deny();
                return;
            }

            String[] rawResources = request.getResources();
            List<String> allowed = new ArrayList<>();
            if (rawResources != null) {
                for (String res : rawResources) {
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)) {
                        allowed.add(res);
                    }
                }
            }
            if (allowed.isEmpty()) {
                request.deny();
                return;
            }

            super.onPermissionRequest(
                new FilteredPermissionRequest(request, allowed.toArray(new String[0]))
            );
        }

        @Override
        public void onGeolocationPermissionsShowPrompt(
            String origin,
            android.webkit.GeolocationPermissions.Callback callback
        ) {
            if (callback != null) {
                callback.invoke(origin, false, false);
            }
        }
    }

    private static class FilteredPermissionRequest extends PermissionRequest {
        private final PermissionRequest delegate;
        private final String[] allowedResources;

        FilteredPermissionRequest(PermissionRequest delegate, String[] allowedResources) {
            this.delegate = delegate;
            this.allowedResources = allowedResources;
        }

        @Override
        public Uri getOrigin() {
            return delegate.getOrigin();
        }

        @Override
        public String[] getResources() {
            return allowedResources;
        }

        @Override
        public void grant(String[] resources) {
            delegate.grant(resources);
        }

        @Override
        public void deny() {
            delegate.deny();
        }
    }

    private void injectBlobDownloadShim(WebView view) {
        String quotedToken = org.json.JSONObject.quote(bridgeToken);
        String js =
            "(function(){" +
            "if(window.__ncDlShimInstalled){return;}" +
            "window.__ncDlShimInstalled=true;" +
            "var TOKEN=" + quotedToken + ";" +
            "var bridge=window.__nightcordNativeDownload;" +
            "if(!bridge){return;}" +
            "var blobMap=new Map();" +
            "var origCreate=URL.createObjectURL.bind(URL);" +
            "var origRevoke=URL.revokeObjectURL.bind(URL);" +
            "URL.createObjectURL=function(obj){" +
            "var u=origCreate(obj);" +
            "try{if(obj&&typeof obj.size==='number'&&typeof obj.slice==='function'){blobMap.set(u,obj);}}catch(e){}" +
            "return u;" +
            "};" +
            "URL.revokeObjectURL=function(u){" +
            "try{window.setTimeout(function(){blobMap.delete(u);},15000);}catch(e){}" +
            "return origRevoke(u);" +
            "};" +
            "function streamBlob(blob,filename,mime){" +
            "if(!blob||typeof blob.size!=='number'){return false;}" +
            "var safeMime=(mime||blob.type||'application/octet-stream');" +
            "var sid=bridge.beginDownload(TOKEN,filename||'nightcord-file',safeMime,blob.size);" +
            "if(!sid){return false;}" +
            "var CHUNK=524288;" +
            "var offset=0;" +
            "function pump(){" +
            "if(offset>=blob.size){bridge.finishDownload(TOKEN,sid);return;}" +
            "var slice=blob.slice(offset,Math.min(blob.size,offset+CHUNK));" +
            "var reader=new FileReader();" +
            "reader.onloadend=function(){" +
            "var res=typeof reader.result==='string'?reader.result:'';" +
            "var idx=res.indexOf(',');" +
            "var b64=idx>=0?res.slice(idx+1):res;" +
            "var ok=bridge.appendDownloadChunk(TOKEN,sid,b64);" +
            "if(!ok){bridge.cancelDownload(TOKEN,sid);return;}" +
            "offset+=slice.size;" +
            "pump();" +
            "};" +
            "reader.onerror=function(){bridge.cancelDownload(TOKEN,sid);};" +
            "reader.readAsDataURL(slice);" +
            "}" +
            "pump();" +
            "return true;" +
            "}" +
            "window.__ncStreamBlobUrl=function(blobUrl,filename,mime){" +
            "var b=blobMap.get(blobUrl);" +
            "if(b){streamBlob(b,filename,mime);return;}" +
            "fetch(blobUrl).then(function(r){return r.blob();}).then(function(fb){streamBlob(fb,filename,mime);}).catch(function(){});" +
            "};" +
            "var origClick=HTMLAnchorElement.prototype.click;" +
            "HTMLAnchorElement.prototype.click=function(){" +
            "try{" +
            "var href=this.getAttribute('href')||this.href||'';" +
            "var dl=this.getAttribute('download')||this.download||'';" +
            "if(href.indexOf('blob:')===0&&dl){" +
            "var b=blobMap.get(href);" +
            "if(b&&streamBlob(b,dl,b.type)){return;}" +
            "fetch(href).then(function(r){return r.blob();}).then(function(fb){streamBlob(fb,dl,fb.type);}).catch(function(){});" +
            "return;" +
            "}" +
            "}catch(e){}" +
            "return origClick.apply(this,arguments);" +
            "};" +
            "document.addEventListener('click',function(ev){" +
            "try{" +
            "var t=ev.target&&ev.target.closest?ev.target.closest('a[download]'):null;" +
            "if(!t){return;}" +
            "var href=t.getAttribute('href')||t.href||'';" +
            "var dl=t.getAttribute('download')||t.download||'';" +
            "if(href.indexOf('blob:')===0&&dl){" +
            "ev.preventDefault();" +
            "window.__ncStreamBlobUrl(href,dl,'');" +
            "}" +
            "}catch(e){}" +
            "},true);" +
            "})();";
        view.evaluateJavascript(js, null);
    }

    private static String sanitizeFilename(String rawName) {
        String name = rawName == null ? "" : rawName.trim();
        name = name.replaceAll("[\\x00-\\x1f\\x7f]", "");
        name = name.replace('/', '_').replace('\\', '_');
        name = name.replaceAll("[:*?\"<>|]", "_");
        while (name.contains("..")) {
            name = name.replace("..", "_");
        }
        while (name.startsWith(".")) {
            name = name.substring(1);
        }
        name = name.trim();
        if (name.isEmpty()) {
            name = "nightcord-download";
        }
        if (name.length() > 180) {
            int dot = name.lastIndexOf('.');
            if (dot > 0 && dot >= name.length() - 16) {
                String ext = name.substring(dot);
                name = name.substring(0, 180 - ext.length()) + ext;
            } else {
                name = name.substring(0, 180);
            }
        }
        return name;
    }

    private static String sanitizeMimeType(String mimeType, String filename) {
        String cleaned = mimeType == null ? "" : mimeType.split(";")[0].trim().toLowerCase(Locale.US);
        if (!cleaned.isEmpty() && cleaned.contains("/") && cleaned.length() <= 120) {
            return cleaned;
        }
        int dot = filename.lastIndexOf('.');
        if (dot >= 0 && dot < filename.length() - 1) {
            String ext = filename.substring(dot + 1).toLowerCase(Locale.US);
            if ("json".equals(ext)) return "application/json";
            if ("md".equals(ext)) return "text/markdown";
            if ("txt".equals(ext)) return "text/plain";
            String guessed = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (guessed != null && !guessed.isEmpty()) {
                return guessed;
            }
        }
        return "application/octet-stream";
    }

    private static class PendingDownload {
        final String filename;
        final long expectedBytes;
        long writtenBytes;
        final OutputStream outputStream;
        final Uri mediaStoreUri;
        final File legacyFile;

        PendingDownload(
            String filename,
            long expectedBytes,
            OutputStream outputStream,
            Uri mediaStoreUri,
            File legacyFile
        ) {
            this.filename = filename;
            this.expectedBytes = expectedBytes;
            this.outputStream = outputStream;
            this.mediaStoreUri = mediaStoreUri;
            this.legacyFile = legacyFile;
        }
    }

    private class NightcordDownloadBridge {

        private final Map<String, PendingDownload> sessions = new ConcurrentHashMap<>();

        private boolean authorize(String token) {
            if (token == null || bridgeToken == null) {
                return false;
            }
            if (!MessageDigest.isEqual(
                token.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                bridgeToken.getBytes(java.nio.charset.StandardCharsets.UTF_8)
            )) {
                return false;
            }
            return isWebViewCurrentlyOnTrustedOrigin();
        }

        @JavascriptInterface
        public String beginDownload(String token, String rawFilename, String rawMimeType, long totalBytes) {
            if (!authorize(token)) {
                return "";
            }
            if (totalBytes < 0 || totalBytes > MAX_DOWNLOAD_BYTES || sessions.size() >= MAX_ACTIVE_DOWNLOADS) {
                return "";
            }

            String filename = sanitizeFilename(rawFilename);
            String mimeType = sanitizeMimeType(rawMimeType, filename);

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentResolver resolver = getContentResolver();
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, filename);
                    values.put(MediaStore.Downloads.MIME_TYPE, mimeType);
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Nightcord");
                    values.put(MediaStore.Downloads.IS_PENDING, 1);

                    Uri itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (itemUri == null) {
                        return "";
                    }
                    OutputStream rawOut = resolver.openOutputStream(itemUri);
                    if (rawOut == null) {
                        resolver.delete(itemUri, null, null);
                        return "";
                    }
                    String sid = UUID.randomUUID().toString();
                    sessions.put(
                        sid,
                        new PendingDownload(filename, totalBytes, new BufferedOutputStream(rawOut, 65536), itemUri, null)
                    );
                    return sid;
                } else {
                    boolean hasWritePerm =
                        ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                        PackageManager.PERMISSION_GRANTED;
                    File baseDir = hasWritePerm
                        ? new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Nightcord")
                        : getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);

                    if (baseDir == null) {
                        return "";
                    }
                    if (!hasWritePerm) {
                        mainHandler.post(() -> legacyWritePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE));
                    }
                    if (!baseDir.exists() && !baseDir.mkdirs()) {
                        return "";
                    }
                    File target = uniqueTargetFile(baseDir, filename);
                    OutputStream rawOut = new BufferedOutputStream(new FileOutputStream(target), 65536);
                    String sid = UUID.randomUUID().toString();
                    sessions.put(
                        sid,
                        new PendingDownload(target.getName(), totalBytes, rawOut, null, target)
                    );
                    return sid;
                }
            } catch (IOException | SecurityException e) {
                return "";
            }
        }

        @JavascriptInterface
        public boolean appendDownloadChunk(String token, String sessionId, String base64Chunk) {
            if (!authorize(token) || sessionId == null || base64Chunk == null) {
                return false;
            }
            if (base64Chunk.length() > MAX_CHUNK_BASE64_LEN) {
                return false;
            }
            PendingDownload pending = sessions.get(sessionId);
            if (pending == null) {
                return false;
            }
            try {
                byte[] decoded = Base64.decode(base64Chunk, Base64.DEFAULT);
                if (pending.writtenBytes + decoded.length > MAX_DOWNLOAD_BYTES) {
                    return false;
                }
                pending.outputStream.write(decoded);
                pending.writtenBytes += decoded.length;
                return true;
            } catch (IllegalArgumentException | IOException e) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean finishDownload(String token, String sessionId) {
            if (!authorize(token) || sessionId == null) {
                return false;
            }
            PendingDownload pending = sessions.remove(sessionId);
            if (pending == null) {
                return false;
            }
            try {
                pending.outputStream.flush();
                pending.outputStream.close();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pending.mediaStoreUri != null) {
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.Downloads.IS_PENDING, 0);
                    getContentResolver().update(pending.mediaStoreUri, done, null, null);
                } else if (pending.legacyFile != null) {
                    MediaScannerConnection.scanFile(
                        MainActivity.this,
                        new String[] { pending.legacyFile.getAbsolutePath() },
                        null,
                        null
                    );
                }
                final String savedName = pending.filename;
                mainHandler.post(() ->
                    Toast.makeText(MainActivity.this, "Saved: " + savedName, Toast.LENGTH_SHORT).show()
                );
                return true;
            } catch (IOException e) {
                cleanupPending(pending);
                return false;
            }
        }

        @JavascriptInterface
        public void cancelDownload(String token, String sessionId) {
            if (!authorize(token) || sessionId == null) {
                return;
            }
            PendingDownload pending = sessions.remove(sessionId);
            if (pending != null) {
                cleanupPending(pending);
            }
        }

        void cleanupAll() {
            for (PendingDownload pending : sessions.values()) {
                cleanupPending(pending);
            }
            sessions.clear();
        }

        private void cleanupPending(PendingDownload pending) {
            try {
                pending.outputStream.close();
            } catch (IOException ignored) {
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && pending.mediaStoreUri != null) {
                try {
                    getContentResolver().delete(pending.mediaStoreUri, null, null);
                } catch (Exception ignored) {
                }
            } else if (pending.legacyFile != null && pending.legacyFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                pending.legacyFile.delete();
            }
        }

        private File uniqueTargetFile(File dir, String filename) {
            File candidate = new File(dir, filename);
            if (!candidate.exists()) {
                return candidate;
            }
            int dot = filename.lastIndexOf('.');
            String base = dot > 0 ? filename.substring(0, dot) : filename;
            String ext = dot > 0 ? filename.substring(dot) : "";
            for (int i = 1; i < 1000; i++) {
                File numbered = new File(dir, base + " (" + i + ")" + ext);
                if (!numbered.exists()) {
                    return numbered;
                }
            }
            return new File(dir, base + "-" + System.currentTimeMillis() + ext);
        }
    }
}
