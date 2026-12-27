package xyz.esahhk.nightcord;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class NightcordWebCacheManagerTest {

    @Test
    public void relativePathAndCodeAssetDiscoveryHandleNestedPathsAndWasm() {
        assertEquals(
            "/assets/nested/chunk.js",
            NightcordWebCacheManager.resolveRelativeAssetPath("./chunk.js", "/assets/nested/entry.js")
        );
        assertEquals(
            "/assets/shared.css",
            NightcordWebCacheManager.resolveRelativeAssetPath("../shared.css", "/assets/nested/entry.js")
        );
        assertNull(
            NightcordWebCacheManager.resolveRelativeAssetPath("../../../etc/passwd", "/assets/nested/entry.js")
        );
        assertNull(
            NightcordWebCacheManager.resolveRelativeAssetPath("../../etc/passwd", "/assets/entry.js")
        );

        String js = "import \"./sub/a.js\"; import \"../common.js\"; const p=\"/src/assets/icon.png\"; const w=\"/assets/dsp.wasm\";";
        List<String> assets = NightcordWebCacheManager.extractAssetsFromCode(js, "/assets/mod/main.js");
        assertTrue(assets.contains("/assets/mod/sub/a.js"));
        assertTrue(assets.contains("/assets/common.js"));
        assertTrue(assets.contains("/src/assets/icon.png"));
        assertTrue(assets.contains("/assets/dsp.wasm"));
    }

    @Test
    public void endToEndThreeTierFallbackAndFailoverWorksWithoutNetworkOrWhenUpdateFails() throws Exception {
        File tmpDir = Files.createTempDirectory("nc-cache-test").toFile();
        try {
            File cacheRoot = new File(tmpDir, "webcache");
            File diagRoot = new File(tmpDir, "diagnostics");
            NightcordDiagnostics diag = NightcordDiagnostics.createForTesting(
                diagRoot, "2.7.2", 1L, "Android 15", "TestDevice"
            );

            InMemoryBuiltin builtin = InMemoryBuiltin.create("2.7.0", "commit-builtin");
            MutableRemoteTransport transport = new MutableRemoteTransport();

            // 1. Offline first launch with valid APK builtin -> enters Tier 2 immediately
            NightcordWebCacheManager offlineMgr = new NightcordWebCacheManager(
                cacheRoot, builtin, transport, diag, Boolean.FALSE
            );
            NightcordWebCacheManager.SyncResult r1 = offlineMgr.prepareOnLaunch(null);
            assertTrue(r1.canEnterApp);
            assertEquals(NightcordWebCacheManager.Status.OFFLINE_USING_BUILTIN, r1.status);
            assertEquals(NightcordWebCacheManager.SOURCE_APK_BUILTIN, r1.resourceSource);
            assertEquals("2.7.0", r1.remoteVersion);
            assertEquals("2.7.0", offlineMgr.getActiveWebVersion());
            assertEquals(
                "2.7.0",
                new JSONObject(diag.buildFullDiagnosticsReportJson(new JSONArray(), null))
                    .getJSONObject("environment")
                    .getString("webVersion")
            );

            // 2. Online launch when remote version.json == builtin -> zero site downloads!
            transport.remoteVersion = "2.7.0";
            NightcordWebCacheManager matchMgr = new NightcordWebCacheManager(
                cacheRoot, builtin, transport, diag, Boolean.TRUE
            );
            NightcordWebCacheManager.SyncResult r2 = matchMgr.prepareOnLaunch(null);
            assertTrue(r2.canEnterApp);
            assertEquals(NightcordWebCacheManager.Status.USING_LOCAL_VERSION, r2.status);
            assertEquals(NightcordWebCacheManager.SOURCE_APK_BUILTIN, r2.resourceSource);
            assertEquals(0, transport.siteRequests.get());
            assertTrue(transport.lastVersionUrl.contains("_nc_ts="));

            // 3. Remote updates to 2.7.1 -> downloads Tier 1 online cache
            transport.setSiteVersion("2.7.1");
            NightcordWebCacheManager mgr271 = new NightcordWebCacheManager(
                cacheRoot, builtin, transport, diag, Boolean.TRUE
            );
            NightcordWebCacheManager.SyncResult r3 = mgr271.prepareOnLaunch(null);
            assertTrue(r3.canEnterApp);
            assertEquals(NightcordWebCacheManager.Status.UPDATE_COMPLETE, r3.status);
            assertEquals(NightcordWebCacheManager.SOURCE_ONLINE_CACHE, r3.resourceSource);
            assertEquals("2.7.1", r3.remoteVersion);
            String v271Id = r3.versionId;

            // 4. Same remote 2.7.1 next boot -> zero site requests
            transport.siteRequests.set(0);
            NightcordWebCacheManager unchangedMgr = new NightcordWebCacheManager(
                cacheRoot, builtin, transport, diag, Boolean.TRUE
            );
            NightcordWebCacheManager.SyncResult r4 = unchangedMgr.prepareOnLaunch(null);
            assertEquals(NightcordWebCacheManager.Status.USING_LOCAL_VERSION, r4.status);
            assertEquals(0, transport.siteRequests.get());

            // 5. Remote updates to 2.7.2 -> promotes Tier 1 & retains 2.7.1 as Tier 3 historical fallback
            transport.setSiteVersion("2.7.2");
            NightcordWebCacheManager mgr272 = new NightcordWebCacheManager(
                cacheRoot, builtin, transport, diag, Boolean.TRUE
            );
            NightcordWebCacheManager.SyncResult r5 = mgr272.prepareOnLaunch(null);
            assertEquals(NightcordWebCacheManager.Status.UPDATE_COMPLETE, r5.status);
            assertEquals("2.7.2", r5.remoteVersion);

            // 6. Simulate broken partial download for 2.7.3 -> preserves intact 2.7.2
            transport.setSiteVersion("2.7.3");
            transport.failAssetPath = "/assets/index-2.7.3.js";
            NightcordWebCacheManager failed273 = new NightcordWebCacheManager(
                cacheRoot, builtin, transport, diag, Boolean.TRUE
            );
            NightcordWebCacheManager.SyncResult r6 = failed273.prepareOnLaunch(null);
            assertEquals(NightcordWebCacheManager.Status.UPDATE_FAILED_FALLBACK, r6.status);
            assertEquals("2.7.2", r6.remoteVersion);

            // 7. Runtime React crash on Tier 1 (2.7.2) -> failover switches to Tier 3 (2.7.1), then to Tier 2 (2.7.0)
            NightcordWebCacheManager.SyncResult failTier3 = mgr272.activateFailoverSource("Simulated crash 2.7.2");
            assertNotNull(failTier3);
            assertEquals(NightcordWebCacheManager.SOURCE_HISTORICAL_CACHE, failTier3.resourceSource);
            assertEquals(v271Id, failTier3.versionId);

            NightcordWebCacheManager.SyncResult failTier2 = mgr272.activateFailoverSource("Simulated crash 2.7.1");
            assertNotNull(failTier2);
            assertEquals(NightcordWebCacheManager.SOURCE_APK_BUILTIN, failTier2.resourceSource);
            assertEquals("2.7.0", failTier2.remoteVersion);

            JSONArray inventory = mgr272.getVersionInventoryJson();
            assertTrue(inventory.length() >= 2);
            assertTrue(transport.versionRequests.stream().anyMatch(u -> u.startsWith("https://nightcord.esahhk.xyz/version.json")));
            assertTrue(transport.versionRequests.stream().anyMatch(u -> u.contains("raw.githubusercontent.com/esahhk/nightcord_fan/main/version.json")));

            try {
                NightcordWebCacheManager.parseRemoteVersionJson("<!doctype html><html><body>SPA</body></html>".getBytes(StandardCharsets.UTF_8));
                fail("Expected HTML fallback rejection");
            } catch (IOException expected) {
            }
            try {
                NightcordWebCacheManager.parseRemoteVersionJson("{\"schemaVersion\":1,\"platforms\":{\"android\":{}}}".getBytes(StandardCharsets.UTF_8));
                fail("Expected native manifest rejection");
            } catch (IOException expected) {
            }

            // 8. Remote version.json bumps to 2.7.7.1 while CDN still returns 2.7.2 HTML/assets -> must NOT poison cached remoteVersion
            transport.setSiteVersion("2.7.2");
            NightcordWebCacheManager mgrClean = new NightcordWebCacheManager(
                cacheRoot, builtin, transport, diag, Boolean.TRUE
            );
            assertEquals("2.7.2", mgrClean.prepareOnLaunch(null).remoteVersion);

            transport.remoteVersion = "2.7.7.1";
            NightcordWebCacheManager staleCdnMgr = new NightcordWebCacheManager(
                cacheRoot, builtin, transport, diag, Boolean.TRUE
            );
            NightcordWebCacheManager.SyncResult staleRes = staleCdnMgr.prepareOnLaunch(null);
            assertEquals(NightcordWebCacheManager.Status.UPDATE_FAILED_FALLBACK, staleRes.status);
            assertEquals("2.7.2", staleRes.remoteVersion);
            assertEquals("2.7.2", staleCdnMgr.getActiveWebVersion());
        } finally {
            deleteDir(tmpDir);
        }
    }

    @Test
    public void adaptsTailwindV4CssForAndroid9Chrome74AndExcludesNonWebPaths() {
        String modernCss =
            "@layer theme, base, components, utilities;\n"
            + "@layer utilities { .box { min-height: 100dvh; position: fixed; inset: 0; color: #fff; } }\n";
        assertTrue(NightcordWebCacheManager.needsLegacyCssAdapt(74));
        assertFalse(NightcordWebCacheManager.needsLegacyCssAdapt(120));

        String adapted74 = NightcordWebCacheManager.adaptCssForLegacyChromium(modernCss, 74);
        assertFalse(adapted74.contains("@layer"));
        assertTrue(adapted74.contains("100vh"));
        assertFalse(adapted74.contains("100dvh"));
        assertTrue(adapted74.contains("top:0;right:0;bottom:0;left:0"));
        assertTrue(adapted74.contains(".box { min-height: 100vh;"));

        assertEquals(modernCss, NightcordWebCacheManager.adaptCssForLegacyChromium(modernCss, 120));

        assertTrue(NightcordWebCacheManager.isExcludedWebPath("/api/hit"));
        assertTrue(NightcordWebCacheManager.isExcludedWebPath("/app/version.json"));
        assertTrue(NightcordWebCacheManager.isExcludedWebPath("/cdn-cgi/rum"));
        assertTrue(NightcordWebCacheManager.isExcludedWebPath("/Nightcord-v2.7.7.apk"));
        assertTrue(NightcordWebCacheManager.isExcludedWebPath("/Nightcord-v2.7.7-linux-x64.tar.gz"));
        assertFalse(NightcordWebCacheManager.isExcludedWebPath("/assets/index-BQTanIzo.css"));
    }

    private static final class InMemoryBuiltin implements NightcordWebCacheManager.BuiltinProvider {
        private final Map<String, byte[]> entries = new HashMap<>();

        static InMemoryBuiltin create(String webVer, String commitSha) throws Exception {
            InMemoryBuiltin p = new InMemoryBuiltin();
            byte[] html = "<!doctype html><html><head><script src=\"/assets/app.js\"></script></head><body><div id=\"root\"></div></body></html>"
                .getBytes(StandardCharsets.UTF_8);
            byte[] js = "console.log('builtin');".getBytes(StandardCharsets.UTF_8);
            p.entries.put(NightcordWebCacheManager.BUILTIN_DIST_ROOT + "/index.html", html);
            p.entries.put(NightcordWebCacheManager.BUILTIN_DIST_ROOT + "/assets/app.js", js);

            JSONObject files = new JSONObject();
            files.put("/index.html", sha256(html));
            files.put("/assets/app.js", sha256(js));
            JSONObject meta = new JSONObject();
            meta.put("webVersion", webVer);
            meta.put("commitSha", commitSha);
            meta.put("buildTime", "2026-12-10T00:00:00Z");
            meta.put("fileCount", 2);
            meta.put("files", files);
            p.entries.put(NightcordWebCacheManager.BUILTIN_META_PATH, meta.toString().getBytes(StandardCharsets.UTF_8));
            return p;
        }

        @Override
        public boolean isAvailable() {
            return entries.containsKey(NightcordWebCacheManager.BUILTIN_META_PATH);
        }

        @Override
        public InputStream openAsset(String assetRelativePath) throws IOException {
            return new ByteArrayInputStream(readAllBytes(assetRelativePath));
        }

        @Override
        public byte[] readAllBytes(String assetRelativePath) throws IOException {
            byte[] b = entries.get(assetRelativePath);
            if (b == null) throw new IOException("Missing builtin asset " + assetRelativePath);
            return b;
        }
    }

    private static final class MutableRemoteTransport implements NightcordWebCacheManager.RemoteTransport {
        String remoteVersion = "2.7.0";
        String failAssetPath = null;
        String lastVersionUrl = "";
        final AtomicInteger siteRequests = new AtomicInteger(0);
        final java.util.List<String> versionRequests = new java.util.ArrayList<>();
        final Map<String, byte[]> siteFiles = new HashMap<>();

        void setSiteVersion(String ver) {
            remoteVersion = ver;
            failAssetPath = null;
            siteFiles.clear();
            String jsPath = "/assets/index-" + ver + ".js";
            String cssPath = "/assets/index-" + ver + ".css";
            siteFiles.put(
                "/",
                ("<!doctype html><html><head><link rel=\"stylesheet\" href=\"" + cssPath + "\"><script type=\"module\" src=\"" + jsPath + "\"></script></head><body><div id=\"root\"></div></body></html>")
                    .getBytes(StandardCharsets.UTF_8)
            );
            siteFiles.put(jsPath, ("import \"./sub-" + ver + ".js\";").getBytes(StandardCharsets.UTF_8));
            siteFiles.put("/assets/sub-" + ver + ".js", ("console.log('" + ver + "');").getBytes(StandardCharsets.UTF_8));
            siteFiles.put(cssPath, ("body{color:#fff;}").getBytes(StandardCharsets.UTF_8));
            for (String core : new String[] {
                "/favicon.svg", "/favicon-32x32.png", "/apple-touch-icon.png", "/k-avatar-512.png",
                "/assets/avatars/enanan.png", "/assets/avatars/amia.png"
            }) {
                siteFiles.put(core, ("core-" + ver).getBytes(StandardCharsets.UTF_8));
            }
        }

        @Override
        public byte[] fetchUrlBytes(String url, Map<String, String> headers, int connectTimeoutMs, int readTimeoutMs)
            throws IOException {
            if (url.contains("version.json")) {
                versionRequests.add(url);
                lastVersionUrl = url;
                if (url.startsWith("https://nightcord.esahhk.xyz/")) {
                    // Simulate SPA HTML fallback on official /version.json so GitHub fallback is verified
                    return "<!doctype html><html><body>SPA</body></html>".getBytes(StandardCharsets.UTF_8);
                }
                return ("{\"version\":\"" + remoteVersion + "\"}").getBytes(StandardCharsets.UTF_8);
            }
            siteRequests.incrementAndGet();
            String path = url.replace(NightcordWebCacheManager.TRUSTED_ORIGIN, "");
            if (failAssetPath != null && failAssetPath.equals(path)) {
                throw new IOException("HTTP 500 fetching " + path);
            }
            byte[] b = siteFiles.get(path);
            if (b == null) {
                throw new IOException("HTTP 404 fetching " + path);
            }
            return b;
        }
    }

    private static String sha256(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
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
