package xyz.esahhk.nightcord;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.webkit.WebResourceResponse;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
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
import org.json.JSONException;
import org.json.JSONObject;

public class NightcordWebCacheManager {

    public static final String TRUSTED_HOST = "nightcord.esahhk.xyz";
    public static final String TRUSTED_ORIGIN = "https://" + TRUSTED_HOST;
    public static final String VERSION_MANIFEST_URL =
        "https://raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json";

    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 15000;
    private static final int VERSION_CONNECT_TIMEOUT_MS = 4000;
    private static final int VERSION_READ_TIMEOUT_MS = 8000;
    private static final int MAX_VERSION_MANIFEST_BYTES = 64 * 1024;
    private static final int MAX_ASSET_BYTES = 24 * 1024 * 1024;
    private static final String USER_AGENT = "NightcordClient/2.7.0 (Android)";

    private static final String[] CORE_PATHS = new String[] {
        "/favicon.svg",
        "/favicon-32x32.png",
        "/apple-touch-icon.png",
        "/k-avatar-512.png",
        "/assets/avatars/enanan.png",
        "/assets/avatars/amia.png",
    };

    private static final Pattern HTML_ATTR_PATTERN = Pattern.compile(
        "\\b(?:src|href|content)\\s*=\\s*[\"']([^\"']+)[\"']",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SCRIPT_TAG_PATTERN = Pattern.compile(
        "<script\\b",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern ASSETS_LITERAL_PATTERN = Pattern.compile(
        "[\"'`](/assets/[A-Za-z0-9_./-]+\\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|ico|woff2?|ttf|json))[\"'`]"
    );
    private static final Pattern REL_CHUNK_PATTERN = Pattern.compile(
        "[\"'`](\\./[A-Za-z0-9_.-]+\\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|ico|woff2?|ttf))[\"'`]"
    );
    private static final Pattern CSS_URL_PATTERN = Pattern.compile(
        "url\\(\\s*[\"']?([^)\"']+)[\"']?\\s*\\)",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern STATIC_EXT_PATTERN = Pattern.compile(
        "\\.(?:js|mjs|css|svg|png|jpg|jpeg|webp|gif|ico|woff2?|ttf|json|txt)$",
        Pattern.CASE_INSENSITIVE
    );

    public enum Status {
        CHECKING_UPDATE,
        DOWNLOADING_UPDATE,
        VERIFYING_RESOURCES,
        UPDATE_COMPLETE,
        USING_LOCAL_VERSION,
        OFFLINE_USING_CACHED,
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

    public static final class SyncResult {
        public final Status status;
        public final boolean canEnterApp;
        public final String versionId;
        public final String remoteVersion;

        SyncResult(Status status, boolean canEnterApp, String versionId, String remoteVersion) {
            this.status = status;
            this.canEnterApp = canEnterApp;
            this.versionId = versionId;
            this.remoteVersion = remoteVersion;
        }
    }

    private final Context appContext;
    private final File cacheRootDir;
    private final File stagingDir;
    private final File versionsDir;
    private final File currentPointerFile;

    private volatile File activeVersionDir;
    private volatile String activeVersionId;
    private volatile String activeRemoteVersion;

    public NightcordWebCacheManager(Context context) {
        this.appContext = context.getApplicationContext();
        this.cacheRootDir = new File(this.appContext.getFilesDir(), "webcache");
        this.stagingDir = new File(this.cacheRootDir, "staging");
        this.versionsDir = new File(this.cacheRootDir, "versions");
        this.currentPointerFile = new File(this.cacheRootDir, "current.json");
    }

    public boolean hasVerifiedLocalVersion() {
        return activeVersionDir != null && activeVersionId != null;
    }

    public SyncResult prepareOnLaunch(StatusCallback callback) {
        ensureDirectories();

        String existingVersionId = readActiveVersionFromDisk();
        if (existingVersionId != null && verifyVersionDirectory(new File(versionsDir, existingVersionId))) {
            activeVersionId = existingVersionId;
            activeVersionDir = new File(versionsDir, existingVersionId);
            activeRemoteVersion = readRemoteVersionFromDisk(existingVersionId);
        } else {
            activeVersionId = null;
            activeVersionDir = null;
            activeRemoteVersion = null;
        }

        if (!isNetworkConnected()) {
            if (activeVersionDir != null) {
                emit(callback, Status.OFFLINE_USING_CACHED, 1, 1, 100);
                return new SyncResult(Status.OFFLINE_USING_CACHED, true, activeVersionId, activeRemoteVersion);
            }
            emit(callback, Status.FIRST_BOOT_OFFLINE, 0, 0, -1);
            return new SyncResult(Status.FIRST_BOOT_OFFLINE, false, null, null);
        }

        emit(callback, Status.CHECKING_UPDATE, 0, 0, -1);

        String resolvedRemoteVersion = null;
        try {
            resolvedRemoteVersion = fetchRemoteVersionManifest();
        } catch (Exception versionError) {
            if (activeVersionDir != null) {
                Status fallbackStatus = isLikelyNetworkException(versionError)
                    ? Status.OFFLINE_USING_CACHED
                    : Status.UPDATE_FAILED_FALLBACK;
                emit(callback, fallbackStatus, 1, 1, 100);
                return new SyncResult(fallbackStatus, true, activeVersionId, activeRemoteVersion);
            }
            if (isLikelyNetworkException(versionError)) {
                emit(callback, Status.FIRST_BOOT_OFFLINE, 0, 0, -1);
                return new SyncResult(Status.FIRST_BOOT_OFFLINE, false, null, null);
            }
            resolvedRemoteVersion = null;
        }

        if (
            activeVersionDir != null &&
            activeVersionId != null &&
            resolvedRemoteVersion != null &&
            resolvedRemoteVersion.equals(activeRemoteVersion)
        ) {
            try {
                writeCurrentPointer(activeVersionId, resolvedRemoteVersion);
            } catch (Exception ignored) {
            }
            emit(callback, Status.USING_LOCAL_VERSION, 1, 1, 100);
            return new SyncResult(Status.USING_LOCAL_VERSION, true, activeVersionId, resolvedRemoteVersion);
        }

        File stageSubdir = null;
        try {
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

                byte[] body = fetchRemoteAsset(nextPath);
                validateArtifact(nextPath, body);
                downloaded.put(nextPath, body);

                String lowerPath = nextPath.toLowerCase(Locale.US);
                if (lowerPath.endsWith(".js") || lowerPath.endsWith(".mjs") || lowerPath.endsWith(".css")) {
                    String text = new String(body, StandardCharsets.UTF_8);
                    for (String extra : extractAssetsFromCode(text)) {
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
            if (activeVersionId != null && activeVersionId.equals(newVersionId) && verifyVersionDirectory(activeVersionDir)) {
                if (resolvedRemoteVersion != null) {
                    updateManifestRemoteVersion(activeVersionDir, resolvedRemoteVersion);
                }
                writeCurrentPointer(newVersionId, effectiveRemoteVersion);
                activeRemoteVersion = effectiveRemoteVersion;
                emit(callback, Status.USING_LOCAL_VERSION, totalAssets, totalAssets, 100);
                return new SyncResult(Status.USING_LOCAL_VERSION, true, newVersionId, effectiveRemoteVersion);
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

            pruneOldVersions(newVersionId);

            emit(callback, Status.UPDATE_COMPLETE, totalAssets, totalAssets, 100);
            return new SyncResult(Status.UPDATE_COMPLETE, true, newVersionId, resolvedRemoteVersion);
        } catch (Exception e) {
            if (stageSubdir != null) {
                deleteRecursively(stageSubdir);
            }
            if (activeVersionDir != null) {
                Status fallbackStatus = isLikelyNetworkException(e)
                    ? Status.OFFLINE_USING_CACHED
                    : Status.UPDATE_FAILED_FALLBACK;
                emit(callback, fallbackStatus, 1, 1, 100);
                return new SyncResult(fallbackStatus, true, activeVersionId, activeRemoteVersion);
            }
            emit(callback, Status.FIRST_BOOT_OFFLINE, 0, 0, -1);
            return new SyncResult(Status.FIRST_BOOT_OFFLINE, false, null, null);
        }
    }

    public WebResourceResponse resolveCachedResponse(Uri uri, Map<String, String> requestHeaders) {
        File versionDir = this.activeVersionDir;
        if (versionDir == null || uri == null) {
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
        if ("/api".equals(rawPath) || rawPath.startsWith("/api/")) {
            return null;
        }
        String encodedPath = uri.getEncodedPath();
        if (hasUnsafeSegments(rawPath) || (encodedPath != null && hasUnsafeSegments(encodedPath))) {
            return null;
        }

        String lookupPath = "/".equals(rawPath) ? "/index.html" : rawPath;
        File candidate = safeResolveInside(versionDir, lookupPath);
        if (candidate == null || !candidate.isFile()) {
            if (isSpaDocumentRequest(rawPath, requestHeaders)) {
                candidate = safeResolveInside(versionDir, "/index.html");
                lookupPath = "/index.html";
            } else {
                return null;
            }
        }

        if (candidate == null || !candidate.isFile()) {
            return null;
        }

        try {
            InputStream stream = new BufferedInputStream(new FileInputStream(candidate));
            String mimeType = guessMimeType(lookupPath);
            String encoding = mimeType.startsWith("text/") || mimeType.contains("javascript") || mimeType.contains("json") || mimeType.contains("svg")
                ? "utf-8"
                : null;
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store");
            headers.put("X-Nightcord-Cache", "verified-local");
            return new WebResourceResponse(mimeType, encoding, 200, "OK", headers, stream);
        } catch (IOException e) {
            return null;
        }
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

    private String fetchRemoteVersionManifest() throws IOException, JSONException {
        URL currentUrl = new URL(VERSION_MANIFEST_URL);
        for (int hop = 0; hop < 3; hop++) {
            HttpURLConnection conn = (HttpURLConnection) currentUrl.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(VERSION_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(VERSION_READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setRequestProperty("Accept", "application/json");
            try {
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        throw new IOException("Redirect without Location fetching version.json");
                    }
                    URL nextUrl = new URL(currentUrl, loc);
                    String host = nextUrl.getHost() != null ? nextUrl.getHost().toLowerCase(Locale.US) : "";
                    if (
                        !"https".equalsIgnoreCase(nextUrl.getProtocol()) ||
                        (!"raw.githubusercontent.com".equals(host) && !"github.com".equals(host))
                    ) {
                        throw new IOException("Rejected untrusted redirect host for version.json: " + host);
                    }
                    currentUrl = nextUrl;
                    continue;
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw new IOException("HTTP " + code + " fetching version.json");
                }
                InputStream raw = conn.getInputStream();
                if ("gzip".equalsIgnoreCase(conn.getContentEncoding()) && !(raw instanceof GZIPInputStream)) {
                    raw = new GZIPInputStream(raw);
                }
                try (InputStream in = new BufferedInputStream(raw); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[4096];
                    int total = 0;
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        total += n;
                        if (total > MAX_VERSION_MANIFEST_BYTES) {
                            throw new IOException("version.json exceeds size cap");
                        }
                        out.write(buf, 0, n);
                    }
                    return parseRemoteVersionJson(out.toByteArray());
                }
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("Too many redirects fetching version.json");
    }

    private static String parseRemoteVersionJson(byte[] bytes) throws IOException, JSONException {
        if (bytes == null || bytes.length == 0) {
            throw new IOException("Empty version.json response");
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        JSONObject obj = new JSONObject(text);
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
        URL url = new URL(TRUSTED_ORIGIN + assetPath);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(false);
        conn.setUseCaches(false);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Cache-Control", "no-cache");

        try {
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code + " fetching " + assetPath);
            }
            InputStream raw = conn.getInputStream();
            String contentEncoding = conn.getContentEncoding();
            if ("gzip".equalsIgnoreCase(contentEncoding) && !(raw instanceof GZIPInputStream)) {
                raw = new GZIPInputStream(raw);
            }
            try (InputStream in = new BufferedInputStream(raw); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[16384];
                int total = 0;
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_ASSET_BYTES) {
                        throw new IOException("Asset exceeds size cap: " + assetPath);
                    }
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } finally {
            conn.disconnect();
        }
    }

    private static void validateArtifact(String assetPath, byte[] bytes) throws IOException {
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
            if (lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".css")) {
                int prefixLen = Math.min(bytes.length, 256);
                String prefix = new String(bytes, 0, prefixLen, StandardCharsets.UTF_8).trim().toLowerCase(Locale.US);
                if (prefix.startsWith("<!doctype html") || prefix.startsWith("<html")) {
                    throw new IOException("Unexpected HTML payload for " + assetPath);
                }
            }
        }
    }

    private static List<String> extractAssetsFromHtml(String html) {
        Set<String> out = new HashSet<>();
        Collections.addAll(out, CORE_PATHS);
        Matcher m = HTML_ATTR_PATTERN.matcher(html);
        while (m.find()) {
            String norm = normalizeSameOriginPath(m.group(1));
            if (norm != null && !"/".equals(norm) && (norm.startsWith("/assets/") || STATIC_EXT_PATTERN.matcher(norm).find())) {
                out.add(norm);
            }
        }
        return new ArrayList<>(out);
    }

    private static List<String> extractAssetsFromCode(String code) {
        Set<String> out = new HashSet<>();
        Matcher assetsM = ASSETS_LITERAL_PATTERN.matcher(code);
        while (assetsM.find()) {
            String norm = normalizeSameOriginPath(assetsM.group(1));
            if (norm != null) {
                out.add(norm);
            }
        }
        Matcher relM = REL_CHUNK_PATTERN.matcher(code);
        while (relM.find()) {
            String raw = relM.group(1);
            String norm = normalizeSameOriginPath(raw.startsWith("./") ? "/assets/" + raw.substring(2) : raw);
            if (norm != null) {
                out.add(norm);
            }
        }
        Matcher cssM = CSS_URL_PATTERN.matcher(code);
        while (cssM.find()) {
            String norm = normalizeSameOriginPath(cssM.group(1));
            if (norm != null && STATIC_EXT_PATTERN.matcher(norm).find()) {
                out.add(norm);
            }
        }
        return new ArrayList<>(out);
    }

    private static String normalizeSameOriginPath(String rawRef) {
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
            lower.startsWith("http://")
        ) {
            return null;
        }

        Uri uri;
        if (trimmed.startsWith("//")) {
            return null;
        } else if (trimmed.startsWith("/")) {
            uri = Uri.parse(TRUSTED_ORIGIN + trimmed);
        } else if (lower.startsWith("https://")) {
            uri = Uri.parse(trimmed);
        } else {
            uri = Uri.parse(TRUSTED_ORIGIN + "/" + trimmed);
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
        if ("/api".equals(path) || path.startsWith("/api/") || hasUnsafeSegments(path)) {
            return null;
        }
        return path;
    }

    private static boolean hasUnsafeSegments(String value) {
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
            File manifestFile = new File(new File(versionsDir, versionId), "manifest.json");
            if (manifestFile.isFile()) {
                try {
                    JSONObject manifest = new JSONObject(readTextFile(manifestFile));
                    String rv = manifest.optString("remoteVersion", "").trim();
                    if (!rv.isEmpty()) {
                        return rv;
                    }
                } catch (IOException | JSONException ignored) {
                }
            }
        }
        return null;
    }

    private void updateManifestRemoteVersion(File versionDir, String remoteVersion) {
        if (versionDir == null || remoteVersion == null || remoteVersion.isEmpty()) {
            return;
        }
        File manifestFile = new File(versionDir, "manifest.json");
        if (!manifestFile.isFile()) {
            return;
        }
        try {
            JSONObject manifest = new JSONObject(readTextFile(manifestFile));
            if (remoteVersion.equals(manifest.optString("remoteVersion", "").trim())) {
                return;
            }
            manifest.put("remoteVersion", remoteVersion);
            File tmp = new File(versionDir, "manifest.json.tmp-" + System.currentTimeMillis());
            writeBytes(tmp, manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(manifestFile)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (IOException | JSONException ignored) {
        }
    }

    private boolean verifyVersionDirectory(File versionDir) {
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
        for (File child : children) {
            if (!keepVersionId.equals(child.getName())) {
                deleteRecursively(child);
            }
        }
    }

    private static File safeResolveInside(File rootDir, String requestPath) {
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
        return (
            e instanceof UnknownHostException ||
            e instanceof SocketTimeoutException ||
            e instanceof javax.net.ssl.SSLException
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
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".ogg")) return "audio/ogg";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".wasm")) return "application/wasm";
        return "application/octet-stream";
    }
}
