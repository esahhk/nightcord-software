package xyz.esahhk.nightcord;

import android.content.Context;
import android.content.res.AssetManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.webkit.WebResourceResponse;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class NightcordWebCacheManager {

    public static final String TRUSTED_HOST = "nightcord.esahhk.xyz";
    public static final String TRUSTED_ORIGIN = "https://nightcord.esahhk.xyz";
    public static final String OFFICIAL_VERSION_MANIFEST_URL = "https://nightcord.esahhk.xyz/version.json";
    public static final String VERSION_MANIFEST_URL =
        "https://raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json";
    public static final String[] VERSION_MANIFEST_URLS = new String[] {
        OFFICIAL_VERSION_MANIFEST_URL,
        VERSION_MANIFEST_URL,
    };
    public static final String BUILTIN_ASSET_ROOT = "nightcord-builtin";
    public static final String BUILTIN_DIST_ROOT = BUILTIN_ASSET_ROOT + "/dist";
    public static final String BUILTIN_META_PATH = BUILTIN_ASSET_ROOT + "/builtin-meta.json";

    public static final String SOURCE_ONLINE_CACHE = "online_cache";
    public static final String SOURCE_APK_BUILTIN = "apk_builtin";
    public static final String SOURCE_HISTORICAL_CACHE = "historical_cache";
    public static final String SOURCE_NONE = "none";

    private static final int MAX_HISTORICAL_VERSIONS = 1;
    private static final int CONNECT_TIMEOUT_MS = 6000;
    private static final int READ_TIMEOUT_MS = 18000;
    private static final int VERSION_CONNECT_TIMEOUT_MS = 4500;
    private static final int VERSION_READ_TIMEOUT_MS = 8500;
    private static final int MAX_VERSION_MANIFEST_BYTES = 64 * 1024;
    private static final int MAX_ASSET_BYTES = 24 * 1024 * 1024;
    private static final String USER_AGENT = "NightcordClient/2.7.0 (Android)";
    private static final SecureRandom NONCE_RANDOM = new SecureRandom();

    private static final String[] CORE_PATHS = new String[] {
        "/favicon.svg",
        "/favicon-32x32.png",
        "/apple-touch-icon.png",
        "/k-avatar-512.png",
        "/assets/avatars/enanan.png",
        "/assets/avatars/amia.png",
    };

    private static final Pattern HTML_ATTR_PATTERN = Pattern.compile(
        "\\b(?:src|href|content|poster)\\s*=\\s*[\"']([^\"']+)[\"']",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SCRIPT_TAG_PATTERN = Pattern.compile(
        "<script\\b",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern ASSETS_LITERAL_PATTERN = Pattern.compile(
        "[\"'`](/(?:assets|src/assets)/[A-Za-z0-9_./-]+\\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|gif|ico|woff2?|ttf|otf|json|mp3|wav|ogg|mp4|webm|wasm))[\"'`]"
    );
    private static final Pattern REL_CHUNK_PATTERN = Pattern.compile(
        "[\"'`](\\.\\.?/[A-Za-z0-9_./-]+\\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|gif|ico|woff2?|ttf|otf|json|mp3|wav|ogg|mp4|webm|wasm))[\"'`]"
    );
    private static final Pattern CSS_URL_PATTERN = Pattern.compile(
        "url\\(\\s*[\"']?([^)\"']+)[\"']?\\s*\\)",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern STATIC_EXT_PATTERN = Pattern.compile(
        "\\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|gif|ico|woff2?|ttf|otf|json|txt|mp3|wav|ogg|mp4|webm|wasm)$",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern NON_WEB_ARCHIVE_EXT_PATTERN = Pattern.compile(
        "\\.(?:map|apk|aab|exe|msi|ipa|tar\\.gz|tgz|zip|dmg|deb|rpm|appimage|7z|pkg|tar|gz|bz2|xz|sig|asc)$",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CRITICAL_CODE_STYLE_EXT_PATTERN = Pattern.compile(
        "\\.(?:css|js|mjs|wasm)$",
        Pattern.CASE_INSENSITIVE
    );

    public enum Status {
        CHECKING_UPDATE,
        DOWNLOADING_UPDATE,
        VERIFYING_RESOURCES,
        UPDATE_COMPLETE,
        USING_LOCAL_VERSION,
        OFFLINE_USING_CACHED,
        OFFLINE_USING_BUILTIN,
        FIRST_BOOT_OFFLINE,
        UPDATE_FAILED_FALLBACK,
    }

    public static final class ProgressInfo {
        public final Status status;
        public final int completed;
        public final int total;
        public final int percent;

        public ProgressInfo(Status status, int completed, int total, int percent) {
            this.status = status;
            this.completed = completed;
            this.total = total;
            this.percent = percent;
        }
    }

    public interface StatusCallback {
        void onProgress(ProgressInfo progress);
    }

    public static final class BuiltinMeta {
        public final String webVersion;
        public final String commitSha;
        public final String buildTime;
        public final int fileCount;
        public final Map<String, String> files;

        public BuiltinMeta(
            String webVersion,
            String commitSha,
            String buildTime,
            int fileCount,
            Map<String, String> files
        ) {
            this.webVersion = webVersion;
            this.commitSha = commitSha;
            this.buildTime = buildTime;
            this.fileCount = fileCount;
            this.files = files;
        }
    }

    public interface BuiltinProvider {
        boolean isAvailable();
        InputStream openAsset(String assetRelativePath) throws IOException;
        byte[] readAllBytes(String assetRelativePath) throws IOException;
    }

    public interface RemoteTransport {
        byte[] fetchUrlBytes(String url, Map<String, String> headers, int connectTimeoutMs, int readTimeoutMs)
            throws IOException;
    }

    public static final class SyncResult {
        public final Status status;
        public final boolean canEnterApp;
        public final String versionId;
        public final String remoteVersion;
        public final String resourceSource;
        public final String commitSha;
        public final String buildTime;
        public final String errorId;
        public final String errorSummary;

        SyncResult(
            Status status,
            boolean canEnterApp,
            String versionId,
            String remoteVersion,
            String resourceSource,
            String commitSha,
            String buildTime,
            String errorId,
            String errorSummary
        ) {
            this.status = status;
            this.canEnterApp = canEnterApp;
            this.versionId = versionId;
            this.remoteVersion = remoteVersion;
            this.resourceSource = resourceSource;
            this.commitSha = commitSha;
            this.buildTime = buildTime;
            this.errorId = errorId;
            this.errorSummary = errorSummary;
        }
    }

    private final Context appContext;
    private final File cacheRootDir;
    private final File stagingDir;
    private final File versionsDir;
    private final File currentPointerFile;
    private final BuiltinProvider builtinProvider;
    private final RemoteTransport transport;
    private final NightcordDiagnostics diagnostics;
    private final boolean networkStatusOverride;
    private final Boolean forcedNetworkConnected;

    private volatile File activeVersionDir;
    private volatile String activeVersionId;
    private volatile String activeRemoteVersion;
    private volatile String activeResourceSource = SOURCE_NONE;
    private volatile BuiltinMeta verifiedBuiltinMeta;
    private volatile boolean builtinChecked = false;
    private volatile int chromiumMajorVersion = 0;

    public NightcordWebCacheManager(Context context) {
        this.appContext = context.getApplicationContext();
        this.cacheRootDir = new File(this.appContext.getFilesDir(), "webcache");
        this.stagingDir = new File(this.cacheRootDir, "staging");
        this.versionsDir = new File(this.cacheRootDir, "versions");
        this.currentPointerFile = new File(this.cacheRootDir, "current.json");
        this.builtinProvider = new AssetManagerBuiltinProvider(this.appContext.getAssets());
        this.transport = new HttpRemoteTransport();
        this.diagnostics = NightcordDiagnostics.getInstance(this.appContext);
        this.networkStatusOverride = false;
        this.forcedNetworkConnected = null;
    }

    public NightcordWebCacheManager(
        File cacheRootDir,
        BuiltinProvider builtinProvider,
        RemoteTransport transport,
        NightcordDiagnostics diagnostics,
        Boolean forcedNetworkConnected
    ) {
        this.appContext = null;
        this.cacheRootDir = cacheRootDir;
        this.stagingDir = new File(cacheRootDir, "staging");
        this.versionsDir = new File(cacheRootDir, "versions");
        this.currentPointerFile = new File(cacheRootDir, "current.json");
        this.builtinProvider = builtinProvider;
        this.transport = transport != null ? transport : new HttpRemoteTransport();
        this.diagnostics = diagnostics;
        this.networkStatusOverride = forcedNetworkConnected != null;
        this.forcedNetworkConnected = forcedNetworkConnected;
    }

    public boolean hasVerifiedLocalVersion() {
        if (SOURCE_APK_BUILTIN.equals(activeResourceSource)) {
            return verifiedBuiltinMeta != null;
        }
        return activeVersionDir != null && activeVersionId != null;
    }

    public String getActiveResourceSource() {
        return activeResourceSource;
    }

    public String getActiveVersionId() {
        return activeVersionId;
    }

    public void setChromiumMajorVersion(int chromiumMajorVersion) {
        if (chromiumMajorVersion > 0) {
            this.chromiumMajorVersion = chromiumMajorVersion;
        }
    }

    public int getChromiumMajorVersion() {
        return chromiumMajorVersion;
    }

    public String getActiveWebVersion() {
        if (SOURCE_APK_BUILTIN.equals(activeResourceSource) && verifiedBuiltinMeta != null) {
            return verifiedBuiltinMeta.webVersion;
        }
        if (activeRemoteVersion != null && !activeRemoteVersion.trim().isEmpty()) {
            return activeRemoteVersion;
        }
        if (verifiedBuiltinMeta != null && verifiedBuiltinMeta.webVersion != null && !verifiedBuiltinMeta.webVersion.trim().isEmpty()) {
            return verifiedBuiltinMeta.webVersion;
        }
        return activeVersionId != null && !activeVersionId.trim().isEmpty() ? activeVersionId : "unknown";
    }

    public String getActiveCommitSha() {
        if (SOURCE_APK_BUILTIN.equals(activeResourceSource) && verifiedBuiltinMeta != null) {
            return verifiedBuiltinMeta.commitSha;
        }
        return "";
    }

    public BuiltinMeta getVerifiedBuiltinMeta() {
        ensureBuiltinChecked();
        return verifiedBuiltinMeta;
    }

    public synchronized SyncResult prepareOnLaunch(StatusCallback callback) {
        ensureDirectories();
        logRun(NightcordDiagnostics.SEV_INFO, "boot", "开始检查本地离线资源与 APK 内置快照");

        ensureBuiltinChecked();
        boolean hasBootableTier1OrTier3 = restoreBestVerifiedDiskVersion();
        publishDiagnosticsSnapshot();

        if (!isNetworkConnected()) {
            if (!networkStatusOverride) {
                logRun(
                    NightcordDiagnostics.SEV_WARN,
                    "network_probe",
                    "系统当前未报告可用网络接口（可能是冷启动/VPN/双卡切换），仍尝试快速探测版本清单"
                );
            } else {
                if (hasBootableTier1OrTier3) {
                publishDiagnosticsSnapshot();
                logRun(
                    NightcordDiagnostics.SEV_INFO,
                    "offline_boot",
                    "当前离线，命中已校验本地缓存版本: " + getActiveWebVersion() + " (" + activeResourceSource + ")"
                );
                emit(callback, Status.OFFLINE_USING_CACHED, 1, 1, 100);
                return buildSyncResult(Status.OFFLINE_USING_CACHED, true, null, null);
            }
            if (verifiedBuiltinMeta != null) {
                activateBuiltinTier();
                logRun(
                    NightcordDiagnostics.SEV_INFO,
                    "offline_boot",
                    "当前离线且无在线缓存，自动降级使用 APK 内置网页 v" + verifiedBuiltinMeta.webVersion
                );
                emit(callback, Status.OFFLINE_USING_BUILTIN, 1, 1, 100);
                return buildSyncResult(Status.OFFLINE_USING_BUILTIN, true, null, null);
            }
            String errId = recordDiagnosticError(
                "FIRST_BOOT_OFFLINE_NO_BUILTIN",
                NightcordDiagnostics.SEV_ERROR,
                "WebCache",
                "首次启动离线且内置网页快照不可用",
                "设备无网络连接，且未检测到有效本地缓存或可验证的 APK 内置网页资源。",
                null,
                VERSION_MANIFEST_URL,
                0
            );
            emit(callback, Status.FIRST_BOOT_OFFLINE, 0, 0, -1);
            return new SyncResult(
                Status.FIRST_BOOT_OFFLINE,
                false,
                null,
                null,
                SOURCE_NONE,
                "",
                "",
                errId,
                "离线且无可用内置或缓存资源"
            );
            }
        }

        emit(callback, Status.CHECKING_UPDATE, 0, 0, -1);
        logRun(NightcordDiagnostics.SEV_INFO, "version_check", "开始请求远端版本清单 version.json");

        String resolvedRemoteVersion = null;
        try {
            resolvedRemoteVersion = fetchRemoteVersionManifest();
            logRun(NightcordDiagnostics.SEV_INFO, "version_check", "版本检测成功，远端版本: v" + resolvedRemoteVersion);
        } catch (Exception versionError) {
            String errId = recordDiagnosticError(
                "VERSION_CHECK_FAILED",
                NightcordDiagnostics.SEV_WARN,
                "VersionUpdater",
                "远端版本检测失败",
                "从官网及 GitHub 备用源获取或解析 version.json 失败: " + versionError.getMessage(),
                versionError,
                OFFICIAL_VERSION_MANIFEST_URL,
                extractHttpStatus(versionError)
            );
            logRun(NightcordDiagnostics.SEV_WARN, "version_check", "检测失败: " + versionError.getMessage());

            if (hasBootableTier1OrTier3) {
                Status fallbackStatus = isLikelyNetworkException(versionError)
                    ? Status.OFFLINE_USING_CACHED
                    : Status.UPDATE_FAILED_FALLBACK;
                publishDiagnosticsSnapshot();
                emit(callback, fallbackStatus, 1, 1, 100);
                return buildSyncResult(fallbackStatus, true, errId, versionError.getMessage());
            }
            if (verifiedBuiltinMeta != null) {
                activateBuiltinTier();
                Status fallbackStatus = isLikelyNetworkException(versionError)
                    ? Status.OFFLINE_USING_BUILTIN
                    : Status.UPDATE_FAILED_FALLBACK;
                logRun(
                    NightcordDiagnostics.SEV_WARN,
                    "fallback",
                    "版本检测失败且无在线缓存，回退至 APK 内置网页 v" + verifiedBuiltinMeta.webVersion
                );
                emit(callback, fallbackStatus, 1, 1, 100);
                return buildSyncResult(fallbackStatus, true, errId, versionError.getMessage());
            }
            if (isLikelyNetworkException(versionError)) {
                emit(callback, Status.FIRST_BOOT_OFFLINE, 0, 0, -1);
                return new SyncResult(
                    Status.FIRST_BOOT_OFFLINE,
                    false,
                    null,
                    null,
                    SOURCE_NONE,
                    "",
                    "",
                    errId,
                    versionError.getMessage()
                );
            }
            resolvedRemoteVersion = null;
        }

        // Tier 1 / Tier 3 already matches remote version -> zero site requests
        if (
            hasBootableTier1OrTier3 &&
            resolvedRemoteVersion != null &&
            resolvedRemoteVersion.equals(activeRemoteVersion)
        ) {
            try {
                writeCurrentPointer(activeVersionId, resolvedRemoteVersion);
            } catch (Exception ignored) {
            }
            publishDiagnosticsSnapshot();
            logRun(NightcordDiagnostics.SEV_INFO, "version_check", "当前已经是最新版本 (本地缓存 v" + resolvedRemoteVersion + ")，零站点请求直接启动");
            emit(callback, Status.USING_LOCAL_VERSION, 1, 1, 100);
            return buildSyncResult(Status.USING_LOCAL_VERSION, true, null, null);
        }

        // First boot (no online cache yet) and APK built-in already matches remote version -> instant verified start without redundant download
        if (
            !hasBootableTier1OrTier3 &&
            verifiedBuiltinMeta != null &&
            resolvedRemoteVersion != null &&
            resolvedRemoteVersion.equals(verifiedBuiltinMeta.webVersion)
        ) {
            activateBuiltinTier();
            logRun(
                NightcordDiagnostics.SEV_INFO,
                "version_check",
                "当前已经是最新版本 (APK 内置网页 v" + verifiedBuiltinMeta.webVersion + ")，无需重复下载"
            );
            emit(callback, Status.USING_LOCAL_VERSION, 1, 1, 100);
            return buildSyncResult(Status.USING_LOCAL_VERSION, true, null, null);
        }

        if (resolvedRemoteVersion != null) {
            logRun(
                NightcordDiagnostics.SEV_INFO,
                "update",
                "发现新版本 v" + resolvedRemoteVersion + " (当前本地: " +
                (hasBootableTier1OrTier3 ? "v" + activeRemoteVersion : verifiedBuiltinMeta != null ? "内置 v" + verifiedBuiltinMeta.webVersion : "无") +
                ")，准备开始下载"
            );
        }

        File stageSubdir = null;
        String currentDownloadingAsset = "/";
        try {
            logRun(NightcordDiagnostics.SEV_INFO, "download", "开始下载网页资源包: " + TRUSTED_ORIGIN);
            byte[] indexBytes = fetchRemoteAsset("/");
            validateArtifact("/index.html", indexBytes);
            String html = new String(indexBytes, StandardCharsets.UTF_8);
            String indexSha = sha256Hex(indexBytes);

            List<String> initialAssets = extractAssetsFromHtml(html);
            ArrayDeque<String> queue = new ArrayDeque<>(initialAssets);
            Set<String> visited = new HashSet<>();
            visited.add("/index.html");
            Set<String> knownAssets = new HashSet<>(initialAssets);
            knownAssets.add("/index.html");

            Map<String, byte[]> downloaded = new LinkedHashMap<>();
            downloaded.put("/index.html", indexBytes);

            emit(
                callback,
                Status.DOWNLOADING_UPDATE,
                downloaded.size(),
                knownAssets.size(),
                computeDownloadPercent(downloaded.size(), knownAssets.size())
            );

            while (!queue.isEmpty()) {
                String nextPath = queue.poll();
                if (nextPath == null || visited.contains(nextPath)) {
                    continue;
                }
                visited.add(nextPath);
                currentDownloadingAsset = nextPath;

                byte[] body = fetchRemoteAsset(nextPath);
                validateArtifact(nextPath, body);
                downloaded.put(nextPath, body);

                String lowerPath = nextPath.toLowerCase(Locale.US);
                if (lowerPath.endsWith(".js") || lowerPath.endsWith(".mjs") || lowerPath.endsWith(".css")) {
                    String text = new String(body, StandardCharsets.UTF_8);
                    for (String extra : extractAssetsFromCode(text, nextPath)) {
                        knownAssets.add(extra);
                        if (!visited.contains(extra)) {
                            queue.add(extra);
                        }
                    }
                }

                emit(
                    callback,
                    Status.DOWNLOADING_UPDATE,
                    downloaded.size(),
                    knownAssets.size(),
                    computeDownloadPercent(downloaded.size(), knownAssets.size())
                );
            }

            currentDownloadingAsset = "verify";
            int totalAssets = downloaded.size();
            emit(callback, Status.VERIFYING_RESOURCES, 0, totalAssets, 85);

            TreeMap<String, String> sortedHashes = new TreeMap<>();
            int hashedCount = 0;
            for (Map.Entry<String, byte[]> entry : downloaded.entrySet()) {
                sortedHashes.put(entry.getKey(), sha256Hex(entry.getValue()));
                hashedCount++;
                emit(
                    callback,
                    Status.VERIFYING_RESOURCES,
                    hashedCount,
                    totalAssets,
                    85 + Math.round((hashedCount * 5f) / Math.max(1, totalAssets))
                );
            }

            String newVersionId = computeVersionId(indexSha, sortedHashes);
            String effectiveRemoteVersion = resolvedRemoteVersion != null ? resolvedRemoteVersion : activeRemoteVersion;
            if (hasBootableTier1OrTier3 && activeVersionId != null && activeVersionId.equals(newVersionId) && verifyVersionDirectory(activeVersionDir)) {
                boolean staleCdnHit =
                    resolvedRemoteVersion != null &&
                    activeRemoteVersion != null &&
                    !activeRemoteVersion.trim().isEmpty() &&
                    !resolvedRemoteVersion.equals(activeRemoteVersion);
                if (staleCdnHit) {
                    throw new IOException(
                        "version.json 已更新至 v" + resolvedRemoteVersion + "，但站点页面仍命中旧缓存 (v" + activeRemoteVersion + ")"
                    );
                }
                if (resolvedRemoteVersion != null) {
                    updateManifestFields(activeVersionDir, resolvedRemoteVersion, Boolean.TRUE);
                }
                writeCurrentPointer(newVersionId, effectiveRemoteVersion);
                activeRemoteVersion = effectiveRemoteVersion;
                publishDiagnosticsSnapshot();
                logRun(NightcordDiagnostics.SEV_INFO, "update", "远端资源内容哈希未变化，沿用已验证本地版本 v" + effectiveRemoteVersion);
                emit(callback, Status.USING_LOCAL_VERSION, totalAssets, totalAssets, 100);
                return buildSyncResult(Status.USING_LOCAL_VERSION, true, null, null);
            }

            stageSubdir = new File(stagingDir, newVersionId + "-" + System.currentTimeMillis());
            if (!stageSubdir.mkdirs()) {
                throw new IOException("Unable to create staging directory");
            }

            int stagedCount = 0;
            for (Map.Entry<String, byte[]> entry : downloaded.entrySet()) {
                File target = safeResolveInside(stageSubdir, entry.getKey());
                if (target == null) {
                    throw new IOException("Rejected unsafe asset path: " + entry.getKey());
                }
                File parent = target.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new IOException("Unable to create asset parent directory");
                }
                writeBytes(target, entry.getValue());
                stagedCount++;
                emit(
                    callback,
                    Status.VERIFYING_RESOURCES,
                    stagedCount,
                    totalAssets,
                    90 + Math.round((stagedCount * 5f) / Math.max(1, totalAssets))
                );
            }

            JSONObject filesJson = new JSONObject();
            for (Map.Entry<String, String> entry : sortedHashes.entrySet()) {
                filesJson.put(entry.getKey(), entry.getValue());
            }
            JSONObject manifest = new JSONObject();
            manifest.put("versionId", newVersionId);
            if (resolvedRemoteVersion != null) {
                manifest.put("remoteVersion", resolvedRemoteVersion);
            }
            manifest.put("origin", TRUSTED_ORIGIN);
            manifest.put("source", SOURCE_ONLINE_CACHE);
            manifest.put("bootable", true);
            manifest.put("createdAt", System.currentTimeMillis());
            manifest.put("files", filesJson);
            writeBytes(new File(stageSubdir, "manifest.json"), manifest.toString(2).getBytes(StandardCharsets.UTF_8));

            File finalVersionDir = new File(versionsDir, newVersionId);
            if (finalVersionDir.exists()) {
                deleteRecursively(finalVersionDir);
            }
            if (!stageSubdir.renameTo(finalVersionDir)) {
                throw new IOException("Atomic promotion to versions directory failed");
            }
            stageSubdir = null;

            emit(callback, Status.VERIFYING_RESOURCES, totalAssets, totalAssets, 97);
            if (!verifyVersionDirectory(finalVersionDir)) {
                deleteRecursively(finalVersionDir);
                throw new IOException("Newly promoted bundle failed SHA-256 verification");
            }

            writeCurrentPointer(newVersionId, resolvedRemoteVersion);
            activeVersionId = newVersionId;
            activeVersionDir = finalVersionDir;
            activeRemoteVersion = resolvedRemoteVersion;
            activeResourceSource = SOURCE_ONLINE_CACHE;

            pruneOldVersions(newVersionId);
            publishDiagnosticsSnapshot();
            logRun(
                NightcordDiagnostics.SEV_INFO,
                "update",
                "更新成功，已原子切换至 v" + (resolvedRemoteVersion != null ? resolvedRemoteVersion : newVersionId) +
                " (" + totalAssets + " 个文件 SHA-256 校验通过)"
            );
            emit(callback, Status.UPDATE_COMPLETE, totalAssets, totalAssets, 100);
            return buildSyncResult(Status.UPDATE_COMPLETE, true, null, null);
        } catch (Exception e) {
            if (stageSubdir != null) {
                deleteRecursively(stageSubdir);
            }
            String errType = "verify".equals(currentDownloadingAsset) ? "CACHE_VERIFY_FAILED" : "BUNDLE_DOWNLOAD_FAILED";
            String errTitle = "verify".equals(currentDownloadingAsset) ? "资源完整性校验失败" : "网页资源下载失败";
            String errId = recordDiagnosticError(
                errType,
                NightcordDiagnostics.SEV_ERROR,
                "WebCache",
                errTitle,
                "处理资源 " + currentDownloadingAsset + " 失败: " + e.getMessage(),
                e,
                TRUSTED_ORIGIN + currentDownloadingAsset,
                extractHttpStatus(e)
            );
            logRun(NightcordDiagnostics.SEV_ERROR, "update", errTitle + " (" + currentDownloadingAsset + "): " + e.getMessage());

            if (hasBootableTier1OrTier3 && activeVersionDir != null && verifyVersionDirectory(activeVersionDir)) {
                Status fallbackStatus = isLikelyNetworkException(e)
                    ? Status.OFFLINE_USING_CACHED
                    : Status.UPDATE_FAILED_FALLBACK;
                publishDiagnosticsSnapshot();
                logRun(NightcordDiagnostics.SEV_WARN, "rollback", "回退旧版本继续使用缓存: " + activeVersionId);
                emit(callback, fallbackStatus, 1, 1, 100);
                return buildSyncResult(fallbackStatus, true, errId, e.getMessage());
            }
            if (verifiedBuiltinMeta != null) {
                activateBuiltinTier();
                Status fallbackStatus = isLikelyNetworkException(e)
                    ? Status.OFFLINE_USING_BUILTIN
                    : Status.UPDATE_FAILED_FALLBACK;
                logRun(NightcordDiagnostics.SEV_WARN, "rollback", "在线更新失败，回退至 APK 内置网页 v" + verifiedBuiltinMeta.webVersion);
                emit(callback, fallbackStatus, 1, 1, 100);
                return buildSyncResult(fallbackStatus, true, errId, e.getMessage());
            }
            emit(callback, Status.FIRST_BOOT_OFFLINE, 0, 0, -1);
            return new SyncResult(
                Status.FIRST_BOOT_OFFLINE,
                false,
                null,
                null,
                SOURCE_NONE,
                "",
                "",
                errId,
                e.getMessage()
            );
        }
    }

    /**
     * Runtime failover when active Tier 1 online cache fails React mount / crashes WebView.
     * Marks faulty cached version as non-bootable and moves cleanly to Tier 3 historical cache or Tier 2 APK builtin.
     */
    public synchronized SyncResult activateFailoverSource(String reason) {
        logRun(NightcordDiagnostics.SEV_WARN, "failover", "触发运行时故障兜底切换，原因: " + reason);
        String failedVersionId = activeVersionId;
        File failedDir = activeVersionDir;
        if (failedDir != null && failedVersionId != null) {
            updateManifestFields(failedDir, null, Boolean.FALSE);
        }

        // Try Tier 3 historical verified cache excluding the failing versionId
        File candidate = findBestVerifiedDiskVersion(failedVersionId);
        if (candidate != null) {
            activeVersionDir = candidate;
            activeVersionId = candidate.getName();
            activeRemoteVersion = readRemoteVersionFromManifest(candidate);
            activeResourceSource = SOURCE_HISTORICAL_CACHE;
            try {
                writeCurrentPointer(activeVersionId, activeRemoteVersion);
            } catch (Exception ignored) {
            }
            publishDiagnosticsSnapshot();
            logRun(
                NightcordDiagnostics.SEV_INFO,
                "failover",
                "已自动回退至历史可用本地缓存: " + activeVersionId + " (v" + getActiveWebVersion() + ")"
            );
            return buildSyncResult(Status.UPDATE_FAILED_FALLBACK, true, null, reason);
        }

        ensureBuiltinChecked();
        if (verifiedBuiltinMeta != null && !SOURCE_APK_BUILTIN.equals(activeResourceSource)) {
            activateBuiltinTier();
            logRun(
                NightcordDiagnostics.SEV_INFO,
                "failover",
                "无可用历史缓存，已自动回退至 APK 内置网页 v" + verifiedBuiltinMeta.webVersion
            );
            return buildSyncResult(Status.OFFLINE_USING_BUILTIN, true, null, reason);
        }

        return null;
    }

    public WebResourceResponse resolveCachedResponse(Uri uri, Map<String, String> requestHeaders, String method) {
        if (uri == null) {
            return null;
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        int port = uri.getPort();
        if (!"https".equalsIgnoreCase(scheme) || !TRUSTED_HOST.equalsIgnoreCase(host) || (port != -1 && port != 443)) {
            return null;
        }

        String rawPath = uri.getPath();
        if (rawPath == null || rawPath.isEmpty()) {
            rawPath = "/";
        }
        if (isExcludedWebPath(rawPath)) {
            return null;
        }

        if ("OPTIONS".equalsIgnoreCase(method)) {
            Map<String, String> preflightHeaders = buildResponseHeaders("text/plain", rawPath);
            return new WebResourceResponse("text/plain", "utf-8", 204, "No Content", preflightHeaders, new ByteArrayInputStream(new byte[0]));
        }

        String encodedPath = uri.getEncodedPath();
        if (hasUnsafeSegments(rawPath) || (encodedPath != null && hasUnsafeSegments(encodedPath))) {
            return null;
        }

        String lookupPath = "/".equals(rawPath) ? "/index.html" : rawPath;
        if (SOURCE_APK_BUILTIN.equals(activeResourceSource)) {
            return resolveBuiltinResponse(rawPath, lookupPath, requestHeaders);
        }

        File versionDir = this.activeVersionDir;
        if (versionDir == null) {
            return null;
        }

        File candidate = safeResolveInside(versionDir, lookupPath);
        if (candidate == null || !candidate.isFile()) {
            if (isSpaDocumentRequest(rawPath, requestHeaders)) {
                candidate = safeResolveInside(versionDir, "/index.html");
                lookupPath = "/index.html";
            } else {
                if (shouldReturnExplicit404ForMissingAsset(lookupPath)) {
                    return buildMissingAsset404Response(lookupPath);
                }
                return null;
            }
        }

        if (candidate == null || !candidate.isFile()) {
            return null;
        }

        try {
            String mimeType = guessMimeType(lookupPath);
            String encoding = isTextMime(mimeType) ? "utf-8" : null;
            InputStream stream;
            if ("text/css".equals(mimeType) && needsLegacyCssAdapt(chromiumMajorVersion)) {
                String adapted = adaptCssForLegacyChromium(readTextFile(candidate), chromiumMajorVersion);
                stream = new ByteArrayInputStream(adapted.getBytes(StandardCharsets.UTF_8));
            } else {
                stream = new BufferedInputStream(new FileInputStream(candidate));
            }
            return new WebResourceResponse(mimeType, encoding, 200, "OK", buildResponseHeaders(mimeType, lookupPath), stream);
        } catch (IOException e) {
            recordDiagnosticError(
                "CACHE_DISK_READ_ERROR",
                NightcordDiagnostics.SEV_ERROR,
                "WebCache",
                "本地缓存资源读取失败",
                "读取本地缓存文件失败: " + lookupPath + " - " + e.getMessage(),
                e,
                TRUSTED_ORIGIN + lookupPath,
                0
            );
            return null;
        }
    }

    public WebResourceResponse resolveCachedResponse(Uri uri, Map<String, String> requestHeaders) {
        return resolveCachedResponse(uri, requestHeaders, "GET");
    }

    private WebResourceResponse resolveBuiltinResponse(
        String rawPath,
        String lookupPath,
        Map<String, String> requestHeaders
    ) {
        BuiltinMeta meta = this.verifiedBuiltinMeta;
        if (meta == null || builtinProvider == null || !builtinProvider.isAvailable()) {
            return null;
        }
        String resolvedPath = lookupPath;
        if (!meta.files.containsKey(resolvedPath)) {
            if (isSpaDocumentRequest(rawPath, requestHeaders) && meta.files.containsKey("/index.html")) {
                resolvedPath = "/index.html";
            } else {
                if (shouldReturnExplicit404ForMissingAsset(lookupPath)) {
                    return buildMissingAsset404Response(lookupPath);
                }
                return null;
            }
        }
        try {
            String relAsset = BUILTIN_DIST_ROOT + resolvedPath;
            String mimeType = guessMimeType(resolvedPath);
            String encoding = isTextMime(mimeType) ? "utf-8" : null;
            InputStream stream;
            if ("text/css".equals(mimeType) && needsLegacyCssAdapt(chromiumMajorVersion)) {
                String cssText = new String(builtinProvider.readAllBytes(relAsset), StandardCharsets.UTF_8);
                String adapted = adaptCssForLegacyChromium(cssText, chromiumMajorVersion);
                stream = new ByteArrayInputStream(adapted.getBytes(StandardCharsets.UTF_8));
            } else {
                stream = builtinProvider.openAsset(relAsset);
            }
            return new WebResourceResponse(mimeType, encoding, 200, "OK", buildResponseHeaders(mimeType, resolvedPath), stream);
        } catch (IOException e) {
            recordDiagnosticError(
                "BUILTIN_ASSET_READ_FAILED",
                NightcordDiagnostics.SEV_ERROR,
                "BuiltinWeb",
                "APK 内置网页资源读取失败",
                "读取 APK 内置资源失败: " + resolvedPath + " - " + e.getMessage(),
                e,
                TRUSTED_ORIGIN + resolvedPath,
                0
            );
            return null;
        }
    }

    private boolean shouldReturnExplicit404ForMissingAsset(String lookupPath) {
        if (lookupPath == null || lookupPath.isEmpty()) {
            return false;
        }
        if (CRITICAL_CODE_STYLE_EXT_PATTERN.matcher(lookupPath).find()) {
            return true;
        }
        return !isNetworkConnected() && STATIC_EXT_PATTERN.matcher(lookupPath).find();
    }

    private WebResourceResponse buildMissingAsset404Response(String assetPath) {
        return new WebResourceResponse(
            "text/plain",
            "utf-8",
            404,
            "Not Found",
            buildResponseHeaders("text/plain", assetPath),
            new ByteArrayInputStream(new byte[0])
        );
    }

    private Map<String, String> buildResponseHeaders(String mimeType, String assetPath) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
        headers.put("Pragma", "no-cache");
        headers.put("Expires", "0");
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS");
        headers.put("Access-Control-Allow-Headers", "*");
        headers.put("X-Content-Type-Options", "nosniff");
        headers.put("X-Nightcord-Cache", SOURCE_APK_BUILTIN.equals(activeResourceSource) ? "apk-builtin" : "verified-local");
        headers.put("X-Nightcord-Source", activeResourceSource);
        headers.put("X-Nightcord-Web-Version", getActiveWebVersion());
        return headers;
    }

    public JSONArray getVersionInventoryJson() {
        JSONArray arr = new JSONArray();
        ensureBuiltinChecked();
        String currentActiveId = this.activeVersionId;
        String currentSource = this.activeResourceSource;

        File[] children = versionsDir.listFiles();
        if (children != null) {
            List<File> dirs = new ArrayList<>();
            for (File child : children) {
                if (child.isDirectory()) {
                    dirs.add(child);
                }
            }
            dirs.sort((a, b) -> Long.compare(readCreatedAt(b), readCreatedAt(a)));
            for (File dir : dirs) {
                JSONObject item = new JSONObject();
                try {
                    File manifestFile = new File(dir, "manifest.json");
                    JSONObject m = manifestFile.isFile() ? new JSONObject(readTextFile(manifestFile)) : new JSONObject();
                    String vid = dir.getName();
                    boolean intact = verifyVersionDirectory(dir);
                    boolean bootable = m.optBoolean("bootable", true);
                    boolean isActive = vid.equals(currentActiveId) &&
                        (SOURCE_ONLINE_CACHE.equals(currentSource) || SOURCE_HISTORICAL_CACHE.equals(currentSource));
                    item.put("tier", isActive ? "Tier 1 · 当前在线缓存" : "Tier 3 · 历史本地缓存");
                    item.put("versionId", vid);
                    item.put("version", m.optString("remoteVersion", "unknown"));
                    item.put("source", isActive ? currentSource : SOURCE_HISTORICAL_CACHE);
                    item.put("commitSha", m.optString("commitSha", ""));
                    long ts = m.optLong("createdAt", 0L);
                    item.put("time", ts > 0 ? String.valueOf(ts) : "");
                    item.put("integrityVerified", intact);
                    item.put("bootable", bootable);
                    item.put("isActive", isActive);
                    JSONObject filesObj = m.optJSONObject("files");
                    item.put("fileCount", filesObj != null ? filesObj.length() : 0);
                    arr.put(item);
                } catch (Exception ignored) {
                }
            }
        }

        if (verifiedBuiltinMeta != null) {
            JSONObject item = new JSONObject();
            try {
                boolean isActive = SOURCE_APK_BUILTIN.equals(currentSource);
                item.put("tier", "Tier 2 · APK 内置网页快照");
                item.put("versionId", "builtin-" + verifiedBuiltinMeta.webVersion);
                item.put("version", verifiedBuiltinMeta.webVersion);
                item.put("source", SOURCE_APK_BUILTIN);
                item.put("commitSha", verifiedBuiltinMeta.commitSha);
                item.put("time", verifiedBuiltinMeta.buildTime);
                item.put("integrityVerified", true);
                item.put("bootable", true);
                item.put("isActive", isActive);
                item.put("fileCount", verifiedBuiltinMeta.fileCount);
                arr.put(item);
            } catch (JSONException ignored) {
            }
        }
        return arr;
    }

    private void ensureBuiltinChecked() {
        if (builtinChecked) {
            return;
        }
        builtinChecked = true;
        if (builtinProvider == null || !builtinProvider.isAvailable()) {
            logRun(NightcordDiagnostics.SEV_INFO, "builtin", "未在 APK 中检测到内置网页快照目录");
            return;
        }
        try {
            byte[] metaBytes = builtinProvider.readAllBytes(BUILTIN_META_PATH);
            JSONObject metaJson = new JSONObject(new String(metaBytes, StandardCharsets.UTF_8));
            String webVer = metaJson.optString("webVersion", "").trim();
            String commitSha = metaJson.optString("commitSha", "").trim();
            String buildTime = metaJson.optString("buildTime", "").trim();
            JSONObject filesObj = metaJson.optJSONObject("files");
            if (webVer.isEmpty() || filesObj == null || !filesObj.has("/index.html")) {
                throw new IOException("builtin-meta.json 缺少必要字段或 /index.html");
            }
            Map<String, String> verifiedMap = new LinkedHashMap<>();
            Iterator<String> keys = filesObj.keys();
            while (keys.hasNext()) {
                String assetPath = keys.next();
                String expectedSha = filesObj.optString(assetPath, "");
                if (expectedSha.isEmpty() || hasUnsafeSegments(assetPath)) {
                    throw new IOException("非法内置资源路径或缺失摘要: " + assetPath);
                }
                byte[] assetBytes = builtinProvider.readAllBytes(BUILTIN_DIST_ROOT + assetPath);
                String actualSha = sha256Hex(assetBytes);
                if (!expectedSha.equalsIgnoreCase(actualSha)) {
                    throw new IOException("APK 内置资源 SHA-256 校验失败: " + assetPath);
                }
                verifiedMap.put(assetPath, expectedSha);
            }
            verifiedBuiltinMeta = new BuiltinMeta(webVer, commitSha, buildTime, verifiedMap.size(), verifiedMap);
            publishDiagnosticsSnapshot();
            logRun(
                NightcordDiagnostics.SEV_INFO,
                "builtin",
                "APK 内置网页快照校验通过: v" + webVer + " (" + verifiedMap.size() + " 个文件)"
            );
        } catch (Exception e) {
            verifiedBuiltinMeta = null;
            recordDiagnosticError(
                "BUILTIN_SNAPSHOT_INVALID",
                NightcordDiagnostics.SEV_ERROR,
                "BuiltinWeb",
                "APK 内置网页快照校验失败",
                "APK 内置网页完整性验证失败，已跳过内置兜底: " + e.getMessage(),
                e,
                BUILTIN_META_PATH,
                0
            );
            logRun(NightcordDiagnostics.SEV_ERROR, "builtin", "APK 内置网页快照校验失败: " + e.getMessage());
        }
    }

    private boolean restoreBestVerifiedDiskVersion() {
        String existingVersionId = readActiveVersionFromDisk();
        if (existingVersionId != null) {
            File dir = new File(versionsDir, existingVersionId);
            if (isVersionBootable(dir) && verifyVersionDirectory(dir)) {
                activeVersionId = existingVersionId;
                activeVersionDir = dir;
                activeRemoteVersion = readRemoteVersionFromDisk(existingVersionId);
                activeResourceSource = SOURCE_ONLINE_CACHE;
                return true;
            }
            logRun(NightcordDiagnostics.SEV_WARN, "cache_restore", "主缓存版本校验或启动状态异常，尝试回退历史本地缓存: " + existingVersionId);
        }

        File historical = findBestVerifiedDiskVersion(null);
        if (historical != null) {
            activeVersionId = historical.getName();
            activeVersionDir = historical;
            activeRemoteVersion = readRemoteVersionFromManifest(historical);
            activeResourceSource = SOURCE_HISTORICAL_CACHE;
            try {
                writeCurrentPointer(activeVersionId, activeRemoteVersion);
            } catch (Exception ignored) {
            }
            logRun(NightcordDiagnostics.SEV_WARN, "cache_restore", "已切换至历史本地缓存: " + activeVersionId);
            return true;
        }

        activeVersionId = null;
        activeVersionDir = null;
        activeRemoteVersion = null;
        activeResourceSource = SOURCE_NONE;
        return false;
    }

    private File findBestVerifiedDiskVersion(String excludeVersionId) {
        File[] children = versionsDir.listFiles();
        if (children == null) {
            return null;
        }
        List<File> candidates = new ArrayList<>();
        for (File child : children) {
            if (child.isDirectory() && (excludeVersionId == null || !excludeVersionId.equals(child.getName()))) {
                candidates.add(child);
            }
        }
        candidates.sort((a, b) -> Long.compare(readCreatedAt(b), readCreatedAt(a)));
        for (File dir : candidates) {
            if (isVersionBootable(dir) && verifyVersionDirectory(dir)) {
                return dir;
            }
        }
        return null;
    }

    private void activateBuiltinTier() {
        activeVersionDir = null;
        activeVersionId = null;
        activeRemoteVersion = verifiedBuiltinMeta != null ? verifiedBuiltinMeta.webVersion : null;
        activeResourceSource = SOURCE_APK_BUILTIN;
        publishDiagnosticsSnapshot();
    }

    private void publishDiagnosticsSnapshot() {
        if (diagnostics == null) {
            return;
        }
        String commit = SOURCE_APK_BUILTIN.equals(activeResourceSource) && verifiedBuiltinMeta != null
            ? verifiedBuiltinMeta.commitSha
            : "";
        String buildTime = SOURCE_APK_BUILTIN.equals(activeResourceSource) && verifiedBuiltinMeta != null
            ? verifiedBuiltinMeta.buildTime
            : "";
        diagnostics.updateEnvironmentSnapshot(
            getActiveWebVersion(),
            activeVersionId != null ? activeVersionId : "",
            commit,
            activeResourceSource,
            buildTime
        );
    }

    private SyncResult buildSyncResult(Status status, boolean canEnterApp, String errId, String errSummary) {
        return new SyncResult(
            status,
            canEnterApp,
            activeVersionId,
            getActiveWebVersion(),
            activeResourceSource,
            getActiveCommitSha(),
            verifiedBuiltinMeta != null ? verifiedBuiltinMeta.buildTime : "",
            errId,
            errSummary
        );
    }

    private void ensureDirectories() {
        if (!cacheRootDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            cacheRootDir.mkdirs();
        }
        if (!stagingDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            stagingDir.mkdirs();
        }
        if (!versionsDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            versionsDir.mkdirs();
        }
    }

    private boolean isNetworkConnected() {
        if (networkStatusOverride) {
            return Boolean.TRUE.equals(forcedNetworkConnected);
        }
        if (appContext == null) {
            return false;
        }
        ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) {
            return false;
        }
        Network active = cm.getActiveNetwork();
        if (active == null) {
            return false;
        }
        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    public static String buildCacheBustedVersionUrl(long nowMillis, String nonce) {
        return buildCacheBustedVersionUrl(VERSION_MANIFEST_URL, nowMillis, nonce);
    }

    public static String buildCacheBustedVersionUrl(String baseUrl, long nowMillis, String nonce) {
        String safeNonce = (nonce == null || nonce.isEmpty()) ? "0" : nonce;
        String sep = baseUrl.contains("?") ? "&" : "?";
        return baseUrl + sep + "_nc_ts=" + nowMillis + "&_nc_n=" + safeNonce;
    }

    private String fetchRemoteVersionManifest() throws IOException, JSONException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", USER_AGENT);
        headers.put("Cache-Control", "no-cache, no-store, max-age=0");
        headers.put("Pragma", "no-cache");
        headers.put("Accept", "application/json");

        Exception lastException = null;
        StringBuilder errSummary = new StringBuilder();

        for (String baseUrl : VERSION_MANIFEST_URLS) {
            for (int attempt = 0; attempt < 2; attempt++) {
                String nonce = Integer.toHexString(NONCE_RANDOM.nextInt());
                String bustedUrl = buildCacheBustedVersionUrl(baseUrl, System.currentTimeMillis(), nonce);
                try {
                    byte[] bytes = transport.fetchUrlBytes(
                        bustedUrl,
                        headers,
                        VERSION_CONNECT_TIMEOUT_MS,
                        VERSION_READ_TIMEOUT_MS
                    );
                    String parsed = parseRemoteVersionJson(bytes);
                    if (errSummary.length() > 0) {
                        logRun(
                            NightcordDiagnostics.SEV_INFO,
                            "version_check",
                            "官网版本清单不可用，已自动回退至备用源 (" + baseUrl + "): " + errSummary
                        );
                    }
                    return parsed;
                } catch (Exception e) {
                    lastException = e;
                    if (errSummary.length() > 0) {
                        errSummary.append(" | ");
                    }
                    errSummary.append(baseUrl).append(": ").append(e.getMessage());
                    // Retry same URL once on transient network/socket errors, otherwise fall back immediately
                    if (!isLikelyNetworkException(e) || attempt >= 1) {
                        break;
                    }
                }
            }
        }
        if (lastException instanceof IOException) {
            throw (IOException) lastException;
        }
        if (lastException instanceof JSONException) {
            throw (JSONException) lastException;
        }
        throw new IOException("All version.json sources failed: " + errSummary);
    }

    public static String parseRemoteVersionJson(byte[] bytes) throws IOException, JSONException {
        if (bytes == null || bytes.length == 0) {
            throw new IOException("Empty version.json response");
        }
        int prefixLen = Math.min(bytes.length, 256);
        String prefix = new String(bytes, 0, prefixLen, StandardCharsets.UTF_8)
            .trim()
            .toLowerCase(Locale.US);
        if (
            prefix.startsWith("<!doctype") ||
            prefix.startsWith("<html") ||
            prefix.startsWith("<head") ||
            prefix.startsWith("<?xml")
        ) {
            throw new IOException("Expected version.json JSON, received HTML fallback");
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        JSONObject obj = new JSONObject(text);
        if (obj.has("platforms")) {
            throw new IOException("Rejected native update manifest when parsing web version.json");
        }
        String ver = obj.optString("version", "").trim();
        if (ver.isEmpty() || ver.length() > 64 || hasUnsafeSegments(ver) || ver.contains("/")) {
            throw new IOException("Invalid version field in version.json");
        }
        for (int i = 0; i < ver.length(); i++) {
            char c = ver.charAt(i);
            if (c <= 0x20 || c >= 0x7F) {
                throw new IOException("Invalid character in version.json version field");
            }
        }
        return ver;
    }

    private byte[] fetchRemoteAsset(String assetPath) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", USER_AGENT);
        headers.put("Cache-Control", "no-cache, no-store");
        headers.put("Pragma", "no-cache");

        IOException primaryErr = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                byte[] body = transport.fetchUrlBytes(
                    TRUSTED_ORIGIN + assetPath,
                    headers,
                    CONNECT_TIMEOUT_MS,
                    READ_TIMEOUT_MS
                );
                validateArtifact(assetPath, body);
                return body;
            } catch (IOException e) {
                primaryErr = e;
                if (!isLikelyNetworkException(e) || attempt >= 1) {
                    break;
                }
            }
        }

        String githubFallbackUrl = buildStaticGithubAssetFallbackUrl(assetPath);
        if (githubFallbackUrl != null) {
            try {
                byte[] fallbackBody = transport.fetchUrlBytes(
                    githubFallbackUrl,
                    headers,
                    CONNECT_TIMEOUT_MS,
                    READ_TIMEOUT_MS
                );
                validateArtifact(assetPath, fallbackBody);
                logRun(
                    NightcordDiagnostics.SEV_INFO,
                    "asset_fallback",
                    "静态资源从 GitHub 备用源恢复: " + assetPath
                );
                return fallbackBody;
            } catch (IOException fallbackErr) {
                throw new IOException(
                    "官网与 GitHub 备用源获取资源均失败 (" + assetPath + "): " + primaryErr.getMessage() + " | " + fallbackErr.getMessage(),
                    primaryErr
                );
            }
        }
        throw primaryErr != null ? primaryErr : new IOException("Failed to fetch " + assetPath);
    }

    private static String buildStaticGithubAssetFallbackUrl(String assetPath) {
        if (assetPath == null || assetPath.isEmpty()) {
            return null;
        }
        String fileName = assetPath.substring(assetPath.lastIndexOf('/') + 1);
        // Never attempt GitHub raw fallback for Vite hashed build bundles.
        if (assetPath.startsWith("/assets/") && fileName.matches(".+-[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9]+$")) {
            return null;
        }
        if (assetPath.startsWith("/src/assets/")) {
            return "https://raw.githubusercontent.com/esahhk/nightcord_fan/main" + assetPath;
        }
        if (
            "/favicon.svg".equals(assetPath) ||
            "/favicon-32x32.png".equals(assetPath) ||
            "/apple-touch-icon.png".equals(assetPath) ||
            "/k-avatar-512.png".equals(assetPath) ||
            assetPath.startsWith("/assets/avatars/")
        ) {
            return "https://raw.githubusercontent.com/esahhk/nightcord_fan/main/public" + assetPath;
        }
        return null;
    }

    public static void validateArtifact(String assetPath, byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) {
            throw new IOException("Empty asset body for " + assetPath);
        }
        if ("/index.html".equals(assetPath) || "/".equals(assetPath)) {
            String html = new String(bytes, StandardCharsets.UTF_8);
            if (!html.contains("id=\"root\"") && !html.contains("id='root'")) {
                throw new IOException("Remote index.html missing #root container");
            }
            if (!SCRIPT_TAG_PATTERN.matcher(html).find()) {
                throw new IOException("Remote index.html missing script entry");
            }
        } else {
            String lower = assetPath.toLowerCase(Locale.US);
            if (STATIC_EXT_PATTERN.matcher(lower).find()) {
                int prefixLen = Math.min(bytes.length, 256);
                String prefix = new String(bytes, 0, prefixLen, StandardCharsets.UTF_8).trim().toLowerCase(Locale.US);
                if (prefix.startsWith("<!doctype html") || prefix.startsWith("<html") || prefix.startsWith("<head")) {
                    throw new IOException("Unexpected HTML payload for " + assetPath);
                }
            }
        }
    }

    public static List<String> extractAssetsFromHtml(String html) {
        Set<String> out = new HashSet<>();
        Collections.addAll(out, CORE_PATHS);
        Matcher m = HTML_ATTR_PATTERN.matcher(html);
        while (m.find()) {
            String norm = normalizeSameOriginPath(m.group(1));
            if (
                norm != null &&
                !"/".equals(norm) &&
                (norm.startsWith("/assets/") || norm.startsWith("/src/assets/") || STATIC_EXT_PATTERN.matcher(norm).find())
            ) {
                out.add(norm);
            }
        }
        return new ArrayList<>(out);
    }

    public static List<String> extractAssetsFromCode(String code, String sourceFilePath) {
        Set<String> out = new HashSet<>();
        if (code == null || code.isEmpty()) {
            return new ArrayList<>(out);
        }
        Matcher assetsM = ASSETS_LITERAL_PATTERN.matcher(code);
        while (assetsM.find()) {
            String norm = normalizeSameOriginPath(assetsM.group(1));
            if (norm != null) {
                out.add(norm);
            }
        }
        Matcher relM = REL_CHUNK_PATTERN.matcher(code);
        while (relM.find()) {
            String norm = resolveRelativeAssetPath(relM.group(1), sourceFilePath);
            if (norm != null) {
                out.add(norm);
            }
        }
        Matcher cssM = CSS_URL_PATTERN.matcher(code);
        while (cssM.find()) {
            String norm = resolveRelativeAssetPath(cssM.group(1), sourceFilePath);
            if (norm != null && STATIC_EXT_PATTERN.matcher(norm).find()) {
                out.add(norm);
            }
        }
        return new ArrayList<>(out);
    }

    public static String resolveRelativeAssetPath(String rawRef, String sourceFilePath) {
        if (rawRef == null) {
            return null;
        }
        String trimmed = rawRef.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("?")) {
            return null;
        }
        String lower = trimmed.toLowerCase(Locale.US);
        if (
            lower.startsWith("data:") ||
            lower.startsWith("blob:") ||
            lower.startsWith("javascript:") ||
            lower.startsWith("mailto:") ||
            lower.startsWith("http://") ||
            trimmed.startsWith("//")
        ) {
            return null;
        }
        if (trimmed.startsWith("./") || trimmed.startsWith("../")) {
            try {
                String cleanSource = normalizeSameOriginPath(sourceFilePath);
                if (cleanSource == null) {
                    cleanSource = "/assets/index.js";
                }
                String[] srcParts = cleanSource.split("/");
                int depth = 0;
                for (int i = 0; i < srcParts.length - 1; i++) {
                    if (!srcParts[i].isEmpty()) {
                        depth++;
                    }
                }
                String refClean = trimmed.split("[?#]")[0];
                for (String seg : refClean.split("/")) {
                    if (seg.isEmpty() || ".".equals(seg)) {
                        continue;
                    }
                    if ("..".equals(seg)) {
                        depth--;
                        if (depth < 0) {
                            return null;
                        }
                    } else {
                        depth++;
                    }
                }
                URI base = URI.create(TRUSTED_ORIGIN + cleanSource);
                URI resolved = base.resolve(trimmed);
                if (!"https".equalsIgnoreCase(resolved.getScheme()) || !TRUSTED_HOST.equalsIgnoreCase(resolved.getHost())) {
                    return null;
                }
                if (hasUnsafeSegments(resolved.getRawPath())) {
                    return null;
                }
                String path = resolved.getPath();
                if (path == null || path.isEmpty() || isExcludedWebPath(path)) {
                    return null;
                }
                return path;
            } catch (Exception e) {
                return null;
            }
        }
        return normalizeSameOriginPath(trimmed);
    }

    public static String normalizeSameOriginPath(String rawRef) {
        if (rawRef == null) {
            return null;
        }
        String trimmed = rawRef.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("?")) {
            return null;
        }
        if (hasUnsafeSegments(trimmed)) {
            return null;
        }
        String lower = trimmed.toLowerCase(Locale.US);
        if (
            lower.startsWith("data:") ||
            lower.startsWith("blob:") ||
            lower.startsWith("javascript:") ||
            lower.startsWith("mailto:") ||
            lower.startsWith("http://") ||
            trimmed.startsWith("//")
        ) {
            return null;
        }

        try {
            URI uri;
            if (trimmed.startsWith("/")) {
                uri = URI.create(TRUSTED_ORIGIN + trimmed);
            } else if (lower.startsWith("https://")) {
                uri = URI.create(trimmed);
            } else {
                uri = URI.create(TRUSTED_ORIGIN + "/" + trimmed);
            }

            if (
                !"https".equalsIgnoreCase(uri.getScheme()) ||
                !TRUSTED_HOST.equalsIgnoreCase(uri.getHost()) ||
                (uri.getPort() != -1 && uri.getPort() != 443)
            ) {
                return null;
            }
            String path = uri.getPath();
            if (path == null || path.isEmpty()) {
                path = "/";
            }
            if (isExcludedWebPath(path) || hasUnsafeSegments(path)) {
                return null;
            }
            return path;
        } catch (Exception e) {
            return null;
        }
    }

    public static boolean isExcludedWebPath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return false;
        }
        String lower = rawPath.toLowerCase(Locale.US);
        if (
            "/api".equals(lower) ||
            lower.startsWith("/api/") ||
            "/app".equals(lower) ||
            lower.startsWith("/app/") ||
            "/admin".equals(lower) ||
            lower.startsWith("/admin/") ||
            "/cdn-cgi".equals(lower) ||
            lower.startsWith("/cdn-cgi/")
        ) {
            return true;
        }
        return NON_WEB_ARCHIVE_EXT_PATTERN.matcher(lower).find();
    }

    public static boolean needsLegacyCssAdapt(int chromiumMajorVersion) {
        return chromiumMajorVersion > 0 && chromiumMajorVersion < 108;
    }

    public static String adaptCssForLegacyChromium(String css, int chromiumMajorVersion) {
        if (css == null || css.isEmpty() || !needsLegacyCssAdapt(chromiumMajorVersion)) {
            return css != null ? css : "";
        }
        String out = css;
        if (chromiumMajorVersion < 99) {
            out = unwrapCssAtLayers(out);
        }
        if (chromiumMajorVersion < 108) {
            out = out.replaceAll("(\\b[0-9]+(?:\\.[0-9]+)?)(?:dvh|svh|lvh)\\b", "$1vh");
        }
        if (chromiumMajorVersion < 87) {
            out = out.replaceAll("(?<![A-Za-z0-9_-])inset:\\s*0(?=[;}])", "top:0;right:0;bottom:0;left:0");
        }
        return out;
    }

    private static String unwrapCssAtLayers(String css) {
        StringBuilder out = new StringBuilder(css.length());
        int n = css.length();
        int i = 0;
        ArrayDeque<Boolean> layerBraceStack = new ArrayDeque<>();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean inComment = false;

        while (i < n) {
            char c = css.charAt(i);
            if (inComment) {
                out.append(c);
                if (c == '*' && i + 1 < n && css.charAt(i + 1) == '/') {
                    out.append('/');
                    i += 2;
                    inComment = false;
                    continue;
                }
                i++;
                continue;
            }
            if (inSingle) {
                out.append(c);
                if (c == '\\' && i + 1 < n) {
                    out.append(css.charAt(i + 1));
                    i += 2;
                    continue;
                }
                if (c == '\'') {
                    inSingle = false;
                }
                i++;
                continue;
            }
            if (inDouble) {
                out.append(c);
                if (c == '\\' && i + 1 < n) {
                    out.append(css.charAt(i + 1));
                    i += 2;
                    continue;
                }
                if (c == '"') {
                    inDouble = false;
                }
                i++;
                continue;
            }
            if (c == '/' && i + 1 < n && css.charAt(i + 1) == '*') {
                inComment = true;
                out.append("/*");
                i += 2;
                continue;
            }
            if (c == '\'') {
                inSingle = true;
                out.append(c);
                i++;
                continue;
            }
            if (c == '"') {
                inDouble = true;
                out.append(c);
                i++;
                continue;
            }
            if (c == '@' && i + 6 <= n && css.regionMatches(true, i, "@layer", 0, 6)) {
                char next = i + 6 < n ? css.charAt(i + 6) : '\0';
                if (Character.isWhitespace(next) || next == '{') {
                    int j = i + 6;
                    while (j < n) {
                        char jc = css.charAt(j);
                        if (jc == '{') {
                            layerBraceStack.push(Boolean.TRUE);
                            i = j + 1;
                            break;
                        }
                        if (jc == ';') {
                            i = j + 1;
                            break;
                        }
                        j++;
                    }
                    if (j < n && (css.charAt(j) == '{' || css.charAt(j) == ';')) {
                        continue;
                    }
                }
            }
            if (c == '{') {
                layerBraceStack.push(Boolean.FALSE);
                out.append(c);
                i++;
                continue;
            }
            if (c == '}') {
                if (!layerBraceStack.isEmpty()) {
                    boolean wasLayer = layerBraceStack.pop();
                    if (wasLayer) {
                        i++;
                        continue;
                    }
                }
                out.append(c);
                i++;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static boolean hasUnsafeSegments(String value) {
        if (value == null) {
            return true;
        }
        String lower = value.toLowerCase(Locale.US);
        return lower.contains("..") || lower.contains("%2e") || lower.contains("\\") || lower.contains("%5c");
    }

    private static boolean isSpaDocumentRequest(String rawPath, Map<String, String> headers) {
        String accept = headers != null ? headers.get("Accept") : null;
        if (accept == null && headers != null) {
            accept = headers.get("accept");
        }
        if (accept != null && accept.contains("text/html")) {
            return true;
        }
        int lastSlash = rawPath.lastIndexOf('/');
        String lastSegment = lastSlash >= 0 ? rawPath.substring(lastSlash + 1) : rawPath;
        return !lastSegment.contains(".");
    }

    private String readActiveVersionFromDisk() {
        if (!currentPointerFile.isFile()) {
            return null;
        }
        try {
            String raw = readTextFile(currentPointerFile);
            JSONObject json = new JSONObject(raw);
            String vid = json.optString("activeVersionId", "");
            if (vid.isEmpty() || hasUnsafeSegments(vid) || vid.contains("/")) {
                return null;
            }
            return vid;
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    private String readRemoteVersionFromDisk(String versionId) {
        if (currentPointerFile.isFile()) {
            try {
                JSONObject json = new JSONObject(readTextFile(currentPointerFile));
                String rv = json.optString("remoteVersion", "").trim();
                if (!rv.isEmpty()) {
                    return rv;
                }
            } catch (IOException | JSONException ignored) {
            }
        }
        if (versionId != null && !versionId.isEmpty()) {
            return readRemoteVersionFromManifest(new File(versionsDir, versionId));
        }
        return null;
    }

    private static String readRemoteVersionFromManifest(File versionDir) {
        if (versionDir == null) {
            return null;
        }
        File manifestFile = new File(versionDir, "manifest.json");
        if (!manifestFile.isFile()) {
            return null;
        }
        try {
            JSONObject manifest = new JSONObject(readTextFile(manifestFile));
            String rv = manifest.optString("remoteVersion", "").trim();
            return rv.isEmpty() ? null : rv;
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    private static long readCreatedAt(File versionDir) {
        if (versionDir == null) {
            return 0L;
        }
        File manifestFile = new File(versionDir, "manifest.json");
        if (!manifestFile.isFile()) {
            return versionDir.lastModified();
        }
        try {
            JSONObject manifest = new JSONObject(readTextFile(manifestFile));
            return manifest.optLong("createdAt", versionDir.lastModified());
        } catch (IOException | JSONException e) {
            return versionDir.lastModified();
        }
    }

    private static boolean isVersionBootable(File versionDir) {
        if (versionDir == null) {
            return false;
        }
        File manifestFile = new File(versionDir, "manifest.json");
        if (!manifestFile.isFile()) {
            return false;
        }
        try {
            JSONObject manifest = new JSONObject(readTextFile(manifestFile));
            return manifest.optBoolean("bootable", true);
        } catch (IOException | JSONException e) {
            return false;
        }
    }

    private void updateManifestFields(File versionDir, String remoteVersion, Boolean bootable) {
        if (versionDir == null) {
            return;
        }
        File manifestFile = new File(versionDir, "manifest.json");
        if (!manifestFile.isFile()) {
            return;
        }
        try {
            JSONObject manifest = new JSONObject(readTextFile(manifestFile));
            if (remoteVersion != null && !remoteVersion.isEmpty()) {
                manifest.put("remoteVersion", remoteVersion);
            }
            if (bootable != null) {
                manifest.put("bootable", bootable.booleanValue());
            }
            File tmp = new File(versionDir, "manifest.json.tmp-" + System.currentTimeMillis());
            writeBytes(tmp, manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(manifestFile)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (IOException | JSONException ignored) {
        }
    }

    public boolean verifyVersionDirectory(File versionDir) {
        if (versionDir == null || !versionDir.isDirectory()) {
            return false;
        }
        File manifestFile = new File(versionDir, "manifest.json");
        if (!manifestFile.isFile()) {
            return false;
        }
        try {
            JSONObject manifest = new JSONObject(readTextFile(manifestFile));
            JSONObject files = manifest.optJSONObject("files");
            if (files == null || !files.has("/index.html")) {
                return false;
            }
            Iterator<String> keys = files.keys();
            while (keys.hasNext()) {
                String assetPath = keys.next();
                String expectedSha = files.optString(assetPath, "");
                if (expectedSha.isEmpty()) {
                    return false;
                }
                File onDisk = safeResolveInside(versionDir, assetPath);
                if (onDisk == null || !onDisk.isFile()) {
                    return false;
                }
                String actualSha = sha256File(onDisk);
                if (!expectedSha.equalsIgnoreCase(actualSha)) {
                    return false;
                }
            }
            return true;
        } catch (IOException | JSONException | NoSuchAlgorithmException e) {
            return false;
        }
    }

    private void writeCurrentPointer(String versionId, String remoteVersion) throws IOException, JSONException {
        JSONObject json = new JSONObject();
        json.put("activeVersionId", versionId);
        if (remoteVersion != null && !remoteVersion.isEmpty()) {
            json.put("remoteVersion", remoteVersion);
        }
        json.put("updatedAt", System.currentTimeMillis());
        File tmp = new File(cacheRootDir, "current.json.tmp-" + System.currentTimeMillis());
        writeBytes(tmp, json.toString(2).getBytes(StandardCharsets.UTF_8));
        if (!tmp.renameTo(currentPointerFile)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Failed to atomically commit current.json");
        }
    }

    private void pruneOldVersions(String keepVersionId) {
        File[] children = versionsDir.listFiles();
        if (children == null) {
            return;
        }
        List<File> others = new ArrayList<>();
        for (File child : children) {
            if (!keepVersionId.equals(child.getName())) {
                others.add(child);
            }
        }
        others.sort(Comparator.comparingLong(NightcordWebCacheManager::readCreatedAt).reversed());
        int kept = 0;
        for (File dir : others) {
            if (kept < MAX_HISTORICAL_VERSIONS && isVersionBootable(dir) && verifyVersionDirectory(dir)) {
                kept++;
                continue;
            }
            deleteRecursively(dir);
        }
    }

    public static File safeResolveInside(File rootDir, String requestPath) {
        if (rootDir == null || requestPath == null || hasUnsafeSegments(requestPath)) {
            return null;
        }
        String rel = requestPath.startsWith("/") ? requestPath.substring(1) : requestPath;
        if (rel.isEmpty()) {
            rel = "index.html";
        }
        try {
            String rootCanonical = rootDir.getCanonicalPath();
            File candidate = new File(rootDir, rel);
            String candidateCanonical = candidate.getCanonicalPath();
            if (!candidateCanonical.startsWith(rootCanonical + File.separator)) {
                return null;
            }
            return candidate;
        } catch (IOException e) {
            return null;
        }
    }

    private static String computeVersionId(String indexSha, TreeMap<String, String> sortedHashes)
        throws NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(("index:" + indexSha + "\n").getBytes(StandardCharsets.UTF_8));
        for (Map.Entry<String, String> entry : sortedHashes.entrySet()) {
            digest.update((entry.getKey() + ":" + entry.getValue() + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return "v-" + toHex(digest.digest()).substring(0, 16);
    }

    private static String sha256Hex(byte[] bytes) throws NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return toHex(digest.digest(bytes));
    }

    private static String sha256File(File file) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        return toHex(digest.digest());
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    private static void writeBytes(File file, byte[] data) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(data);
            out.getFD().sync();
        }
    }

    private static String readTextFile(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void deleteRecursively(File target) {
        if (target == null || !target.exists()) {
            return;
        }
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        target.delete();
    }

    private static boolean isLikelyNetworkException(Exception e) {
        Throwable cursor = e;
        int depth = 0;
        while (cursor != null && depth < 6) {
            if (
                cursor instanceof UnknownHostException ||
                cursor instanceof SocketTimeoutException ||
                cursor instanceof ConnectException ||
                cursor instanceof NoRouteToHostException ||
                cursor instanceof SocketException ||
                cursor instanceof EOFException ||
                cursor instanceof InterruptedIOException ||
                cursor instanceof javax.net.ssl.SSLException
            ) {
                return true;
            }
            Throwable next = cursor.getCause();
            if (next == cursor) {
                break;
            }
            cursor = next;
            depth++;
        }
        return false;
    }

    private static int extractHttpStatus(Exception e) {
        if (e == null || e.getMessage() == null) {
            return 0;
        }
        Matcher m = Pattern.compile("\\bHTTP\\s+(\\d{3})\\b").matcher(e.getMessage());
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    private void logRun(String level, String stage, String msg) {
        if (diagnostics != null) {
            diagnostics.recordRunLog(level, stage, msg);
        }
    }

    private String recordDiagnosticError(
        String type,
        String severity,
        String module,
        String title,
        String message,
        Throwable throwable,
        String url,
        int httpStatus
    ) {
        if (diagnostics == null) {
            return "";
        }
        return diagnostics.recordException(
            type,
            severity,
            module,
            title,
            message,
            throwable,
            url,
            httpStatus,
            "",
            "",
            null
        );
    }

    private static int computeDownloadPercent(int downloadedCount, int totalKnown) {
        if (totalKnown <= 0) {
            return 5;
        }
        int pct = Math.round((downloadedCount * 84f) / totalKnown);
        return Math.max(5, Math.min(84, pct));
    }

    private static void emit(StatusCallback callback, Status status, int completed, int total, int percent) {
        if (callback != null) {
            callback.onProgress(new ProgressInfo(status, completed, total, percent));
        }
    }

    private static boolean isTextMime(String mimeType) {
        return (
            mimeType.startsWith("text/") ||
            mimeType.contains("javascript") ||
            mimeType.contains("json") ||
            mimeType.contains("svg")
        );
    }

    private static String guessMimeType(String assetPath) {
        String lower = assetPath.toLowerCase(Locale.US);
        if (lower.endsWith(".html")) return "text/html";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".ico")) return "image/x-icon";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".txt")) return "text/plain";
        if (lower.endsWith(".woff2")) return "font/woff2";
        if (lower.endsWith(".woff")) return "font/woff";
        if (lower.endsWith(".ttf")) return "font/ttf";
        if (lower.endsWith(".otf")) return "font/otf";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".ogg")) return "audio/ogg";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".wasm")) return "application/wasm";
        return "application/octet-stream";
    }

    private static final class AssetManagerBuiltinProvider implements BuiltinProvider {
        private final AssetManager assets;

        AssetManagerBuiltinProvider(AssetManager assets) {
            this.assets = assets;
        }

        @Override
        public boolean isAvailable() {
            if (assets == null) {
                return false;
            }
            try (InputStream ignored = assets.open(BUILTIN_META_PATH)) {
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        @Override
        public InputStream openAsset(String assetRelativePath) throws IOException {
            return new BufferedInputStream(assets.open(assetRelativePath));
        }

        @Override
        public byte[] readAllBytes(String assetRelativePath) throws IOException {
            try (InputStream in = openAsset(assetRelativePath); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        }
    }

    private static final class HttpRemoteTransport implements RemoteTransport {
        private static final Pattern HASHED_VITE_ASSET_URL_PATTERN = Pattern.compile(
            "^https://nightcord\\.esahhk\\.xyz/assets/[^/?#]+-[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9]+$"
        );

        private static String appendLiveCacheBuster(String rawUrl) {
            if (rawUrl == null || rawUrl.contains("?") || rawUrl.contains("version.json")) {
                return rawUrl;
            }
            if (HASHED_VITE_ASSET_URL_PATTERN.matcher(rawUrl).matches()) {
                return rawUrl;
            }
            if (rawUrl.startsWith(TRUSTED_ORIGIN + "/") || rawUrl.startsWith("https://raw.githubusercontent.com/")) {
                return rawUrl + "?_nc_ts=" + System.currentTimeMillis() + "&_nc_n=" + NONCE_RANDOM.nextInt(1000000);
            }
            return rawUrl;
        }

        @Override
        public byte[] fetchUrlBytes(
            String startUrl,
            Map<String, String> headers,
            int connectTimeoutMs,
            int readTimeoutMs
        ) throws IOException {
            URL currentUrl = new URL(appendLiveCacheBuster(startUrl));
            for (int hop = 0; hop < 4; hop++) {
                HttpURLConnection conn = (HttpURLConnection) currentUrl.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(connectTimeoutMs);
                conn.setReadTimeout(readTimeoutMs);
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                if (headers != null) {
                    for (Map.Entry<String, String> entry : headers.entrySet()) {
                        conn.setRequestProperty(entry.getKey(), entry.getValue());
                    }
                }
                try {
                    int code = conn.getResponseCode();
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        String loc = conn.getHeaderField("Location");
                        if (loc == null || loc.trim().isEmpty()) {
                            throw new IOException("Redirect without Location for " + currentUrl);
                        }
                        URL nextUrl = new URL(currentUrl, loc);
                        String host = nextUrl.getHost() != null ? nextUrl.getHost().toLowerCase(Locale.US) : "";
                        boolean trustedRedirect =
                            "https".equalsIgnoreCase(nextUrl.getProtocol()) &&
                            (
                                TRUSTED_HOST.equals(host) ||
                                "raw.githubusercontent.com".equals(host) ||
                                "github.com".equals(host) ||
                                "objects.githubusercontent.com".equals(host) ||
                                "release-assets.githubusercontent.com".equals(host) ||
                                "github-releases.githubusercontent.com".equals(host)
                            );
                        if (!trustedRedirect) {
                            throw new IOException("Rejected untrusted redirect host: " + host);
                        }
                        currentUrl = nextUrl;
                        continue;
                    }
                    if (code != HttpURLConnection.HTTP_OK) {
                        throw new IOException("HTTP " + code + " fetching " + currentUrl);
                    }
                    String ct = conn.getContentType();
                    String pathLower = currentUrl.getPath() != null ? currentUrl.getPath().toLowerCase(Locale.US) : "";
                    boolean expectsNonHtml = pathLower.endsWith(".json") || STATIC_EXT_PATTERN.matcher(pathLower).find();
                    if (expectsNonHtml && ct != null && ct.toLowerCase(Locale.US).contains("text/html")) {
                        throw new IOException("Unexpected text/html Content-Type fetching " + currentUrl);
                    }
                    InputStream raw = conn.getInputStream();
                    if ("gzip".equalsIgnoreCase(conn.getContentEncoding()) && !(raw instanceof GZIPInputStream)) {
                        raw = new GZIPInputStream(raw);
                    }
                    try (InputStream in = new BufferedInputStream(raw); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                        byte[] buf = new byte[16384];
                        int total = 0;
                        int maxLimit = startUrl.contains("version.json") ? MAX_VERSION_MANIFEST_BYTES : MAX_ASSET_BYTES;
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            total += n;
                            if (total > maxLimit) {
                                throw new IOException("Response exceeds size cap for " + currentUrl);
                            }
                            out.write(buf, 0, n);
                        }
                        return out.toByteArray();
                    }
                } finally {
                    conn.disconnect();
                }
            }
            throw new IOException("Too many redirects fetching " + startUrl);
        }
    }
}
