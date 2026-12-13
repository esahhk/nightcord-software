package xyz.esahhk.nightcord;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Locale;
import org.junit.Test;

public class NightcordAppUpdaterTest {

    @Test
    public void semverOrderingAndTrustedHostsValidateCleanly() {
        NightcordAppUpdater.Semver v270 = NightcordAppUpdater.Semver.parse("2.7.0");
        NightcordAppUpdater.Semver v280Beta = NightcordAppUpdater.Semver.parse("2.8.0-beta.1");
        NightcordAppUpdater.Semver v280 = NightcordAppUpdater.Semver.parse("v2.8.0");

        assertNotNull(v270);
        assertNotNull(v280Beta);
        assertNotNull(v280);
        assertTrue(v270.compareTo(v280Beta) < 0);
        assertTrue(v280Beta.compareTo(v280) < 0);
        assertEquals(0, v270.compareTo(NightcordAppUpdater.Semver.parse("v2.7.0")));

        assertTrue(
            NightcordAppUpdater.isTrustedAppUpdateUrl(
                "https://nightcord.esahhk.xyz/app/releases/2.8.0/Nightcord-v2.8.0-android-release.apk"
            )
        );
        assertTrue(
            NightcordAppUpdater.isTrustedAppUpdateUrl(
                "https://github.com/esahhk/nightcord-software/releases/download/v2.8.0/Nightcord-v2.8.0-android-release.apk"
            )
        );
        assertTrue(
            NightcordAppUpdater.isTrustedAppUpdateUrl(
                "https://objects.githubusercontent.com/github-production-release-asset/foo.apk"
            )
        );
        assertFalse(NightcordAppUpdater.isTrustedAppUpdateUrl("http://github.com/esahhk/nightcord-software/app.apk"));
        assertFalse(NightcordAppUpdater.isTrustedAppUpdateUrl("https://evil.example.com/app.apk"));
    }

    @Test
    public void evaluatesUpToDateOptionalForceAndMinimumVersionWithoutTouchingWebManifest() throws Exception {
        String sha = repeatChar('a', 64);
        String apkUrl = "https://github.com/esahhk/nightcord-software/releases/download/v2.8.0/Nightcord-v2.8.0-android-release.apk";

        String sameJson = manifestJson("2.7.0", "2.7.0", false, sha, apkUrl);
        NightcordAppUpdater.UpdateCheckResult rSame = NightcordAppUpdater.evaluateManifestJson(sameJson, "2.7.0");
        assertEquals(NightcordAppUpdater.Status.UP_TO_DATE, rSame.status);
        assertFalse(rSame.updateAvailable);
        assertTrue(rSame.canContinueStartup);

        String optJson = manifestJson("2.8.0", "2.7.0", false, sha, apkUrl);
        NightcordAppUpdater.UpdateCheckResult rOpt = NightcordAppUpdater.evaluateManifestJson(optJson, "2.7.0");
        assertEquals(NightcordAppUpdater.Status.OPTIONAL_UPDATE, rOpt.status);
        assertTrue(rOpt.updateAvailable);
        assertFalse(rOpt.mandatory);
        assertEquals(2, rOpt.downloadUrls.size());
        assertTrue(rOpt.downloadUrls.get(0).startsWith("https://nightcord.esahhk.xyz/app/releases/2.8.0/"));
        assertEquals(apkUrl, rOpt.downloadUrls.get(1));

        String minForceJson = manifestJson("2.8.0", "2.7.5", false, sha, apkUrl);
        NightcordAppUpdater.UpdateCheckResult rMinForce = NightcordAppUpdater.evaluateManifestJson(minForceJson, "2.7.0");
        assertEquals(NightcordAppUpdater.Status.FORCED_UPDATE, rMinForce.status);
        assertTrue(rMinForce.mandatory);
        assertFalse(rMinForce.canContinueStartup);

        String flagForceJson = manifestJson("2.8.0", "2.7.0", true, sha, apkUrl);
        NightcordAppUpdater.UpdateCheckResult rFlagForce = NightcordAppUpdater.evaluateManifestJson(flagForceJson, "2.7.0");
        assertEquals(NightcordAppUpdater.Status.FORCED_UPDATE, rFlagForce.status);
        assertTrue(rFlagForce.mandatory);
    }

    @Test
    public void checksOfficialSiteFirstSkipsHtmlSpaFallbackAndFallsBackToGithub() throws Exception {
        File tmpDir = Files.createTempDirectory("nc-app-upd-fallback").toFile();
        try {
            File updatesDir = new File(tmpDir, "updates");
            NightcordDiagnostics diag = NightcordDiagnostics.createForTesting(
                new File(tmpDir, "diag"), "2.7.0", 1L, "Android 15", "TestDevice"
            );

            final byte[] validApkBytes = "PK\u0003\u0004verified-apk-bytes".getBytes(StandardCharsets.UTF_8);
            final String validSha = sha256Hex(validApkBytes);
            final String githubApkUrl = "https://github.com/esahhk/nightcord-software/releases/download/v2.8.0/Nightcord-v2.8.0-android-release.apk";
            final String manifest = manifestJson("2.8.0", "2.7.0", false, validSha, githubApkUrl);

            final java.util.List<String> manifestRequests = new java.util.ArrayList<>();
            final java.util.List<String> downloadRequests = new java.util.ArrayList<>();

            NightcordAppUpdater updater = new NightcordAppUpdater(
                updatesDir,
                "2.7.0",
                NightcordAppUpdater.DEFAULT_MANIFEST_URLS,
                diag,
                new NightcordAppUpdater.Transport() {
                    @Override
                    public byte[] fetchManifestBytes(String url) throws IOException {
                        manifestRequests.add(url);
                        if (url.contains("/app/update.json")) {
                            return "<!doctype html><html><body>SPA</body></html>".getBytes(StandardCharsets.UTF_8);
                        }
                        if (url.contains("/app/version.json")) {
                            throw new IOException("Simulated 502 from /app/version.json");
                        }
                        if (url.contains("/app/releases/catalog.json")) {
                            throw new IOException("Simulated 502 from catalog.json");
                        }
                        if (url.contains("esahhk/nightcord-software/main/update.json")) {
                            return manifest.getBytes(StandardCharsets.UTF_8);
                        }
                        throw new IOException("Unexpected URL: " + url);
                    }

                    @Override
                    public File downloadToFile(
                        String url,
                        File partFile,
                        long expectedSize,
                        NightcordAppUpdater.DownloadProgressListener listener
                    ) throws IOException {
                        downloadRequests.add(url);
                        if (url.startsWith("https://nightcord.esahhk.xyz/")) {
                            // Website returns SPA HTML or corrupted stream -> must fall back to GitHub
                            Files.write(partFile.toPath(), "<!doctype html><html>404</html>".getBytes(StandardCharsets.UTF_8));
                            return partFile;
                        }
                        Files.write(partFile.toPath(), validApkBytes);
                        return partFile;
                    }
                }
            );

            NightcordAppUpdater.UpdateCheckResult check = updater.checkOnceOnLaunch();
            assertTrue(check.updateAvailable);
            assertEquals(4, manifestRequests.size());
            assertTrue(manifestRequests.get(0).contains("nightcord.esahhk.xyz/app/update.json"));
            assertTrue(manifestRequests.get(1).contains("nightcord.esahhk.xyz/app/version.json"));
            assertTrue(manifestRequests.get(2).contains("nightcord.esahhk.xyz/app/releases/catalog.json"));
            assertTrue(manifestRequests.get(3).contains("esahhk/nightcord-software/main/update.json"));

            File apk = updater.downloadAndVerifyApk(check, null);
            assertTrue(apk.isFile());
            assertTrue(NightcordAppUpdater.verifyFileSha256(apk, validSha));
            assertEquals(2, downloadRequests.size());
            assertTrue(downloadRequests.get(0).startsWith("https://nightcord.esahhk.xyz/app/releases/2.8.0/"));
            assertEquals(githubApkUrl, downloadRequests.get(1));
        } finally {
            deleteDir(tmpDir);
        }
    }

    @Test
    public void networkFailureNeverBlocksStartupAndLogsDiagnostics() throws Exception {
        File tmpDir = Files.createTempDirectory("nc-app-upd-net").toFile();
        try {
            File updatesDir = new File(tmpDir, "updates");
            NightcordDiagnostics diag = NightcordDiagnostics.createForTesting(
                new File(tmpDir, "diag"), "2.7.0", 1L, "Android 15", "TestDevice"
            );
            NightcordAppUpdater updater = new NightcordAppUpdater(
                updatesDir,
                "2.7.0",
                NightcordAppUpdater.APP_UPDATE_MANIFEST_URL,
                diag,
                new NightcordAppUpdater.Transport() {
                    @Override
                    public byte[] fetchManifestBytes(String url) throws IOException {
                        assertTrue(url.contains("esahhk/nightcord-software/main/update.json"));
                        assertFalse(url.contains("nightcord_fan"));
                        throw new IOException("Simulated offline network");
                    }

                    @Override
                    public File downloadToFile(
                        String url,
                        File partFile,
                        long expectedSize,
                        NightcordAppUpdater.DownloadProgressListener listener
                    ) throws IOException {
                        throw new IOException("Not reached");
                    }
                }
            );

            NightcordAppUpdater.UpdateCheckResult res = updater.checkOnceOnLaunch();
            assertEquals(NightcordAppUpdater.Status.CHECK_FAILED_CONTINUE, res.status);
            assertFalse(res.updateAvailable);
            assertTrue(res.canContinueStartup);
            assertTrue(diag.getErrorCount() >= 1);
            assertEquals("APP_UPDATE_CHECK_FAILED", diag.getErrors("ALL", true).get(0).optString("type"));
        } finally {
            deleteDir(tmpDir);
        }
    }

    @Test
    public void downloadVerifiesSha256AndRejectsCorruptApk() throws Exception {
        File tmpDir = Files.createTempDirectory("nc-app-upd-dl").toFile();
        try {
            File updatesDir = new File(tmpDir, "updates");
            NightcordDiagnostics diag = NightcordDiagnostics.createForTesting(
                new File(tmpDir, "diag"), "2.7.0", 1L, "Android 15", "TestDevice"
            );

            final byte[] validApkBytes = "PK\u0003\u0004mock-signed-apk-binary".getBytes(StandardCharsets.UTF_8);
            final String validSha = sha256Hex(validApkBytes);
            final byte[] badApkBytes = "PK\u0003\u0004tampered-apk".getBytes(StandardCharsets.UTF_8);
            final boolean[] serveBad = new boolean[] { true };

            String apkUrl = "https://github.com/esahhk/nightcord-software/releases/download/v2.8.0/Nightcord-v2.8.0-android-release.apk";
            String manifest = manifestJson("2.8.0", "2.7.0", false, validSha, apkUrl);

            NightcordAppUpdater updater = new NightcordAppUpdater(
                updatesDir,
                "2.7.0",
                NightcordAppUpdater.APP_UPDATE_MANIFEST_URL,
                diag,
                new NightcordAppUpdater.Transport() {
                    @Override
                    public byte[] fetchManifestBytes(String url) {
                        return manifest.getBytes(StandardCharsets.UTF_8);
                    }

                    @Override
                    public File downloadToFile(
                        String url,
                        File partFile,
                        long expectedSize,
                        NightcordAppUpdater.DownloadProgressListener listener
                    ) throws IOException {
                        byte[] payload = serveBad[0] ? badApkBytes : validApkBytes;
                        Files.write(partFile.toPath(), payload);
                        if (listener != null) {
                            listener.onProgress(payload.length, payload.length, 100);
                        }
                        return partFile;
                    }
                }
            );

            NightcordAppUpdater.UpdateCheckResult check = updater.checkOnceOnLaunch();
            assertTrue(check.updateAvailable);

            try {
                updater.downloadAndVerifyApk(check, null);
                fail("Expected IOException for SHA-256 mismatch");
            } catch (IOException expected) {
                assertFalse(new File(updatesDir, check.fileName).exists());
                assertEquals("APP_UPDATE_SHA256_MISMATCH", diag.getErrors("ALL", true).get(0).optString("type"));
            }

            serveBad[0] = false;
            File verifiedApk = updater.downloadAndVerifyApk(check, null);
            assertTrue(verifiedApk.isFile());
            assertTrue(NightcordAppUpdater.verifyFileSha256(verifiedApk, validSha));
        } finally {
            deleteDir(tmpDir);
        }
    }

    private static String manifestJson(
        String latest,
        String minimum,
        boolean force,
        String sha256,
        String downloadUrl
    ) {
        return "{\"schemaVersion\":1,\"platforms\":{\"android\":{"
            + "\"latestVersion\":\"" + latest + "\","
            + "\"minimumVersion\":\"" + minimum + "\","
            + "\"forceUpdate\":" + force + ","
            + "\"changelog\":\"Android updater release\","
            + "\"releaseUrl\":\"https://github.com/esahhk/nightcord-software/releases/tag/v" + latest + "\","
            + "\"downloadUrl\":\"" + downloadUrl + "\","
            + "\"sha256\":\"" + sha256 + "\","
            + "\"size\":2048,"
            + "\"fileName\":\"Nightcord-v" + latest + "-android-release.apk\""
            + "}}}";
    }

    private static String repeatChar(char ch, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            sb.append(ch);
        }
        return sb.toString();
    }

    private static String sha256Hex(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    private static void deleteDir(File dir) {
        if (dir == null || !dir.exists()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteDir(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        dir.delete();
    }
}
