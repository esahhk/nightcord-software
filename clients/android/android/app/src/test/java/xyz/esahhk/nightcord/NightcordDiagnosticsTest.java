package xyz.esahhk.nightcord;

import static org.junit.Assert.*;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class NightcordDiagnosticsTest {

    @Test
    public void redactsSensitiveTokensAndCredentials() {
        String raw = "Authorization: Bearer abcdef1234567890 api_key=AIzaSyDummyKey123456789012 " +
            "token=\"sk-proj-secret12345678\" cookie: session=xyz; https://nightcord.esahhk.xyz/api?key=mysecret&foo=bar";
        String redacted = NightcordDiagnostics.redactSensitiveData(raw);

        assertFalse(redacted.contains("abcdef1234567890"));
        assertFalse(redacted.contains("AIzaSyDummyKey123456789012"));
        assertFalse(redacted.contains("sk-proj-secret12345678"));
        assertFalse(redacted.contains("mysecret"));
        assertFalse(redacted.contains("session=xyz"));
        assertTrue(redacted.contains("REDACTED"));
        assertTrue(redacted.contains("foo=bar"));
    }

    @Test
    public void persistsAndReloadsErrorsWithSeverityFilteringAndReportGeneration() throws Exception {
        File tmpDir = Files.createTempDirectory("nc-diag-test").toFile();
        try {
            NightcordDiagnostics diag = NightcordDiagnostics.createForTesting(
                tmpDir,
                "2.7.2",
                42L,
                "Android 15 (API 35)",
                "Pixel 9"
            );
            diag.updateEnvironmentSnapshot("2.7.2", "v-1234", "commitsha1", NightcordWebCacheManager.SOURCE_ONLINE_CACHE, "2026-12-10T00:00:00Z");
            diag.recordRunLog(NightcordDiagnostics.SEV_INFO, "boot", "启动检查开始");

            String errId1 = diag.recordException(
                "JS_UNCAUGHT_ERROR",
                NightcordDiagnostics.SEV_FATAL,
                "JavaScript",
                "前端脚本异常",
                "Cannot read property 'foo' with token sk-1234567890abcdef",
                new IllegalStateException("Boom sk-1234567890abcdef"),
                "https://nightcord.esahhk.xyz/assets/index.js",
                500,
                "Authorization: Bearer secret123",
                "{\"error\":\"fail\"}",
                null
            );
            Thread.sleep(5L);
            diag.recordError(
                "WEB_FETCH_HTTP_ERROR",
                NightcordDiagnostics.SEV_WARN,
                "WebNetwork",
                "接口警告",
                "HTTP 429 rate limited",
                "",
                "",
                "App.tsx:10",
                "Too Many Requests",
                "https://nightcord.esahhk.xyz/api/hit",
                429,
                "",
                "",
                null
            );

            // Re-open diagnostics from disk to verify persistence across restarts
            NightcordDiagnostics reopened = NightcordDiagnostics.createForTesting(
                tmpDir,
                "2.7.2",
                42L,
                "Android 15 (API 35)",
                "Pixel 9"
            );
            assertEquals(2, reopened.getErrorCount());
            List<JSONObject> fatals = reopened.getErrors(NightcordDiagnostics.SEV_FATAL, true);
            assertEquals(1, fatals.size());
            JSONObject found = reopened.findErrorById(errId1);
            assertNotNull(found);
            assertFalse(found.toString().contains("sk-1234567890abcdef"));
            assertFalse(found.toString().contains("secret123"));

            String txtReport = reopened.buildSingleErrorReportText(found, new JSONArray());
            assertTrue(txtReport.contains("Nightcord Android 错误诊断报告"));
            assertTrue(txtReport.contains("前端脚本异常"));
            assertFalse(txtReport.contains("sk-1234567890abcdef"));

            String jsonReport = reopened.buildFullDiagnosticsReportJson(new JSONArray(), found);
            JSONObject parsed = new JSONObject(jsonReport);
            assertEquals("2.7.2", parsed.getJSONObject("environment").getString("appVersion"));
            assertEquals(2, parsed.getJSONArray("errors").length());

            reopened.clearErrors();
            assertEquals(0, reopened.getErrorCount());
        } finally {
            deleteDir(tmpDir);
        }
    }

    private static void deleteDir(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) deleteDir(c);
        }
        //noinspection ResultOfMethodCallIgnored
        dir.delete();
    }
}
