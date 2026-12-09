package xyz.esahhk.nightcord;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ext.SdkExtensions;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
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
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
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
import androidx.annotation.RequiresApi;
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

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService cacheExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService exportExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean syncInFlight = new AtomicBoolean(false);
    private final AtomicBoolean appPageLoaded = new AtomicBoolean(false);
    private final Queue<SafExportRequest> safExportQueue = new ArrayDeque<>();

    private NightcordWebCacheManager cacheManager;
    private String bridgeToken;
    private NightcordDownloadBridge downloadBridge;
    private ActivityResultLauncher<Intent> safExportLauncher;
    private ActivityResultLauncher<Intent> fileChooserLauncher;
    private ValueCallback<Uri[]> pendingFilePathCallback;
    private SafExportRequest activeSafExport;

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
    private Button bootRetryButton;
    private int lastProgressPercent = -1;
    private final Runnable fallbackHideRunnable = this::hideBootOverlayIfReady;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().setBackgroundDrawable(new ColorDrawable(0xFF3E365B));

        cleanupStaleExportTemps();
        cacheManager = new NightcordWebCacheManager(this);
        bridgeToken = generateBridgeToken();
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
        webView.setOnScrollChangeListener((v, scrollX, scrollY, oldScrollX, oldScrollY) -> {
            if (scrollX != 0 || scrollY != 0) {
                v.scrollTo(0, 0);
            }
        });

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
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) {
            return;
        }
        WebView webView = this.bridge != null ? this.bridge.getWebView() : null;
        if (webView == null) {
            return;
        }
        webView.scrollTo(0, 0);
        if (isWebViewCurrentlyOnTrustedOrigin()) {
            webView.evaluateJavascript(
                "window.__ncRecoverSelectViewport&&window.__ncRecoverSelectViewport();",
                null
            );
        }
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(fallbackHideRunnable);
        stopIndeterminateAnimation();
        cacheExecutor.shutdownNow();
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

    private void startCacheSync() {
        if (!syncInFlight.compareAndSet(false, true)) {
            return;
        }
        mainHandler.removeCallbacks(fallbackHideRunnable);
        mainHandler.post(() -> {
            if (bootOverlay != null) {
                bootOverlay.animate().cancel();
                bootOverlay.setAlpha(1f);
                bootOverlay.setVisibility(View.VISIBLE);
                bootOverlay.bringToFront();
            }
            if (bootRetryButton != null) {
                bootRetryButton.setVisibility(View.GONE);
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
            } finally {
                syncInFlight.set(false);
            }
        });
    }

    private void onCacheSyncFinished(NightcordWebCacheManager.SyncResult result) {
        if (!result.canEnterApp) {
            applyBootProgressUi(
                new NightcordWebCacheManager.ProgressInfo(result.status, 0, 0, -1)
            );
            if (bootRetryButton != null) {
                bootRetryButton.setVisibility(View.VISIBLE);
            }
            return;
        }

        if (bootUrlView != null) {
            bootUrlView.setText(
                result.remoteVersion != null && !result.remoteVersion.isEmpty()
                    ? START_URL + "  ·  v" + result.remoteVersion
                    : START_URL
            );
        }

        long delayMs = result.status == NightcordWebCacheManager.Status.UPDATE_COMPLETE ? 160L : 0L;
        Runnable loadStartUrl = () -> {
            WebView webView = bridge != null ? bridge.getWebView() : null;
            if (webView == null || isFinishing() || isDestroyed()) {
                return;
            }
            appPageLoaded.set(false);
            webView.loadUrl(START_URL);
            mainHandler.removeCallbacks(fallbackHideRunnable);
            mainHandler.postDelayed(fallbackHideRunnable, 5500L);
        };
        if (delayMs == 0L) {
            loadStartUrl.run();
        } else {
            mainHandler.postDelayed(loadStartUrl, delayMs);
        }
    }

    private void waitForWebUiPaintedAndHide(WebView webView, int attempt) {
        if (appPageLoaded.get() || webView == null || isFinishing() || isDestroyed()) {
            return;
        }
        webView.evaluateJavascript(
            "(function(){var r=document.getElementById('root');return !!(r&&r.childElementCount>0&&document.readyState!=='loading');})()",
            value -> {
                if (appPageLoaded.get() || isFinishing() || isDestroyed()) {
                    return;
                }
                if ("true".equals(value)) {
                    webView.postDelayed(this::hideBootOverlayIfReady, 50L);
                } else if (attempt < 75) {
                    mainHandler.postDelayed(() -> waitForWebUiPaintedAndHide(webView, attempt + 1), 60L);
                } else {
                    hideBootOverlayIfReady();
                }
            }
        );
    }

    private void hideBootOverlayIfReady() {
        mainHandler.removeCallbacks(fallbackHideRunnable);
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
                    detail = "离线状态下已安全载入上次完整校验通过的版本。";
                    taskLabel = "离线缓存就绪";
                    break;
                case UPDATE_FAILED_FALLBACK:
                    title = "更新失败，继续使用上次版本";
                    detail = "新版本未完整获取，已自动回退到上次可用缓存。";
                    taskLabel = "已安全回退";
                    break;
                case FIRST_BOOT_OFFLINE:
                default:
                    title = "首次启动需要联网";
                    detail = "尚未保存完整离线网页版本。请连接网络完成首次资源下载与校验后重试。";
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
                case UPDATE_FAILED_FALLBACK:
                    title = "更新失敗・前回のバージョンで続行";
                    detail = "新バージョンの取得に失敗したため、前回のキャッシュを維持します。";
                    taskLabel = "フォールバック完了";
                    break;
                case FIRST_BOOT_OFFLINE:
                default:
                    title = "初回起動時はインターネット接続が必要です";
                    detail = "完全なオフラインデータ未保存のため起動できません。接続後に再試行してください。";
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
                case UPDATE_FAILED_FALLBACK:
                    title = "Update failed — using previous version";
                    detail = "Incomplete update discarded; keeping your last working version.";
                    taskLabel = "Restored fallback";
                    break;
                case FIRST_BOOT_OFFLINE:
                default:
                    title = "Internet Required on First Launch";
                    detail = "Connect to download and verify Nightcord once before using offline mode.";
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
        if (bootRetryButton != null) {
            bootRetryButton.setVisibility(isOfflineBlock ? View.VISIBLE : View.GONE);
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
                injectAndroidInputCompatShim(view);
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            if (url != null && isTrustedNightcordUri(Uri.parse(url))) {
                injectBlobDownloadShim(view);
                injectAndroidInputCompatShim(view);
                waitForWebUiPaintedAndHide(view, 0);
            }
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
            "resetDocScroll();" +
            "var ae=document.activeElement;" +
            "if(ae&&ae.tagName==='SELECT'){try{ae.blur();}catch(e){}}" +
            "ae=document.activeElement;" +
            "var isText=ae&&(ae.tagName==='INPUT'||ae.tagName==='TEXTAREA'||ae.isContentEditable);" +
            "if(!isText){" +
            "try{" +
            "document.documentElement.style.setProperty('--nc-app-height','100dvh');" +
            "document.documentElement.style.setProperty('--nc-app-offset-top','0px');" +
            "}catch(e){}" +
            "}" +
            "try{window.dispatchEvent(new Event('resize'));}catch(e){}" +
            "}" +
            "window.__ncRecoverSelectViewport=recoverSelectViewport;" +
            "document.addEventListener('change',function(ev){" +
            "if(ev.target&&ev.target.tagName==='SELECT'){window.setTimeout(recoverSelectViewport,20);}" +
            "},true);" +
            "document.addEventListener('blur',function(ev){" +
            "if(ev.target&&ev.target.tagName==='SELECT'){window.setTimeout(resetDocScroll,10);}" +
            "},true);" +
            "window.addEventListener('scroll',function(){" +
            "var ae=document.activeElement;" +
            "if(!ae||ae.tagName==='SELECT'||ae===document.body||ae===document.documentElement){resetDocScroll();}" +
            "},{passive:true});" +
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
}
