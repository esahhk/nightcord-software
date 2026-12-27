package xyz.esahhk.nightcord;

import android.content.Context;
import android.content.pm.PackageInfo;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class NightcordAppUpdater {

    public static final String OFFICIAL_SITE_HOST = "nightcord.esahhk.xyz";
    public static final String OFFICIAL_SITE_ORIGIN = "https://nightcord.esahhk.xyz";
    public static final String DOWNLOAD_SITE_HOST = "download.esahhk.xyz";
    public static final String DOWNLOAD_SITE_ORIGIN = "https://download.esahhk.xyz";
    public static final String OFFICIAL_APP_UPDATE_MANIFEST_URL =
        "https://nightcord.esahhk.xyz/app/update.json";
    public static final String OFFICIAL_APP_VERSION_MANIFEST_URL =
        "https://nightcord.esahhk.xyz/app/version.json";
    public static final String OFFICIAL_APP_CATALOG_URL =
        "https://nightcord.esahhk.xyz/app/releases/catalog.json";
    public static final String APP_UPDATE_MANIFEST_URL =
        "https://raw.githubusercontent.com/esahhk/nightcord-software/main/update.json";
    public static final List<String> DEFAULT_MANIFEST_URLS = Collections.unmodifiableList(
        Arrays.asList(
            OFFICIAL_APP_UPDATE_MANIFEST_URL,
            OFFICIAL_APP_VERSION_MANIFEST_URL,
            OFFICIAL_APP_CATALOG_URL,
            APP_UPDATE_MANIFEST_URL
        )
    );

    private static final int MAX_MANIFEST_BYTES = 512 * 1024;
    private static final long MAX_APK_BYTES = 256L * 1024L * 1024L;
    private static final int MAX_REDIRECTS = 6;
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 12000;
    private static final int DOWNLOAD_CONNECT_TIMEOUT_MS = 15000;
    private static final int DOWNLOAD_READ_TIMEOUT_MS = 60000;

    private static final Pattern SEMVER_PATTERN = Pattern.compile(
        "^v?(\\d+)\\.(\\d+)\\.(\\d+)(?:-([0-9A-Za-z.-]+))?(?:\\+[0-9A-Za-z.-]+)?$"
    );
    private static final Pattern SHA256_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

    public enum Status {
        UP_TO_DATE,
        OPTIONAL_UPDATE,
        FORCED_UPDATE,
        CHECK_FAILED_CONTINUE
    }

    public static final class UpdateCheckResult {
        public final Status status;
        public final boolean updateAvailable;
        public final boolean mandatory;
        public final boolean canContinueStartup;
        public final String currentVersion;
        public final String latestVersion;
        public final String minimumVersion;
        public final String changelog;
        public final String downloadUrl;
        public final List<String> downloadUrls;
        public final String releaseUrl;
        public final String sha256;
        public final String fileName;
        public final long expectedSize;
        public final String sourceUrl;
        public final String errorMessage;

        UpdateCheckResult(
            Status status,
            boolean updateAvailable,
            boolean mandatory,
            boolean canContinueStartup,
            String currentVersion,
            String latestVersion,
            String minimumVersion,
            String changelog,
            String downloadUrl,
            String releaseUrl,
            String sha256,
            String fileName,
            long expectedSize,
            String errorMessage
        ) {
            this(
                status,
                updateAvailable,
                mandatory,
                canContinueStartup,
                currentVersion,
                latestVersion,
                minimumVersion,
                changelog,
                downloadUrl,
                downloadUrl != null && !downloadUrl.isEmpty()
                    ? Collections.singletonList(downloadUrl)
                    : Collections.emptyList(),
                releaseUrl,
                sha256,
                fileName,
                expectedSize,
                "",
                errorMessage
            );
        }

        UpdateCheckResult(
            Status status,
            boolean updateAvailable,
            boolean mandatory,
            boolean canContinueStartup,
            String currentVersion,
            String latestVersion,
            String minimumVersion,
            String changelog,
            String downloadUrl,
            List<String> downloadUrls,
            String releaseUrl,
            String sha256,
            String fileName,
            long expectedSize,
            String sourceUrl,
            String errorMessage
        ) {
            this.status = status;
            this.updateAvailable = updateAvailable;
            this.mandatory = mandatory;
            this.canContinueStartup = canContinueStartup;
            this.currentVersion = currentVersion;
            this.latestVersion = latestVersion;
            this.minimumVersion = minimumVersion;
            this.changelog = changelog;
            this.downloadUrl = downloadUrl;
            this.downloadUrls = downloadUrls != null
                ? Collections.unmodifiableList(new ArrayList<>(downloadUrls))
                : Collections.emptyList();
            this.releaseUrl = releaseUrl;
            this.sha256 = sha256;
            this.fileName = fileName;
            this.expectedSize = expectedSize;
            this.sourceUrl = sourceUrl != null ? sourceUrl : "";
            this.errorMessage = errorMessage;
        }
    }

    public interface DownloadProgressListener {
        void onProgress(long downloadedBytes, long totalBytes, int percent);
    }

    public interface Transport {
        byte[] fetchManifestBytes(String url) throws IOException;

        File downloadToFile(
            String url,
            File partFile,
            long expectedSize,
            DownloadProgressListener listener
        ) throws IOException;
    }

    public static final class Semver implements Comparable<Semver> {
        public final int major;
        public final int minor;
        public final int patch;
        public final List<String> prerelease;

        private Semver(int major, int minor, int patch, List<String> prerelease) {
            this.major = major;
            this.minor = minor;
            this.patch = patch;
            this.prerelease = prerelease;
        }

        public static Semver parse(String raw) {
            if (raw == null) {
                return null;
            }
            Matcher m = SEMVER_PATTERN.matcher(raw.trim());
            if (!m.matches()) {
                return null;
            }
            try {
                int maj = Integer.parseInt(m.group(1));
                int min = Integer.parseInt(m.group(2));
                int pat = Integer.parseInt(m.group(3));
                String preRaw = m.group(4);
                List<String> pre = new ArrayList<>();
                if (preRaw != null && !preRaw.isEmpty()) {
                    Collections.addAll(pre, preRaw.split("\\."));
                }
                return new Semver(maj, min, pat, pre);
            } catch (NumberFormatException e) {
                return null;
            }
        }

        @Override
        public int compareTo(Semver other) {
            if (this.major != other.major) {
                return Integer.compare(this.major, other.major);
            }
            if (this.minor != other.minor) {
                return Integer.compare(this.minor, other.minor);
            }
            if (this.patch != other.patch) {
                return Integer.compare(this.patch, other.patch);
            }
            if (this.prerelease.isEmpty() && other.prerelease.isEmpty()) {
                return 0;
            }
            if (this.prerelease.isEmpty()) {
                return 1;
            }
            if (other.prerelease.isEmpty()) {
                return -1;
            }
            int len = Math.max(this.prerelease.size(), other.prerelease.size());
            for (int i = 0; i < len; i++) {
                if (i >= this.prerelease.size()) {
                    return -1;
                }
                if (i >= other.prerelease.size()) {
                    return 1;
                }
                String a = this.prerelease.get(i);
                String b = other.prerelease.get(i);
                if (a.equals(b)) {
                    continue;
                }
                Integer na = tryParsePositiveInt(a);
                Integer nb = tryParsePositiveInt(b);
                if (na != null && nb != null) {
                    return Integer.compare(na, nb);
                }
                if (na != null) {
                    return -1;
                }
                if (nb != null) {
                    return 1;
                }
                return a.compareTo(b);
            }
            return 0;
        }

        private static Integer tryParsePositiveInt(String s) {
            if (s == null || s.isEmpty()) {
                return null;
            }
            for (int i = 0; i < s.length(); i++) {
                if (!Character.isDigit(s.charAt(i))) {
                    return null;
                }
            }
            try {
                return Integer.parseInt(s);
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    private final File updatesDir;
    private final String installedVersion;
    private final List<String> manifestUrls;
    private final NightcordDiagnostics diagnostics;
    private final Transport transport;
    private final AtomicBoolean downloadInFlight = new AtomicBoolean(false);
    private volatile UpdateCheckResult cachedLaunchCheckResult;

    public NightcordAppUpdater(Context context, NightcordDiagnostics diagnostics) {
        this(
            new File(context.getCacheDir(), "updates"),
            resolveInstalledAppVersion(context),
            DEFAULT_MANIFEST_URLS,
            diagnostics,
            new DefaultHttpTransport(resolveInstalledAppVersion(context))
        );
    }

    public NightcordAppUpdater(
        File updatesDir,
        String installedVersion,
        String manifestUrl,
        NightcordDiagnostics diagnostics,
        Transport transport
    ) {
        this(
            updatesDir,
            installedVersion,
            manifestUrl != null && !manifestUrl.trim().isEmpty()
                ? Collections.singletonList(manifestUrl.trim())
                : DEFAULT_MANIFEST_URLS,
            diagnostics,
            transport
        );
    }

    public NightcordAppUpdater(
        File updatesDir,
        String installedVersion,
        List<String> manifestUrls,
        NightcordDiagnostics diagnostics,
        Transport transport
    ) {
        this.updatesDir = updatesDir;
        this.installedVersion = installedVersion != null ? installedVersion.trim() : "2.7.0";
        List<String> urls = new ArrayList<>();
        if (manifestUrls != null) {
            for (String u : manifestUrls) {
                if (u != null && !u.trim().isEmpty()) {
                    urls.add(u.trim());
                }
            }
        }
        this.manifestUrls = urls.isEmpty() ? DEFAULT_MANIFEST_URLS : Collections.unmodifiableList(urls);
        this.diagnostics = diagnostics;
        this.transport = transport;
    }

    public static String resolveInstalledAppVersion(Context context) {
        try {
            PackageInfo pkg = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            if (pkg != null && pkg.versionName != null && !pkg.versionName.trim().isEmpty()) {
                return pkg.versionName.trim();
            }
        } catch (Exception ignored) {
        }
        return "2.7.0";
    }

    public String getInstalledVersion() {
        return installedVersion;
    }

    public static String buildCacheBustedManifestUrl(String baseUrl, long nowMs) {
        String sep = baseUrl.contains("?") ? "&" : "?";
        return baseUrl + sep + "_nc_ts=" + nowMs;
    }

    public static boolean isTrustedAppUpdateUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return false;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            if (uri.getUserInfo() != null && !uri.getUserInfo().isEmpty()) {
                return false;
            }
            int port = uri.getPort();
            if (port != -1 && port != 443) {
                return false;
            }
            String host = uri.getHost();
            if (host == null) {
                return false;
            }
            String lower = host.toLowerCase(Locale.US);
            return DOWNLOAD_SITE_HOST.equals(lower)
                || OFFICIAL_SITE_HOST.equals(lower)
                || "raw.githubusercontent.com".equals(lower)
                || "github.com".equals(lower)
                || "objects.githubusercontent.com".equals(lower)
                || "release-assets.githubusercontent.com".equals(lower)
                || "github-releases.githubusercontent.com".equals(lower);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static boolean isValidSha256Hex(String raw) {
        return raw != null && SHA256_PATTERN.matcher(raw.trim()).matches();
    }

    public static boolean looksLikeHtmlPayload(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return false;
        }
        int len = Math.min(bytes.length, 256);
        String head = new String(bytes, 0, len, StandardCharsets.UTF_8).trim().toLowerCase(Locale.US);
        return head.startsWith("<!doctype")
            || head.startsWith("<html")
            || head.startsWith("<head")
            || head.startsWith("<body")
            || head.startsWith("<?xml");
    }

    private static String encodePathSegment(String raw) {
        try {
            return URLEncoder.encode(raw, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return raw;
        }
    }

    private static String extractReleaseFileName(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        String base = slash >= 0 ? trimmed.substring(slash + 1).trim() : trimmed;
        if (base.isEmpty() || ".".equals(base) || "..".equals(base) || base.contains("..")) {
            return "";
        }
        return base;
    }

    private static String buildEncodedReleaseUrl(String prefix, String version, String fileName) {
        if (version == null || fileName == null) {
            return "";
        }
        String cleanVer = version.trim();
        if (cleanVer.startsWith("v") || cleanVer.startsWith("V")) {
            cleanVer = cleanVer.substring(1);
        }
        String cleanFile = extractReleaseFileName(fileName);
        if (cleanVer.isEmpty()
            || cleanFile.isEmpty()
            || cleanVer.contains("..")
            || cleanVer.contains("/")
            || cleanVer.contains("\\")) {
            return "";
        }
        String base = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
        return base + "/" + encodePathSegment(cleanVer) + "/" + encodePathSegment(cleanFile);
    }

    public static String buildPrimaryDownloadServerUrl(String version, String fileName) {
        return buildEncodedReleaseUrl(DOWNLOAD_SITE_ORIGIN + "/app/releases", version, fileName);
    }

    public static boolean isAndroidApkArtifact(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return true;
        }
        String lower = raw.trim().toLowerCase(Locale.US);
        int qIdx = lower.indexOf('?');
        if (qIdx >= 0) {
            lower = lower.substring(0, qIdx);
        }
        int hIdx = lower.indexOf('#');
        if (hIdx >= 0) {
            lower = lower.substring(0, hIdx);
        }
        if (lower.endsWith(".exe")
            || lower.endsWith(".msi")
            || lower.endsWith(".ipa")
            || lower.endsWith(".tar.gz")
            || lower.endsWith(".tgz")
            || lower.endsWith(".dmg")
            || lower.endsWith(".deb")
            || lower.endsWith(".rpm")
            || lower.endsWith(".appimage")) {
            return false;
        }
        return !lower.contains(".") || lower.endsWith(".apk");
    }

    public static String sanitizeApkFilename(String raw, String fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        String cleaned = raw.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        while (cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1);
        }
        if (cleaned.isEmpty() || cleaned.contains("..")) {
            return fallback;
        }
        if (!cleaned.toLowerCase(Locale.US).endsWith(".apk")) {
            cleaned = cleaned + ".apk";
        }
        return cleaned;
    }

    public synchronized UpdateCheckResult checkOnceOnLaunch() {
        if (cachedLaunchCheckResult != null) {
            return cachedLaunchCheckResult;
        }
        List<String> attemptErrors = new ArrayList<>();
        for (String candidateUrl : manifestUrls) {
            String checkedUrl = buildCacheBustedManifestUrl(candidateUrl, System.currentTimeMillis());
            try {
                byte[] rawBytes = transport.fetchManifestBytes(checkedUrl);
                if (rawBytes == null || rawBytes.length == 0 || rawBytes.length > MAX_MANIFEST_BYTES) {
                    throw new IOException("更新清单响应大小无效 (" + candidateUrl + ")");
                }
                if (looksLikeHtmlPayload(rawBytes)) {
                    throw new IOException("收到网页 HTML 回退内容，跳过非 JSON 源: " + candidateUrl);
                }
                UpdateCheckResult evaluated = evaluateManifestJson(
                    new String(rawBytes, StandardCharsets.UTF_8),
                    installedVersion,
                    candidateUrl
                );
                if (!attemptErrors.isEmpty()) {
                    recordDiag(
                        "APP_UPDATE_SOURCE_FALLBACK",
                        NightcordDiagnostics.SEV_INFO,
                        "App 更新清单已切换备用源",
                        "主地址不可用，已自动回退至 " + candidateUrl + "。前置错误: " + joinErrors(attemptErrors),
                        null,
                        candidateUrl
                    );
                }
                cachedLaunchCheckResult = evaluated;
                return evaluated;
            } catch (Exception e) {
                attemptErrors.add(candidateUrl + ": " + e.getMessage());
            }
        }

        String combined = joinErrors(attemptErrors);
        String lastUrl = manifestUrls.get(manifestUrls.size() - 1);
        boolean invalidPayload = combined.contains("HTML") || combined.contains("JSON") || combined.contains("missing platforms");
        recordDiag(
            invalidPayload ? "APP_UPDATE_INVALID_MANIFEST" : "APP_UPDATE_CHECK_FAILED",
            NightcordDiagnostics.SEV_WARN,
            invalidPayload ? "原生 App 更新清单无效" : "检查原生 App 更新失败",
            combined,
            null,
            lastUrl
        );
        return continueResult(combined);
    }

    public static UpdateCheckResult evaluateManifestJson(String jsonText, String currentVersion)
        throws JSONException {
        return evaluateManifestJson(jsonText, currentVersion, "");
    }

    public static UpdateCheckResult evaluateManifestJson(
        String jsonText,
        String currentVersion,
        String sourceUrl
    ) throws JSONException {
        Semver current = Semver.parse(currentVersion);
        if (current == null) {
            throw new IllegalArgumentException("Invalid local app version: " + currentVersion);
        }
        if (jsonText == null || looksLikeHtmlPayload(jsonText.getBytes(StandardCharsets.UTF_8))) {
            throw new IllegalArgumentException("Expected JSON manifest, received HTML fallback");
        }
        JSONObject root = new JSONObject(jsonText);
        String catalogRelPath = "";
        if (!root.has("platforms") && root.has("releases")) {
            JSONArray releases = root.optJSONArray("releases");
            if (releases != null && releases.length() > 0) {
                String latestTag = root.optString("latestVersion", "").trim();
                JSONObject selected = null;
                for (int i = 0; i < releases.length(); i++) {
                    JSONObject rel = releases.optJSONObject(i);
                    if (rel == null) {
                        continue;
                    }
                    if (selected == null) {
                        selected = rel;
                    }
                    if (!latestTag.isEmpty() && latestTag.equals(rel.optString("version", "").trim())) {
                        selected = rel;
                        break;
                    }
                }
                if (selected != null && selected.optJSONObject("manifest") != null) {
                    JSONArray assets = selected.optJSONArray("assets");
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject a = assets.optJSONObject(i);
                            if (a != null && "android".equalsIgnoreCase(a.optString("platform", ""))) {
                                String p = a.optString("path", "").trim();
                                String name = a.optString("name", "").trim().toLowerCase(Locale.US);
                                if (p.startsWith("/app/releases/") && !p.contains("..")
                                    && (a.optBoolean("isPrimary", false) || name.endsWith(".apk"))) {
                                    catalogRelPath = p;
                                    if (a.optBoolean("isPrimary", false)) {
                                        break;
                                    }
                                }
                            }
                        }
                    }
                    root = selected.optJSONObject("manifest");
                }
            }
        }

        JSONObject platforms = root.optJSONObject("platforms");
        if (platforms == null) {
            throw new IllegalArgumentException("update.json missing platforms");
        }
        JSONObject android = platforms.optJSONObject("android");
        if (android == null) {
            throw new IllegalArgumentException("update.json missing platforms.android");
        }

        String latestRaw = android.optString("latestVersion", "").trim();
        Semver latest = Semver.parse(latestRaw);
        if (latest == null) {
            throw new IllegalArgumentException("Invalid latestVersion: " + latestRaw);
        }

        String minRaw = android.optString("minimumVersion", "0.0.0").trim();
        if (minRaw.isEmpty()) {
            minRaw = "0.0.0";
        }
        Semver minimum = Semver.parse(minRaw);
        if (minimum == null) {
            throw new IllegalArgumentException("Invalid minimumVersion: " + minRaw);
        }

        boolean hasNewer = latest.compareTo(current) > 0;
        boolean belowMinimum = current.compareTo(minimum) < 0;
        if (!hasNewer && !belowMinimum) {
            return new UpdateCheckResult(
                Status.UP_TO_DATE,
                false,
                false,
                true,
                currentVersion.trim(),
                latestRaw,
                minRaw,
                "",
                "",
                Collections.emptyList(),
                "",
                "",
                "",
                0L,
                sourceUrl,
                ""
            );
        }

        boolean mandatory = android.optBoolean("forceUpdate", false) || belowMinimum;
        String githubDownloadUrl = android.optString("downloadUrl", "").trim();
        String explicitOfficial = android.optString("officialDownloadUrl", "").trim();
        String releaseUrl = android.optString("releaseUrl", "").trim();
        String sha256 = android.optString("sha256", "").trim().toLowerCase(Locale.US);
        String changelog = android.optString("changelog", "").trim();
        long size = Math.max(0L, android.optLong("size", 0L));
        String rawFileName = android.optString("fileName", "").trim();
        if (!rawFileName.isEmpty() && !isAndroidApkArtifact(rawFileName)) {
            throw new IllegalArgumentException("Mismatched non-Android artifact fileName: " + rawFileName);
        }
        String fileName = sanitizeApkFilename(
            rawFileName,
            "Nightcord-v" + latestRaw + "-android-release.apk"
        );
        if (!githubDownloadUrl.isEmpty() && !isAndroidApkArtifact(githubDownloadUrl)) {
            throw new IllegalArgumentException("Mismatched non-Android artifact downloadUrl: " + githubDownloadUrl);
        }

        String urlFileName = (!rawFileName.isEmpty()
            && !rawFileName.contains("..")
            && !rawFileName.contains("/")
            && !rawFileName.contains("\\"))
            ? rawFileName
            : fileName;
        List<String> downloadCandidates = new ArrayList<>();
        if (!catalogRelPath.isEmpty()) {
            addTrustedCandidate(downloadCandidates, DOWNLOAD_SITE_ORIGIN + catalogRelPath);
        }
        addTrustedCandidate(downloadCandidates, explicitOfficial);
        addTrustedCandidate(downloadCandidates, buildPrimaryDownloadServerUrl(latestRaw, urlFileName));
        addTrustedCandidate(downloadCandidates, githubDownloadUrl);

        if (!githubDownloadUrl.isEmpty() && !isTrustedAppUpdateUrl(githubDownloadUrl)) {
            throw new IllegalArgumentException("Untrusted Android APK downloadUrl: " + githubDownloadUrl);
        }
        if (downloadCandidates.isEmpty()) {
            throw new IllegalArgumentException("Untrusted Android APK downloadUrl: " + githubDownloadUrl);
        }
        if (!isValidSha256Hex(sha256)) {
            throw new IllegalArgumentException("Missing or invalid SHA-256 checksum for Android APK");
        }

        String primaryDownloadUrl = downloadCandidates.get(0);
        return new UpdateCheckResult(
            mandatory ? Status.FORCED_UPDATE : Status.OPTIONAL_UPDATE,
            true,
            mandatory,
            !mandatory,
            currentVersion.trim(),
            latestRaw,
            minRaw,
            changelog,
            primaryDownloadUrl,
            downloadCandidates,
            releaseUrl,
            sha256,
            fileName,
            size,
            sourceUrl,
            ""
        );
    }

    private static void addTrustedCandidate(List<String> target, String candidate) {
        if (candidate == null) {
            return;
        }
        String trimmed = candidate.trim();
        if (!trimmed.isEmpty()
            && isTrustedAppUpdateUrl(trimmed)
            && isAndroidApkArtifact(trimmed)
            && !target.contains(trimmed)) {
            target.add(trimmed);
        }
    }

    private static void deletePartFiles(File partFile, File metaFile) {
        if (partFile != null && partFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
        }
        if (metaFile != null && metaFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            metaFile.delete();
        }
    }

    private static JSONObject readPartMeta(File metaFile) {
        if (metaFile == null || !metaFile.isFile()) {
            return null;
        }
        try (InputStream in = new FileInputStream(metaFile)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > 16384) {
                    return null;
                }
                out.write(buf, 0, n);
            }
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void writePartMeta(File metaFile, UpdateCheckResult update, String activeUrl) {
        if (metaFile == null || update == null) {
            return;
        }
        try (FileOutputStream out = new FileOutputStream(metaFile, false)) {
            JSONObject obj = new JSONObject();
            obj.put("version", update.latestVersion != null ? update.latestVersion : "");
            obj.put("sha256", update.sha256 != null ? update.sha256 : "");
            obj.put("fileName", update.fileName != null ? update.fileName : "");
            obj.put("expectedSize", update.expectedSize);
            obj.put("url", activeUrl != null ? activeUrl : "");
            obj.put("updatedAtMs", System.currentTimeMillis());
            out.write(obj.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Exception ignored) {
        }
    }

    private static final class HtmlPayloadException extends IOException {
        HtmlPayloadException(String msg) {
            super(msg);
        }
    }

    private static final class HttpStatusException extends IOException {
        final int statusCode;

        HttpStatusException(int statusCode, String msg) {
            super(msg);
            this.statusCode = statusCode;
        }
    }

    public File downloadAndVerifyApk(
        UpdateCheckResult update,
        DownloadProgressListener progressListener
    ) throws IOException {
        if (update == null || !update.updateAvailable) {
            throw new IOException("没有可下载的 App 更新");
        }
        if (!downloadInFlight.compareAndSet(false, true)) {
            throw new IOException("已有更新包下载任务正在进行中，请稍候。");
        }
        try {
            if (!isValidSha256Hex(update.sha256)) {
                String msg = "更新清单缺少有效 SHA-256 摘要，已取消下载";
                recordDiag("APP_UPDATE_SHA256_MISMATCH", NightcordDiagnostics.SEV_ERROR, "APK 校验失败", msg, null, update.downloadUrl);
                throw new IOException(msg);
            }

            List<String> candidates = new ArrayList<>();
            if (update.downloadUrls != null) {
                for (String u : update.downloadUrls) {
                    addTrustedCandidate(candidates, u);
                }
            }
            addTrustedCandidate(candidates, update.downloadUrl);
            if (candidates.isEmpty()) {
                String msg = "APK 下载地址不在受信任的 HTTPS 白名单域名内";
                recordDiag("APP_UPDATE_DOWNLOAD_FAILED", NightcordDiagnostics.SEV_ERROR, "APK 下载被拒绝", msg, null, update.downloadUrl);
                throw new IOException(msg);
            }
            if (!updatesDir.exists() && !updatesDir.mkdirs()) {
                throw new IOException("无法创建更新缓存目录");
            }

            String safeName = sanitizeApkFilename(
                update.fileName,
                "Nightcord-v" + update.latestVersion + "-android-release.apk"
            );
            File finalApk = new File(updatesDir, safeName);
            if (finalApk.exists()) {
                try {
                    if (verifyFileSha256(finalApk, update.sha256)) {
                        if (progressListener != null) {
                            progressListener.onProgress(finalApk.length(), finalApk.length(), 100);
                        }
                        return finalApk;
                    }
                } catch (Exception ignored) {
                }
                //noinspection ResultOfMethodCallIgnored
                finalApk.delete();
            }

            File partFile = new File(updatesDir, safeName + ".part");
            File partMetaFile = new File(updatesDir, safeName + ".part.meta");

            if (partFile.exists()) {
                JSONObject meta = readPartMeta(partMetaFile);
                boolean metaMatches = meta != null
                    && update.sha256.equalsIgnoreCase(meta.optString("sha256", ""))
                    && (update.latestVersion == null || update.latestVersion.equals(meta.optString("version", "")));
                if (!metaMatches || partFile.length() <= 0L || partFile.length() > MAX_APK_BYTES) {
                    deletePartFiles(partFile, partMetaFile);
                } else {
                    try {
                        if (verifyFileSha256(partFile, update.sha256)) {
                            deletePartFiles(null, partMetaFile);
                            if (partFile.renameTo(finalApk)) {
                                if (progressListener != null) {
                                    progressListener.onProgress(finalApk.length(), finalApk.length(), 100);
                                }
                                return finalApk;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    recordDiag(
                        "APP_UPDATE_DOWNLOAD_RESUME",
                        NightcordDiagnostics.SEV_INFO,
                        "检测到未完成的 APK 断点缓存",
                        "将尝试从已下载的 " + partFile.length() + " 字节继续断点续传下载。",
                        null,
                        candidates.get(0)
                    );
                }
            } else if (partMetaFile.exists()) {
                deletePartFiles(null, partMetaFile);
            }

            List<String> attemptErrors = new ArrayList<>();
            boolean hadShaMismatch = false;

            for (String candidateUrl : candidates) {
                int maxTries = 2;
                for (int attempt = 0; attempt < maxTries; attempt++) {
                    long beforeLen = partFile.isFile() ? partFile.length() : 0L;
                    writePartMeta(partMetaFile, update, candidateUrl);
                    try {
                        transport.downloadToFile(candidateUrl, partFile, update.expectedSize, progressListener);
                        byte[] magic = readFileHeader(partFile, 256);
                        if (looksLikeHtmlPayload(magic)) {
                            throw new HtmlPayloadException("下载源返回网页 HTML 回退页面而非 APK 安装包");
                        }
                        if (!verifyFileSha256(partFile, update.sha256)) {
                            hadShaMismatch = true;
                            deletePartFiles(partFile, partMetaFile);
                            throw new IOException("APK 文件 SHA-256 校验不匹配");
                        }
                        if (finalApk.exists()) {
                            //noinspection ResultOfMethodCallIgnored
                            finalApk.delete();
                        }
                        if (!partFile.renameTo(finalApk)) {
                            throw new IOException("无法保存校验通过的安装包文件");
                        }
                        deletePartFiles(null, partMetaFile);
                        if (!attemptErrors.isEmpty()) {
                            recordDiag(
                                "APP_UPDATE_DOWNLOAD_FALLBACK",
                                NightcordDiagnostics.SEV_INFO,
                                "APK 下载已切换备用源",
                                "已自动切换下载源并完成 SHA-256 校验 (" + candidateUrl + ")。前置失败: " + joinErrors(attemptErrors),
                                null,
                                candidateUrl
                            );
                        }
                        return finalApk;
                    } catch (NoSuchAlgorithmException e) {
                        deletePartFiles(partFile, partMetaFile);
                        throw new IOException("设备不支持 SHA-256 校验", e);
                    } catch (HtmlPayloadException e) {
                        if (partFile.isFile() && (partFile.length() == 0L || looksLikeHtmlPayload(readFileHeader(partFile, 256)))) {
                            deletePartFiles(partFile, partMetaFile);
                        }
                        attemptErrors.add(candidateUrl + ": " + e.getMessage());
                        recordDiag(
                            "APP_UPDATE_DOWNLOAD_FAILED",
                            NightcordDiagnostics.SEV_WARN,
                            "下载源返回 HTML 页面，切换备用源",
                            e.getMessage() + (partFile.isFile() ? " (保留断点 " + partFile.length() + " 字节)" : ""),
                            e,
                            candidateUrl
                        );
                        break;
                    } catch (HttpStatusException e) {
                        // HTTP 404/410/403/5xx did not overwrite partial bytes unless no meta existed; switch mirror
                        attemptErrors.add(candidateUrl + ": " + e.getMessage());
                        recordDiag(
                            "APP_UPDATE_DOWNLOAD_FAILED",
                            NightcordDiagnostics.SEV_WARN,
                            "下载服务器返回异常状态码，准备尝试备用源",
                            e.getMessage() + (partFile.isFile() ? " (保留已下载 " + partFile.length() + " 字节)" : ""),
                            e,
                            candidateUrl
                        );
                        break;
                    } catch (IOException e) {
                        String msg = e.getMessage() != null ? e.getMessage() : "IOException";
                        boolean isShaError = msg.contains("SHA-256");
                        if (isShaError || msg.contains("HTML")) {
                            if (isShaError || (partFile.isFile() && (partFile.length() == 0L || looksLikeHtmlPayload(readFileHeader(partFile, 256))))) {
                                deletePartFiles(partFile, partMetaFile);
                            }
                            attemptErrors.add(candidateUrl + ": " + msg);
                            recordDiag(
                                isShaError ? "APP_UPDATE_SHA256_MISMATCH" : "APP_UPDATE_DOWNLOAD_FAILED",
                                NightcordDiagnostics.SEV_WARN,
                                isShaError ? "APK 校验失败，切换备用源" : "下载内容异常，切换备用源",
                                msg + (!isShaError && partFile.isFile() ? " (保留断点 " + partFile.length() + " 字节)" : ""),
                                e,
                                candidateUrl
                            );
                            break;
                        }
                        long afterLen = partFile.isFile() ? partFile.length() : 0L;
                        boolean canResumeRetry = attempt == 0 && afterLen > beforeLen && afterLen > 0L;
                        if (canResumeRetry) {
                            recordDiag(
                                "APP_UPDATE_DOWNLOAD_RESUME",
                                NightcordDiagnostics.SEV_INFO,
                                "下载连接中断，尝试断点续传重试",
                                "保留进度 " + afterLen + " 字节后继续请求: " + candidateUrl,
                                e,
                                candidateUrl
                            );
                            continue;
                        }
                        attemptErrors.add(candidateUrl + ": " + msg);
                        recordDiag(
                            "APP_UPDATE_DOWNLOAD_FAILED",
                            NightcordDiagnostics.SEV_WARN,
                            "下载 APK 中断，准备尝试备用源",
                            msg + (afterLen > 0L ? " (已保留断点 " + afterLen + " 字节)" : ""),
                            e,
                            candidateUrl
                        );
                        break;
                    }
                }
            }

            String combined = "所有下载源均失败: " + joinErrors(attemptErrors);
            recordDiag(
                hadShaMismatch ? "APP_UPDATE_SHA256_MISMATCH" : "APP_UPDATE_DOWNLOAD_FAILED",
                NightcordDiagnostics.SEV_ERROR,
                hadShaMismatch ? "APK 完整性校验失败" : "下载新版 APK 失败",
                combined,
                null,
                candidates.get(candidates.size() - 1)
            );
            throw new IOException(combined);
        } finally {
            downloadInFlight.set(false);
        }
    }

    private static byte[] readFileHeader(File file, int maxBytes) throws IOException {
        if (file == null || !file.isFile()) {
            return new byte[0];
        }
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[maxBytes];
            int n = in.read(buf);
            if (n <= 0) {
                return new byte[0];
            }
            if (n == maxBytes) {
                return buf;
            }
            byte[] slice = new byte[n];
            System.arraycopy(buf, 0, slice, 0, n);
            return slice;
        }
    }

    private static String joinErrors(List<String> errors) {
        if (errors == null || errors.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < errors.size(); i++) {
            if (i > 0) {
                sb.append(" | ");
            }
            sb.append(errors.get(i));
        }
        return sb.toString();
    }

    public static boolean verifyFileSha256(File file, String expectedHex)
        throws IOException, NoSuchAlgorithmException {
        if (file == null || !file.isFile() || !isValidSha256Hex(expectedHex)) {
            return false;
        }
        long length = file.length();
        if (length <= 0L || length > MAX_APK_BYTES) {
            return false;
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[65536];
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        byte[] hash = digest.digest();
        StringBuilder hex = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            hex.append(String.format(Locale.US, "%02x", b));
        }
        return hex.toString().equalsIgnoreCase(expectedHex.trim());
    }

    private UpdateCheckResult continueResult(String errMsg) {
        return new UpdateCheckResult(
            Status.CHECK_FAILED_CONTINUE,
            false,
            false,
            true,
            installedVersion,
            "",
            "",
            "",
            "",
            Collections.emptyList(),
            "",
            "",
            "",
            0L,
            "",
            errMsg != null ? errMsg : ""
        );
    }

    private void recordDiag(
        String type,
        String severity,
        String title,
        String message,
        Throwable throwable,
        String url
    ) {
        if (diagnostics == null) {
            return;
        }
        if (throwable != null) {
            diagnostics.recordException(
                type,
                severity,
                "AppUpdater",
                title,
                message != null ? message : type,
                throwable,
                url,
                0,
                "",
                "",
                null
            );
        } else {
            diagnostics.recordError(
                type,
                severity,
                "AppUpdater",
                title,
                message != null ? message : type,
                "",
                "",
                url != null ? url : "",
                message != null ? message : "",
                url,
                0,
                "",
                "",
                null
            );
        }
    }

    private static final class DefaultHttpTransport implements Transport {
        private final String userAgent;

        DefaultHttpTransport(String appVersion) {
            this.userAgent = "NightcordAndroidUpdater/" + (appVersion != null ? appVersion : "2.7.0");
        }

        @Override
        public byte[] fetchManifestBytes(String url) throws IOException {
            HttpURLConnection conn = openWithSafeRedirects(url, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
            try {
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("HTTP " + code + " reading update manifest");
                }
                String ct = conn.getContentType();
                if (ct != null && ct.toLowerCase(Locale.US).contains("text/html")) {
                    throw new IOException("Unexpected text/html Content-Type reading update manifest");
                }
                try (InputStream in = new BufferedInputStream(conn.getInputStream())) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int total = 0;
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        total += read;
                        if (total > MAX_MANIFEST_BYTES) {
                            throw new IOException("update manifest exceeds 512KB safety limit");
                        }
                        out.write(buf, 0, read);
                    }
                    return out.toByteArray();
                }
            } finally {
                conn.disconnect();
            }
        }

        @Override
        public File downloadToFile(
            String url,
            File partFile,
            long expectedSize,
            DownloadProgressListener listener
        ) throws IOException {
            long existingOffset = (partFile.isFile() && partFile.length() > 0L && partFile.length() < MAX_APK_BYTES)
                ? partFile.length()
                : 0L;
            if (existingOffset > 0L && expectedSize > 0L && existingOffset > expectedSize) {
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
                existingOffset = 0L;
            }

            for (int rangeAttempt = 0; rangeAttempt < 2; rangeAttempt++) {
                HttpURLConnection conn = openWithSafeRedirects(
                    url,
                    DOWNLOAD_CONNECT_TIMEOUT_MS,
                    DOWNLOAD_READ_TIMEOUT_MS,
                    existingOffset
                );
                try {
                    int code = conn.getResponseCode();
                    if (code == 416 && existingOffset > 0L) {
                        long rangeTotal = parseContentRangeTotal(conn.getHeaderField("Content-Range"));
                        if ((rangeTotal > 0L && existingOffset == rangeTotal)
                            || (expectedSize > 0L && existingOffset == expectedSize)) {
                            if (listener != null) {
                                listener.onProgress(existingOffset, existingOffset, 100);
                            }
                            return partFile;
                        }
                        //noinspection ResultOfMethodCallIgnored
                        partFile.delete();
                        existingOffset = 0L;
                        continue;
                    }
                    if (code < 200 || code >= 300) {
                        throw new HttpStatusException(code, "下载服务器返回 HTTP " + code);
                    }
                    String ct = conn.getContentType();
                    if (ct != null && ct.toLowerCase(Locale.US).contains("text/html")) {
                        throw new HtmlPayloadException("下载服务器返回 HTML 页面而非 APK 安装包");
                    }

                    boolean appendMode = false;
                    long startOffset = 0L;
                    long headerLen = conn.getContentLengthLong();
                    long totalBytes;

                    if (code == HttpURLConnection.HTTP_PARTIAL && existingOffset > 0L) {
                        long[] range = parseContentRange(conn.getHeaderField("Content-Range"));
                        if (range == null || range[0] != existingOffset) {
                            // Server returned unexpected byte range; restart cleanly from 0
                            //noinspection ResultOfMethodCallIgnored
                            partFile.delete();
                            existingOffset = 0L;
                            continue;
                        }
                        appendMode = true;
                        startOffset = existingOffset;
                        totalBytes = range[1] > 0L
                            ? range[1]
                            : (headerLen > 0L ? startOffset + headerLen : Math.max(0L, expectedSize));
                    } else {
                        totalBytes = headerLen > 0L ? headerLen : Math.max(0L, expectedSize);
                    }

                    if (totalBytes > MAX_APK_BYTES) {
                        throw new IOException("APK 文件大小超出安全上限");
                    }

                    try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536)) {
                        byte[] buf = new byte[65536];
                        int firstRead = -1;
                        if (!appendMode) {
                            firstRead = in.read(buf);
                            if (firstRead <= 0) {
                                throw new IOException("下载源返回空响应体");
                            }
                            int headLen = Math.min(firstRead, 256);
                            byte[] head = new byte[headLen];
                            System.arraycopy(buf, 0, head, 0, headLen);
                            if (looksLikeHtmlPayload(head)) {
                                throw new HtmlPayloadException("下载源返回网页 HTML 回退页面而非 APK 安装包");
                            }
                        }
                        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(partFile, appendMode), 65536)) {
                            long downloaded = startOffset;
                            int lastPercent = totalBytes > 0L && startOffset > 0L
                                ? (int) Math.min(99L, (startOffset * 100L) / totalBytes)
                                : -1;
                            if (listener != null && startOffset > 0L) {
                                listener.onProgress(startOffset, totalBytes, lastPercent);
                            }
                            if (firstRead > 0) {
                                downloaded += firstRead;
                                if (downloaded > MAX_APK_BYTES) {
                                    throw new IOException("下载 APK 数据超出 256MB 安全上限");
                                }
                                out.write(buf, 0, firstRead);
                                if (listener != null) {
                                    int pct = totalBytes > 0L
                                        ? (int) Math.min(99L, (downloaded * 100L) / totalBytes)
                                        : -1;
                                    if (pct != lastPercent || totalBytes <= 0L) {
                                        lastPercent = pct;
                                        listener.onProgress(downloaded, totalBytes, pct);
                                    }
                                }
                            }
                            int n;
                            while ((n = in.read(buf)) != -1) {
                                downloaded += n;
                                if (downloaded > MAX_APK_BYTES) {
                                    throw new IOException("下载 APK 数据超出 256MB 安全上限");
                                }
                                out.write(buf, 0, n);
                                if (listener != null) {
                                    int pct = totalBytes > 0L
                                        ? (int) Math.min(99L, (downloaded * 100L) / totalBytes)
                                        : -1;
                                    if (pct != lastPercent || totalBytes <= 0L) {
                                        lastPercent = pct;
                                        listener.onProgress(downloaded, totalBytes, pct);
                                    }
                                }
                            }
                            out.flush();
                        }
                    }
                    if (listener != null) {
                        long finalSize = partFile.length();
                        listener.onProgress(finalSize, finalSize, 100);
                    }
                    return partFile;
                } finally {
                    conn.disconnect();
                }
            }
            throw new IOException("APK 下载断点续传重试失败");
        }

        private static long[] parseContentRange(String header) {
            if (header == null) {
                return null;
            }
            Matcher m = Pattern.compile("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", Pattern.CASE_INSENSITIVE)
                .matcher(header.trim());
            if (!m.matches()) {
                return null;
            }
            try {
                long start = Long.parseLong(m.group(1));
                long end = Long.parseLong(m.group(2));
                if (end < start) {
                    return null;
                }
                long total = "*".equals(m.group(3)) ? -1L : Long.parseLong(m.group(3));
                return new long[] { start, total };
            } catch (NumberFormatException e) {
                return null;
            }
        }

        private static long parseContentRangeTotal(String header) {
            if (header == null) {
                return -1L;
            }
            Matcher m = Pattern.compile("^bytes\\s+\\*/(\\d+)$", Pattern.CASE_INSENSITIVE)
                .matcher(header.trim());
            if (!m.matches()) {
                return -1L;
            }
            try {
                return Long.parseLong(m.group(1));
            } catch (NumberFormatException e) {
                return -1L;
            }
        }

        private HttpURLConnection openWithSafeRedirects(String startUrl, int connectMs, int readMs)
            throws IOException {
            return openWithSafeRedirects(startUrl, connectMs, readMs, 0L);
        }

        private HttpURLConnection openWithSafeRedirects(
            String startUrl,
            int connectMs,
            int readMs,
            long rangeOffset
        ) throws IOException {
            String current = startUrl;
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                if (!isTrustedAppUpdateUrl(current)) {
                    throw new IOException("Untrusted update host: " + current);
                }
                HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(connectMs);
                conn.setReadTimeout(readMs);
                conn.setRequestMethod("GET");
                conn.setRequestProperty("User-Agent", userAgent);
                conn.setRequestProperty("Cache-Control", "no-cache");
                conn.setRequestProperty("Accept", "application/json, application/vnd.android.package-archive, */*");
                if (rangeOffset > 0L) {
                    conn.setRequestProperty("Range", "bytes=" + rangeOffset + "-");
                }
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (location == null || location.trim().isEmpty()) {
                        throw new IOException("Redirect missing Location header");
                    }
                    current = URI.create(current).resolve(location.trim()).toString();
                    continue;
                }
                return conn;
            }
            throw new IOException("Too many redirects fetching update resource");
        }
    }
}
