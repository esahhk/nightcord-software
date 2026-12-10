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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

public class NightcordAppUpdater {

    public static final String APP_UPDATE_MANIFEST_URL =
        "https://raw.githubusercontent.com/esahhk/nightcord-software/main/update.json";

    private static final int MAX_MANIFEST_BYTES = 128 * 1024;
    private static final long MAX_APK_BYTES = 256L * 1024L * 1024L;
    private static final int MAX_REDIRECTS = 6;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 8000;
    private static final int DOWNLOAD_CONNECT_TIMEOUT_MS = 10000;
    private static final int DOWNLOAD_READ_TIMEOUT_MS = 45000;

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
        public final String releaseUrl;
        public final String sha256;
        public final String fileName;
        public final long expectedSize;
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
            this.status = status;
            this.updateAvailable = updateAvailable;
            this.mandatory = mandatory;
            this.canContinueStartup = canContinueStartup;
            this.currentVersion = currentVersion;
            this.latestVersion = latestVersion;
            this.minimumVersion = minimumVersion;
            this.changelog = changelog;
            this.downloadUrl = downloadUrl;
            this.releaseUrl = releaseUrl;
            this.sha256 = sha256;
            this.fileName = fileName;
            this.expectedSize = expectedSize;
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
    private final String manifestUrl;
    private final NightcordDiagnostics diagnostics;
    private final Transport transport;

    public NightcordAppUpdater(Context context, NightcordDiagnostics diagnostics) {
        this(
            new File(context.getCacheDir(), "updates"),
            resolveInstalledAppVersion(context),
            APP_UPDATE_MANIFEST_URL,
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
        this.updatesDir = updatesDir;
        this.installedVersion = installedVersion != null ? installedVersion.trim() : "2.7.0";
        this.manifestUrl = manifestUrl != null ? manifestUrl.trim() : APP_UPDATE_MANIFEST_URL;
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
            return "raw.githubusercontent.com".equals(lower)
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

    public UpdateCheckResult checkOnceOnLaunch() {
        String checkedUrl = buildCacheBustedManifestUrl(manifestUrl, System.currentTimeMillis());
        byte[] rawBytes;
        try {
            rawBytes = transport.fetchManifestBytes(checkedUrl);
        } catch (Exception e) {
            recordDiag(
                "APP_UPDATE_CHECK_FAILED",
                NightcordDiagnostics.SEV_WARN,
                "检查原生 App 更新失败",
                e.getMessage(),
                e,
                checkedUrl
            );
            return continueResult(e.getMessage());
        }

        if (rawBytes == null || rawBytes.length == 0 || rawBytes.length > MAX_MANIFEST_BYTES) {
            String msg = "update.json 响应大小无效";
            recordDiag(
                "APP_UPDATE_INVALID_MANIFEST",
                NightcordDiagnostics.SEV_WARN,
                "原生 App 更新清单无效",
                msg,
                null,
                checkedUrl
            );
            return continueResult(msg);
        }

        try {
            return evaluateManifestJson(new String(rawBytes, StandardCharsets.UTF_8), installedVersion);
        } catch (Exception e) {
            recordDiag(
                "APP_UPDATE_INVALID_MANIFEST",
                NightcordDiagnostics.SEV_WARN,
                "解析原生 App 更新清单失败",
                e.getMessage(),
                e,
                checkedUrl
            );
            return continueResult(e.getMessage());
        }
    }

    public static UpdateCheckResult evaluateManifestJson(String jsonText, String currentVersion)
        throws JSONException {
        Semver current = Semver.parse(currentVersion);
        if (current == null) {
            throw new IllegalArgumentException("Invalid local app version: " + currentVersion);
        }
        JSONObject root = new JSONObject(jsonText);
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
                "",
                "",
                "",
                0L,
                ""
            );
        }

        boolean mandatory = android.optBoolean("forceUpdate", false) || belowMinimum;
        String downloadUrl = android.optString("downloadUrl", "").trim();
        String releaseUrl = android.optString("releaseUrl", "").trim();
        String sha256 = android.optString("sha256", "").trim().toLowerCase(Locale.US);
        String changelog = android.optString("changelog", "").trim();
        long size = Math.max(0L, android.optLong("size", 0L));
        String fileName = sanitizeApkFilename(
            android.optString("fileName", ""),
            "Nightcord-v" + latestRaw + "-android-release.apk"
        );

        if (!isTrustedAppUpdateUrl(downloadUrl)) {
            throw new IllegalArgumentException("Untrusted Android APK downloadUrl: " + downloadUrl);
        }
        if (!isValidSha256Hex(sha256)) {
            throw new IllegalArgumentException("Missing or invalid SHA-256 checksum for Android APK");
        }

        return new UpdateCheckResult(
            mandatory ? Status.FORCED_UPDATE : Status.OPTIONAL_UPDATE,
            true,
            mandatory,
            !mandatory,
            currentVersion.trim(),
            latestRaw,
            minRaw,
            changelog,
            downloadUrl,
            releaseUrl,
            sha256,
            fileName,
            size,
            ""
        );
    }

    public File downloadAndVerifyApk(
        UpdateCheckResult update,
        DownloadProgressListener progressListener
    ) throws IOException {
        if (update == null || !update.updateAvailable) {
            throw new IOException("没有可下载的 App 更新");
        }
        if (!isTrustedAppUpdateUrl(update.downloadUrl)) {
            String msg = "APK 下载地址不在受信任的 GitHub HTTPS 白名单域名内";
            recordDiag("APP_UPDATE_DOWNLOAD_FAILED", NightcordDiagnostics.SEV_ERROR, "APK 下载被拒绝", msg, null, update.downloadUrl);
            throw new IOException(msg);
        }
        if (!isValidSha256Hex(update.sha256)) {
            String msg = "更新清单缺少有效 SHA-256 摘要，已取消下载";
            recordDiag("APP_UPDATE_SHA256_MISMATCH", NightcordDiagnostics.SEV_ERROR, "APK 校验失败", msg, null, update.downloadUrl);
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
        //noinspection ResultOfMethodCallIgnored
        partFile.delete();

        try {
            transport.downloadToFile(update.downloadUrl, partFile, update.expectedSize, progressListener);
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            recordDiag(
                "APP_UPDATE_DOWNLOAD_FAILED",
                NightcordDiagnostics.SEV_ERROR,
                "下载新版 APK 失败",
                e.getMessage(),
                e,
                update.downloadUrl
            );
            throw e;
        }

        try {
            if (!verifyFileSha256(partFile, update.sha256)) {
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
                String msg = "APK 文件 SHA-256 校验不匹配，已清除异常安装包";
                recordDiag(
                    "APP_UPDATE_SHA256_MISMATCH",
                    NightcordDiagnostics.SEV_ERROR,
                    "APK 完整性校验失败",
                    msg,
                    null,
                    update.downloadUrl
                );
                throw new IOException(msg);
            }
        } catch (NoSuchAlgorithmException e) {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            throw new IOException("设备不支持 SHA-256 校验", e);
        }

        if (finalApk.exists()) {
            //noinspection ResultOfMethodCallIgnored
            finalApk.delete();
        }
        if (!partFile.renameTo(finalApk)) {
            //noinspection ResultOfMethodCallIgnored
            partFile.delete();
            throw new IOException("无法保存校验通过的安装包文件");
        }
        return finalApk;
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
            "",
            "",
            "",
            0L,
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
                    throw new IOException("HTTP " + code + " reading update.json");
                }
                try (InputStream in = new BufferedInputStream(conn.getInputStream())) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int total = 0;
                    int read;
                    while ((read = in.read(buf)) != -1) {
                        total += read;
                        if (total > MAX_MANIFEST_BYTES) {
                            throw new IOException("update.json exceeds 128KB safety limit");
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
            HttpURLConnection conn = openWithSafeRedirects(url, DOWNLOAD_CONNECT_TIMEOUT_MS, DOWNLOAD_READ_TIMEOUT_MS);
            try {
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("下载服务器返回 HTTP " + code);
                }
                long headerLen = conn.getContentLengthLong();
                long totalBytes = headerLen > 0L ? headerLen : Math.max(0L, expectedSize);
                if (totalBytes > MAX_APK_BYTES) {
                    throw new IOException("APK 文件大小超出安全上限");
                }
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536);
                     OutputStream out = new BufferedOutputStream(new FileOutputStream(partFile), 65536)) {
                    byte[] buf = new byte[65536];
                    long downloaded = 0L;
                    int lastPercent = -1;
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
                if (listener != null) {
                    long finalSize = partFile.length();
                    listener.onProgress(finalSize, finalSize, 100);
                }
                return partFile;
            } finally {
                conn.disconnect();
            }
        }

        private HttpURLConnection openWithSafeRedirects(String startUrl, int connectMs, int readMs)
            throws IOException {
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
