package xyz.esahhk.nightcord;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ext.SdkExtensions;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebChromeClient;
import com.getcapacitor.BridgeWebViewClient;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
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
    private static final String TEMP_EXPORT_PREFIX = "nc-export-";
    private static final String ACTION_OPEN_DIAGNOSTICS = "xyz.esahhk.nightcord.OPEN_DIAGNOSTICS";
    private static final long STARTUP_RENDER_TIMEOUT_MS = 12000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService cacheExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService appUpdateExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService exportExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean syncInFlight = new AtomicBoolean(false);
    private final AtomicBoolean appUpdateCheckedThisLaunch = new AtomicBoolean(false);
    private final AtomicBoolean appPageLoaded = new AtomicBoolean(false);
    private final AtomicBoolean failoverUsedThisAttempt = new AtomicBoolean(false);
    private final AtomicBoolean renderProcessCrashed = new AtomicBoolean(false);
    private final Queue<SafExportRequest> safExportQueue = new ArrayDeque<>();

    private NightcordDiagnostics diagnostics;
    private NightcordWebCacheManager cacheManager;
    private NightcordAppUpdater appUpdater;
    private String bridgeToken;
    private NightcordDownloadBridge downloadBridge;
    private NightcordDiagnosticsBridge diagnosticsBridge;
    private ActivityResultLauncher<Intent> safExportLauncher;
    private ActivityResultLauncher<Intent> fileChooserLauncher;
    private ActivityResultLauncher<Intent> diagnosticsLauncher;
    private ActivityResultLauncher<Intent> unknownSourcesLauncher;
    private ValueCallback<Uri[]> pendingFilePathCallback;
    private SafExportRequest activeSafExport;
    private AlertDialog appUpdateDialog;
    private NightcordAppUpdater.UpdateCheckResult activeAppUpdateResult;
    private File pendingInstallApkFile;
    private volatile boolean mandatoryAppUpdateBlocking = false;

    private FrameLayout bootOverlay;
    private TextView bootTitleView;
    private TextView bootDetailView;
    private LinearLayout bootProgressSection;
    private FrameLayout bootProgressTrack;
    private View bootProgressFill;
    private TextView bootProgressTaskView;
    private TextView bootProgressPercentView;
    private TextView bootUrlView;
    private ObjectAnimator indeterminateAnimator;
    private LinearLayout bootActionRow;
    private Button bootRetryButton;
    private Button bootDiagDetailButton;
    private Button bootCopyReportButton;
    private volatile String lastBootErrorId = "";
    private int lastProgressPercent = -1;
    private final Runnable startupTimeoutRunnable = this::handleStartupRenderTimeout;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        diagnostics = NightcordDiagnostics.getInstance(this);
        diagnostics.installUncaughtExceptionHandler();
        diagnostics.recordRunLog(NightcordDiagnostics.SEV_INFO, "app_launch", "Nightcord Android 启动");

        super.onCreate(savedInstanceState);

        getWindow().setBackgroundDrawable(new ColorDrawable(0xFF3E365B));

        cleanupStaleExportTemps();
        cacheManager = new NightcordWebCacheManager(this);
        appUpdater = new NightcordAppUpdater(this, diagnostics);
        bridgeToken = generateBridgeToken();
        diagnosticsLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() == NightcordDiagnosticsActivity.RESULT_RETRY_RELOAD) {
                    failoverUsedThisAttempt.set(false);
                    startCacheSync();
                }
            }
        );
        unknownSourcesLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (pendingInstallApkFile != null && pendingInstallApkFile.isFile()) {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || getPackageManager().canRequestPackageInstalls()) {
                        File apk = pendingInstallApkFile;
                        pendingInstallApkFile = null;
                        triggerApkSystemInstaller(apk);
                    }
                }
            }
        );
        safExportLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                SafExportRequest completedRequest = activeSafExport;
                activeSafExport = null;
                if (completedRequest == null) {
                    pumpNextSafExport();
                    return;
                }

                Uri targetUri = result.getData() != null ? result.getData().getData() : null;
                if (result.getResultCode() != RESULT_OK || targetUri == null) {
                    deleteFileQuietly(completedRequest.tempFile);
                    pumpNextSafExport();
                    return;
                }

                exportExecutor.execute(() -> writeTempExportToUri(completedRequest, targetUri));
                pumpNextSafExport();
            }
        );
        fileChooserLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                ValueCallback<Uri[]> callback = pendingFilePathCallback;
                pendingFilePathCallback = null;
                if (callback == null) {
                    return;
                }
                Uri[] uris = extractPickerResultUris(result.getResultCode(), result.getData());
                callback.onReceiveValue(uris);
            }
        );

        setupSystemBarsAndInsets();
        setupBackNavigation();

        if (this.bridge == null || this.bridge.getWebView() == null) {
            return;
        }

        WebView webView = this.bridge.getWebView();
        WebView.setWebContentsDebuggingEnabled(false);
        webView.setBackgroundColor(0xFF3E365B);
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setTextZoom(100);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setGeolocationEnabled(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);

        int chromiumMajor = detectChromiumMajorVersion(webView, settings);
        if (chromiumMajor > 0) {
            cacheManager.setChromiumMajorVersion(chromiumMajor);
            diagnostics.recordRunLog(
                NightcordDiagnostics.SEV_INFO,
                "webview_env",
                "检测到 WebView 内核主版本: Chromium " + chromiumMajor
            );
        }

        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        cookieManager.setAcceptThirdPartyCookies(webView, false);

        downloadBridge = new NightcordDownloadBridge();
        diagnosticsBridge = new NightcordDiagnosticsBridge();
        webView.addJavascriptInterface(downloadBridge, "__nightcordNativeDownload");
        webView.addJavascriptInterface(diagnosticsBridge, "__nightcordDiagnostics");

        // Detach initial Capacitor load before first event loop tick so unverified online/offline states never flash.
        webView.stopLoading();
        this.bridge.setWebViewClient(new NightcordWebViewClient(this.bridge));
        webView.setWebChromeClient(new NightcordWebChromeClient(this.bridge));
        webView.setDownloadListener(createFallbackDownloadListener());
        webView.loadUrl("about:blank");

        installBootOverlay();
        startCacheSync();
        checkAppUpdateOnceOnLaunch();

        if (getIntent() != null && ACTION_OPEN_DIAGNOSTICS.equals(getIntent().getAction())) {
            openDiagnosticsActivity(null);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && ACTION_OPEN_DIAGNOSTICS.equals(intent.getAction())) {
            openDiagnosticsActivity(null);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (renderProcessCrashed.compareAndSet(true, false)) {
            showBootFatalError(
                lastBootErrorId,
                "WebView 渲染进程意外终止",
                "页面内核此前异常退出，可查看诊断详情或点击重试重新进入 Nightcord。"
            );
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) {
            return;
        }
        WebView webView = this.bridge != null ? this.bridge.getWebView() : null;
        if (webView == null) {
            return;
        }
        if (isWebViewCurrentlyOnTrustedOrigin()) {
            webView.evaluateJavascript(
                "window.__ncRecoverSelectViewport&&window.__ncRecoverSelectViewport();",
                null
            );
        }
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(startupTimeoutRunnable);
        stopIndeterminateAnimation();
        if (appUpdateDialog != null && appUpdateDialog.isShowing()) {
            appUpdateDialog.dismiss();
        }
        cacheExecutor.shutdownNow();
        appUpdateExecutor.shutdownNow();
        exportExecutor.shutdownNow();
        if (pendingFilePathCallback != null) {
            pendingFilePathCallback.onReceiveValue(null);
            pendingFilePathCallback = null;
        }
        if (downloadBridge != null) {
            downloadBridge.cleanupAll();
        }
        if (activeSafExport != null) {
            deleteFileQuietly(activeSafExport.tempFile);
            activeSafExport = null;
        }
        while (!safExportQueue.isEmpty()) {
            SafExportRequest req = safExportQueue.poll();
            if (req != null) {
                deleteFileQuietly(req.tempFile);
            }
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
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(Color.parseColor("#3E365B"));
        int padH = dp(14);
        topBar.setPadding(padH, 0, padH, 0);

        TextView topDiagTrigger = new TextView(this);
        topDiagTrigger.setText("诊断中心");
        topDiagTrigger.setTextColor(Color.parseColor("#A8A0B9"));
        topDiagTrigger.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        topDiagTrigger.setOnClickListener(v -> openDiagnosticsActivity(lastBootErrorId));
        topBar.addView(topDiagTrigger, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        topBar.addView(makeDotView("#45DDFD", 0));
        topBar.addView(makeDotView("#FFDD57", dp(8)));
        topBar.addView(makeDotView("#FE55A8", dp(8)));

        View topDivider = new View(this);
        topDivider.setBackgroundColor(Color.parseColor("#29203B"));

        ScrollView centerScroll = new ScrollView(this);
        centerScroll.setFillViewport(true);
        centerScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        FrameLayout centerWrap = new FrameLayout(this);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(22), dp(26), dp(22), dp(24));

        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#3E365B"));
        cardBg.setStroke(dp(1), Color.parseColor("#6B6483"));
        cardBg.setCornerRadius(dp(12));
        card.setBackground(cardBg);

        ImageView iconView = new ImageView(this);
        iconView.setImageResource(R.drawable.nightcord_boot_icon);
        iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(56), dp(56));
        card.addView(iconView, iconLp);

        bootTitleView = new TextView(this);
        bootTitleView.setTextColor(Color.WHITE);
        bootTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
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

        // Progress section matching Windows desktop boot UI
        bootProgressSection = new LinearLayout(this);
        bootProgressSection.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams progSectionLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        progSectionLp.topMargin = dp(16);

        bootProgressTrack = new FrameLayout(this);
        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setColor(Color.parseColor("#29203B"));
        trackBg.setStroke(dp(1), Color.parseColor("#6B6483"));
        trackBg.setCornerRadius(dp(4));
        bootProgressTrack.setBackground(trackBg);
        bootProgressTrack.setClipToOutline(true);

        bootProgressFill = new View(this);
        GradientDrawable fillBg = new GradientDrawable();
        fillBg.setColor(Color.parseColor("#45DDFD"));
        fillBg.setCornerRadius(dp(4));
        bootProgressFill.setBackground(fillBg);
        bootProgressTrack.addView(
            bootProgressFill,
            new FrameLayout.LayoutParams(dp(96), ViewGroup.LayoutParams.MATCH_PARENT)
        );
        bootProgressTrack.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if ((right - left) > 0 && (right - left) != (oldRight - oldLeft)) {
                renderProgressBar(lastProgressPercent);
            }
        });
        bootProgressSection.addView(
            bootProgressTrack,
            new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6))
        );

        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        metaLp.topMargin = dp(8);

        bootProgressTaskView = new TextView(this);
        bootProgressTaskView.setTextColor(Color.parseColor("#C5BED4"));
        bootProgressTaskView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        bootProgressTaskView.setSingleLine(true);
        bootProgressTaskView.setEllipsize(TextUtils.TruncateAt.END);
        metaRow.addView(
            bootProgressTaskView,
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        );

        bootProgressPercentView = new TextView(this);
        bootProgressPercentView.setTextColor(Color.WHITE);
        bootProgressPercentView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        bootProgressPercentView.getPaint().setFakeBoldText(true);
        bootProgressPercentView.setGravity(Gravity.END);
        LinearLayout.LayoutParams pctLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        pctLp.leftMargin = dp(8);
        metaRow.addView(bootProgressPercentView, pctLp);

        bootProgressSection.addView(metaRow, metaLp);
        card.addView(bootProgressSection, progSectionLp);

        bootActionRow = new LinearLayout(this);
        bootActionRow.setOrientation(LinearLayout.HORIZONTAL);
        bootActionRow.setGravity(Gravity.CENTER);
        bootActionRow.setVisibility(View.GONE);

        bootRetryButton = makeBootActionButton(getLocalizedRetryLabel(), "#51476A", "#45DDFD");
        bootRetryButton.setOnClickListener(v -> {
            failoverUsedThisAttempt.set(false);
            startCacheSync();
        });
        bootActionRow.addView(bootRetryButton, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));

        bootDiagDetailButton = makeBootActionButton("查看详情", "#315D70", "#45DDFD");
        bootDiagDetailButton.setOnClickListener(v -> openDiagnosticsActivity(lastBootErrorId));
        LinearLayout.LayoutParams detailBtnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        detailBtnLp.leftMargin = dp(8);
        bootActionRow.addView(bootDiagDetailButton, detailBtnLp);

        bootCopyReportButton = makeBootActionButton("复制报告", "#51476A", "#7D7694");
        bootCopyReportButton.setOnClickListener(v -> copyDiagnosticsReportToClipboard());
        LinearLayout.LayoutParams copyBtnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        copyBtnLp.leftMargin = dp(8);
        bootActionRow.addView(bootCopyReportButton, copyBtnLp);

        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        btnLp.topMargin = dp(16);
        card.addView(bootActionRow, btnLp);

        bootUrlView = new TextView(this);
        bootUrlView.setText(START_URL);
        bootUrlView.setTextColor(Color.parseColor("#A8A0B9"));
        bootUrlView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        bootUrlView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        urlLp.topMargin = dp(14);
        card.addView(bootUrlView, urlLp);

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
            dp(344),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        );
        int marginH = dp(20);
        int marginV = dp(16);
        cardLp.leftMargin = marginH;
        cardLp.rightMargin = marginH;
        cardLp.topMargin = marginV;
        cardLp.bottomMargin = marginV;
        centerWrap.addView(card, cardLp);
        centerScroll.addView(
            centerWrap,
            new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        );

        shell.addView(topBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28)));
        shell.addView(topDivider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        shell.addView(
            centerScroll,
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
        bootOverlay.bringToFront();
        applyBootProgressUi(
            new NightcordWebCacheManager.ProgressInfo(
                NightcordWebCacheManager.Status.CHECKING_UPDATE,
                0,
                0,
                -1
            )
        );
    }

    private View makeDotView(String hexColor, int marginStartPx) {
        View dot = new View(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(Color.parseColor(hexColor));
        dot.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(11), dp(11));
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

    private Button makeBootActionButton(String text, String fillHex, String strokeHex) {
        Button btn = new Button(this);
        btn.setAllCaps(false);
        btn.setTextColor(Color.WHITE);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        btn.setText(text);
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setColor(Color.parseColor(fillHex));
        btnBg.setStroke(dp(1), Color.parseColor(strokeHex));
        btnBg.setCornerRadius(dp(6));
        btn.setBackground(btnBg);
        btn.setPadding(dp(12), 0, dp(12), 0);
        return btn;
    }

    private void openDiagnosticsActivity(String focusErrorId) {
        if (diagnosticsLauncher == null) {
            return;
        }
        Intent intent = new Intent(this, NightcordDiagnosticsActivity.class);
        if (focusErrorId != null && !focusErrorId.isEmpty()) {
            intent.putExtra(NightcordDiagnosticsActivity.EXTRA_FOCUS_ERROR_ID, focusErrorId);
        }
        diagnosticsLauncher.launch(intent);
    }

    private void checkAppUpdateOnceOnLaunch() {
        if (appUpdater == null || !appUpdateCheckedThisLaunch.compareAndSet(false, true)) {
            return;
        }
        appUpdateExecutor.execute(() -> {
            NightcordAppUpdater.UpdateCheckResult result = appUpdater.checkOnceOnLaunch();
            if (result.updateAvailable && !isFinishing() && !isDestroyed()) {
                mainHandler.post(() -> presentAppUpdateDialog(result));
            }
        });
    }

    private void presentAppUpdateDialog(NightcordAppUpdater.UpdateCheckResult result) {
        if (isFinishing() || isDestroyed() || result == null || !result.updateAvailable) {
            return;
        }
        activeAppUpdateResult = result;
        mandatoryAppUpdateBlocking = result.mandatory;
        if (appUpdateDialog != null && appUpdateDialog.isShowing()) {
            appUpdateDialog.dismiss();
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(16));
        root.setBackgroundColor(Color.parseColor("#3E365B"));

        TextView titleTv = new TextView(this);
        titleTv.setText(result.mandatory ? "需要更新 Nightcord" : "发现 Nightcord 新版本");
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        titleTv.getPaint().setFakeBoldText(true);
        root.addView(titleTv);

        TextView verTv = new TextView(this);
        verTv.setText("当前 v" + result.currentVersion + " → 最新 v" + result.latestVersion);
        verTv.setTextColor(Color.parseColor("#45DDFD"));
        verTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        verTv.setPadding(0, dp(6), 0, 0);
        root.addView(verTv);

        if (result.mandatory) {
            TextView warnTv = new TextView(this);
            warnTv.setText("此更新为强制更新（或当前版本低于最低兼容要求 " + result.minimumVersion + "），完成安装前无法跳过。");
            warnTv.setTextColor(Color.parseColor("#FFD7EA"));
            warnTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            warnTv.setPadding(dp(10), dp(8), dp(10), dp(8));
            GradientDrawable warnBg = new GradientDrawable();
            warnBg.setColor(Color.parseColor("#4A2945"));
            warnBg.setStroke(dp(1), Color.parseColor("#FE55A8"));
            warnBg.setCornerRadius(dp(6));
            warnTv.setBackground(warnBg);
            LinearLayout.LayoutParams warnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            );
            warnLp.topMargin = dp(10);
            root.addView(warnTv, warnLp);
        }

        TextView notesLabel = new TextView(this);
        notesLabel.setText("更新内容");
        notesLabel.setTextColor(Color.parseColor("#C5BED4"));
        notesLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        notesLabel.setPadding(0, dp(12), 0, dp(4));
        root.addView(notesLabel);

        ScrollView notesScroll = new ScrollView(this);
        TextView notesTv = new TextView(this);
        notesTv.setText(
            result.changelog != null && !result.changelog.isEmpty()
                ? result.changelog
                : "Nightcord 客户端常规优化与稳定性修复。"
        );
        notesTv.setTextColor(Color.parseColor("#EFEBF5"));
        notesTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        notesTv.setLineSpacing(0f, 1.4f);
        notesScroll.addView(notesTv);
        GradientDrawable notesBg = new GradientDrawable();
        notesBg.setColor(Color.parseColor("#29203B"));
        notesBg.setStroke(dp(1), Color.parseColor("#5D5578"));
        notesBg.setCornerRadius(dp(8));
        notesScroll.setBackground(notesBg);
        notesScroll.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams notesLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(132)
        );
        root.addView(notesScroll, notesLp);

        LinearLayout progressBox = new LinearLayout(this);
        progressBox.setOrientation(LinearLayout.VERTICAL);
        progressBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams progBoxLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        progBoxLp.topMargin = dp(12);
        ProgressBar progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        progressBox.addView(progressBar);

        TextView progressStatusTv = new TextView(this);
        progressStatusTv.setTextColor(Color.parseColor("#C5BED4"));
        progressStatusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        progressStatusTv.setPadding(0, dp(6), 0, 0);
        progressBox.addView(progressStatusTv);
        root.addView(progressBox, progBoxLp);

        TextView errTv = new TextView(this);
        errTv.setTextColor(Color.parseColor("#FFD7EA"));
        errTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        errTv.setVisibility(View.GONE);
        errTv.setPadding(0, dp(10), 0, 0);
        root.addView(errTv);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.END);
        LinearLayout.LayoutParams btnRowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        btnRowLp.topMargin = dp(16);

        Button diagBtn = makeBootActionButton("诊断详情", "#51476A", "#7D7694");
        diagBtn.setVisibility(View.GONE);
        diagBtn.setOnClickListener(v -> openDiagnosticsActivity(""));
        LinearLayout.LayoutParams diagLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(38)
        );
        diagLp.rightMargin = dp(8);
        btnRow.addView(diagBtn, diagLp);

        Button laterBtn = makeBootActionButton("稍后更新", "#51476A", "#7D7694");
        laterBtn.setVisibility(result.mandatory ? View.GONE : View.VISIBLE);
        LinearLayout.LayoutParams laterLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(38)
        );
        laterLp.rightMargin = dp(8);
        btnRow.addView(laterBtn, laterLp);

        Button updateBtn = makeBootActionButton("立即更新", "#315D70", "#45DDFD");
        LinearLayout.LayoutParams updateLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(38)
        );
        btnRow.addView(updateBtn, updateLp);
        root.addView(btnRow, btnRowLp);

        ScrollView dialogScroll = new ScrollView(this);
        dialogScroll.setFillViewport(true);
        dialogScroll.addView(
            root,
            new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        );

        AlertDialog dialog = new AlertDialog.Builder(this, R.style.NightcordPlatformAlertDialog)
            .setView(dialogScroll)
            .setCancelable(!result.mandatory)
            .create();
        dialog.setCanceledOnTouchOutside(!result.mandatory);

        laterBtn.setOnClickListener(v -> {
            if (!result.mandatory) {
                mandatoryAppUpdateBlocking = false;
                dialog.dismiss();
            }
        });

        updateBtn.setOnClickListener(v -> {
            if (pendingInstallApkFile != null && pendingInstallApkFile.isFile()) {
                triggerApkSystemInstaller(pendingInstallApkFile);
                return;
            }
            updateBtn.setEnabled(false);
            laterBtn.setEnabled(false);
            diagBtn.setVisibility(View.GONE);
            errTv.setVisibility(View.GONE);
            progressBox.setVisibility(View.VISIBLE);
            progressBar.setIndeterminate(true);
            progressStatusTv.setText("正在优先连接官网下载源（异常时自动回退 GitHub）…");

            appUpdateExecutor.execute(() -> {
                try {
                    File apkFile = appUpdater.downloadAndVerifyApk(result, (downloaded, total, percent) ->
                        mainHandler.post(() -> {
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            if (percent >= 0) {
                                progressBar.setIndeterminate(false);
                                progressBar.setProgress(Math.min(100, percent));
                                double mbDone = downloaded / (1024.0 * 1024.0);
                                double mbTotal = total / (1024.0 * 1024.0);
                                progressStatusTv.setText(String.format(
                                    Locale.US,
                                    "正在下载更新 (%.1f / %.1f MB · %d%%)…",
                                    mbDone,
                                    mbTotal,
                                    percent
                                ));
                            } else {
                                progressBar.setIndeterminate(true);
                                double mbDone = downloaded / (1024.0 * 1024.0);
                                progressStatusTv.setText(String.format(Locale.US, "正在下载更新 (%.1f MB)…", mbDone));
                            }
                        })
                    );

                    mainHandler.post(() -> {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        pendingInstallApkFile = apkFile;
                        progressBar.setIndeterminate(false);
                        progressBar.setProgress(100);
                        progressStatusTv.setText("SHA-256 校验通过，正在调起系统安装器…");
                        updateBtn.setEnabled(true);
                        updateBtn.setText("重新安装");
                        if (!result.mandatory) {
                            laterBtn.setEnabled(true);
                        }
                        triggerApkSystemInstaller(apkFile);
                    });
                } catch (Exception e) {
                    mainHandler.post(() -> {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        pendingInstallApkFile = null;
                        progressBox.setVisibility(View.GONE);
                        errTv.setText("更新失败: " + (e.getMessage() != null ? e.getMessage() : "网络或校验异常"));
                        errTv.setVisibility(View.VISIBLE);
                        diagBtn.setVisibility(View.VISIBLE);
                        updateBtn.setEnabled(true);
                        updateBtn.setText("重试更新");
                        if (!result.mandatory) {
                            laterBtn.setEnabled(true);
                        }
                    });
                }
            });
        });

        appUpdateDialog = dialog;
        dialog.show();
    }

    private void triggerApkSystemInstaller(File apkFile) {
        if (apkFile == null || !apkFile.isFile()) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !getPackageManager().canRequestPackageInstalls()) {
            pendingInstallApkFile = apkFile;
            Toast.makeText(this, "请允许 Nightcord 安装未知来源更新包", Toast.LENGTH_LONG).show();
            try {
                Intent permIntent = new Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())
                );
                unknownSourcesSettingsOrLaunch(permIntent);
            } catch (Exception e) {
                diagnostics.recordException(
                    "APP_UPDATE_INSTALL_FAILED",
                    NightcordDiagnostics.SEV_ERROR,
                    "AppUpdater",
                    "打开未知来源安装权限页面失败",
                    e.getMessage(),
                    e,
                    "",
                    0,
                    "",
                    "",
                    null
                );
            }
            return;
        }

        try {
            Uri apkUri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", apkFile);
            Intent installIntent = new Intent(Intent.ACTION_VIEW);
            installIntent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(installIntent);
            if (!mandatoryAppUpdateBlocking && appUpdateDialog != null && appUpdateDialog.isShowing()) {
                appUpdateDialog.dismiss();
            }
        } catch (Exception e) {
            diagnostics.recordException(
                "APP_UPDATE_INSTALL_FAILED",
                NightcordDiagnostics.SEV_ERROR,
                "AppUpdater",
                "调用 Android 系统安装包安装器失败",
                e.getMessage(),
                e,
                "",
                0,
                "",
                "",
                null
            );
            Toast.makeText(this, "无法启动系统安装器，请检查安装权限或诊断中心详情。", Toast.LENGTH_LONG).show();
        }
    }

    private void unknownSourcesSettingsOrLaunch(Intent permIntent) {
        if (unknownSourcesLauncher != null) {
            unknownSourcesLauncher.launch(permIntent);
        } else {
            startActivity(permIntent);
        }
    }

    private void copyDiagnosticsReportToClipboard() {
        String text = diagnostics.buildFullDiagnosticsReportText(cacheManager.getVersionInventoryJson());
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Nightcord Diagnostics", text));
            Toast.makeText(this, "诊断报告已复制到剪贴板", Toast.LENGTH_SHORT).show();
        }
    }

    private void startCacheSync() {
        if (!syncInFlight.compareAndSet(false, true)) {
            return;
        }
        failoverUsedThisAttempt.set(false);
        mainHandler.removeCallbacks(startupTimeoutRunnable);
        lastBootErrorId = "";
        mainHandler.post(() -> {
            if (bootOverlay != null) {
                bootOverlay.animate().cancel();
                bootOverlay.setAlpha(1f);
                bootOverlay.setVisibility(View.VISIBLE);
                bootOverlay.bringToFront();
            }
            if (bootActionRow != null) {
                bootActionRow.setVisibility(View.GONE);
            }
            applyBootProgressUi(
                new NightcordWebCacheManager.ProgressInfo(
                    NightcordWebCacheManager.Status.CHECKING_UPDATE,
                    0,
                    0,
                    -1
                )
            );
        });

        cacheExecutor.execute(() -> {
            try {
                NightcordWebCacheManager.SyncResult result = cacheManager.prepareOnLaunch(progress ->
                    mainHandler.post(() -> applyBootProgressUi(progress))
                );
                mainHandler.post(() -> onCacheSyncFinished(result));
            } catch (Throwable t) {
                String errId = diagnostics.recordException(
                    "CACHE_SYNC_UNEXPECTED_ERROR",
                    NightcordDiagnostics.SEV_FATAL,
                    "WebCache",
                    "启动资源检查发生异常",
                    "初始化或同步网页缓存时发生未预期异常: " + t.getMessage(),
                    t,
                    NightcordWebCacheManager.OFFICIAL_VERSION_MANIFEST_URL,
                    0,
                    "",
                    "",
                    null
                );
                mainHandler.post(() ->
                    showBootFatalError(errId, "启动资源初始化失败", String.valueOf(t.getMessage()))
                );
            } finally {
                syncInFlight.set(false);
            }
        });
    }

    private void onCacheSyncFinished(NightcordWebCacheManager.SyncResult result) {
        if (!result.canEnterApp) {
            lastBootErrorId = result.errorId != null ? result.errorId : "";
            applyBootProgressUi(
                new NightcordWebCacheManager.ProgressInfo(result.status, 0, 0, -1)
            );
            if (bootActionRow != null) {
                bootActionRow.setVisibility(View.VISIBLE);
            }
            return;
        }

        if (bootUrlView != null) {
            String srcLabel = NightcordDiagnostics.formatResourceSourceLabel(result.resourceSource);
            String ver = result.remoteVersion != null && !result.remoteVersion.isEmpty() ? "v" + result.remoteVersion : "";
            bootUrlView.setText(START_URL + (ver.isEmpty() ? "" : " · " + ver) + " · " + srcLabel);
        }

        long delayMs = result.status == NightcordWebCacheManager.Status.UPDATE_COMPLETE ? 160L : 0L;
        Runnable loadStartUrl = () -> loadActiveWebBundleIntoView();
        if (delayMs == 0L) {
            loadStartUrl.run();
        } else {
            mainHandler.postDelayed(loadStartUrl, delayMs);
        }
    }

    private void loadActiveWebBundleIntoView() {
        WebView webView = bridge != null ? bridge.getWebView() : null;
        if (webView == null || isFinishing() || isDestroyed()) {
            return;
        }
        appPageLoaded.set(false);
        webView.clearCache(true);
        webView.getSettings().setCacheMode(WebSettings.LOAD_NO_CACHE);
        diagnostics.recordRunLog(
            NightcordDiagnostics.SEV_INFO,
            "webview_load",
            "开始加载网页资源: v" + cacheManager.getActiveWebVersion() + " (" + cacheManager.getActiveResourceSource() + ")"
        );
        webView.loadUrl(START_URL);
        mainHandler.removeCallbacks(startupTimeoutRunnable);
        mainHandler.postDelayed(startupTimeoutRunnable, STARTUP_RENDER_TIMEOUT_MS);
    }

    private int detectChromiumMajorVersion(WebView webView, WebSettings settings) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.content.pm.PackageInfo pkg = WebView.getCurrentWebViewPackage();
                if (pkg != null && pkg.versionName != null) {
                    diagnostics.setWebViewVersion(pkg.packageName + " " + pkg.versionName);
                    int dot = pkg.versionName.indexOf('.');
                    String majStr = dot > 0 ? pkg.versionName.substring(0, dot) : pkg.versionName;
                    int maj = Integer.parseInt(majStr.replaceAll("[^0-9]", ""));
                    if (maj > 0) {
                        return maj;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            String ua = settings != null ? settings.getUserAgentString() : "";
            if (ua != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("Chrome/(\\d+)\\.").matcher(ua);
                if (m.find()) {
                    int maj = Integer.parseInt(m.group(1));
                    if (diagnostics != null && "unknown".equals(diagnostics.getWebViewVersionLabel())) {
                        diagnostics.setWebViewVersion("WebView Chrome/" + maj);
                    }
                    return maj;
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private void waitForWebUiPaintedAndHide(WebView webView, int attempt) {
        if (appPageLoaded.get() || webView == null || isFinishing() || isDestroyed()) {
            return;
        }
        webView.evaluateJavascript(
            "(function(){try{" +
            "var r=document.getElementById('root');" +
            "if(!r||document.readyState==='loading'){return JSON.stringify({ready:false,cssReady:false,reason:'dom_loading'});}" +
            "var rect=r.getBoundingClientRect();" +
            "var hasChildren=r.childElementCount>0;" +
            "var hasText=(r.innerText||'').trim().length>0;" +
            "var hasUiNode=!!r.querySelector('canvas,svg,input,textarea,button,img,video,audio');" +
            "var cssReady=false;" +
            "if(document.body){" +
            "var probe=document.createElement('div');" +
            "probe.className='hidden';" +
            "probe.style.cssText='position:fixed;left:-9999px;pointer-events:none;';" +
            "document.body.appendChild(probe);" +
            "var disp=window.getComputedStyle(probe).display;" +
            "document.body.removeChild(probe);" +
            "var hasRules=false;" +
            "for(var i=0;i<document.styleSheets.length;i++){" +
            "try{var sh=document.styleSheets[i];if(sh&&sh.cssRules&&sh.cssRules.length>0){hasRules=true;break;}}catch(se){hasRules=true;break;}" +
            "}" +
            "cssReady=(disp==='none')&&hasRules;" +
            "}" +
            "var ready=!!(hasChildren&&cssReady&&rect.width>0&&rect.height>0&&(hasText||hasUiNode)&&!window.__ncLastFatalReactError);" +
            "return JSON.stringify({ready:ready,hasChildren:hasChildren,cssReady:cssReady,sheetCount:document.styleSheets.length,childCount:r.childElementCount,w:rect.width,h:rect.height,fatalError:window.__ncLastFatalReactError||''});" +
            "}catch(e){return JSON.stringify({ready:false,cssReady:false,reason:String(e)});}})()",
            value -> {
                if (appPageLoaded.get() || isFinishing() || isDestroyed()) {
                    return;
                }
                boolean ready = false;
                boolean hasChildren = false;
                boolean cssReady = false;
                int sheetCount = 0;
                String fatalReactErr = "";
                try {
                    if (value != null && !value.equals("null")) {
                        String rawJson = value.startsWith("\"") ? new org.json.JSONTokener(value).nextValue().toString() : value;
                        org.json.JSONObject obj = new org.json.JSONObject(rawJson);
                        ready = obj.optBoolean("ready", false);
                        hasChildren = obj.optBoolean("hasChildren", false);
                        cssReady = obj.optBoolean("cssReady", false);
                        sheetCount = obj.optInt("sheetCount", 0);
                        fatalReactErr = obj.optString("fatalError", "");
                    }
                } catch (Exception ignored) {
                }

                if (ready) {
                    diagnostics.recordRunLog(
                        NightcordDiagnostics.SEV_INFO,
                        "render_ready",
                        "React 挂载与样式表生效完成，关闭启动遮罩"
                    );
                    webView.postDelayed(this::hideBootOverlayIfReady, 60L);
                } else if (!fatalReactErr.isEmpty()) {
                    handleStartupRenderFailure("REACT_RENDER_CRASH", "前端组件渲染崩溃", fatalReactErr);
                } else if (hasChildren && !cssReady && attempt >= 45) {
                    handleStartupRenderFailure(
                        "WEB_CSS_NOT_APPLIED",
                        "页面样式表未生效",
                        "React DOM 已挂载但 CSS 样式规则未能正常应用 (stylesheets=" + sheetCount + ")，已阻止展示无样式界面。"
                    );
                } else if (attempt < 150) {
                    mainHandler.postDelayed(() -> waitForWebUiPaintedAndHide(webView, attempt + 1), 80L);
                }
            }
        );
    }

    private void handleStartupRenderTimeout() {
        if (appPageLoaded.get() || isFinishing() || isDestroyed()) {
            return;
        }
        handleStartupRenderFailure(
            "STARTUP_RENDER_TIMEOUT",
            "网页首屏渲染超时 (" + (STARTUP_RENDER_TIMEOUT_MS / 1000) + "s)",
            "WebView 未能在规定时间内完成 Nightcord 界面挂载或渲染（已主动拦截空白/紫屏直接展示）。"
        );
    }

    private void handleStartupRenderFailure(String type, String title, String reason) {
        if (appPageLoaded.get() || isFinishing() || isDestroyed()) {
            return;
        }
        mainHandler.removeCallbacks(startupTimeoutRunnable);
        String errId = diagnostics.recordException(
            type,
            NightcordDiagnostics.SEV_FATAL,
            "StartupRender",
            title,
            reason,
            null,
            START_URL,
            0,
            "",
            "",
            null
        );

        // Attempt one clean automatic failover to historical cache or APK builtin when Tier 1 fails to mount
        if (
            failoverUsedThisAttempt.compareAndSet(false, true) &&
            NightcordWebCacheManager.SOURCE_ONLINE_CACHE.equals(cacheManager.getActiveResourceSource())
        ) {
            cacheExecutor.execute(() -> {
                NightcordWebCacheManager.SyncResult failoverResult = cacheManager.activateFailoverSource(title + ": " + reason);
                mainHandler.post(() -> {
                    if (failoverResult != null && failoverResult.canEnterApp) {
                        if (bootDetailView != null) {
                            bootDetailView.setText("当前缓存页面启动异常，正在自动切换至备用版本并重新加载…");
                        }
                        if (bootUrlView != null) {
                            bootUrlView.setText(
                                START_URL + " · v" + failoverResult.remoteVersion + " · " +
                                NightcordDiagnostics.formatResourceSourceLabel(failoverResult.resourceSource)
                            );
                        }
                        loadActiveWebBundleIntoView();
                    } else {
                        showBootFatalError(errId, title, reason);
                    }
                });
            });
            return;
        }

        showBootFatalError(errId, title, reason);
    }

    private void showBootFatalError(String errorId, String title, String detail) {
        mainHandler.removeCallbacks(startupTimeoutRunnable);
        stopIndeterminateAnimation();
        if (errorId != null && !errorId.isEmpty()) {
            lastBootErrorId = errorId;
        }
        if (bootOverlay != null) {
            bootOverlay.animate().cancel();
            bootOverlay.setAlpha(1f);
            bootOverlay.setVisibility(View.VISIBLE);
            bootOverlay.bringToFront();
        }
        if (bootProgressSection != null) {
            bootProgressSection.setVisibility(View.GONE);
        }
        if (bootTitleView != null) {
            bootTitleView.setText(title != null && !title.isEmpty() ? title : "页面加载失败");
        }
        if (bootDetailView != null) {
            bootDetailView.setText(
                (detail != null && !detail.isEmpty() ? detail : "网页未能正常渲染，请查看诊断详情或尝试重新加载。") +
                "\n当前来源: " + NightcordDiagnostics.formatResourceSourceLabel(cacheManager.getActiveResourceSource()) +
                " (Web v" + cacheManager.getActiveWebVersion() + ")"
            );
        }
        if (bootActionRow != null) {
            bootActionRow.setVisibility(View.VISIBLE);
        }
    }

    private void hideBootOverlayIfReady() {
        mainHandler.removeCallbacks(startupTimeoutRunnable);
        if (bootOverlay != null && appPageLoaded.compareAndSet(false, true)) {
            stopIndeterminateAnimation();
            bootOverlay
                .animate()
                .alpha(0f)
                .setDuration(140L)
                .withEndAction(() -> {
                    bootOverlay.setVisibility(View.GONE);
                    bootOverlay.setAlpha(1f);
                })
                .start();
        }
    }

    private void stopIndeterminateAnimation() {
        if (indeterminateAnimator != null) {
            indeterminateAnimator.cancel();
            indeterminateAnimator = null;
        }
        if (bootProgressFill != null) {
            bootProgressFill.setTranslationX(0f);
        }
    }

    private void renderProgressBar(int percent) {
        lastProgressPercent = percent;
        if (bootProgressTrack == null || bootProgressFill == null) {
            return;
        }
        Runnable applyBar = () -> {
            int trackWidth = bootProgressTrack.getWidth();
            if (trackWidth <= 0) {
                return;
            }
            ViewGroup.LayoutParams lp = bootProgressFill.getLayoutParams();
            if (percent < 0) {
                int pillWidth = Math.max(dp(48), Math.round(trackWidth * 0.34f));
                if (lp.width != pillWidth) {
                    lp.width = pillWidth;
                    bootProgressFill.setLayoutParams(lp);
                }
                if (indeterminateAnimator == null) {
                    indeterminateAnimator = ObjectAnimator.ofFloat(
                        bootProgressFill,
                        View.TRANSLATION_X,
                        -pillWidth,
                        trackWidth
                    );
                    indeterminateAnimator.setDuration(1200L);
                    indeterminateAnimator.setRepeatCount(ValueAnimator.INFINITE);
                    indeterminateAnimator.setInterpolator(new AccelerateDecelerateInterpolator());
                    indeterminateAnimator.start();
                }
            } else {
                stopIndeterminateAnimation();
                int clamped = Math.max(0, Math.min(100, percent));
                int targetWidth = Math.round((trackWidth * clamped) / 100f);
                if (lp.width != targetWidth) {
                    lp.width = targetWidth;
                    bootProgressFill.setLayoutParams(lp);
                }
            }
        };

        if (bootProgressTrack.getWidth() > 0) {
            applyBar.run();
        } else {
            bootProgressTrack.post(applyBar);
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

    private String getLocalizedSavedMessage(String filename) {
        String lang = getLanguageCode();
        if ("zh".equals(lang)) {
            return "已保存: " + filename;
        }
        if ("ja".equals(lang)) {
            return "保存しました: " + filename;
        }
        return "Saved: " + filename;
    }

    private String getLocalizedSavedToGalleryMessage(String filename) {
        String lang = getLanguageCode();
        if ("zh".equals(lang)) {
            return "已保存到相册: " + filename;
        }
        if ("ja".equals(lang)) {
            return "アルバムに保存しました: " + filename;
        }
        return "Saved to Gallery: " + filename;
    }

    private String getLocalizedSaveFailedMessage() {
        String lang = getLanguageCode();
        if ("zh".equals(lang)) {
            return "保存文件失败";
        }
        if ("ja".equals(lang)) {
            return "ファイルの保存に失敗しました";
        }
        return "Failed to save file";
    }

    private void applyBootProgressUi(NightcordWebCacheManager.ProgressInfo progress) {
        if (bootTitleView == null || bootDetailView == null || progress == null) {
            return;
        }
        NightcordWebCacheManager.Status status = progress.status;
        String lang = getLanguageCode();
        String title;
        String detail;
        String taskLabel;

        if ("zh".equals(lang)) {
            switch (status) {
                case CHECKING_UPDATE:
                    title = "正在检查更新";
                    detail = "25時、ナイトコードで。正在核对最新网页版本…";
                    taskLabel = "正在请求版本清单";
                    break;
                case DOWNLOADING_UPDATE:
                    title = "正在下载更新";
                    detail = "正在获取 Nightcord 完整网页资源并建立本地离线缓存…";
                    taskLabel = "下载资源";
                    break;
                case VERIFYING_RESOURCES:
                    title = "正在验证网页资源";
                    detail = "正在校验资源完整性（SHA-256），完成后自动切换…";
                    taskLabel = "校验文件";
                    break;
                case UPDATE_COMPLETE:
                    title = "更新完成";
                    detail = "已完成最新版缓存校验，正在进入 Nightcord…";
                    taskLabel = "准备就绪";
                    break;
                case USING_LOCAL_VERSION:
                    title = "正在使用本地版本";
                    detail = "当前本地离线版本已是最新，正在打开 Nightcord…";
                    taskLabel = "本地已同步";
                    break;
                case OFFLINE_USING_CACHED:
                    title = "当前离线，正在使用本地版本";
                    detail = "将直接加载上次完整校验通过的本地网页版本。";
                    taskLabel = "离线本地就绪";
                    break;
                case OFFLINE_USING_BUILTIN:
                    title = "当前离线，正在使用内置网页";
                    detail = "已通过 SHA-256 校验安全载入 APK 内置网页版本。";
                    taskLabel = "内置快照就绪";
                    break;
                case UPDATE_FAILED_FALLBACK:
                    title = "更新失败，继续使用可用版本";
                    detail = "新版本未完整获取，已自动回退到已验证的可用本地或内置版本。";
                    taskLabel = "已安全回退";
                    break;
                case FIRST_BOOT_OFFLINE:
                default:
                    title = "无法加载本地或内置资源";
                    detail = "请检查网络连接并重试，或打开诊断中心查看详细记录。";
                    taskLabel = "";
                    break;
            }
        } else if ("ja".equals(lang)) {
            switch (status) {
                case CHECKING_UPDATE:
                    title = "アップデートを確認中";
                    detail = "最新の Nightcord Web バージョンを確認しています…";
                    taskLabel = "バージョン確認中";
                    break;
                case DOWNLOADING_UPDATE:
                    title = "アップデートをダウンロード中";
                    detail = "完全な Web リソースを取得してローカルに保存しています…";
                    taskLabel = "リソース取得";
                    break;
                case VERIFYING_RESOURCES:
                    title = "リソースを検証中";
                    detail = "SHA-256 整合性を検証しています…";
                    taskLabel = "SHA-256 検証";
                    break;
                case UPDATE_COMPLETE:
                    title = "アップデート完了";
                    detail = "検証済みの最新バージョンを開いています…";
                    taskLabel = "完了";
                    break;
                case USING_LOCAL_VERSION:
                    title = "ローカル版を使用中";
                    detail = "保存済みバージョンが最新です。Nightcord を開いています…";
                    taskLabel = "同期済み";
                    break;
                case OFFLINE_USING_CACHED:
                    title = "オフライン・保存済みバージョンを使用";
                    detail = "前回の検証済みバージョンをローカルから読み込みます。";
                    taskLabel = "キャッシュ使用中";
                    break;
                case OFFLINE_USING_BUILTIN:
                    title = "オフライン・内蔵 Web を使用中";
                    detail = "APK に内蔵された検証済み Web スナップショットを読み込みます。";
                    taskLabel = "内蔵リソース準備完了";
                    break;
                case UPDATE_FAILED_FALLBACK:
                    title = "更新失敗・利用可能なバージョンで続行";
                    detail = "新バージョンの取得に失敗したため、検証済みのローカル/内蔵版を使用します。";
                    taskLabel = "フォールバック完了";
                    break;
                case FIRST_BOOT_OFFLINE:
                default:
                    title = "起動可能なリソースが見つかりません";
                    detail = "ネットワークに接続して再試行するか、診断センターで詳細を確認してください。";
                    taskLabel = "";
                    break;
            }
        } else {
            switch (status) {
                case CHECKING_UPDATE:
                    title = "Checking for updates";
                    detail = "Checking Nightcord for a newer web bundle…";
                    taskLabel = "Checking manifest";
                    break;
                case DOWNLOADING_UPDATE:
                    title = "Downloading update";
                    detail = "Saving complete web assets for offline availability…";
                    taskLabel = "Downloading assets";
                    break;
                case VERIFYING_RESOURCES:
                    title = "Verifying web assets";
                    detail = "Checking bundle integrity before switching versions…";
                    taskLabel = "Verifying SHA-256";
                    break;
                case UPDATE_COMPLETE:
                    title = "Update complete";
                    detail = "Opening the verified Nightcord bundle…";
                    taskLabel = "Ready";
                    break;
                case USING_LOCAL_VERSION:
                    title = "Using local version";
                    detail = "Local verified bundle is already up to date…";
                    taskLabel = "Up to date";
                    break;
                case OFFLINE_USING_CACHED:
                    title = "Offline — using local version";
                    detail = "Loading your last complete verified Nightcord bundle.";
                    taskLabel = "Cached bundle ready";
                    break;
                case OFFLINE_USING_BUILTIN:
                    title = "Offline — using built-in web";
                    detail = "Loading the SHA-256 verified web snapshot bundled in this APK.";
                    taskLabel = "Built-in bundle ready";
                    break;
                case UPDATE_FAILED_FALLBACK:
                    title = "Update failed — using safe fallback";
                    detail = "Incomplete update discarded; using verified cached or built-in version.";
                    taskLabel = "Restored fallback";
                    break;
                case FIRST_BOOT_OFFLINE:
                default:
                    title = "Unable to load web bundle";
                    detail = "Connect to the internet and retry, or open Diagnostics for details.";
                    taskLabel = "";
                    break;
            }
        }

        bootTitleView.setText(title);
        bootDetailView.setText(detail);

        boolean isOfflineBlock = status == NightcordWebCacheManager.Status.FIRST_BOOT_OFFLINE;
        if (bootProgressSection != null) {
            bootProgressSection.setVisibility(isOfflineBlock ? View.GONE : View.VISIBLE);
        }
        if (bootActionRow != null) {
            bootActionRow.setVisibility(isOfflineBlock ? View.VISIBLE : View.GONE);
        }
        if (isOfflineBlock) {
            stopIndeterminateAnimation();
            return;
        }

        if (bootProgressTaskView != null) {
            String taskText = progress.total > 0
                ? String.format(Locale.US, "%s (%d/%d)", taskLabel, progress.completed, progress.total)
                : taskLabel;
            bootProgressTaskView.setText(taskText);
        }
        if (bootProgressPercentView != null) {
            bootProgressPercentView.setText(
                progress.percent >= 0 ? String.format(Locale.US, "%d%%", Math.max(0, Math.min(100, progress.percent))) : "—"
            );
        }
        renderProgressBar(progress.percent);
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
                boolean imeVisible = windowInsets.isVisible(WindowInsetsCompat.Type.ime());
                int bottomPadding = imeVisible ? Math.max(sys.bottom, ime.bottom) : sys.bottom;
                view.setPadding(sys.left, sys.top, sys.right, bottomPadding);
                return new WindowInsetsCompat.Builder(windowInsets)
                    .setInsets(
                        WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout(),
                        Insets.NONE
                    )
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.NONE)
                    .setVisible(WindowInsetsCompat.Type.ime(), false)
                    .build();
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
                    if (mandatoryAppUpdateBlocking) {
                        return;
                    }
                    WebView webView = bridge != null ? bridge.getWebView() : null;
                    if (appPageLoaded.get() && webView != null && webView.canGoBack() && cacheManager.hasVerifiedLocalVersion()) {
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

    private static boolean isTrustedExternalDownloadUri(Uri uri) {
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme())) {
            return false;
        }
        String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.US) : "";
        int port = uri.getPort();
        if (port != -1 && port != 443) {
            return false;
        }
        return TRUSTED_HOST.equals(host) ||
            "download.esahhk.xyz".equals(host) ||
            "github.com".equals(host) ||
            "objects.githubusercontent.com".equals(host) ||
            "release-assets.githubusercontent.com".equals(host) ||
            "github-releases.githubusercontent.com".equals(host) ||
            "raw.githubusercontent.com".equals(host);
    }

    private static boolean isNightcordExternalAssetPath(Uri uri) {
        if (uri == null) {
            return false;
        }
        String path = uri.getPath() != null ? uri.getPath().toLowerCase(Locale.US) : "";
        return "/app".equals(path) ||
            path.startsWith("/app/") ||
            "/version.json".equals(path) ||
            path.endsWith(".apk") ||
            path.endsWith(".aab") ||
            path.endsWith(".exe") ||
            path.endsWith(".msi") ||
            path.endsWith(".ipa") ||
            path.endsWith(".tar.gz") ||
            path.endsWith(".tgz") ||
            path.endsWith(".zip");
    }

    private DownloadListener createFallbackDownloadListener() {
        return (url, userAgent, contentDisposition, mimetype, contentLength) -> {
            if (url == null || !isWebViewCurrentlyOnTrustedOrigin()) {
                return;
            }
            if (url.startsWith("blob:") || url.startsWith("data:")) {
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
            if (isTrustedExternalDownloadUri(parsed)) {
                openInExternalBrowser(parsed);
            }
        };
    }

    private static boolean isCloudflareAnalyticsNoiseUrl(Uri uri) {
        if (uri == null) {
            return false;
        }
        String host = uri.getHost();
        if (host != null) {
            String lowerHost = host.toLowerCase(Locale.US);
            if ("cloudflareinsights.com".equals(lowerHost) || lowerHost.endsWith(".cloudflareinsights.com")) {
                return true;
            }
        }
        String path = uri.getPath();
        if (path != null) {
            String lowerPath = path.toLowerCase(Locale.US);
            if (lowerPath.startsWith("/cdn-cgi/rum")) {
                return true;
            }
        }
        return false;
    }

    private static WebResourceResponse buildSilencedCloudflareResponse(Uri uri) {
        String path = uri != null && uri.getPath() != null ? uri.getPath().toLowerCase(Locale.US) : "";
        java.util.Map<String, String> headers = new java.util.HashMap<>();
        headers.put("Cache-Control", "no-store");
        headers.put("Access-Control-Allow-Origin", "*");
        if (path.endsWith(".js")) {
            return new WebResourceResponse(
                "application/javascript",
                "utf-8",
                200,
                "OK",
                headers,
                new java.io.ByteArrayInputStream("/* cloudflare-insights bypassed */".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            );
        }
        return new WebResourceResponse(
            "text/plain",
            "utf-8",
            204,
            "No Content",
            headers,
            new java.io.ByteArrayInputStream(new byte[0])
        );
    }

    private class NightcordWebViewClient extends BridgeWebViewClient {

        NightcordWebViewClient(Bridge bridge) {
            super(bridge);
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            if (request != null) {
                Uri reqUri = request.getUrl();
                if (isCloudflareAnalyticsNoiseUrl(reqUri)) {
                    return buildSilencedCloudflareResponse(reqUri);
                }
                String method = request.getMethod();
                if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method) || "OPTIONS".equalsIgnoreCase(method)) {
                    WebResourceResponse cached = cacheManager.resolveCachedResponse(
                        reqUri,
                        request.getRequestHeaders(),
                        method
                    );
                    if (cached != null) {
                        return cached;
                    }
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
            if ("about:blank".equals(uri.toString())) {
                return false;
            }
            if (isTrustedNightcordUri(uri)) {
                if (request.isForMainFrame() && isNightcordExternalAssetPath(uri)) {
                    openInExternalBrowser(uri);
                    return true;
                }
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
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            super.onPageStarted(view, url, favicon);
            if (url != null && isTrustedNightcordUri(Uri.parse(url))) {
                injectRuntimeDiagnosticsMonitor(view);
            }
        }

        @Override
        public void onPageCommitVisible(WebView view, String url) {
            super.onPageCommitVisible(view, url);
            if (url != null && isTrustedNightcordUri(Uri.parse(url))) {
                injectRuntimeDiagnosticsMonitor(view);
                injectBlobDownloadShim(view);
                injectAndroidInputCompatShim(view);
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            if (url != null && isTrustedNightcordUri(Uri.parse(url))) {
                injectRuntimeDiagnosticsMonitor(view);
                injectBlobDownloadShim(view);
                injectAndroidInputCompatShim(view);
                waitForWebUiPaintedAndHide(view, 0);
            }
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            super.onReceivedError(view, request, error);
            if (request == null || error == null) {
                return;
            }
            Uri uri = request.getUrl();
            if (!request.isForMainFrame() && isCloudflareAnalyticsNoiseUrl(uri)) {
                return;
            }
            String urlStr = uri != null ? uri.toString() : "";
            int code = error.getErrorCode();
            String desc = error.getDescription() != null ? error.getDescription().toString() : "WebResourceError";
            boolean isMain = request.isForMainFrame();
            String errId = diagnostics.recordError(
                isMain ? "WEBVIEW_MAIN_FRAME_ERROR" : "WEBVIEW_SUBRESOURCE_ERROR",
                isMain ? NightcordDiagnostics.SEV_FATAL : NightcordDiagnostics.SEV_WARN,
                "WebView",
                isMain ? "网页主文档加载失败" : "网页子资源加载失败",
                desc + " (code=" + code + ")",
                "",
                "",
                urlStr,
                desc,
                urlStr,
                0,
                request.getMethod() + " " + urlStr,
                "",
                null
            );
            if (isMain) {
                mainHandler.post(() -> handleStartupRenderFailure("WEBVIEW_MAIN_FRAME_ERROR", "网页加载失败 (" + code + ")", desc));
            } else {
                lastBootErrorId = errId;
            }
        }

        @Override
        public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse errorResponse) {
            super.onReceivedHttpError(view, request, errorResponse);
            if (request == null || errorResponse == null) {
                return;
            }
            Uri uri = request.getUrl();
            if (!request.isForMainFrame() && isCloudflareAnalyticsNoiseUrl(uri)) {
                return;
            }
            int status = errorResponse.getStatusCode();
            String urlStr = uri != null ? uri.toString() : "";
            boolean isMain = request.isForMainFrame();
            diagnostics.recordError(
                isMain ? "WEBVIEW_HTTP_ERROR" : "WEBVIEW_ASSET_HTTP_ERROR",
                isMain ? NightcordDiagnostics.SEV_FATAL : NightcordDiagnostics.SEV_WARN,
                "WebViewHTTP",
                isMain ? "网页主文档返回 HTTP " + status : "资源请求返回 HTTP " + status,
                errorResponse.getReasonPhrase(),
                "",
                "",
                urlStr,
                "HTTP " + status + " " + errorResponse.getReasonPhrase(),
                urlStr,
                status,
                request.getMethod() + " " + urlStr,
                "",
                null
            );
            if (isMain) {
                mainHandler.post(() -> handleStartupRenderFailure("WEBVIEW_HTTP_ERROR", "网页返回 HTTP " + status, urlStr));
            }
        }

        @Override
        public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
            if (handler != null) {
                handler.cancel();
            }
            String urlStr = error != null ? error.getUrl() : "";
            int primaryError = error != null ? error.getPrimaryError() : -1;
            diagnostics.recordError(
                "WEBVIEW_SSL_ERROR",
                NightcordDiagnostics.SEV_FATAL,
                "WebViewSecurity",
                "HTTPS 证书校验失败",
                "已拦截不安全 TLS 连接 (primaryError=" + primaryError + ")",
                "",
                "",
                urlStr,
                error != null ? error.toString() : "SslError",
                urlStr,
                0,
                "",
                "",
                null
            );
            mainHandler.post(() -> handleStartupRenderFailure("WEBVIEW_SSL_ERROR", "安全证书验证失败", urlStr));
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            boolean didCrash = detail != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && detail.didCrash();
            String errId = diagnostics.recordError(
                "WEBVIEW_RENDER_PROCESS_GONE",
                NightcordDiagnostics.SEV_FATAL,
                "WebViewRenderer",
                didCrash ? "WebView 渲染进程崩溃" : "WebView 渲染进程被系统回收",
                "渲染内核意外退出，已捕获并阻止白屏/紫屏挂死。",
                "",
                "",
                "Chromium Renderer",
                "didCrash=" + didCrash,
                START_URL,
                0,
                "",
                "",
                null
            );
            lastBootErrorId = errId;
            renderProcessCrashed.set(true);
            mainHandler.post(() -> {
                appPageLoaded.set(false);
                showBootFatalError(
                    errId,
                    didCrash ? "网页渲染进程崩溃" : "网页进程被系统回收",
                    "请查看诊断详情或点击重试重新启动 Nightcord。"
                );
            });
            return true;
        }
    }

    private class NightcordWebChromeClient extends BridgeWebChromeClient {

        NightcordWebChromeClient(Bridge bridge) {
            super(bridge);
        }

        @Override
        public boolean onShowFileChooser(
            WebView webView,
            ValueCallback<Uri[]> filePathCallback,
            FileChooserParams fileChooserParams
        ) {
            if (filePathCallback == null) {
                return false;
            }
            if (pendingFilePathCallback != null) {
                pendingFilePathCallback.onReceiveValue(null);
                pendingFilePathCallback = null;
            }
            if (!isWebViewCurrentlyOnTrustedOrigin() || fileChooserLauncher == null) {
                filePathCallback.onReceiveValue(null);
                return true;
            }

            boolean allowMultiple =
                fileChooserParams != null && fileChooserParams.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE;
            String[] rawAccepts = fileChooserParams != null ? fileChooserParams.getAcceptTypes() : null;
            List<String> normalizedMimes = normalizeAcceptTypes(rawAccepts);

            boolean hasImage = false;
            boolean hasVideo = false;
            boolean hasOther = false;
            for (String mime : normalizedMimes) {
                if (mime.startsWith("image/")) {
                    hasImage = true;
                } else if (mime.startsWith("video/")) {
                    hasVideo = true;
                } else {
                    hasOther = true;
                }
            }
            if (normalizedMimes.isEmpty()) {
                hasOther = true;
            }

            Intent launchIntent = null;
            if ((hasImage || hasVideo) && !hasOther) {
                launchIntent = buildMediaGalleryPickerIntent(hasImage, hasVideo, allowMultiple);
            } else if ((hasImage || hasVideo) && hasOther) {
                Intent docIntent = buildDocumentPickerIntent(normalizedMimes, allowMultiple);
                Intent galleryIntent = buildMediaGalleryPickerIntent(true, true, allowMultiple);
                Intent chooser = Intent.createChooser(docIntent, null);
                if (galleryIntent != null) {
                    chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[] { galleryIntent });
                }
                launchIntent = chooser;
            } else {
                launchIntent = buildDocumentPickerIntent(normalizedMimes, allowMultiple);
            }

            if (launchIntent == null) {
                filePathCallback.onReceiveValue(null);
                return true;
            }

            pendingFilePathCallback = filePathCallback;
            try {
                fileChooserLauncher.launch(launchIntent);
            } catch (ActivityNotFoundException e) {
                pendingFilePathCallback = null;
                filePathCallback.onReceiveValue(null);
            }
            return true;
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

            String[] allowedArray = allowed.toArray(new String[0]);
            if (
                ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                request.grant(allowedArray);
                return;
            }

            super.onPermissionRequest(new FilteredPermissionRequest(request, allowedArray));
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

    @RequiresApi(api = Build.VERSION_CODES.R)
    private static final class Api30Helper {
        static boolean isPhotoPickerExtensionReady() {
            return SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2;
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.TIRAMISU)
    private static final class Api33PhotoPickerHelper {
        static int getMaxPickLimit() {
            return MediaStore.getPickImagesMaxLimit();
        }
    }

    private boolean isPhotoPickerSupported() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return true;
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Api30Helper.isPhotoPickerExtensionReady();
    }

    private Intent buildMediaGalleryPickerIntent(boolean wantImage, boolean wantVideo, boolean allowMultiple) {
        if (isPhotoPickerSupported()) {
            Intent photoPicker = new Intent(MediaStore.ACTION_PICK_IMAGES);
            if (wantImage && !wantVideo) {
                photoPicker.setType("image/*");
            } else if (!wantImage && wantVideo) {
                photoPicker.setType("video/*");
            }
            if (allowMultiple && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                photoPicker.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, Api33PhotoPickerHelper.getMaxPickLimit());
            }
            if (photoPicker.resolveActivity(getPackageManager()) != null) {
                return photoPicker;
            }
        }

        Intent galleryIntent = new Intent(Intent.ACTION_PICK);
        if (wantImage && !wantVideo) {
            galleryIntent.setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*");
        } else if (!wantImage && wantVideo) {
            galleryIntent.setDataAndType(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video/*");
        } else {
            galleryIntent.setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "*/*");
            galleryIntent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "image/*", "video/*" });
        }
        if (allowMultiple) {
            galleryIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        if (galleryIntent.resolveActivity(getPackageManager()) != null) {
            return galleryIntent;
        }

        List<String> fallbackMimes = new ArrayList<>();
        if (wantImage) {
            fallbackMimes.add("image/*");
        }
        if (wantVideo) {
            fallbackMimes.add("video/*");
        }
        return buildDocumentPickerIntent(fallbackMimes, allowMultiple);
    }

    private Intent buildDocumentPickerIntent(List<String> mimeTypes, boolean allowMultiple) {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        if (allowMultiple) {
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        if (mimeTypes == null || mimeTypes.isEmpty()) {
            intent.setType("*/*");
            return intent;
        }
        if (mimeTypes.size() == 1) {
            intent.setType(mimeTypes.get(0));
            return intent;
        }
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toArray(new String[0]));
        return intent;
    }

    private static List<String> normalizeAcceptTypes(String[] rawAccepts) {
        Set<String> out = new LinkedHashSet<>();
        if (rawAccepts == null) {
            return new ArrayList<>(out);
        }
        for (String item : rawAccepts) {
            if (item == null) {
                continue;
            }
            for (String token : item.split(",")) {
                String trimmed = token.trim().toLowerCase(Locale.US);
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (trimmed.startsWith(".")) {
                    String ext = trimmed.substring(1);
                    String mapped = guessMimeTypeFromFilename("file." + ext);
                    if (mapped != null) {
                        out.add(mapped);
                    }
                } else if (trimmed.contains("/") && !"*/*".equals(trimmed)) {
                    out.add(trimmed);
                } else if ("*/*".equals(trimmed)) {
                    out.add("*/*");
                }
            }
        }
        return new ArrayList<>(out);
    }

    private static Uri[] extractPickerResultUris(int resultCode, Intent data) {
        if (resultCode != RESULT_OK || data == null) {
            return null;
        }
        List<Uri> results = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null && clip.getItemCount() > 0) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri itemUri = clip.getItemAt(i).getUri();
                if (itemUri != null) {
                    results.add(itemUri);
                }
            }
        } else if (data.getData() != null) {
            results.add(data.getData());
        }
        return results.isEmpty() ? null : results.toArray(new Uri[0]);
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

    private void injectAndroidInputCompatShim(WebView view) {
        String js =
            "(function(){" +
            "if(window.__ncInputShimInstalled){return;}" +
            "window.__ncInputShimInstalled=true;" +
            "function isEditableComposerInput(el){" +
            "if(!el||el.tagName!=='INPUT'){return false;}" +
            "var t=(el.type||'text').toLowerCase();" +
            "if(t!=='text'&&t!=='search'&&t!=='email'&&t!=='url'){return false;}" +
            "return !el.readOnly&&!el.disabled&&!!el.form;" +
            "}" +
            "function syncComposerForm(el){" +
            "if(!el||el.tagName!=='INPUT'){return;}" +
            "if(el.getAttribute('aria-label')!=='\u30e1\u30c3\u30bb\u30fc\u30b8\u3092\u9001\u4fe1'){return;}" +
            "if(!el.readOnly&&!el.disabled){" +
            "if(el.getAttribute('enterkeyhint')!=='send'){el.setAttribute('enterkeyhint','send');try{el.enterKeyHint='send';}catch(e){}}" +
            "if(el.form&&!el.form.querySelector('button[type=\"submit\"],input[type=\"submit\"]')){" +
            "var sb=document.createElement('button');" +
            "sb.type='submit';" +
            "sb.tabIndex=-1;" +
            "sb.setAttribute('aria-hidden','true');" +
            "sb.setAttribute('data-nc-compat-submit','1');" +
            "sb.style.cssText='position:fixed;left:-9999px;top:0;width:1px;height:1px;padding:0;margin:0;border:0;opacity:0.001;pointer-events:none;';" +
            "el.form.appendChild(sb);" +
            "}" +
            "}else{" +
            "if(el.hasAttribute('enterkeyhint')){el.removeAttribute('enterkeyhint');}" +
            "}" +
            "}" +
            "function syncAllComposers(){" +
            "try{" +
            "var nodes=document.querySelectorAll('input[aria-label=\"\u30e1\u30c3\u30bb\u30fc\u30b8\u3092\u9001\u4fe1\"]');" +
            "for(var i=0;i<nodes.length;i++){syncComposerForm(nodes[i]);}" +
            "}catch(e){}" +
            "}" +
            "function triggerFormSubmitOnce(input){" +
            "var form=input&&input.form;" +
            "if(!form||!isEditableComposerInput(input)){return false;}" +
            "var now=Date.now();" +
            "if(form.__ncLastSubmitAt&&(now-form.__ncLastSubmitAt)<120){return false;}" +
            "if(form.__ncSubmitting){return false;}" +
            "form.__ncSubmitting=true;" +
            "try{" +
            "if(typeof form.requestSubmit==='function'){form.requestSubmit();}" +
            "else{form.dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}));}" +
            "return true;" +
            "}finally{form.__ncSubmitting=false;}" +
            "}" +
            "function isEnterKeyEvent(ev){" +
            "if(!ev||ev.shiftKey||ev.altKey||ev.ctrlKey||ev.metaKey){return false;}" +
            "return ev.key==='Enter'||ev.code==='Enter'||ev.code==='NumpadEnter'||ev.keyCode===13||ev.which===13;" +
            "}" +
            "document.addEventListener('submit',function(ev){" +
            "var form=ev.target;" +
            "if(form&&form.tagName==='FORM'){" +
            "form.__ncLastSubmitAt=Date.now();" +
            "var active=document.activeElement;" +
            "if(isEditableComposerInput(active)&&active.form===form){" +
            "window.setTimeout(function(){" +
            "if(document.activeElement===active&&active.value===''){" +
            "try{active.setSelectionRange(0,0);}catch(e){}" +
            "}" +
            "},40);" +
            "}" +
            "}" +
            "},true);" +
            "document.addEventListener('focusin',function(ev){" +
            "syncComposerForm(ev.target);" +
            "},true);" +
            "document.addEventListener('compositionend',function(ev){" +
            "var el=ev.target;" +
            "if(!isEditableComposerInput(el)){return;}" +
            "el.__ncLastCompEndAt=Date.now();" +
            "if(el.__ncPendingCompSubmitAt&&(Date.now()-el.__ncPendingCompSubmitAt)<500){" +
            "el.__ncPendingCompSubmitAt=0;" +
            "window.setTimeout(function(){triggerFormSubmitOnce(el);},0);" +
            "}" +
            "},true);" +
            "document.addEventListener('keydown',function(ev){" +
            "var el=ev.target;" +
            "if(ev.defaultPrevented||!isEditableComposerInput(el)){return;}" +
            "syncComposerForm(el);" +
            "if(!isEnterKeyEvent(ev)){return;}" +
            "if(ev.isComposing||ev.keyCode===229){" +
            "if(ev.key==='Enter'||ev.code==='Enter'||ev.code==='NumpadEnter'){" +
            "el.__ncPendingCompSubmitAt=Date.now();" +
            "}" +
            "return;" +
            "}" +
            "ev.preventDefault();" +
            "if(el.__ncLastCompEndAt&&(Date.now()-el.__ncLastCompEndAt)<40){" +
            "window.setTimeout(function(){triggerFormSubmitOnce(el);},0);" +
            "}else{" +
            "triggerFormSubmitOnce(el);" +
            "}" +
            "},true);" +
            "document.addEventListener('keypress',function(ev){" +
            "var el=ev.target;" +
            "if(ev.defaultPrevented||!isEditableComposerInput(el)||!isEnterKeyEvent(ev)||ev.isComposing){return;}" +
            "ev.preventDefault();" +
            "triggerFormSubmitOnce(el);" +
            "},true);" +
            "document.addEventListener('beforeinput',function(ev){" +
            "var el=ev.target;" +
            "if(ev.defaultPrevented||!isEditableComposerInput(el)){return;}" +
            "if(ev.inputType==='insertLineBreak'||ev.inputType==='insertParagraph'){" +
            "ev.preventDefault();" +
            "window.setTimeout(function(){triggerFormSubmitOnce(el);},0);" +
            "}" +
            "},true);" +
            "var supportsDvh=false;" +
            "try{supportsDvh=!!(window.CSS&&typeof CSS.supports==='function'&&CSS.supports('height','100dvh'));}catch(e){}" +
            "var rootStyle=document.documentElement&&document.documentElement.style;" +
            "var rawSetProp=rootStyle&&rootStyle.setProperty?rootStyle.setProperty.bind(rootStyle):null;" +
            "try{" +
            "if(!document.getElementById('nc-android-layout-compat')){" +
            "var st=document.createElement('style');" +
            "st.id='nc-android-layout-compat';" +
            "st.textContent=" +
            "'[role=\"dialog\"]>form,[role=\"dialog\"]>div{max-height:calc(var(--nc-app-height,100vh) - 24px)!important;}'+" +
            "'[data-testid=\"stage-guide-modal\"]>div{display:flex!important;flex-direction:column!important;overflow-y:auto!important;}'+" +
            "'[role=\"dialog\"] .overflow-y-auto,[role=\"dialog\"] .nc-scroll{min-height:0!important;overscroll-behavior:contain;-webkit-overflow-scrolling:touch;touch-action:pan-y;}';" +
            "(document.head||document.documentElement).appendChild(st);" +
            "}" +
            "}catch(e){}" +
            "function safeAppHeightValue(val){" +
            "if(supportsDvh){return val;}" +
            "var s=String(val==null?'':val).trim().toLowerCase();" +
            "if(s.indexOf('dvh')>=0||s.indexOf('svh')>=0||s.indexOf('lvh')>=0){return Math.max(window.innerHeight||0,document.documentElement.clientHeight||0)+'px';}" +
            "return val;" +
            "}" +
            "function applySafeAppHeight(val){" +
            "if(!rootStyle||!rawSetProp){return;}" +
            "try{rawSetProp('--nc-app-height',safeAppHeightValue(val));}catch(e){}" +
            "}" +
            "function syncVisualViewportHeight(){" +
            "if(!rootStyle||!rawSetProp){return;}" +
            "try{" +
            "var vvH=(window.visualViewport&&window.visualViewport.height)||window.innerHeight||document.documentElement.clientHeight||0;" +
            "if(vvH>0){rawSetProp('--nc-app-height',vvH+'px');}" +
            "}catch(e){}" +
            "}" +
            "if(rootStyle&&rawSetProp){" +
            "try{" +
            "if(!supportsDvh){" +
            "rootStyle.setProperty=function(prop,val,prio){" +
            "if(prop==='--nc-app-height'){val=safeAppHeightValue(val);}" +
            "return rawSetProp(prop,val,prio);" +
            "};" +
            "}" +
            "syncVisualViewportHeight();" +
            "window.addEventListener('resize',syncVisualViewportHeight,{passive:true});" +
            "if(window.visualViewport&&window.visualViewport.addEventListener){" +
            "window.visualViewport.addEventListener('resize',syncVisualViewportHeight,{passive:true});" +
            "}" +
            "window.addEventListener('orientationchange',function(){" +
            "window.setTimeout(syncVisualViewportHeight,120);" +
            "},{passive:true});" +
            "document.addEventListener('focusin',function(ev){" +
            "var el=ev&&ev.target;" +
            "if(!el||!(el.tagName==='INPUT'||el.tagName==='TEXTAREA'||el.tagName==='SELECT')){return;}" +
            "if(el.closest&&el.closest('[role=\"dialog\"]')){" +
            "window.setTimeout(function(){" +
            "try{el.scrollIntoView({block:'nearest',inline:'nearest'});}catch(e){}" +
            "},140);" +
            "}" +
            "},true);" +
            "}catch(e){}" +
            "}" +
            "window.__ncLastSelectAt=0;" +
            "function markSelectActive(ev){if(ev&&ev.target&&ev.target.tagName==='SELECT'){window.__ncLastSelectAt=Date.now();}}" +
            "document.addEventListener('touchstart',markSelectActive,true);" +
            "document.addEventListener('mousedown',markSelectActive,true);" +
            "document.addEventListener('pointerdown',markSelectActive,true);" +
            "document.addEventListener('focusin',markSelectActive,true);" +
            "function resetDocScroll(){" +
            "try{" +
            "if(window.scrollX!==0||window.scrollY!==0){window.scrollTo(0,0);}" +
            "if(document.documentElement&&(document.documentElement.scrollTop!==0||document.documentElement.scrollLeft!==0)){" +
            "document.documentElement.scrollTop=0;document.documentElement.scrollLeft=0;" +
            "}" +
            "if(document.body&&(document.body.scrollTop!==0||document.body.scrollLeft!==0)){" +
            "document.body.scrollTop=0;document.body.scrollLeft=0;" +
            "}" +
            "}catch(e){}" +
            "}" +
            "function recoverSelectViewport(){" +
            "var recentSelect=window.__ncLastSelectAt&&(Date.now()-window.__ncLastSelectAt)<1200;" +
            "var ae=document.activeElement;" +
            "var selectFocused=ae&&ae.tagName==='SELECT';" +
            "if(selectFocused){try{ae.blur();}catch(e){}}" +
            "if(recentSelect||selectFocused){resetDocScroll();}" +
            "ae=document.activeElement;" +
            "var isText=ae&&(ae.tagName==='INPUT'||ae.tagName==='TEXTAREA'||ae.isContentEditable);" +
            "if(!isText&&rootStyle){" +
            "try{" +
            "applySafeAppHeight('100dvh');" +
            "rootStyle.setProperty('--nc-app-offset-top','0px');" +
            "}catch(e){}" +
            "}" +
            "if(recentSelect||selectFocused){try{window.dispatchEvent(new Event('resize'));}catch(e){}}" +
            "}" +
            "window.__ncRecoverSelectViewport=recoverSelectViewport;" +
            "document.addEventListener('change',function(ev){" +
            "if(ev.target&&ev.target.tagName==='SELECT'){window.__ncLastSelectAt=Date.now();window.setTimeout(recoverSelectViewport,20);}" +
            "},true);" +
            "document.addEventListener('blur',function(ev){" +
            "if(ev.target&&ev.target.tagName==='SELECT'){window.__ncLastSelectAt=Date.now();window.setTimeout(resetDocScroll,10);}" +
            "},true);" +
            "window.addEventListener('scroll',function(){" +
            "if(window.__ncLastSelectAt&&(Date.now()-window.__ncLastSelectAt)<800){resetDocScroll();}" +
            "},{passive:true});" +
            "document.addEventListener('click',function(ev){" +
            "try{" +
            "var btn=ev.target&&ev.target.closest?ev.target.closest('button[data-action=\"dropdown-version-upgrade\"]'):null;" +
            "if(!btn||typeof window.__nightcordTriggerWebUpdate!=='function'){return;}" +
            "var now=Date.now();" +
            "if(window.__ncLastWebSyncAt&&(now-window.__ncLastWebSyncAt)<1000){ev.preventDefault();ev.stopPropagation();if(typeof ev.stopImmediatePropagation==='function'){ev.stopImmediatePropagation();}return;}" +
            "window.__ncLastWebSyncAt=now;" +
            "ev.preventDefault();" +
            "ev.stopPropagation();" +
            "if(typeof ev.stopImmediatePropagation==='function'){ev.stopImmediatePropagation();}" +
            "window.__nightcordTriggerWebUpdate();" +
            "}catch(e){}" +
            "},true);" +
            "syncAllComposers();" +
            "if(typeof MutationObserver==='function'){" +
            "var obs=new MutationObserver(function(){syncAllComposers();});" +
            "obs.observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['readonly','aria-readonly','disabled']});" +
            "}" +
            "})();";
        view.evaluateJavascript(js, null);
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
            "fetch(blobUrl).then(function(r){return r.blob();}).then(function(fb){streamBlob(fb,filename,mime||fb.type);}).catch(function(){});" +
            "};" +
            "var origClick=HTMLAnchorElement.prototype.click;" +
            "HTMLAnchorElement.prototype.click=function(){" +
            "try{" +
            "var href=this.getAttribute('href')||this.href||'';" +
            "var hasDl=this.hasAttribute('download');" +
            "var dl=this.getAttribute('download')||this.download||'';" +
            "if((href.indexOf('blob:')===0||href.indexOf('data:')===0)&&(hasDl||dl)){" +
            "var b=blobMap.get(href);" +
            "var outName=dl||'nightcord-export';" +
            "if(b&&streamBlob(b,outName,b.type)){return;}" +
            "fetch(href).then(function(r){return r.blob();}).then(function(fb){streamBlob(fb,outName,fb.type);}).catch(function(){});" +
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
            "var dl=t.getAttribute('download')||t.download||'nightcord-export';" +
            "if(href.indexOf('blob:')===0||href.indexOf('data:')===0){" +
            "ev.preventDefault();" +
            "window.__ncStreamBlobUrl(href,dl,'');" +
            "}" +
            "}catch(e){}" +
            "},true);" +
            "})();";
        view.evaluateJavascript(js, null);
    }

    private static boolean isGalleryMediaMime(String mimeType) {
        if (mimeType == null) {
            return false;
        }
        String lower = mimeType.toLowerCase(Locale.US);
        if (lower.startsWith("video/")) {
            return true;
        }
        return lower.startsWith("image/") && !"image/svg+xml".equals(lower);
    }

    private void exportCompletedFile(SafExportRequest request) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isGalleryMediaMime(request.mimeType)) {
            exportExecutor.execute(() -> saveMediaToGalleryOrFallback(request));
            return;
        }
        enqueueSafExport(request);
    }

    @RequiresApi(api = Build.VERSION_CODES.Q)
    private void saveMediaToGalleryOrFallback(SafExportRequest request) {
        ContentResolver resolver = getContentResolver();
        boolean isVideo = request.mimeType != null && request.mimeType.toLowerCase(Locale.US).startsWith("video/");
        Uri collection = isVideo
            ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            : MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String relDir = (isVideo ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES) + File.separator + "Nightcord";

        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, request.filename);
        values.put(MediaStore.MediaColumns.MIME_TYPE, request.mimeType);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, relDir);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri inserted = null;
        try {
            inserted = resolver.insert(collection, values);
            if (inserted == null) {
                throw new IOException("MediaStore insert returned null");
            }
            try (InputStream in = new BufferedInputStream(new FileInputStream(request.tempFile));
                 OutputStream rawOut = resolver.openOutputStream(inserted, "w")) {
                if (rawOut == null) {
                    throw new IOException("Unable to open MediaStore output stream");
                }
                try (OutputStream out = new BufferedOutputStream(rawOut, 65536)) {
                    byte[] buffer = new byte[65536];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                    }
                    out.flush();
                }
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(inserted, done, null, null);

            String displayName = queryDisplayName(resolver, inserted, request.filename);
            deleteFileQuietly(request.tempFile);
            mainHandler.post(() ->
                Toast.makeText(
                    MainActivity.this,
                    getLocalizedSavedToGalleryMessage(displayName),
                    Toast.LENGTH_SHORT
                ).show()
            );
        } catch (Exception e) {
            if (inserted != null) {
                try {
                    resolver.delete(inserted, null, null);
                } catch (Exception ignored) {
                }
            }
            enqueueSafExport(request);
        }
    }

    private void enqueueSafExport(SafExportRequest request) {
        mainHandler.post(() -> {
            if (isFinishing() || isDestroyed()) {
                deleteFileQuietly(request.tempFile);
                return;
            }
            safExportQueue.offer(request);
            pumpNextSafExport();
        });
    }

    private void pumpNextSafExport() {
        if (activeSafExport != null || safExportLauncher == null) {
            return;
        }
        SafExportRequest next = safExportQueue.poll();
        if (next == null) {
            return;
        }
        activeSafExport = next;
        try {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType(next.mimeType);
            intent.putExtra(Intent.EXTRA_TITLE, next.filename);
            safExportLauncher.launch(intent);
        } catch (ActivityNotFoundException e) {
            deleteFileQuietly(next.tempFile);
            activeSafExport = null;
            Toast.makeText(this, getLocalizedSaveFailedMessage(), Toast.LENGTH_SHORT).show();
            pumpNextSafExport();
        }
    }

    private void writeTempExportToUri(SafExportRequest request, Uri targetUri) {
        try {
            ContentResolver resolver = getContentResolver();
            OutputStream out;
            try {
                out = resolver.openOutputStream(targetUri, "w");
            } catch (Exception ignored) {
                out = null;
            }
            if (out == null) {
                out = resolver.openOutputStream(targetUri);
            }
            if (out == null) {
                throw new IOException("Unable to open SAF output stream");
            }

            try (InputStream in = new BufferedInputStream(new FileInputStream(request.tempFile));
                 OutputStream wrappedOut = new BufferedOutputStream(out, 65536)) {
                byte[] buffer = new byte[65536];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    wrappedOut.write(buffer, 0, read);
                }
                wrappedOut.flush();
            }

            String savedDisplayName = queryDisplayName(resolver, targetUri, request.filename);
            mainHandler.post(() ->
                Toast.makeText(
                    MainActivity.this,
                    getLocalizedSavedMessage(savedDisplayName),
                    Toast.LENGTH_SHORT
                ).show()
            );
        } catch (IOException | SecurityException e) {
            mainHandler.post(() ->
                Toast.makeText(MainActivity.this, getLocalizedSaveFailedMessage(), Toast.LENGTH_SHORT).show()
            );
        } finally {
            deleteFileQuietly(request.tempFile);
        }
    }

    private static String queryDisplayName(ContentResolver resolver, Uri uri, String fallbackName) {
        try (Cursor cursor = resolver.query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String name = cursor.getString(idx);
                    if (name != null && !name.trim().isEmpty()) {
                        return name.trim();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return fallbackName;
    }

    private void cleanupStaleExportTemps() {
        File cacheDir = getCacheDir();
        if (cacheDir == null || !cacheDir.isDirectory()) {
            return;
        }
        File[] files = cacheDir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (f != null && f.isFile() && f.getName().startsWith(TEMP_EXPORT_PREFIX)) {
                deleteFileQuietly(f);
            }
        }
    }

    private static void deleteFileQuietly(File file) {
        if (file != null && file.exists()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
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
        String extMime = guessMimeTypeFromFilename(filename);
        String cleaned = mimeType == null ? "" : mimeType.split(";")[0].trim().toLowerCase(Locale.US);
        if (
            !cleaned.isEmpty() &&
            !"application/octet-stream".equals(cleaned) &&
            cleaned.contains("/") &&
            cleaned.length() <= 120
        ) {
            return cleaned;
        }
        if (extMime != null) {
            return extMime;
        }
        return "application/octet-stream";
    }

    private static String guessMimeTypeFromFilename(String filename) {
        if (filename == null) {
            return null;
        }
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot >= filename.length() - 1) {
            return null;
        }
        String ext = filename.substring(dot + 1).toLowerCase(Locale.US);
        switch (ext) {
            case "json":
                return "application/json";
            case "txt":
                return "text/plain";
            case "md":
                return "text/markdown";
            case "csv":
                return "text/csv";
            case "mp3":
                return "audio/mpeg";
            case "wav":
                return "audio/wav";
            case "ogg":
                return "audio/ogg";
            case "m4a":
                return "audio/mp4";
            case "aac":
                return "audio/aac";
            case "flac":
                return "audio/flac";
            case "webm":
                return "video/webm";
            case "mp4":
                return "video/mp4";
            case "mov":
                return "video/quicktime";
            case "png":
                return "image/png";
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "webp":
                return "image/webp";
            case "gif":
                return "image/gif";
            case "svg":
                return "image/svg+xml";
            case "pdf":
                return "application/pdf";
            case "zip":
                return "application/zip";
            default:
                String guessed = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                return guessed != null && !guessed.isEmpty() ? guessed : null;
        }
    }

    private static class SafExportRequest {
        final String filename;
        final String mimeType;
        final File tempFile;

        SafExportRequest(String filename, String mimeType, File tempFile) {
            this.filename = filename;
            this.mimeType = mimeType;
            this.tempFile = tempFile;
        }
    }

    private static class PendingDownload {
        final String filename;
        final String mimeType;
        final long expectedBytes;
        long writtenBytes;
        final OutputStream outputStream;
        final File tempFile;

        PendingDownload(
            String filename,
            String mimeType,
            long expectedBytes,
            OutputStream outputStream,
            File tempFile
        ) {
            this.filename = filename;
            this.mimeType = mimeType;
            this.expectedBytes = expectedBytes;
            this.outputStream = outputStream;
            this.tempFile = tempFile;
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
                File cacheDir = getCacheDir();
                if (cacheDir == null || (!cacheDir.exists() && !cacheDir.mkdirs())) {
                    return "";
                }
                String sid = UUID.randomUUID().toString();
                File tempFile = new File(cacheDir, TEMP_EXPORT_PREFIX + sid + ".tmp");
                OutputStream rawOut = new BufferedOutputStream(new FileOutputStream(tempFile), 65536);
                sessions.put(
                    sid,
                    new PendingDownload(filename, mimeType, totalBytes, rawOut, tempFile)
                );
                return sid;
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
                exportCompletedFile(new SafExportRequest(pending.filename, pending.mimeType, pending.tempFile));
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
            deleteFileQuietly(pending.tempFile);
        }
    }

    private void injectRuntimeDiagnosticsMonitor(WebView view) {
        if (view == null || bridgeToken == null) {
            return;
        }
        String quotedToken = org.json.JSONObject.quote(bridgeToken);
        String js =
            "(function(){" +
            "if(window.__ncDiagMonitorInstalled){return;}" +
            "window.__ncDiagMonitorInstalled=true;" +
            "var TOKEN=" + quotedToken + ";" +
            "var diag=window.__nightcordDiagnostics;" +
            "if(!diag){return;}" +
            "function safeStr(v){try{return String(v==null?'':v);}catch(e){return '';}}" +
            "function isTelemetryNoiseUrl(u){var s=safeStr(u).toLowerCase();return s.indexOf('cloudflareinsights.com')>=0||s.indexOf('/cdn-cgi/rum')>=0;}" +
            "function rootEmpty(){try{var r=document.getElementById('root');return !r||r.childElementCount===0;}catch(e){return false;}}" +
            "function report(type,sev,mod,title,msg,loc,stack,url,httpStatus){" +
            "if(isTelemetryNoiseUrl(url)){return;}" +
            "try{diag.reportWebError(TOKEN,safeStr(type),safeStr(sev),safeStr(mod),safeStr(title),safeStr(msg),safeStr(loc),safeStr(stack),safeStr(url),Number(httpStatus)||0);}catch(e){}" +
            "}" +
            "window.__nightcordOpenDiagnostics=function(){try{diag.openDiagnostics(TOKEN);}catch(e){}};" +
            "window.__nightcordTriggerWebUpdate=function(){try{diag.triggerWebCacheSync(TOKEN);}catch(e){}};" +
            "window.__ncReportReactError=function(err,info){" +
            "var m=safeStr(err&&err.message?err.message:err);" +
            "var s=safeStr((err&&err.stack?err.stack:'')+(info&&info.componentStack?'\\n'+info.componentStack:''));" +
            "window.__ncLastFatalReactError=m;" +
            "report('REACT_RENDER_ERROR','FATAL','React', 'React 组件渲染异常', m, '', s, location.href, 0);" +
            "};" +
            "window.addEventListener('error',function(ev){" +
            "try{" +
            "var t=ev&&ev.target;" +
            "if(t&&t!==window&&t.tagName){" +
            "var tag=t.tagName.toUpperCase();" +
            "if(tag==='SCRIPT'||tag==='LINK'||tag==='IMG'||tag==='VIDEO'||tag==='AUDIO'){" +
            "var assetUrl=t.src||t.href||'';" +
            "if(isTelemetryNoiseUrl(assetUrl)){return;}" +
            "var isCritical=(tag==='SCRIPT'||tag==='LINK');" +
            "if(isCritical&&rootEmpty()){window.__ncLastFatalReactError='核心资源加载失败: '+assetUrl;}" +
            "report('WEB_RESOURCE_LOAD_ERROR',isCritical?'ERROR':'WARN','WebResource','静态资源加载失败 ('+tag+')','加载资源失败: '+assetUrl,location.href,'',assetUrl,0);" +
            "return;" +
            "}" +
            "}" +
            "var msg=safeStr(ev&&ev.message?ev.message:'JavaScript Runtime Error');" +
            "var loc=safeStr((ev&&ev.filename?ev.filename:'')+(ev&&ev.lineno?':'+ev.lineno:'')+(ev&&ev.colno?':'+ev.colno:''));" +
            "var stk=safeStr(ev&&ev.error&&ev.error.stack?ev.error.stack:'');" +
            "if(rootEmpty()){window.__ncLastFatalReactError=msg;}" +
            "report('JS_UNCAUGHT_ERROR',rootEmpty()?'FATAL':'ERROR','JavaScript','前端脚本未捕获异常',msg,loc,stk,location.href,0);" +
            "}catch(e){}" +
            "},true);" +
            "window.addEventListener('unhandledrejection',function(ev){" +
            "try{" +
            "var r=ev?ev.reason:null;" +
            "var msg=safeStr(r&&r.message?r.message:r||'Unhandled Promise Rejection');" +
            "var stk=safeStr(r&&r.stack?r.stack:'');" +
            "if(rootEmpty()){window.__ncLastFatalReactError=msg;}" +
            "report('JS_UNHANDLED_REJECTION',rootEmpty()?'FATAL':'ERROR','JavaScript','未处理的 Promise 异常',msg,location.href,stk,location.href,0);" +
            "}catch(e){}" +
            "});" +
            "if(typeof window.fetch==='function'){" +
            "var origFetch=window.fetch.bind(window);" +
            "window.fetch=function(input,init){" +
            "var reqUrl=(typeof input==='string')?input:(input&&input.url?input.url:'');" +
            "if(isTelemetryNoiseUrl(reqUrl)){return Promise.resolve(new Response('',{status:204,statusText:'No Content'}));}" +
            "return origFetch(input,init).then(function(resp){" +
            "if(resp&&!resp.ok){" +
            "report('WEB_FETCH_HTTP_ERROR',resp.status>=500?'ERROR':'WARN','WebNetwork','网络请求返回 HTTP '+resp.status,reqUrl+' -> HTTP '+resp.status,location.href,'',reqUrl,resp.status);" +
            "}" +
            "return resp;" +
            "},function(err){" +
            "report('WEB_FETCH_NETWORK_ERROR','WARN','WebNetwork','网络请求异常',reqUrl+' -> '+safeStr(err&&err.message?err.message:err),location.href,safeStr(err&&err.stack?err.stack:''),reqUrl,0);" +
            "throw err;" +
            "});" +
            "};" +
            "}" +
            "})();";
        view.evaluateJavascript(js, null);
    }

    private class NightcordDiagnosticsBridge {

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
        public void reportWebError(
            String token,
            String type,
            String severity,
            String module,
            String title,
            String message,
            String location,
            String stackTrace,
            String url,
            int httpStatus
        ) {
            if (!authorize(token) || diagnostics == null) {
                return;
            }
            diagnostics.recordError(
                type,
                severity,
                module,
                title,
                message,
                "",
                stackTrace,
                location,
                message,
                url,
                httpStatus,
                "",
                "",
                null
            );
            if (NightcordDiagnostics.SEV_FATAL.equals(severity) && !appPageLoaded.get()) {
                mainHandler.post(() -> handleStartupRenderFailure(type, title, message));
            }
        }

        @JavascriptInterface
        public void openDiagnostics(String token) {
            if (!authorize(token)) {
                return;
            }
            mainHandler.post(() -> openDiagnosticsActivity(lastBootErrorId));
        }

        @JavascriptInterface
        public void triggerWebCacheSync(String token) {
            if (!authorize(token)) {
                return;
            }
            mainHandler.post(MainActivity.this::startCacheSync);
        }
    }
}
