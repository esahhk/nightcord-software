package xyz.esahhk.nightcord;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.webkit.WebView;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class NightcordDiagnostics {

    public static final String SEV_INFO = "INFO";
    public static final String SEV_WARN = "WARN";
    public static final String SEV_ERROR = "ERROR";
    public static final String SEV_FATAL = "FATAL";

    private static final int MAX_ERROR_RECORDS = 150;
    private static final int MAX_RUN_LOGS = 400;
    private static final int MAX_FIELD_CHARS = 12000;
    private static final int MAX_ERRORS_FILE_BYTES = 512 * 1024;
    private static final int MAX_LOGS_FILE_BYTES = 384 * 1024;

    private static final Pattern BEARER_PATTERN = Pattern.compile(
        "(?i)\\b(Bearer)\\s+[A-Za-z0-9._~+/=-]{6,}"
    );
    private static final Pattern SK_TOKEN_PATTERN = Pattern.compile(
        "\\b(?:sk|rk|pk)-(?:proj-|live-|test-)?[A-Za-z0-9_-]{8,}\\b"
    );
    private static final Pattern AI_KEY_PATTERN = Pattern.compile(
        "\\bAIza[A-Za-z0-9_-]{12,}\\b"
    );
    private static final Pattern GH_TOKEN_PATTERN = Pattern.compile(
        "\\bgh[pousr]_[A-Za-z0-9_]{12,}\\b"
    );
    private static final Pattern HEADER_OR_JSON_SECRET_PATTERN = Pattern.compile(
        "(?i)([\"']?(?:authorization|cookie|set-cookie|x-api-key|api[_-]?key|password|passwd|secret|access[_-]?token|refresh[_-]?token|id[_-]?token|client[_-]?secret)[\"']?\\s*[:=]\\s*[\"']?)([^\"'\\r\\n,;}\\]]{2,})([\"']?)"
    );
    private static final Pattern QUERY_SECRET_PATTERN = Pattern.compile(
        "(?i)([?&](?:api[_-]?key|key|token|auth|access_token|password|secret)=)([^&#\\s]+)"
    );

    private static volatile NightcordDiagnostics instance;

    private final Object lock = new Object();
    private final File diagnosticsDir;
    private final File errorsFile;
    private final File runLogsFile;

    private volatile String appVersionName;
    private volatile long appVersionCode;
    private volatile String androidVersionLabel;
    private volatile String deviceEnvLabel;
    private volatile String webViewVersionLabel;

    private volatile String currentWebVersion = "unknown";
    private volatile String currentWebVersionId = "";
    private volatile String currentCommitSha = "";
    private volatile String currentResourceSource = "none";
    private volatile String currentBuildTime = "";

    private volatile boolean uncaughtHandlerInstalled = false;

    public static NightcordDiagnostics getInstance(Context context) {
        if (instance == null) {
            synchronized (NightcordDiagnostics.class) {
                if (instance == null) {
                    instance = createFromContext(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    public static NightcordDiagnostics createForTesting(
        File diagnosticsDir,
        String appVersionName,
        long appVersionCode,
        String androidVersionLabel,
        String deviceEnvLabel
    ) {
        return new NightcordDiagnostics(
            diagnosticsDir,
            appVersionName,
            appVersionCode,
            androidVersionLabel,
            deviceEnvLabel,
            "TestWebView/1.0"
        );
    }

    private static NightcordDiagnostics createFromContext(Context appContext) {
        String verName = "2.7.0";
        long verCode = 1L;
        try {
            PackageInfo pkg = appContext.getPackageManager().getPackageInfo(appContext.getPackageName(), 0);
            if (pkg.versionName != null) {
                verName = pkg.versionName;
            }
            verCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                ? pkg.getLongVersionCode()
                : pkg.versionCode;
        } catch (PackageManager.NameNotFoundException ignored) {
        }

        String androidVer = "Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")";
        String deviceEnv = Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.HARDWARE + ")";
        String wvVersion = "unknown";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                PackageInfo wvPkg = WebView.getCurrentWebViewPackage();
                if (wvPkg != null) {
                    wvVersion = wvPkg.packageName + " " + wvPkg.versionName;
                }
            } catch (Throwable ignored) {
            }
        }
        return new NightcordDiagnostics(
            new File(appContext.getFilesDir(), "diagnostics"),
            verName,
            verCode,
            androidVer,
            deviceEnv,
            wvVersion
        );
    }

    private NightcordDiagnostics(
        File diagnosticsDir,
        String appVersionName,
        long appVersionCode,
        String androidVersionLabel,
        String deviceEnvLabel,
        String webViewVersionLabel
    ) {
        this.diagnosticsDir = diagnosticsDir;
        this.errorsFile = new File(diagnosticsDir, "errors.json");
        this.runLogsFile = new File(diagnosticsDir, "run_logs.json");
        this.appVersionName = safeStr(appVersionName, "2.7.0");
        this.appVersionCode = appVersionCode;
        this.androidVersionLabel = safeStr(androidVersionLabel, "Android");
        this.deviceEnvLabel = safeStr(deviceEnvLabel, "Unknown Device");
        this.webViewVersionLabel = safeStr(webViewVersionLabel, "unknown");
        ensureDir();
    }

    public void installUncaughtExceptionHandler() {
        synchronized (lock) {
            if (uncaughtHandlerInstalled) {
                return;
            }
            uncaughtHandlerInstalled = true;
            final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
                try {
                    JSONObject ctx = new JSONObject();
                    ctx.put("threadName", thread != null ? thread.getName() : "unknown");
                    ctx.put("threadId", thread != null ? thread.getId() : -1L);
                    recordException(
                        "JAVA_UNCAUGHT_EXCEPTION",
                        SEV_FATAL,
                        "AppRuntime",
                        "未捕获的 Java 运行时异常",
                        throwable != null && throwable.getMessage() != null
                            ? throwable.getMessage()
                            : "Application crashed with uncaught exception",
                        throwable,
                        null,
                        0,
                        null,
                        null,
                        ctx
                    );
                } catch (Throwable ignored) {
                }
                if (previous != null) {
                    previous.uncaughtException(thread, throwable);
                }
            });
        }
    }

    public void updateEnvironmentSnapshot(
        String webVersion,
        String webVersionId,
        String commitSha,
        String resourceSource,
        String buildTime
    ) {
        if (webVersion != null && !webVersion.trim().isEmpty()) {
            this.currentWebVersion = webVersion.trim();
        }
        if (webVersionId != null) {
            this.currentWebVersionId = webVersionId.trim();
        }
        if (commitSha != null) {
            this.currentCommitSha = commitSha.trim();
        }
        if (resourceSource != null && !resourceSource.trim().isEmpty()) {
            this.currentResourceSource = resourceSource.trim();
        }
        if (buildTime != null) {
            this.currentBuildTime = buildTime.trim();
        }
    }

    public void setWebViewVersion(String version) {
        if (version != null && !version.trim().isEmpty()) {
            this.webViewVersionLabel = version.trim();
        }
    }

    public String getAppVersionName() {
        return appVersionName;
    }

    public long getAppVersionCode() {
        return appVersionCode;
    }

    public String getCurrentWebVersion() {
        return currentWebVersion;
    }

    public String getCurrentWebVersionId() {
        return currentWebVersionId;
    }

    public String getCurrentCommitSha() {
        return currentCommitSha;
    }

    public String getCurrentResourceSource() {
        return currentResourceSource;
    }

    public String getCurrentBuildTime() {
        return currentBuildTime;
    }

    public String getAndroidVersionLabel() {
        return androidVersionLabel;
    }

    public String getWebViewVersionLabel() {
        return webViewVersionLabel;
    }

    public String getDeviceEnvLabel() {
        return deviceEnvLabel;
    }

    public void recordRunLog(String level, String stage, String message) {
        recordRunLog(level, stage, message, null);
    }

    public void recordRunLog(String level, String stage, String message, JSONObject context) {
        try {
            long now = System.currentTimeMillis();
            JSONObject entry = new JSONObject();
            entry.put("id", UUID.randomUUID().toString());
            entry.put("timestampMs", now);
            entry.put("timestampIso", formatIso(now));
            entry.put("level", safeStr(level, SEV_INFO));
            entry.put("stage", safeStr(stage, "runtime"));
            entry.put("message", truncate(redactSensitiveData(safeStr(message, "")), 2000));
            entry.put("webVersion", currentWebVersion);
            entry.put("resourceSource", currentResourceSource);
            if (context != null && context.length() > 0) {
                entry.put("context", sanitizeJsonObject(context));
            }
            synchronized (lock) {
                ensureDir();
                JSONArray existing = readJsonArrayLocked(runLogsFile);
                JSONArray next = new JSONArray();
                next.put(entry);
                int limit = Math.min(existing.length(), MAX_RUN_LOGS - 1);
                for (int i = 0; i < limit; i++) {
                    next.put(existing.opt(i));
                }
                writeBoundedArrayLocked(runLogsFile, next, MAX_LOGS_FILE_BYTES);
            }
        } catch (Throwable ignored) {
        }
    }

    public String recordException(
        String type,
        String severity,
        String module,
        String title,
        String message,
        Throwable throwable,
        String url,
        int httpStatus,
        String requestSummary,
        String responseSummary,
        JSONObject context
    ) {
        String stack = throwable != null ? throwableToString(throwable) : "";
        String excClass = throwable != null ? throwable.getClass().getName() : "";
        String loc = extractTopLocation(throwable);
        String rawMsg = throwable != null && throwable.getMessage() != null
            ? throwable.getMessage()
            : safeStr(message, "");
        return recordError(
            type,
            severity,
            module,
            title,
            message,
            excClass,
            stack,
            loc,
            rawMsg,
            url,
            httpStatus,
            requestSummary,
            responseSummary,
            context
        );
    }

    public String recordError(
        String type,
        String severity,
        String module,
        String title,
        String message,
        String exceptionClass,
        String stackTrace,
        String sourceLocation,
        String rawMessage,
        String url,
        int httpStatus,
        String requestSummary,
        String responseSummary,
        JSONObject context
    ) {
        String id = UUID.randomUUID().toString();
        try {
            long now = System.currentTimeMillis();
            JSONObject obj = new JSONObject();
            obj.put("id", id);
            obj.put("type", safeStr(type, "RUNTIME_ERROR"));
            obj.put("severity", safeStr(severity, SEV_ERROR));
            obj.put("module", safeStr(module, "Nightcord"));
            obj.put("title", truncate(redactSensitiveData(safeStr(title, "程序错误")), 240));
            obj.put("message", truncate(redactSensitiveData(safeStr(message, "")), 2000));
            obj.put("exceptionClass", safeStr(exceptionClass, ""));
            obj.put("stackTrace", truncate(redactSensitiveData(safeStr(stackTrace, "")), MAX_FIELD_CHARS));
            obj.put("sourceLocation", truncate(redactSensitiveData(safeStr(sourceLocation, "")), 500));
            obj.put("rawMessage", truncate(redactSensitiveData(safeStr(rawMessage, "")), MAX_FIELD_CHARS));
            obj.put("url", truncate(redactSensitiveData(safeStr(url, "")), 1000));
            obj.put("httpStatus", httpStatus);
            obj.put("requestSummary", truncate(redactSensitiveData(safeStr(requestSummary, "")), 4000));
            obj.put("responseSummary", truncate(redactSensitiveData(safeStr(responseSummary, "")), 4000));
            obj.put("timestampMs", now);
            obj.put("timestampIso", formatIso(now));
            obj.put("appVersion", appVersionName);
            obj.put("appVersionCode", appVersionCode);
            obj.put("webVersion", currentWebVersion);
            obj.put("webVersionId", currentWebVersionId);
            obj.put("webCommitSha", currentCommitSha);
            obj.put("resourceSource", currentResourceSource);
            obj.put("androidVersion", androidVersionLabel);
            obj.put("webViewVersion", webViewVersionLabel);
            obj.put("deviceEnv", deviceEnvLabel);
            if (context != null && context.length() > 0) {
                obj.put("context", sanitizeJsonObject(context));
            }
            synchronized (lock) {
                ensureDir();
                JSONArray existing = readJsonArrayLocked(errorsFile);
                JSONArray next = new JSONArray();
                next.put(obj);
                int limit = Math.min(existing.length(), MAX_ERROR_RECORDS - 1);
                for (int i = 0; i < limit; i++) {
                    next.put(existing.opt(i));
                }
                writeBoundedArrayLocked(errorsFile, next, MAX_ERRORS_FILE_BYTES);
            }
            recordRunLog(
                SEV_FATAL.equals(severity) ? SEV_FATAL : SEV_ERROR,
                safeStr(module, "Nightcord"),
                "[" + safeStr(type, "ERROR") + "] " + safeStr(title, message)
            );
        } catch (Throwable ignored) {
        }
        return id;
    }

    public List<JSONObject> getErrors(String severityFilter, boolean newestFirst) {
        List<JSONObject> list = new ArrayList<>();
        synchronized (lock) {
            JSONArray arr = readJsonArrayLocked(errorsFile);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                if (
                    severityFilter != null &&
                    !severityFilter.isEmpty() &&
                    !"ALL".equalsIgnoreCase(severityFilter) &&
                    !severityFilter.equalsIgnoreCase(item.optString("severity", ""))
                ) {
                    continue;
                }
                list.add(item);
            }
        }
        list.sort((a, b) -> {
            long ta = a.optLong("timestampMs", 0L);
            long tb = b.optLong("timestampMs", 0L);
            return newestFirst ? Long.compare(tb, ta) : Long.compare(ta, tb);
        });
        return list;
    }

    public JSONObject findErrorById(String errorId) {
        if (errorId == null || errorId.isEmpty()) {
            return null;
        }
        synchronized (lock) {
            JSONArray arr = readJsonArrayLocked(errorsFile);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item != null && errorId.equals(item.optString("id", ""))) {
                    return item;
                }
            }
        }
        return null;
    }

    public List<JSONObject> getRunLogs(int maxCount) {
        List<JSONObject> list = new ArrayList<>();
        synchronized (lock) {
            JSONArray arr = readJsonArrayLocked(runLogsFile);
            int cap = maxCount > 0 ? Math.min(arr.length(), maxCount) : arr.length();
            for (int i = 0; i < cap; i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item != null) {
                    list.add(item);
                }
            }
        }
        return list;
    }

    public void clearErrors() {
        synchronized (lock) {
            ensureDir();
            writeBoundedArrayLocked(errorsFile, new JSONArray(), MAX_ERRORS_FILE_BYTES);
        }
    }

    public void clearRunLogs() {
        synchronized (lock) {
            ensureDir();
            writeBoundedArrayLocked(runLogsFile, new JSONArray(), MAX_LOGS_FILE_BYTES);
        }
    }

    public int getErrorCount() {
        synchronized (lock) {
            return readJsonArrayLocked(errorsFile).length();
        }
    }

    public String buildSingleErrorReportText(JSONObject err, JSONArray versionInventory) {
        if (err == null) {
            return buildFullDiagnosticsReportText(versionInventory);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("=== Nightcord Android 错误诊断报告 ===\n");
        appendErrorSection(sb, err);
        sb.append("\n--- 关联运行日志 (最近 30 条) ---\n");
        List<JSONObject> logs = getRunLogs(30);
        for (JSONObject log : logs) {
            sb.append('[')
                .append(log.optString("timestampIso", ""))
                .append("][")
                .append(log.optString("level", "INFO"))
                .append("][")
                .append(log.optString("stage", ""))
                .append("] ")
                .append(log.optString("message", ""))
                .append('\n');
        }
        if (versionInventory != null && versionInventory.length() > 0) {
            sb.append("\n--- 本地版本清单 ---\n");
            for (int i = 0; i < versionInventory.length(); i++) {
                JSONObject v = versionInventory.optJSONObject(i);
                if (v != null) {
                    sb.append(v.toString()).append('\n');
                }
            }
        }
        return redactSensitiveData(sb.toString());
    }

    public String buildFullDiagnosticsReportText(JSONArray versionInventory) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== Nightcord Android 完整诊断报告 ===\n");
        sb.append("生成时间: ").append(formatIso(System.currentTimeMillis())).append('\n');
        sb.append("App 版本: ").append(appVersionName).append(" (").append(appVersionCode).append(")\n");
        sb.append("当前网页版本: ").append(currentWebVersion).append('\n');
        sb.append("资源来源: ").append(formatResourceSourceLabel(currentResourceSource)).append(" (").append(currentResourceSource).append(")\n");
        if (!currentWebVersionId.isEmpty()) {
            sb.append("缓存 VersionId: ").append(currentWebVersionId).append('\n');
        }
        if (!currentCommitSha.isEmpty()) {
            sb.append("网页 Commit SHA: ").append(currentCommitSha).append('\n');
        }
        if (!currentBuildTime.isEmpty()) {
            sb.append("内置构建时间: ").append(currentBuildTime).append('\n');
        }
        sb.append("系统版本: ").append(androidVersionLabel).append('\n');
        sb.append("WebView: ").append(webViewVersionLabel).append('\n');
        sb.append("设备环境: ").append(deviceEnvLabel).append('\n');

        if (versionInventory != null && versionInventory.length() > 0) {
            sb.append("\n--- 资源版本清单 ---\n");
            for (int i = 0; i < versionInventory.length(); i++) {
                JSONObject v = versionInventory.optJSONObject(i);
                if (v != null) {
                    sb.append(String.format(
                        Locale.US,
                        "- [%s] version=%s id=%s source=%s verified=%s active=%s files=%d\n",
                        v.optString("tier", ""),
                        v.optString("version", ""),
                        v.optString("versionId", ""),
                        v.optString("source", ""),
                        v.optBoolean("integrityVerified", false),
                        v.optBoolean("isActive", false),
                        v.optInt("fileCount", 0)
                    ));
                }
            }
        }

        List<JSONObject> errors = getErrors(null, true);
        sb.append("\n--- 错误记录 (").append(errors.size()).append(" 条) ---\n");
        for (JSONObject err : errors) {
            appendErrorSection(sb, err);
            sb.append('\n');
        }

        List<JSONObject> logs = getRunLogs(100);
        sb.append("\n--- 运行日志 (最近 ").append(logs.size()).append(" 条) ---\n");
        for (JSONObject log : logs) {
            sb.append('[')
                .append(log.optString("timestampIso", ""))
                .append("][")
                .append(log.optString("level", "INFO"))
                .append("][")
                .append(log.optString("stage", ""))
                .append("] ")
                .append(log.optString("message", ""))
                .append('\n');
        }
        return redactSensitiveData(sb.toString());
    }

    public String buildFullDiagnosticsReportJson(JSONArray versionInventory, JSONObject singleErrorOrNull) {
        try {
            JSONObject root = new JSONObject();
            root.put("generatedAt", formatIso(System.currentTimeMillis()));
            JSONObject env = new JSONObject();
            env.put("appVersion", appVersionName);
            env.put("appVersionCode", appVersionCode);
            env.put("webVersion", currentWebVersion);
            env.put("webVersionId", currentWebVersionId);
            env.put("webCommitSha", currentCommitSha);
            env.put("resourceSource", currentResourceSource);
            env.put("builtinBuildTime", currentBuildTime);
            env.put("androidVersion", androidVersionLabel);
            env.put("webViewVersion", webViewVersionLabel);
            env.put("deviceEnv", deviceEnvLabel);
            root.put("environment", env);
            if (versionInventory != null) {
                root.put("versions", versionInventory);
            }
            if (singleErrorOrNull != null) {
                root.put("focusError", singleErrorOrNull);
            }
            root.put("errors", new JSONArray(getErrors(null, true)));
            root.put("runLogs", new JSONArray(getRunLogs(150)));
            return redactSensitiveData(root.toString(2));
        } catch (JSONException e) {
            return "{}";
        }
    }

    public static String formatResourceSourceLabel(String source) {
        if ("online_cache".equals(source)) {
            return "在线下载缓存";
        }
        if ("apk_builtin".equals(source)) {
            return "APK 内置网页";
        }
        if ("historical_cache".equals(source)) {
            return "历史本地缓存";
        }
        return "尚未就绪";
    }

    public static String redactSensitiveData(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String out = BEARER_PATTERN.matcher(input).replaceAll("$1 ***REDACTED***");
        out = SK_TOKEN_PATTERN.matcher(out).replaceAll("***REDACTED_KEY***");
        out = AI_KEY_PATTERN.matcher(out).replaceAll("***REDACTED_KEY***");
        out = GH_TOKEN_PATTERN.matcher(out).replaceAll("***REDACTED_TOKEN***");
        out = HEADER_OR_JSON_SECRET_PATTERN.matcher(out).replaceAll("$1***REDACTED***$3");
        out = QUERY_SECRET_PATTERN.matcher(out).replaceAll("$1***REDACTED***");
        return out;
    }

    private void appendErrorSection(StringBuilder sb, JSONObject err) {
        sb.append("标题: ").append(err.optString("title", "")).append('\n');
        sb.append("类型/级别: ")
            .append(err.optString("type", ""))
            .append(" / ")
            .append(err.optString("severity", ""))
            .append('\n');
        sb.append("时间: ").append(err.optString("timestampIso", "")).append('\n');
        sb.append("模块: ").append(err.optString("module", "")).append('\n');
        sb.append("说明: ").append(err.optString("message", "")).append('\n');
        if (!err.optString("exceptionClass", "").isEmpty()) {
            sb.append("异常类: ").append(err.optString("exceptionClass", "")).append('\n');
        }
        if (!err.optString("sourceLocation", "").isEmpty()) {
            sb.append("位置: ").append(err.optString("sourceLocation", "")).append('\n');
        }
        if (!err.optString("url", "").isEmpty()) {
            sb.append("URL: ").append(err.optString("url", "")).append('\n');
        }
        int status = err.optInt("httpStatus", 0);
        if (status > 0) {
            sb.append("HTTP 状态码: ").append(status).append('\n');
        }
        sb.append("环境: App=")
            .append(err.optString("appVersion", ""))
            .append(" Web=")
            .append(err.optString("webVersion", ""))
            .append(" Source=")
            .append(err.optString("resourceSource", ""))
            .append(" ")
            .append(err.optString("androidVersion", ""))
            .append('\n');
        if (!err.optString("requestSummary", "").isEmpty()) {
            sb.append("请求信息: ").append(err.optString("requestSummary", "")).append('\n');
        }
        if (!err.optString("responseSummary", "").isEmpty()) {
            sb.append("响应信息: ").append(err.optString("responseSummary", "")).append('\n');
        }
        if (err.has("context")) {
            sb.append("上下文: ").append(err.optJSONObject("context")).append('\n');
        }
        if (!err.optString("rawMessage", "").isEmpty()) {
            sb.append("原始错误信息: ").append(err.optString("rawMessage", "")).append('\n');
        }
        if (!err.optString("stackTrace", "").isEmpty()) {
            sb.append("完整堆栈:\n").append(err.optString("stackTrace", "")).append('\n');
        }
    }

    private JSONObject sanitizeJsonObject(JSONObject src) {
        JSONObject out = new JSONObject();
        if (src == null) {
            return out;
        }
        try {
            JSONArray names = src.names();
            if (names == null) {
                return out;
            }
            for (int i = 0; i < names.length(); i++) {
                String k = names.optString(i, "");
                if (k.isEmpty()) {
                    continue;
                }
                String lowerK = k.toLowerCase(Locale.US);
                if (
                    lowerK.contains("password") ||
                    lowerK.contains("cookie") ||
                    lowerK.contains("authorization") ||
                    lowerK.contains("secret") ||
                    lowerK.contains("apikey") ||
                    lowerK.contains("api_key") ||
                    lowerK.contains("token")
                ) {
                    out.put(k, "***REDACTED***");
                    continue;
                }
                Object val = src.opt(k);
                if (val instanceof String) {
                    out.put(k, truncate(redactSensitiveData((String) val), 2000));
                } else if (val instanceof JSONObject) {
                    out.put(k, sanitizeJsonObject((JSONObject) val));
                } else {
                    out.put(k, val);
                }
            }
        } catch (JSONException ignored) {
        }
        return out;
    }

    private void ensureDir() {
        if (!diagnosticsDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            diagnosticsDir.mkdirs();
        }
    }

    private JSONArray readJsonArrayLocked(File file) {
        if (file == null || !file.isFile()) {
            return new JSONArray();
        }
        try (FileInputStream fis = new FileInputStream(file);
             BufferedInputStream in = new BufferedInputStream(fis);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            String text = new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
            if (text.isEmpty()) {
                return new JSONArray();
            }
            return new JSONArray(text);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private void writeBoundedArrayLocked(File file, JSONArray arr, int maxBytes) {
        try {
            JSONArray trimmed = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                trimmed.put(arr.opt(i));
            }
            byte[] bytes = trimmed.toString().getBytes(StandardCharsets.UTF_8);
            while (bytes.length > maxBytes && trimmed.length() > 1) {
                JSONArray shrunk = new JSONArray();
                int keep = Math.max(1, trimmed.length() - Math.max(1, trimmed.length() / 5));
                for (int i = 0; i < keep; i++) {
                    shrunk.put(trimmed.opt(i));
                }
                trimmed = shrunk;
                bytes = trimmed.toString().getBytes(StandardCharsets.UTF_8);
            }
            File tmp = new File(diagnosticsDir, file.getName() + ".tmp-" + System.currentTimeMillis());
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(bytes);
                fos.getFD().sync();
            }
            if (!tmp.renameTo(file)) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
                if (!tmp.renameTo(file)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static String throwableToString(Throwable t) {
        if (t == null) {
            return "";
        }
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        t.printStackTrace(pw);
        pw.flush();
        return sw.toString();
    }

    private static String extractTopLocation(Throwable t) {
        if (t == null) {
            return "";
        }
        StackTraceElement[] frames = t.getStackTrace();
        if (frames == null || frames.length == 0) {
            return "";
        }
        for (StackTraceElement frame : frames) {
            if (frame != null && frame.getClassName() != null && frame.getClassName().startsWith("xyz.esahhk.nightcord")) {
                return frame.getFileName() + ":" + frame.getLineNumber() + " (" + frame.getMethodName() + ")";
            }
        }
        StackTraceElement top = frames[0];
        return top.getClassName() + ":" + top.getLineNumber();
    }

    private static String formatIso(long epochMs) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date(epochMs));
    }

    private static String safeStr(String s, String fallback) {
        return s == null ? fallback : s;
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        if (s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen) + "\n...(truncated)";
    }
}
