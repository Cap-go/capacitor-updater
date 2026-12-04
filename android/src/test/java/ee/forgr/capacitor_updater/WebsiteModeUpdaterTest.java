package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class WebsiteModeUpdaterTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final class MemoryStore implements WebsiteModeUpdater.Store {

        final Map<String, Object> values = new HashMap<>();

        @Override
        public String getString(String key, String fallback) {
            final Object v = values.get(key);
            return v instanceof String ? (String) v : fallback;
        }

        @Override
        public long getLong(String key, long fallback) {
            final Object v = values.get(key);
            return v instanceof Long ? (Long) v : fallback;
        }

        @Override
        public void putString(String key, String value) {
            values.put(key, value);
        }

        @Override
        public void putLong(String key, long value) {
            values.put(key, value);
        }
    }

    private static final class FakeSite implements WebsiteModeUpdater.Fetcher {

        final Map<String, WebsiteModeUpdater.FetchResponse> responses = new HashMap<>();
        final List<String> requested = new ArrayList<>();
        final Map<String, Boolean> bypassCache = new HashMap<>();
        final Map<String, IOException> errors = new HashMap<>();
        /** Body limit passed by the crawl for each requested URL. */
        final Map<String, Long> limits = new HashMap<>();

        void put(String url, String body, String contentType) {
            put(url, 200, body, contentType);
        }

        void put(String url, int status, String body, String contentType) {
            responses.put(url, new WebsiteModeUpdater.FetchResponse(status, body.getBytes(StandardCharsets.UTF_8), contentType));
        }

        /** {@code url} answered by {@code finalUrl} after a same-origin redirect. */
        void redirect(String url, String finalUrl, String body, String contentType) throws IOException {
            responses.put(
                url,
                new WebsiteModeUpdater.FetchResponse(200, body.getBytes(StandardCharsets.UTF_8), contentType, new URL(finalUrl))
            );
        }

        @Override
        public WebsiteModeUpdater.FetchResponse fetch(URL url, boolean bypass, long maxBytes) throws IOException {
            limits.put(url.toString(), maxBytes);
            return fetch(url, bypass);
        }

        @Override
        public WebsiteModeUpdater.FetchResponse fetch(URL url, boolean bypass) throws IOException {
            requested.add(url.toString());
            bypassCache.put(url.toString(), bypass);
            if (errors.containsKey(url.toString())) {
                throw errors.get(url.toString());
            }
            final WebsiteModeUpdater.FetchResponse response = responses.get(url.toString());
            return response != null ? response : new WebsiteModeUpdater.FetchResponse(404, new byte[0], "text/plain");
        }
    }

    private static List<String> urls(List<WebsiteModeUpdater.Asset> assets) {
        final List<String> result = new ArrayList<>();
        for (WebsiteModeUpdater.Asset asset : assets) {
            result.add(asset.url.toString());
        }
        return result;
    }

    // ---- Response parsing ----

    @Test
    public void parsesAllowedWebsiteResponse() {
        final WebsiteModeUpdater.LiveResponse res = WebsiteModeUpdater.LiveResponse.parse(
            "{\"allowed\":true,\"mode\":\"website\",\"website_url\":\"https://app.example.com/\",\"check_interval_seconds\":600,\"extra\":1}"
        );
        assertNotNull(res);
        assertTrue(res.allowed);
        assertTrue(res.isWebsiteUpdateAllowed());
        assertFalse(res.isCapgoMode());
        assertEquals("https://app.example.com/", res.websiteUrl);
        assertEquals("", res.downloadBaseUrl);
        assertEquals(600L, res.checkIntervalSeconds);
    }

    @Test
    public void parsesDeniedAndCapgoResponses() {
        final WebsiteModeUpdater.LiveResponse upgrade = WebsiteModeUpdater.LiveResponse.parse(
            "{\"allowed\":false,\"mode\":\"website\",\"reason\":\"need_plan_upgrade\"}"
        );
        assertNotNull(upgrade);
        assertFalse(upgrade.isWebsiteUpdateAllowed());
        assertEquals("need_plan_upgrade", upgrade.reason);

        final WebsiteModeUpdater.LiveResponse capgo = WebsiteModeUpdater.LiveResponse.parse(
            "{\"allowed\":false,\"mode\":\"capgo\",\"reason\":\"full_capgo\"}"
        );
        assertNotNull(capgo);
        assertTrue(capgo.isCapgoMode());
        assertFalse(capgo.isWebsiteUpdateAllowed());

        final WebsiteModeUpdater.LiveResponse notFound = WebsiteModeUpdater.LiveResponse.parse(
            "{\"allowed\":false,\"reason\":\"app_not_found\"}"
        );
        assertNotNull(notFound);
        assertFalse(notFound.isCapgoMode());
        assertFalse(notFound.isWebsiteUpdateAllowed());
    }

    @Test
    public void parsesDownloadBaseUrlAndClampsInterval() {
        final WebsiteModeUpdater.LiveResponse res = WebsiteModeUpdater.LiveResponse.parse(
            "{\"allowed\":true,\"mode\":\"website\",\"website_url\":\"https://app.example.com/\",\"download_base_url\":\"https://cdn.example.com/site\",\"check_interval_seconds\":99999999}"
        );
        assertNotNull(res);
        assertEquals("https://cdn.example.com/site", res.downloadBaseUrl);
        assertEquals(WebsiteModeUpdater.MAX_CHECK_INTERVAL_SECONDS, res.checkIntervalSeconds);
    }

    @Test
    public void floorsCheckIntervalAtFiveMinutes() {
        assertEquals(300L, WebsiteModeUpdater.LiveResponse.parse("{\"allowed\":true,\"mode\":\"website\"}").checkIntervalSeconds);
        assertEquals(
            300L,
            WebsiteModeUpdater.LiveResponse.parse(
                "{\"allowed\":true,\"mode\":\"website\",\"check_interval_seconds\":0}"
            ).checkIntervalSeconds
        );
        assertEquals(
            300L,
            WebsiteModeUpdater.LiveResponse.parse(
                "{\"allowed\":true,\"mode\":\"website\",\"check_interval_seconds\":299}"
            ).checkIntervalSeconds
        );
        assertEquals(
            301L,
            WebsiteModeUpdater.LiveResponse.parse(
                "{\"allowed\":true,\"mode\":\"website\",\"check_interval_seconds\":301}"
            ).checkIntervalSeconds
        );
    }

    @Test
    public void rejectsInvalidOrInsecureResponses() {
        assertNull(WebsiteModeUpdater.LiveResponse.parse("not json"));
        assertNull(WebsiteModeUpdater.LiveResponse.parse(""));
        final WebsiteModeUpdater.LiveResponse http = WebsiteModeUpdater.LiveResponse.parse(
            "{\"allowed\":true,\"mode\":\"website\",\"website_url\":\"http://app.example.com/\"}"
        );
        assertNotNull(http);
        assertFalse(http.isWebsiteUpdateAllowed());
    }

    @Test
    public void liveCheckUrlOnlySendsAppId() {
        assertEquals(
            "https://plugin.capgo.app/website_live?app_id=com.example.app",
            WebsiteModeUpdater.buildLiveCheckUrl(WebsiteModeUpdater.DEFAULT_WEBSITE_LIVE_URL, "com.example.app")
        );
        assertNull(WebsiteModeUpdater.buildLiveCheckUrl("not a url", "com.example.app"));
        assertNull(WebsiteModeUpdater.buildLiveCheckUrl("http://plugin.example.com/website_live", "com.example.app"));
        assertEquals(
            "http://localhost:8788/website_live?app_id=com.example.app",
            WebsiteModeUpdater.buildLiveCheckUrl("http://localhost:8788/website_live", "com.example.app")
        );
    }

    @Test
    public void requiresWebsiteServedFromRoot() throws Exception {
        assertTrue(WebsiteModeUpdater.isRootWebsiteUrl(new java.net.URL("https://app.example.com")));
        assertTrue(WebsiteModeUpdater.isRootWebsiteUrl(new java.net.URL("https://app.example.com/")));
        assertTrue(WebsiteModeUpdater.isRootWebsiteUrl(new java.net.URL("https://app.example.com/index.html")));
        assertFalse(WebsiteModeUpdater.isRootWebsiteUrl(new java.net.URL("https://example.com/app/")));
    }

    @Test
    public void comparesOrigins() throws Exception {
        assertTrue(
            WebsiteModeUpdater.isSameOrigin(new java.net.URL("https://a.example.com/x"), new java.net.URL("https://A.example.com:443/y"))
        );
        assertFalse(
            WebsiteModeUpdater.isSameOrigin(new java.net.URL("https://a.example.com/x"), new java.net.URL("https://evil.example.com/x"))
        );
        assertFalse(
            WebsiteModeUpdater.isSameOrigin(new java.net.URL("https://a.example.com/x"), new java.net.URL("http://a.example.com/x"))
        );
    }

    // ---- Version id ----

    @Test
    public void versionIdHashesWebsiteUrlAndEntryHtml() throws Exception {
        final URL site = new URL("https://app.example.com/");
        final byte[] html = "<html></html>".getBytes(StandardCharsets.UTF_8);
        final String entryDigest = WebsiteModeUpdater.fileRecord("index.html", WebsiteModeUpdater.sha256Hex(html));
        final String version = WebsiteModeUpdater.versionForWebsite(site, html, Collections.singletonList(entryDigest));
        // sha256("https://app.example.com/\n<html></html>\nindex.html\0" + sha256(entry)), identical on iOS.
        assertEquals("web-732fc17f7df6", version);
        assertEquals(
            version,
            WebsiteModeUpdater.versionForWebsite(
                new URL("HTTPS://App.Example.com:443"),
                html.clone(),
                Collections.singletonList(entryDigest)
            )
        );
        final byte[] spaced = "<html> </html>".getBytes(StandardCharsets.UTF_8);
        assertFalse(
            version.equals(
                WebsiteModeUpdater.versionForWebsite(
                    site,
                    spaced,
                    Collections.singletonList(WebsiteModeUpdater.fileRecord("index.html", WebsiteModeUpdater.sha256Hex(spaced)))
                )
            )
        );
        assertFalse(
            version.equals(
                WebsiteModeUpdater.versionForWebsite(new URL("https://new.example.com/"), html, Collections.singletonList(entryDigest))
            )
        );
        assertEquals(
            "https://app.example.com:8443/index.html?a=1",
            WebsiteModeUpdater.normalizedWebsiteUrl(new URL("https://APP.example.com:8443/index.html?a=1#x"))
        );
    }

    @Test
    public void versionChangesWhenAssetBytesChange() throws Exception {
        final URL site = new URL("https://app.example.com/");
        final byte[] html = "<html><img src=\"/a.png\"></html>".getBytes(StandardCharsets.UTF_8);
        final String entryDigest = WebsiteModeUpdater.fileRecord("index.html", WebsiteModeUpdater.sha256Hex(html));
        final String pngA = WebsiteModeUpdater.sha256Hex("PNG-A".getBytes(StandardCharsets.UTF_8));
        final List<String> withA = Arrays.asList(entryDigest, WebsiteModeUpdater.fileRecord("a.png", pngA));
        final List<String> withB = Arrays.asList(
            entryDigest,
            WebsiteModeUpdater.fileRecord("a.png", WebsiteModeUpdater.sha256Hex("PNG-B".getBytes(StandardCharsets.UTF_8)))
        );
        final String versionA = WebsiteModeUpdater.versionForWebsite(site, html, withA);
        assertFalse(versionA.equals(WebsiteModeUpdater.versionForWebsite(site, html, withB)));
        // Same bytes under another path is another bundle.
        assertFalse(
            versionA.equals(
                WebsiteModeUpdater.versionForWebsite(site, html, Arrays.asList(entryDigest, WebsiteModeUpdater.fileRecord("b.png", pngA)))
            )
        );
        // Record order (crawl order) does not matter.
        assertEquals(
            versionA,
            WebsiteModeUpdater.versionForWebsite(site, html, Arrays.asList(WebsiteModeUpdater.fileRecord("a.png", pngA), entryDigest))
        );
    }

    @Test
    public void downloadResultRecordsEveryWrittenPathWithItsDigest() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/assets/Logo.png", "PNG", "image/png");
        site.put("https://app.example.com/assets/logo.png", "PNG", "image/png");
        site.put("https://app.example.com/b.png", "B", "image/png");
        final byte[] html = "<img src=\"/b.png\"><img src=\"/assets/Logo.png\"><img src=\"/assets/logo.png\">".getBytes(
            StandardCharsets.UTF_8
        );
        final WebsiteModeUpdater.WebsiteDownloadResult result = new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html,
            new URL("https://app.example.com/"),
            null,
            tmp.newFolder("records")
        );
        final String png = WebsiteModeUpdater.sha256Hex("PNG".getBytes(StandardCharsets.UTF_8));
        assertEquals(
            Arrays.asList(
                WebsiteModeUpdater.fileRecord("assets/Logo.png", png),
                WebsiteModeUpdater.fileRecord("assets/logo.png", png),
                WebsiteModeUpdater.fileRecord("b.png", WebsiteModeUpdater.sha256Hex("B".getBytes(StandardCharsets.UTF_8))),
                WebsiteModeUpdater.fileRecord("index.html", WebsiteModeUpdater.sha256Hex(html))
            ),
            result.fileDigests
        );
        assertEquals(4, result.fileCount);
    }

    // ---- Asset discovery ----

    @Test
    public void discoversSameOriginMarkupAssets() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final String html =
            "<script type=module src=\"/assets/index-abc.js\"></script>" +
            "<link rel=stylesheet href='/assets/index-abc.css'>" +
            "<img srcset=\"/img/a.png 1x, /img/b.png 2x\">" +
            "<script src=\"https://cdn.other.com/x.js\"></script>" +
            "<a href=\"#top\"></a><a href=\"/about\">About</a><img src=\"data:image/png;base64,AA\">" +
            "<link rel=\"manifest\" href=\"/manifest.webmanifest\"><link href=\"/assets/pre.js\" rel=\"modulepreload\">";
        final List<WebsiteModeUpdater.Asset> assets = WebsiteModeUpdater.discoverMarkupAssets(html, root, root, true);
        final List<String> found = urls(assets);
        assertTrue(found.contains("https://app.example.com/assets/index-abc.js"));
        assertTrue(found.contains("https://app.example.com/assets/index-abc.css"));
        assertTrue(found.contains("https://app.example.com/img/a.png"));
        assertTrue(found.contains("https://app.example.com/img/b.png"));
        assertFalse(found.contains("https://cdn.other.com/x.js"));
        assertFalse(found.contains("https://app.example.com/about"));
        assertTrue(found.contains("https://app.example.com/manifest.webmanifest"));
        assertTrue(found.contains("https://app.example.com/assets/pre.js"));
        for (WebsiteModeUpdater.Asset asset : assets) {
            final boolean code = asset.url.getPath().endsWith(".js") || asset.url.getPath().endsWith(".css");
            assertEquals(code, asset.required);
        }
    }

    @Test
    public void discoversCssUrlsRelativeToStylesheet() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final URL css = new URL("https://app.example.com/assets/index.css");
        final String text = "@import \"theme.css\"; .a{background:url(../img/bg.png)} .b{src:url('/fonts/x.woff2?v=1#iefix')}";
        final List<String> found = urls(WebsiteModeUpdater.discoverMarkupAssets(text, css, root, false));
        assertTrue(found.contains("https://app.example.com/assets/theme.css"));
        assertTrue(found.contains("https://app.example.com/img/bg.png"));
        assertTrue(found.contains("https://app.example.com/fonts/x.woff2?v=1"));
    }

    @Test
    public void discoversJavaScriptChunksModuleAndBaseRelative() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final URL js = new URL("https://app.example.com/assets/index.js");
        final String text = "import(\"./About-1.js\");const m=[\"assets/Home-2.js\",\"assets/Home-2.css\"];fetch('/data/x.json')";
        final List<String> found = urls(WebsiteModeUpdater.discoverJavaScriptAssets(text, js, root));
        assertTrue(found.contains("https://app.example.com/assets/About-1.js"));
        assertTrue(found.contains("https://app.example.com/assets/Home-2.js"));
        assertTrue(found.contains("https://app.example.com/assets/assets/Home-2.js"));
        assertTrue(found.contains("https://app.example.com/data/x.json"));
    }

    @Test
    public void rejectsSchemeDowngradeOnSameHostAndPort() throws Exception {
        final URL root = new URL("https://app.example.com/");
        assertNull(WebsiteModeUpdater.sameOriginUrl("http://app.example.com:443/app.js", root, root));
        assertNull(WebsiteModeUpdater.sameOriginUrl("http://app.example.com/app.js", root, root));
        assertNotNull(WebsiteModeUpdater.sameOriginUrl("https://app.example.com:443/app.js", root, root));
        final List<String> found = urls(
            WebsiteModeUpdater.discoverMarkupAssets("<script src=\"http://app.example.com:443/app.js\"></script>", root, root, true)
        );
        assertTrue(found.isEmpty());
    }

    @Test
    public void marksJavaScriptCodeReferencesRequiredAcrossCandidates() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final URL js = new URL("https://app.example.com/assets/index.js");
        final List<WebsiteModeUpdater.Asset> assets = WebsiteModeUpdater.discoverJavaScriptAssets(
            "const a=[\"./Home-2.js\",\"../x/Abs.css\",\"/assets/Root.mjs\",\"https://app.example.com/assets/Full.js\"," +
                "\"assets/Bare-1.js\",\"pdf.worker.js\",\"src/foo.js\",\"./logo.png\"]",
            js,
            root
        );
        final Map<String, Integer> required = new HashMap<>();
        for (WebsiteModeUpdater.Asset asset : assets) {
            assertFalse(asset.required);
            required.put(asset.url.getPath(), asset.requiredCandidates.size());
        }
        assertEquals(Integer.valueOf(1), required.get("/assets/Home-2.js"));
        assertEquals(Integer.valueOf(1), required.get("/x/Abs.css"));
        assertEquals(Integer.valueOf(1), required.get("/assets/Root.mjs"));
        assertEquals(Integer.valueOf(1), required.get("/assets/Full.js"));
        // Bare names are tried module- and root-relative but stay best effort.
        assertEquals(Integer.valueOf(0), required.get("/assets/assets/Bare-1.js"));
        assertEquals(Integer.valueOf(0), required.get("/assets/Bare-1.js"));
        assertEquals(Integer.valueOf(0), required.get("/assets/pdf.worker.js"));
        assertEquals(Integer.valueOf(0), required.get("/src/foo.js"));
        assertEquals(Integer.valueOf(0), required.get("/assets/logo.png"));
    }

    @Test
    public void neverDiscoversVideoOrAudio() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final String html =
            "<video src=\"/media/intro.mp4\"></video><audio src=\"/a.mp3\"></audio><source src=\"/b.webm\">" +
            "<source src=\"/c.MOV\"><audio src=\"/d.m4a\"></audio><audio src=\"/e.ogg\"></audio><audio src=\"/f.wav\"></audio>" +
            "<img src=\"/g.png\">";
        assertEquals(1, WebsiteModeUpdater.discoverMarkupAssets(html, root, root, true).size());
        final String js = "const v=['./intro.mp4','./a.mp3','./b.webm','./c.mov','./d.m4a','./e.ogg','./f.wav','./g.png']";
        final List<String> found = urls(WebsiteModeUpdater.discoverJavaScriptAssets(js, root, root));
        assertEquals(1, found.size());
        assertEquals("https://app.example.com/g.png", found.get(0));
        // Media stays network loaded, so absolute media URLs are not rewritten either.
        final String video = "<video src=\"https://app.example.com/intro.mp4\"></video>";
        assertEquals(video, WebsiteModeUpdater.rewriteAbsoluteAssetUrls(video, root, root));
    }

    @Test
    public void detectsHtmlFallbackForCode() throws Exception {
        final URL js = new URL("https://app.example.com/assets/a.js");
        final URL css = new URL("https://app.example.com/assets/a.css");
        final URL png = new URL("https://app.example.com/a.png");
        final byte[] html = "  \n<!DOCTYPE html><html></html>".getBytes(StandardCharsets.UTF_8);
        final byte[] htmlTag = "\uFEFF<HTML lang=en>".getBytes(StandardCharsets.UTF_8);
        final byte[] code = "export{}".getBytes(StandardCharsets.UTF_8);
        assertTrue(WebsiteModeUpdater.isHtmlFallback(js, new WebsiteModeUpdater.FetchResponse(200, code, "text/html; charset=utf-8")));
        assertTrue(WebsiteModeUpdater.isHtmlFallback(js, new WebsiteModeUpdater.FetchResponse(200, html, "application/octet-stream")));
        assertTrue(WebsiteModeUpdater.isHtmlFallback(css, new WebsiteModeUpdater.FetchResponse(200, htmlTag, "")));
        assertFalse(WebsiteModeUpdater.isHtmlFallback(js, new WebsiteModeUpdater.FetchResponse(200, code, "text/javascript")));
        assertFalse(WebsiteModeUpdater.isHtmlFallback(png, new WebsiteModeUpdater.FetchResponse(200, html, "text/html")));
    }

    @Test
    public void rewritesAbsoluteSameOriginAssetUrlsInMarkup() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final String html =
            "<script src=\"https://app.example.com/assets/app.js\"></script>" +
            "<link rel=stylesheet href='https://app.example.com/assets/app.css?v=2'>" +
            "<img srcset=\"https://app.example.com/a.png 1x, /b.png 2x, https://cdn.other.com/c.png 3x\">" +
            "<a href=\"https://app.example.com/about\">x</a>" +
            "<script src=\"https://cdn.other.com/x.js\"></script><script src=\"http://app.example.com/old.js\"></script>";
        assertEquals(
            "<script src=\"/assets/app.js\"></script>" +
                "<link rel=stylesheet href='/assets/app.css?v=2'>" +
                "<img srcset=\"/a.png 1x, /b.png 2x, https://cdn.other.com/c.png 3x\">" +
                "<a href=\"https://app.example.com/about\">x</a>" +
                "<script src=\"https://cdn.other.com/x.js\"></script><script src=\"http://app.example.com/old.js\"></script>",
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(html, root, root)
        );
        final URL css = new URL("https://app.example.com/assets/app.css");
        assertEquals(
            "@import \"/assets/theme.css\"; .a{background:url(/img/bg.png)} .b{src:url('/f.woff2#iefix')}",
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(
                "@import \"https://app.example.com/assets/theme.css\"; .a{background:url(https://app.example.com/img/bg.png)} " +
                    ".b{src:url('//app.example.com/f.woff2#iefix')}",
                css,
                root
            )
        );
    }

    @Test
    public void localPathRejectsTraversal() throws Exception {
        assertEquals("index.html", WebsiteModeUpdater.localPath(new URL("https://app.example.com/")));
        assertEquals("docs/index.html", WebsiteModeUpdater.localPath(new URL("https://app.example.com/docs/")));
        assertEquals("assets/a b.js", WebsiteModeUpdater.localPath(new URL("https://app.example.com/assets/a%20b.js?x=1")));
        assertThrows(IOException.class, () -> WebsiteModeUpdater.localPath(new URL("https://app.example.com/a/%2e%2e/b.js")));
        assertThrows(IOException.class, () -> WebsiteModeUpdater.localPath(new URL("https://app.example.com/a/%2Fetc.js")));
    }

    @Test
    public void rebaseKeepsPathOnDownloadBase() throws Exception {
        final URL asset = new URL("https://app.example.com/assets/a.js?v=2");
        assertEquals(asset, WebsiteModeUpdater.rebase(asset, null));
        assertEquals(
            "https://cdn.example.com/site/assets/a.js?v=2",
            WebsiteModeUpdater.rebase(asset, new URL("https://cdn.example.com/site/")).toString()
        );
        assertEquals(
            "https://cdn.example.com/site/assets/a.js?token=abc&v=2",
            WebsiteModeUpdater.rebase(asset, new URL("https://cdn.example.com/site/?token=abc")).toString()
        );
    }

    // ---- Download ----

    @Test
    public void downloadsWebsiteIntoFolder() throws Exception {
        final FakeSite site = new FakeSite();
        final String html =
            "<html><script type=module src=\"/assets/index.js\"></script><link rel=stylesheet href=\"/assets/index.css\"><link rel=icon href=\"/missing.ico\"></html>";
        site.put("https://app.example.com/assets/index.js", "import('./chunk.js');const d=['assets/chunk.css']", "application/javascript");
        site.put("https://app.example.com/assets/chunk.js", "export const a=1", "text/javascript");
        site.put("https://app.example.com/assets/chunk.css", ".a{}", "text/css");
        site.put("https://app.example.com/assets/index.css", ".b{background:url(./bg.png)}", "text/css");
        site.put("https://app.example.com/assets/bg.png", "PNG", "image/png");

        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final File dir = tmp.newFolder("site");
        final WebsiteModeUpdater.WebsiteDownloadResult result = updater.downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );

        assertEquals(6, result.fileCount);
        assertEquals(html, new String(Files.readAllBytes(new File(dir, "index.html").toPath()), StandardCharsets.UTF_8));
        assertTrue(new File(dir, "assets/index.js").isFile());
        assertTrue(new File(dir, "assets/chunk.js").isFile());
        assertTrue(new File(dir, "assets/chunk.css").isFile());
        assertTrue(new File(dir, "assets/bg.png").isFile());
        assertFalse(new File(dir, "missing.ico").exists());
    }

    @Test
    public void downloadFailsWhenRequiredScriptIsMissing() throws Exception {
        final FakeSite site = new FakeSite();
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final byte[] html = "<script src=\"/assets/gone.js\"></script>".getBytes(StandardCharsets.UTF_8);
        assertThrows(IOException.class, () ->
            updater.downloadWebsite(html, new URL("https://app.example.com/"), null, tmp.newFolder("broken"))
        );
    }

    @Test
    public void downloadRewritesAbsoluteUrlsInHtmlAndCssButNotJs() throws Exception {
        final FakeSite site = new FakeSite();
        final String html =
            "<script type=module src=\"https://app.example.com/assets/index.js\"></script>" +
            "<link rel=stylesheet href=\"https://app.example.com/assets/index.css\">";
        final String js = "fetch('https://app.example.com/api/data.json')";
        site.put("https://app.example.com/assets/index.js", js, "application/javascript");
        site.put("https://app.example.com/assets/index.css", ".b{background:url(https://app.example.com/bg.png)}", "text/css");
        site.put("https://app.example.com/bg.png", "PNG", "image/png");
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final File dir = tmp.newFolder("absolute");
        updater.downloadWebsite(html.getBytes(StandardCharsets.UTF_8), new URL("https://app.example.com/"), null, dir);
        assertEquals(
            "<script type=module src=\"/assets/index.js\"></script><link rel=stylesheet href=\"/assets/index.css\">",
            new String(Files.readAllBytes(new File(dir, "index.html").toPath()), StandardCharsets.UTF_8)
        );
        assertEquals(
            ".b{background:url(/bg.png)}",
            new String(Files.readAllBytes(new File(dir, "assets/index.css").toPath()), StandardCharsets.UTF_8)
        );
        assertEquals(js, new String(Files.readAllBytes(new File(dir, "assets/index.js").toPath()), StandardCharsets.UTF_8));
        assertTrue(new File(dir, "bg.png").isFile());
    }

    @Test
    public void downloadFailsWhenJavaScriptChunkIsMissingOnEveryCandidate() throws Exception {
        final FakeSite site = new FakeSite();
        site.put(
            "https://app.example.com/assets/index.js",
            "import('./About-1.js');const c=['assets/Home-2.css']",
            "application/javascript"
        );
        site.put("https://app.example.com/assets/Home-2.css", ".a{}", "text/css");
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final byte[] html = "<script src=\"/assets/index.js\"></script>".getBytes(StandardCharsets.UTF_8);
        final IOException error = assertThrows(IOException.class, () ->
            updater.downloadWebsite(html, new URL("https://app.example.com/"), null, tmp.newFolder("race"))
        );
        assertTrue(error.getMessage().contains("About-1.js"));
    }

    @Test
    public void downloadToleratesMissingCandidateAndNonCodeAssets() throws Exception {
        final FakeSite site = new FakeSite();
        // "assets/Home-2.js" 404s module-relative (/assets/assets/Home-2.js) but exists root-relative.
        site.put(
            "https://app.example.com/assets/index.js",
            "const m=['assets/Home-2.js','assets/missing.png','x/gone.json']",
            "text/javascript"
        );
        site.put("https://app.example.com/assets/Home-2.js", "export{}", "text/javascript");
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final byte[] html = "<script src=\"/assets/index.js\"></script>".getBytes(StandardCharsets.UTF_8);
        final File dir = tmp.newFolder("partial");
        updater.downloadWebsite(html, new URL("https://app.example.com/"), null, dir);
        assertTrue(site.requested.contains("https://app.example.com/assets/assets/Home-2.js"));
        assertTrue(new File(dir, "assets/Home-2.js").isFile());
        assertFalse(new File(dir, "assets/missing.png").exists());
    }

    @Test
    public void downloadUsesDownloadBaseUrl() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://cdn.example.com/v1/assets/index.js", "1", "application/javascript");
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final byte[] html = "<script src=\"/assets/index.js\"></script>".getBytes(StandardCharsets.UTF_8);
        final File dir = tmp.newFolder("cdn");
        updater.downloadWebsite(html, new URL("https://app.example.com/"), new URL("https://cdn.example.com/v1"), dir);
        assertTrue(new File(dir, "assets/index.js").isFile());
        assertTrue(site.requested.contains("https://cdn.example.com/v1/assets/index.js"));
        assertEquals(Boolean.TRUE, site.bypassCache.get("https://cdn.example.com/v1/assets/index.js"));
    }

    @Test
    public void downloadSkipsOptionalAssetsOnAnyFailure() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/assets/index.js", "const m=['assets/data.json','pdf.worker.js']", "text/javascript");
        site.put("https://app.example.com/manifest.webmanifest", 500, "", "text/plain");
        site.errors.put("https://app.example.com/icon.png", new IOException("Cross-origin redirect blocked"));
        site.errors.put("https://app.example.com/big.png", new IOException("Asset too large"));
        site.errors.put("https://app.example.com/assets/data.json", new IOException("timeout"));
        site.put("https://app.example.com/assets/pdf.worker.js", "<!doctype html><html></html>", "text/html");
        site.put("https://app.example.com/ok.png", "PNG", "image/png");
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final List<String> logs = new ArrayList<>();
        updater.setLog(logs::add);
        final String html =
            "<script src=\"/assets/index.js\"></script><link rel=manifest href=\"/manifest.webmanifest\">" +
            "<link rel=icon href=\"/icon.png\"><img src=\"/big.png\"><img src=\"/ok.png\">";
        final File dir = tmp.newFolder("optional");
        final WebsiteModeUpdater.WebsiteDownloadResult result = updater.downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        assertEquals(3, result.fileCount);
        assertTrue(new File(dir, "ok.png").isFile());
        assertFalse(new File(dir, "assets/pdf.worker.js").exists());
        assertFalse(new File(dir, "manifest.webmanifest").exists());
        // Every injected failure was actually requested and skipped with its own reason.
        final Map<String, String> expected = new java.util.LinkedHashMap<>();
        expected.put("/manifest.webmanifest", "HTTP 500");
        expected.put("/icon.png", "Cross-origin redirect blocked");
        expected.put("/big.png", "Asset too large");
        expected.put("/assets/data.json", "timeout");
        expected.put("/assets/pdf.worker.js", "HTML fallback page served instead of the file");
        for (Map.Entry<String, String> failure : expected.entrySet()) {
            assertTrue(failure.getKey(), site.requested.contains("https://app.example.com" + failure.getKey()));
            final String log = "Skipping website asset " + failure.getKey() + ": " + failure.getValue();
            assertTrue(log + " in " + logs, logs.contains(log));
        }
    }

    @Test
    public void downloadFailsWhenRequiredAssetFailsInAnyWay() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final byte[] html = "<script src=\"/assets/index.js\"></script>".getBytes(StandardCharsets.UTF_8);

        final FakeSite serverError = new FakeSite();
        serverError.put("https://app.example.com/assets/index.js", 503, "", "text/plain");
        assertThrows(IOException.class, () ->
            new WebsiteModeUpdater(null, serverError, new MemoryStore()).downloadWebsite(html, root, null, tmp.newFolder("e1"))
        );

        final FakeSite network = new FakeSite();
        network.errors.put("https://app.example.com/assets/index.js", new IOException("offline"));
        assertThrows(IOException.class, () ->
            new WebsiteModeUpdater(null, network, new MemoryStore()).downloadWebsite(html, root, null, tmp.newFolder("e2"))
        );

        // SPA fallback: index.html served with 200 for a missing script.
        final FakeSite fallback = new FakeSite();
        fallback.put("https://app.example.com/assets/index.js", "<!DOCTYPE html><html></html>", "text/html");
        final IOException error = assertThrows(IOException.class, () ->
            new WebsiteModeUpdater(null, fallback, new MemoryStore()).downloadWebsite(html, root, null, tmp.newFolder("e3"))
        );
        assertTrue(error.getMessage().contains("HTML fallback"));

        // A required JS chunk answered with the HTML fallback counts as missing.
        final FakeSite chunk = new FakeSite();
        chunk.put("https://app.example.com/assets/index.js", "import('./About-1.js')", "text/javascript");
        chunk.put("https://app.example.com/assets/About-1.js", "\n <html><body></body></html>", "application/javascript");
        final IOException chunkError = assertThrows(IOException.class, () ->
            new WebsiteModeUpdater(null, chunk, new MemoryStore()).downloadWebsite(html, root, null, tmp.newFolder("e4"))
        );
        assertTrue(chunkError.getMessage().contains("About-1.js"));
    }

    @Test
    public void downloadRewritesSavedAbsoluteUrlsInJavaScript() throws Exception {
        final FakeSite site = new FakeSite();
        final String js =
            "const a=\"https://app.example.com/assets/logo.png\";const b='https://app.example.com/assets/missing.png';" +
            "fetch('https://app.example.com/api/users');fetch(`https://app.example.com/data/x.json`);" +
            "const c='https://cdn.other.com/assets/logo.png'";
        site.put("https://app.example.com/assets/index.js", js, "text/javascript");
        site.put("https://app.example.com/assets/logo.png", "PNG", "image/png");
        site.put("https://app.example.com/data/x.json", "{}", "application/json");
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final File dir = tmp.newFolder("jsrewrite");
        final byte[] html = "<script src=\"/assets/index.js\"></script>".getBytes(StandardCharsets.UTF_8);
        updater.downloadWebsite(html, new URL("https://app.example.com/"), null, dir);
        assertTrue(new File(dir, "data/x.json").isFile());
        assertEquals(
            "const a=\"/assets/logo.png\";const b='https://app.example.com/assets/missing.png';" +
                "fetch('https://app.example.com/api/users');fetch(`https://app.example.com/data/x.json`);" +
                "const c='https://cdn.other.com/assets/logo.png'",
            new String(Files.readAllBytes(new File(dir, "assets/index.js").toPath()), StandardCharsets.UTF_8)
        );
    }

    @Test
    public void downloadDoesNotRewriteSkippedAssetsInMarkup() throws Exception {
        final FakeSite site = new FakeSite();
        final String html = "<link rel=icon href=\"https://app.example.com/missing.ico\"><img src=\"https://app.example.com/ok.png\">";
        site.put("https://app.example.com/ok.png", "PNG", "image/png");
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final File dir = tmp.newFolder("skipped");
        updater.downloadWebsite(html.getBytes(StandardCharsets.UTF_8), new URL("https://app.example.com/"), null, dir);
        assertEquals(
            "<link rel=icon href=\"https://app.example.com/missing.ico\"><img src=\"/ok.png\">",
            new String(Files.readAllBytes(new File(dir, "index.html").toPath()), StandardCharsets.UTF_8)
        );
    }

    @Test
    public void downloadFailsOverTotalByteBudget() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/a.png", "0123456789", "image/png");
        site.put("https://app.example.com/b.png", "0123456789", "image/png");
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final byte[] html = "<img src=\"/a.png\"><img src=\"/b.png\">".getBytes(StandardCharsets.UTF_8);
        updater.maxTotalBytes = html.length + 15;
        final IOException error = assertThrows(IOException.class, () ->
            updater.downloadWebsite(html, new URL("https://app.example.com/"), null, tmp.newFolder("budget"))
        );
        assertTrue(error.getMessage().contains("budget"));
        assertEquals(300L * 1024L * 1024L, WebsiteModeUpdater.MAX_TOTAL_BYTES);
    }

    @Test
    public void downloadFailsWhenSingleAssetExceedsMaxBytes() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/big.png", "xxxxxxxxxxxxxxxxxxxx", "image/png");
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        updater.maxAssetBytes = 10;
        final byte[] html = "<img src=\"/big.png\">".getBytes(StandardCharsets.UTF_8);
        final IOException error = assertThrows(IOException.class, () ->
            updater.downloadWebsite(html, new URL("https://app.example.com/"), null, tmp.newFolder("bigasset"))
        );
        assertTrue(error.getMessage().contains("Asset too large"));
        assertEquals(100L * 1024L * 1024L, WebsiteModeUpdater.MAX_ASSET_BYTES);
    }

    @Test
    public void downloadFailsWhenMoreThan1000AssetsReferenced() throws Exception {
        final FakeSite site = new FakeSite();
        final StringBuilder html = new StringBuilder("<html>");
        for (int index = 0; index < 1001; index++) {
            final String path = "/a" + index + ".png";
            html.append("<img src=\"").append(path).append("\">");
            site.put("https://app.example.com" + path, "p", "image/png");
        }
        html.append("</html>");
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final IOException error = assertThrows(IOException.class, () ->
            updater.downloadWebsite(
                html.toString().getBytes(StandardCharsets.UTF_8),
                new URL("https://app.example.com/"),
                null,
                tmp.newFolder("manyassets")
            )
        );
        assertTrue(error.getMessage().contains("more than 1000 assets"));
        assertEquals(1000, WebsiteModeUpdater.MAX_ASSET_COUNT);
    }

    @Test
    public void downloadFailsOnCaseInsensitivePathCollisionWithDifferentBytes() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/assets/App.png", "one", "image/png");
        site.put("https://app.example.com/assets/app.png", "two", "image/png");
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final byte[] html = "<img src=\"/assets/App.png\"><img src=\"/assets/app.png\">".getBytes(StandardCharsets.UTF_8);
        final IOException error = assertThrows(IOException.class, () ->
            updater.downloadWebsite(html, new URL("https://app.example.com/"), null, tmp.newFolder("collision"))
        );
        assertTrue(error.getMessage().contains("collision"));

        final FakeSite query = new FakeSite();
        query.put("https://app.example.com/a.css?v=1", ".a{}", "text/css");
        query.put("https://app.example.com/a.css?v=2", ".b{}", "text/css");
        final byte[] queryHtml = "<link rel=stylesheet href=\"/a.css?v=1\"><link rel=stylesheet href=\"/a.css?v=2\">".getBytes(
            StandardCharsets.UTF_8
        );
        assertThrows(IOException.class, () ->
            new WebsiteModeUpdater(null, query, new MemoryStore()).downloadWebsite(
                queryHtml,
                new URL("https://app.example.com/"),
                null,
                tmp.newFolder("collision2")
            )
        );
    }

    @Test
    public void downloadAcceptsSamePathWithSameBytes() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/a.css?v=1", ".a{}", "text/css");
        site.put("https://app.example.com/a.css?v=2", ".a{}", "text/css");
        site.put("https://app.example.com/assets/Logo.png", "PNG", "image/png");
        site.put("https://app.example.com/assets/logo.png", "PNG", "image/png");
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final byte[] html = (
            "<link rel=stylesheet href=\"/a.css?v=1\"><link rel=stylesheet href=\"/a.css?v=2\">" +
            "<img src=\"/assets/Logo.png\"><img src=\"/assets/logo.png\">"
        ).getBytes(StandardCharsets.UTF_8);
        final File dir = tmp.newFolder("same");
        updater.downloadWebsite(html, new URL("https://app.example.com/"), null, dir);
        assertTrue(new File(dir, "a.css").isFile());
        assertTrue(new File(dir, "assets/logo.png").isFile());
    }

    @Test
    public void fetchLiveResponseCallsEndpointWithAppId() throws Exception {
        final FakeSite site = new FakeSite();
        site.put(
            "https://plugin.capgo.app/website_live?app_id=com.example.app",
            "{\"allowed\":true,\"mode\":\"website\",\"website_url\":\"https://app.example.com/\"}",
            "application/json"
        );
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        assertTrue(updater.fetchLiveResponse("com.example.app").isWebsiteUpdateAllowed());
        // The live check carries no cache-bypass header (edge cacheable); website files bypass caches.
        assertEquals(Boolean.FALSE, site.bypassCache.get("https://plugin.capgo.app/website_live?app_id=com.example.app"));
        assertThrows(IOException.class, () -> updater.fetchLiveResponse("unknown.app"));
    }

    // ---- State ----

    @Test
    public void throttlesUsingCheckInterval() {
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, new FakeSite(), new MemoryStore());
        assertFalse(updater.isThrottled(1_000L));
        updater.recordCheck(
            1_000L,
            WebsiteModeUpdater.LiveResponse.parse("{\"allowed\":true,\"mode\":\"website\",\"check_interval_seconds\":600}")
        );
        assertTrue(updater.isThrottled(1_000L + 599_000L));
        assertFalse(updater.isThrottled(1_000L + 600_000L));
        assertFalse(updater.isThrottled(500L));
        assertFalse(updater.lastKnownModeIsCapgo());
        updater.recordCheck(2_000L, WebsiteModeUpdater.LiveResponse.parse("{\"allowed\":false,\"mode\":\"capgo\"}"));
        // Missing interval falls back to the 300 s floor.
        assertTrue(updater.isThrottled(2_000L + 299_000L));
        assertFalse(updater.isThrottled(2_000L + 300_000L));
        assertTrue(updater.lastKnownModeIsCapgo());
    }

    @Test
    public void throttleAndModeAreScopedToTheAppId() {
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, new FakeSite(), new MemoryStore());
        updater.recordCheck(
            1_000L,
            WebsiteModeUpdater.LiveResponse.parse("{\"allowed\":false,\"mode\":\"capgo\",\"check_interval_seconds\":600}"),
            "com.example.a"
        );
        // Repeated checks of the same app ID stay throttled and keep its mode.
        assertTrue(updater.isThrottled(2_000L, "com.example.a"));
        assertTrue(updater.lastKnownModeIsCapgo("com.example.a"));
        // After setAppId(B), A's decision neither throttles B nor switches B to Capgo mode.
        assertFalse(updater.isThrottled(2_000L, "com.example.b"));
        assertFalse(updater.lastKnownModeIsCapgo("com.example.b"));
        updater.recordCheck(
            3_000L,
            WebsiteModeUpdater.LiveResponse.parse("{\"allowed\":true,\"mode\":\"website\",\"check_interval_seconds\":600}"),
            "com.example.b"
        );
        assertTrue(updater.isThrottled(4_000L, "com.example.b"));
        assertFalse(updater.lastKnownModeIsCapgo("com.example.b"));
        assertFalse(updater.isThrottled(4_000L, "com.example.a"));
    }

    @Test
    public void remembersFailedWebsiteVersions() {
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, new FakeSite(), new MemoryStore());
        // Fixed timestamps: eviction is by count, never by the TTL of a slow test run.
        final long now = 1_000_000L;
        updater.markFailedVersion("web-aaaaaaaaaaaa", now);
        updater.markFailedVersion("1.0.0", now);
        assertTrue(updater.isFailedVersion("web-aaaaaaaaaaaa", now));
        assertFalse(updater.isFailedVersion("1.0.0", now));
        for (int i = 0; i < WebsiteModeUpdater.MAX_FAILED_VERSIONS + 5; i++) {
            updater.markFailedVersion(String.format("web-%012d", i), now + i + 1);
        }
        final long end = now + WebsiteModeUpdater.MAX_FAILED_VERSIONS + 5;
        assertFalse(updater.isFailedVersion("web-aaaaaaaaaaaa", end));
        assertTrue(updater.isFailedVersion(String.format("web-%012d", WebsiteModeUpdater.MAX_FAILED_VERSIONS + 4), end));
    }

    @Test
    public void failedWebsiteVersionsExpireAfterOneDay() {
        final MemoryStore store = new MemoryStore();
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, new FakeSite(), store);
        final long day = WebsiteModeUpdater.FAILED_VERSION_TTL_MS;
        updater.markFailedVersion("web-aaaaaaaaaaaa", 1_000L);
        assertTrue(updater.isFailedVersion("web-aaaaaaaaaaaa", 1_000L));
        assertTrue(updater.isFailedVersion("web-aaaaaaaaaaaa", 1_000L + day - 1));
        assertFalse(updater.isFailedVersion("web-aaaaaaaaaaaa", 1_000L + day));
        // Clock moved backwards: retry rather than block.
        assertFalse(updater.isFailedVersion("web-aaaaaaaaaaaa", 500L));
        // Expired entries are dropped when a new failure is recorded.
        updater.markFailedVersion("web-bbbbbbbbbbbb", 1_000L + day);
        assertEquals("web-bbbbbbbbbbbb:" + (1_000L + day), store.getString(WebsiteModeUpdater.PREF_FAILED_VERSIONS, ""));
        // Legacy entries without a timestamp are retried.
        store.putString(WebsiteModeUpdater.PREF_FAILED_VERSIONS, "web-cccccccccccc");
        assertFalse(updater.isFailedVersion("web-cccccccccccc", 1_000L));
    }

    @Test
    public void autoNotifyReadyOnlyForWebsiteBundlesFromTheAppOrigin() {
        final String app = "https://localhost";
        final String error = "https://localhost/error.html";
        assertTrue(WebsiteModeUpdater.shouldAutoNotifyReady(true, true, "web-0123456789ab", "https://localhost/", app, error));
        assertTrue(WebsiteModeUpdater.shouldAutoNotifyReady(true, true, "web-0123456789ab", "https://localhost/a?b=1#c", app, null));
        assertFalse(WebsiteModeUpdater.shouldAutoNotifyReady(false, true, "web-0123456789ab", "https://localhost/", app, error));
        assertFalse(WebsiteModeUpdater.shouldAutoNotifyReady(true, false, "web-0123456789ab", "https://localhost/", app, error));
        assertFalse(WebsiteModeUpdater.shouldAutoNotifyReady(true, true, "1.0.0", "https://localhost/", app, error));
        assertFalse(WebsiteModeUpdater.shouldAutoNotifyReady(true, true, "builtin", "https://localhost/", app, error));
        assertFalse(WebsiteModeUpdater.shouldAutoNotifyReady(true, true, null, "https://localhost/", app, error));
    }

    @Test
    public void autoNotifyReadySkipsFailedOrForeignLoads() {
        final String app = "https://localhost";
        final String error = "https://localhost/error.html";
        final String v = "web-0123456789ab";
        assertFalse(WebsiteModeUpdater.shouldAutoNotifyReady(true, true, v, "https://localhost/error.html", app, error));
        assertFalse(WebsiteModeUpdater.shouldAutoNotifyReady(true, true, v, "https://localhost/error.html?x=1", app, error));
        assertFalse(WebsiteModeUpdater.shouldAutoNotifyReady(true, true, v, "about:blank", app, error));
        assertFalse(WebsiteModeUpdater.shouldAutoNotifyReady(true, true, v, "chrome-error://chromewebdata/", app, error));
        assertFalse(WebsiteModeUpdater.shouldAutoNotifyReady(true, true, v, "https://app.example.com/", app, error));
        assertFalse(WebsiteModeUpdater.shouldAutoNotifyReady(true, true, v, "http://localhost/", app, error));
        assertFalse(WebsiteModeUpdater.shouldAutoNotifyReady(true, true, v, null, app, error));
        assertFalse(WebsiteModeUpdater.shouldAutoNotifyReady(true, true, v, "", app, error));
    }

    @Test
    public void autoReadyScriptCallsNotifyAppReadyOnlyAfterContent() {
        final String script = WebsiteModeUpdater.AUTO_READY_SCRIPT;
        assertTrue(script.contains("Plugins.CapacitorUpdater"));
        assertTrue(script.contains("notifyAppReady()"));
        assertTrue(script.contains("document.readyState==='complete'&&hasContent()&&call"));
        assertTrue(script.contains("cap.nativePromise('CapacitorUpdater','notifyAppReady',{})"));
        // Text only counts when its parent element is rendered (innerText includes text under an opacity:0 shell).
        assertFalse(script.contains("innerText"));
        assertTrue(script.contains("document.createTreeWalker(b,NodeFilter.SHOW_TEXT,null,false)"));
        assertTrue(script.contains("var p=t.parentElement||t.parentNode;"));
        assertTrue(script.contains("!/^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE)$/i.test(p.nodeName)"));
        // Text is measured with a Range (a display:contents parent has no box) plus the parent visibility chain.
        assertTrue(script.contains("var g=document.createRange();g.selectNodeContents(t);"));
        assertTrue(script.contains("if(sized(g.getBoundingClientRect())&&vis(p)){return true;}"));
        // Media and form elements only count when rendered.
        assertTrue(script.contains("getBoundingClientRect()"));
        assertTrue(script.contains("if(s.visibility==='hidden'||s.visibility==='collapse'){return false;}"));
        // display:none and opacity 0 are checked on the element and every ancestor (opacity is not inherited).
        assertTrue(script.contains("for(var n=e;n&&n.nodeType===1;n=n.parentElement)"));
        assertTrue(script.contains("if(c.display==='none'||parseFloat(c.opacity)===0){return false;}"));
        assertTrue(script.contains("if(n===document.documentElement){break;}"));
        // A box only counts when it is non-empty and intersects the viewport (offscreen content is still blank).
        assertTrue(
            script.contains(
                "function sized(r){var d=document.documentElement,w=window.innerWidth||d.clientWidth,h=window.innerHeight||d.clientHeight;" +
                    "return r.width>0&&r.height>0&&r.right>0&&r.bottom>0&&r.left<w&&r.top<h;}"
            )
        );
        assertTrue(script.contains("function shown(e){return sized(e.getBoundingClientRect())&&vis(e);}"));
        assertTrue(script.contains("if(shown(els[i])){return true;}"));
        assertFalse(script.contains("return !!b.querySelector("));
    }

    @Test
    public void websiteTelemetryUrlStaysBlankUntilCapgoMode() {
        assertEquals("", CapacitorUpdaterPlugin.websiteTelemetryUrl("https://stats.example.com", true, false));
        assertEquals("https://stats.example.com", CapacitorUpdaterPlugin.websiteTelemetryUrl("https://stats.example.com", true, true));
        assertEquals("https://stats.example.com", CapacitorUpdaterPlugin.websiteTelemetryUrl("https://stats.example.com", false, false));
    }

    // ---- Gaps ported from the website updater ----

    @Test
    public void stripHtmlComments() {
        assertEquals("a b", WebsiteModeUpdater.stripHtmlComments("a<!-- x -->b"));
        assertEquals("a b d", WebsiteModeUpdater.stripHtmlComments("a<!--\n<script src=\"/x.js\"></script>\n-->b<!--c-->d"));
        // An unterminated comment comments out the rest of the document.
        assertEquals("a ", WebsiteModeUpdater.stripHtmlComments("a<!-- <script src=\"/x.js\">"));
        assertEquals("no comment", WebsiteModeUpdater.stripHtmlComments("no comment"));
        // "<!--" inside a quoted attribute value or a raw text element (script, style) is text, not a comment.
        assertEquals(
            "<p title=\"<!--\">Hello</p><script src=\"/app.js\"></script>",
            WebsiteModeUpdater.stripHtmlComments("<p title=\"<!--\">Hello</p><script src=\"/app.js\"></script>")
        );
        assertEquals("<p title='a<!--b'>x</p> d", WebsiteModeUpdater.stripHtmlComments("<p title='a<!--b'>x</p><!--c-->d"));
        assertEquals(
            "<script>var s=\"<!--\";</script><script src=\"/app.js\"></script>",
            WebsiteModeUpdater.stripHtmlComments("<script>var s=\"<!--\";</script><script src=\"/app.js\"></script>")
        );
        assertEquals(
            "<style>/* <!-- */</style> <b>x</b>",
            WebsiteModeUpdater.stripHtmlComments("<style>/* <!-- */</style><!-- <script src=\"/old.js\"></script> --><b>x</b>")
        );
        assertEquals("<SCRIPT>a=\"<!--\"</SCRIPT> y", WebsiteModeUpdater.stripHtmlComments("<SCRIPT>a=\"<!--\"</SCRIPT><!--x-->y"));
        assertEquals("<p title=it's> z", WebsiteModeUpdater.stripHtmlComments("<p title=it's><!--x-->z"));
        assertEquals("a < b   c", WebsiteModeUpdater.stripHtmlComments("a < b <!--x--> c"));
        // Raw text the browser never parses as markup is blanked; start tags keep their attributes.
        assertEquals(
            "<textarea name=\"t\"> </textarea><img src=\"/a.png\">",
            WebsiteModeUpdater.stripHtmlComments("<textarea name=\"t\"><script src=\"/old.js\"></script></textarea><img src=\"/a.png\">")
        );
        assertEquals("<TITLE> </TITLE>x", WebsiteModeUpdater.stripHtmlComments("<TITLE><link href=\"/old.css\"></TITLE>x"));
        assertEquals(
            "<noscript> </noscript><style>a{background:url(/b.png)}</style>",
            WebsiteModeUpdater.stripHtmlComments("<noscript><img src=\"/c.png\"></noscript><style>a{background:url(/b.png)}</style>")
        );
        // An end tag needs the whole name followed by whitespace, "/" or ">".
        assertEquals(
            "<script>const s=\"</scriptx>\";</script> y",
            WebsiteModeUpdater.stripHtmlComments("<script>const s=\"</scriptx>\";</script><!--x-->y")
        );
        assertEquals(
            "<textarea> </textarea >z",
            WebsiteModeUpdater.stripHtmlComments("<textarea></textareax><img src=\"/x.png\"></textarea >z")
        );
        // "<!-->" and "<!--->" are complete empty comments (abrupt closing): what follows is markup.
        assertEquals(" <script src=\"/app.js\"></script>", WebsiteModeUpdater.stripHtmlComments("<!--><script src=\"/app.js\"></script>"));
        assertEquals("a b", WebsiteModeUpdater.stripHtmlComments("a<!--->b"));
        assertEquals("a b", WebsiteModeUpdater.stripHtmlComments("a<!---->b"));
        // A genuine unterminated comment still runs to the end.
        assertEquals("a ", WebsiteModeUpdater.stripHtmlComments("a<!-- -><script src=\"/x.js\">"));
    }

    @Test
    public void rawTextBodiesAreNotDiscovered() throws Exception {
        final String html =
            "<textarea><script src=\"/old.js\"></script></textarea><title><link rel=stylesheet href=\"/old.css\"></title>" +
            "<style>body{background:url(/bg.png)}</style><script src=\"/app.js\"></script>";
        final List<String> urls = new ArrayList<>();
        for (WebsiteModeUpdater.Asset asset : WebsiteModeUpdater.discoverMarkupAssets(
            WebsiteModeUpdater.stripHtmlComments(html),
            new URL("https://app.example.com/"),
            new URL("https://app.example.com/"),
            true
        )) {
            urls.add(asset.url.toString());
        }
        assertTrue(urls.contains("https://app.example.com/app.js"));
        assertTrue(urls.contains("https://app.example.com/bg.png"));
        assertFalse(urls.contains("https://app.example.com/old.js"));
        assertFalse(urls.contains("https://app.example.com/old.css"));
    }

    @Test
    public void commentedOutAssetsAreNotDiscoveredOrRequired() throws Exception {
        final FakeSite site = new FakeSite();
        final String html =
            "<!-- <script src=\"/old.js\"></script>\n<link rel=stylesheet href=\"/old.css\"> -->" +
            "<script src=\"/app.js\"></script><!-- <a href=\"/old.html\">x</a> --><a href=\"/about.html\">a</a>";
        // /old.js, /old.css and /old.html 404 (FakeSite default); the crawl must not request or require them.
        site.put("https://app.example.com/app.js", "console.log(1)", "application/javascript");
        site.put("https://app.example.com/about.html", "<!--<script src=\"/gone.js\"></script>--><img src=\"/a.png\">", "text/html");
        site.put("https://app.example.com/a.png", "PNG", "image/png");
        final File dir = tmp.newFolder("comments");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        assertTrue(site.requested.contains("https://app.example.com/app.js"));
        assertTrue(site.requested.contains("https://app.example.com/a.png"));
        for (String stale : Arrays.asList("old.js", "old.css", "old.html", "gone.js")) {
            assertFalse(stale, site.requested.contains("https://app.example.com/" + stale));
        }
        assertTrue(new File(dir, "app.js").isFile());
        assertTrue(new File(dir, "a.png").isFile());
        // The rewrite pass leaves the comment in the saved HTML.
        assertTrue(
            new String(Files.readAllBytes(new File(dir, "index.html").toPath()), StandardCharsets.UTF_8).contains(
                "<!-- <script src=\"/old.js\">"
            )
        );
    }

    @Test
    public void discoversSvgSpriteAndImageHrefs() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final String html =
            "<svg><use href=\"/icons.svg#home\"></use><use xlink:href='/legacy.svg#x'></use>" +
            "<image href=\"/img/logo.png\"/><use href=\"#local\"></use></svg>";
        final List<String> found = urls(WebsiteModeUpdater.discoverMarkupAssets(html, root, root, true));
        assertTrue(found.contains("https://app.example.com/icons.svg"));
        assertTrue(found.contains("https://app.example.com/legacy.svg"));
        assertTrue(found.contains("https://app.example.com/img/logo.png"));
        assertEquals(3, found.size());
    }

    @Test
    public void discoversLinkedStaticPagesOnlyFromEntryHtml() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final String html =
            "<a href=\"/about.html\">About</a><a class=x href='docs/guide.htm#top'>Guide</a>" +
            "<a href=\"/dashboard\">SPA route</a><a href=\"https://other.com/x.html\">Ext</a><area href=\"/map.html\">";
        final List<WebsiteModeUpdater.Asset> assets = WebsiteModeUpdater.discoverMarkupAssets(html, root, root, true);
        final List<String> found = urls(assets);
        assertTrue(found.contains("https://app.example.com/about.html"));
        assertTrue(found.contains("https://app.example.com/docs/guide.htm"));
        assertTrue(found.contains("https://app.example.com/map.html"));
        assertFalse(found.contains("https://app.example.com/dashboard"));
        assertFalse(found.contains("https://other.com/x.html"));
        for (WebsiteModeUpdater.Asset asset : assets) {
            assertFalse(asset.required);
        }
        // Pages are not crawled transitively.
        assertTrue(WebsiteModeUpdater.discoverMarkupAssets(html, root, root, false).isEmpty());
    }

    @Test
    public void downloadBundlesLinkedPagesWithTheirAssets() throws Exception {
        final FakeSite site = new FakeSite();
        final String html =
            "<html><body><a href=\"https://app.example.com/about.html\">About</a><a href=\"/missing.html\">X</a>" +
            "<a href=\"https://app.example.com/route\">R</a></body></html>";
        site.put("https://app.example.com/about.html", "<img src=\"img/team.png\"><a href=\"/deeper.html\">D</a>", "text/html");
        site.put("https://app.example.com/img/team.png", "PNG", "image/png");
        site.put("https://app.example.com/deeper.html", "<p>deep</p>", "text/html");
        // SPA hosts answer unknown pages with the entry HTML.
        site.put("https://app.example.com/missing.html", html, "text/html");

        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final File dir = tmp.newFolder("pages");
        final WebsiteModeUpdater.WebsiteDownloadResult crawl = updater.downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );

        assertEquals(3, crawl.fileCount);
        assertTrue(new File(dir, "about.html").isFile());
        assertTrue(new File(dir, "img/team.png").isFile());
        assertFalse(new File(dir, "missing.html").exists());
        assertFalse(site.requested.contains("https://app.example.com/deeper.html"));
        final String index = new String(Files.readAllBytes(new File(dir, "index.html").toPath()), StandardCharsets.UTF_8);
        assertTrue(index.contains("<a href=\"/about.html\">"));
        assertTrue(index.contains("<a href=\"https://app.example.com/route\">"));
    }

    @Test
    public void downloadReportsNeverDecreasingProgress() throws Exception {
        final FakeSite site = new FakeSite();
        final String html = "<script src=\"/a.js\"></script><link rel=stylesheet href=\"/b.css\">";
        site.put("https://app.example.com/a.js", "import('./c.js');import('./d.js')", "application/javascript");
        site.put("https://app.example.com/b.css", ".a{}", "text/css");
        site.put("https://app.example.com/c.js", "1", "text/javascript");
        site.put("https://app.example.com/d.js", "2", "text/javascript");
        final List<Integer> progress = new ArrayList<>();
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            tmp.newFolder("progress"),
            progress::add
        );
        assertFalse(progress.isEmpty());
        for (int i = 0; i < progress.size(); i++) {
            assertTrue(progress.get(i) >= 5 && progress.get(i) <= 95);
            if (i > 0) {
                assertTrue(progress.get(i) > progress.get(i - 1));
            }
        }
        assertEquals(95, WebsiteModeUpdater.crawlPercent(4, 0));
        assertEquals(5, WebsiteModeUpdater.crawlPercent(0, 0));
    }

    @Test
    public void srcsetAcceptsAnyWhitespaceBeforeDescriptor() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final String html = "<img srcset=\"/a.png\t1x,\n/b.png\n2x\">";
        final List<String> found = urls(WebsiteModeUpdater.discoverMarkupAssets(html, root, root, false));
        assertTrue(found.contains("https://app.example.com/a.png"));
        assertTrue(found.contains("https://app.example.com/b.png"));
        assertEquals(2, found.size());
    }

    @Test
    public void websiteModeKeepsUrlPathAfterReloadByDefault() {
        assertTrue(WebsiteModeUpdater.defaultKeepUrlPathAfterReload(true));
        assertFalse(WebsiteModeUpdater.defaultKeepUrlPathAfterReload(false));
    }

    // ---- Review fixes ----

    @Test
    public void effectiveBaseUrlHonorsOnlySameOriginBase() throws Exception {
        final URL root = new URL("https://app.example.com/");
        assertEquals(root, WebsiteModeUpdater.effectiveBaseUrl("<html><img src=a.png></html>", root, root));
        assertEquals(
            "https://app.example.com/static/",
            WebsiteModeUpdater.effectiveBaseUrl("<head><base href=\"/static/\"></head>", root, root).toString()
        );
        // A commented-out base is ignored, like the browser does.
        assertEquals(
            "https://app.example.com/static/",
            WebsiteModeUpdater.effectiveBaseUrl(
                "<head><!-- <base href=\"/old/\"> --><base href=\"/static/\"></head>",
                root,
                root
            ).toString()
        );
        assertEquals(root, WebsiteModeUpdater.effectiveBaseUrl("<head><!-- <base href=\"/old/\"> --></head>", root, root));
        assertEquals(
            "https://app.example.com/v2/",
            WebsiteModeUpdater.effectiveBaseUrl("<BASE target=_self HREF='https://app.example.com/v2/#x'>", root, root).toString()
        );
        // Another origin (or a scheme downgrade) is ignored: the crawler never fetches from it.
        assertEquals(root, WebsiteModeUpdater.effectiveBaseUrl("<base href=\"https://cdn.evil.com/\">", root, root));
        assertEquals(root, WebsiteModeUpdater.effectiveBaseUrl("<base href=\"http://app.example.com/x/\">", root, root));
        assertEquals(root, WebsiteModeUpdater.effectiveBaseUrl("<base target=_blank>", root, root));
    }

    @Test
    public void downloadResolvesEntryAssetsAgainstBaseHref() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/static/app.js", "export{}", "text/javascript");
        site.put("https://app.example.com/static/logo.png", "PNG", "image/png");
        final String html =
            "<html><head><base href=\"https://app.example.com/static/\"></head>" +
            "<script src=\"app.js\"></script><img src=\"logo.png\"></html>";
        final File dir = tmp.newFolder("base");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        assertTrue(new File(dir, "static/app.js").isFile());
        assertTrue(new File(dir, "static/logo.png").isFile());
        assertFalse(site.requested.contains("https://app.example.com/app.js"));
        // The installed base keeps relative refs resolving to the same bundle paths.
        assertEquals(
            "<html><head><base href=\"/static/\"></head><script src=\"app.js\"></script><img src=\"logo.png\"></html>",
            new String(Files.readAllBytes(new File(dir, "index.html").toPath()), StandardCharsets.UTF_8)
        );
    }

    @Test
    public void downloadRejectsRelativeRequiredRefsUnderCrossOriginBaseHref() throws Exception {
        // The browser would load relative code from the foreign base and absolute code from the live site, never the bundle.
        for (String src : new String[] { "app.js", "/app.js", "//app.example.com/app.js", "https://app.example.com/app.js" }) {
            final FakeSite site = new FakeSite();
            site.put("https://app.example.com/app.js", "export{}", "text/javascript");
            final String html = "<base href=\"https://cdn.evil.com/\"><script src=\"" + src + "\"></script>";
            final IOException error = assertThrows(IOException.class, () ->
                new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
                    html.getBytes(StandardCharsets.UTF_8),
                    new URL("https://app.example.com/"),
                    null,
                    tmp.newFolder()
                )
            );
            assertTrue(error.getMessage(), error.getMessage().contains("cross-origin <base href>"));
            for (String url : site.requested) {
                assertTrue(url, url.startsWith("https://app.example.com/"));
            }
        }
    }

    @Test
    public void downloadKeepsCrossOriginBaseHrefWithoutRequiredCode() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/logo.png", "PNG", "image/png");
        // A foreign base alone is fine when the page has no required code: optional refs are best effort.
        final String html = "<base href=\"https://cdn.evil.com/\"><img src=\"logo.png\"><p>Hello</p>";
        final File dir = tmp.newFolder("evilbase");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        for (String url : site.requested) {
            assertTrue(url, url.startsWith("https://app.example.com/"));
        }
        // Not rewritten: root-relative refs would resolve against the foreign base.
        assertEquals(html, new String(Files.readAllBytes(new File(dir, "index.html").toPath()), StandardCharsets.UTF_8));
        final URL root = new URL("https://app.example.com/");
        assertTrue(WebsiteModeUpdater.hasForeignBase("<base href=\"https://cdn.evil.com/\">", root, root));
        assertTrue(WebsiteModeUpdater.hasForeignBase("<base href=http://app.example.com/>", root, root));
        assertFalse(WebsiteModeUpdater.hasForeignBase("<base href=\"/static/\">", root, root));
        assertFalse(WebsiteModeUpdater.hasForeignBase("<!-- <base href=\"https://cdn.evil.com/\"> -->", root, root));
        assertFalse(WebsiteModeUpdater.hasForeignBase("<base target=_blank>", root, root));
    }

    @Test
    public void downloadChargesBytesOfFailedOptionalTransfers() throws Exception {
        final FakeSite site = new FakeSite();
        site.errors.put("https://app.example.com/a.png", new WebsiteModeUpdater.TransferException("Asset too large", 40));
        site.errors.put("https://app.example.com/b.png", new WebsiteModeUpdater.TransferException("connection reset", 40));
        final byte[] html = "<img src=\"/a.png\"><img src=\"/b.png\">".getBytes(StandardCharsets.UTF_8);
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        updater.maxTotalBytes = html.length + 60;
        final IOException error = assertThrows(IOException.class, () ->
            updater.downloadWebsite(html, new URL("https://app.example.com/"), null, tmp.newFolder("chargefail"))
        );
        assertTrue(error.getMessage().contains("budget"));

        // A rejection that read no body (declared size, network error) charges nothing.
        final FakeSite declared = new FakeSite();
        declared.errors.put("https://app.example.com/a.png", new IOException("Asset too large"));
        declared.errors.put("https://app.example.com/b.png", new WebsiteModeUpdater.TransferException("Asset too large", 0));
        final WebsiteModeUpdater zero = new WebsiteModeUpdater(null, declared, new MemoryStore());
        zero.maxTotalBytes = html.length;
        assertEquals(1, zero.downloadWebsite(html, new URL("https://app.example.com/"), null, tmp.newFolder("chargezero")).fileCount);
    }

    @Test
    public void readLimitedReportsReceivedBytesOnFailure() throws Exception {
        final URL url = new URL("https://app.example.com/a.bin");
        final WebsiteModeUpdater.TransferException tooLarge = assertThrows(WebsiteModeUpdater.TransferException.class, () ->
            WebsiteModeUpdater.readLimited(new java.io.ByteArrayInputStream(new byte[100]), url, 50)
        );
        assertEquals(100L, tooLarge.receivedBytes);
        assertTrue(tooLarge.getMessage().contains("Asset too large"));

        final java.io.InputStream broken = new java.io.InputStream() {
            int served = 0;

            @Override
            public int read() throws IOException {
                if (served >= 30) {
                    throw new IOException("connection reset");
                }
                served++;
                return 1;
            }
        };
        final WebsiteModeUpdater.TransferException reset = assertThrows(WebsiteModeUpdater.TransferException.class, () ->
            WebsiteModeUpdater.readLimited(broken, url, 50)
        );
        assertEquals(30L, reset.receivedBytes);
        assertEquals(3, WebsiteModeUpdater.readLimited(new java.io.ByteArrayInputStream(new byte[3]), url, 50).length);
    }

    @Test
    public void savedPathChecksAreCaseSensitive() throws Exception {
        // Only assets/chunk-a.js exists; the required chunk ./Chunk-A.js is not that file.
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/assets/index.js", "import('./Chunk-A.js')", "text/javascript");
        site.put("https://app.example.com/assets/chunk-a.js", "export{}", "text/javascript");
        final byte[] html = "<script src=\"/assets/index.js\"></script><link rel=modulepreload href=\"/assets/chunk-a.js\">".getBytes(
            StandardCharsets.UTF_8
        );
        final IOException error = assertThrows(IOException.class, () ->
            new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
                html,
                new URL("https://app.example.com/"),
                null,
                tmp.newFolder("case")
            )
        );
        assertTrue(error.getMessage().contains("Chunk-A.js"));

        // An absolute URL whose case differs from every written path is not rewritten into the bundle.
        final FakeSite rewrite = new FakeSite();
        rewrite.put("https://app.example.com/assets/index.js", "const a='https://app.example.com/assets/Logo.png'", "text/javascript");
        rewrite.put("https://app.example.com/assets/logo.png", "PNG", "image/png");
        final File dir = tmp.newFolder("caserewrite");
        new WebsiteModeUpdater(null, rewrite, new MemoryStore()).downloadWebsite(
            "<script src=\"/assets/index.js\"></script><img src=\"/assets/logo.png\">".getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        assertEquals(
            "const a='https://app.example.com/assets/Logo.png'",
            new String(Files.readAllBytes(new File(dir, "assets/index.js").toPath()), StandardCharsets.UTF_8)
        );
    }

    @Test
    public void relativeMediaRefsStayOnTheWebsiteOrigin() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final URL page = new URL("https://app.example.com/docs/page.html");
        assertEquals(
            "<video src=\"https://app.example.com/docs/intro.mp4#t=5\"></video><audio src='https://app.example.com/a.mp3'>" +
                "<video src=\"https://cdn.other.com/v.mp4\"></video><img src=\"logo.png\">",
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(
                "<video src=\"intro.mp4#t=5\"></video><audio src='/a.mp3'>" +
                    "<video src=\"https://cdn.other.com/v.mp4\"></video><img src=\"logo.png\">",
                page,
                root
            )
        );
        // Only rewritten to an HTTPS website origin.
        final URL local = new URL("http://localhost:8080/");
        assertEquals("<video src=\"/a.mp4\">", WebsiteModeUpdater.rewriteAbsoluteAssetUrls("<video src=\"/a.mp4\">", local, local));

        final FakeSite site = new FakeSite();
        final File dir = tmp.newFolder("media");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            "<base href=\"/m/\"><video src=\"intro.webm\"></video>".getBytes(StandardCharsets.UTF_8),
            root,
            null,
            dir
        );
        assertEquals(
            "<base href=\"/m/\"><video src=\"https://app.example.com/m/intro.webm\"></video>",
            new String(Files.readAllBytes(new File(dir, "index.html").toPath()), StandardCharsets.UTF_8)
        );
        assertTrue(site.requested.isEmpty());
    }

    @Test
    public void discoveryFeedsAssetsIncrementally() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final StringBuilder html = new StringBuilder();
        for (int index = 0; index < 50; index++) {
            html.append("<img src=\"/a").append(index).append(".png\">");
        }
        final List<String> seen = new ArrayList<>();
        final IOException stop = assertThrows(IOException.class, () ->
            WebsiteModeUpdater.discoverMarkupAssets(html.toString(), root, root, false, (asset) -> {
                seen.add(asset.url.toString());
                if (seen.size() == 3) {
                    throw new IOException("limit");
                }
            })
        );
        assertEquals("limit", stop.getMessage());
        assertEquals(3, seen.size());

        // Duplicates do not count toward the limit: 1000 unique assets referenced twice still download.
        final FakeSite site = new FakeSite();
        final StringBuilder many = new StringBuilder();
        for (int index = 0; index < 1000; index++) {
            final String path = "/a" + index + ".png";
            many.append("<img src=\"").append(path).append("\"><img src=\"").append(path).append("\">");
            site.put("https://app.example.com" + path, "p", "image/png");
        }
        assertEquals(
            1001,
            new WebsiteModeUpdater(null, site, new MemoryStore())
                .downloadWebsite(many.toString().getBytes(StandardCharsets.UTF_8), root, null, tmp.newFolder("dupes"))
                .fileCount
        );
    }

    @Test
    public void sameOriginUrlKeepsEncodedPathAndQuery() throws Exception {
        final URL root = new URL("https://app.example.com/");
        assertEquals(
            "https://app.example.com/assets/a%20b.js?q=a%26b&x=%2F",
            WebsiteModeUpdater.sameOriginUrl("https://user:pw@app.example.com/assets/a%20b.js?q=a%26b&x=%2F#frag", root, root).toString()
        );
        assertEquals(
            "https://app.example.com:8443/x.css?v=%3D1",
            WebsiteModeUpdater.sameOriginUrl(
                "/x.css?v=%3D1",
                new URL("https://app.example.com:8443/"),
                new URL("https://app.example.com:8443/")
            ).toString()
        );
        assertThrows(IOException.class, () -> WebsiteModeUpdater.localPath(WebsiteModeUpdater.sameOriginUrl("/a%2F..%2Fb.js", root, root)));
    }

    @Test
    public void effectiveBaseUrlAcceptsUnquotedBaseHref() throws Exception {
        final URL root = new URL("https://app.example.com/");
        assertEquals("https://app.example.com/app/", WebsiteModeUpdater.effectiveBaseUrl("<base href=/app/>", root, root).toString());
        assertEquals(
            "https://app.example.com/v2/",
            WebsiteModeUpdater.effectiveBaseUrl("<BASE HREF=https://app.example.com/v2/ target=_self>", root, root).toString()
        );
        // Same-origin rule still applies to the unquoted form.
        assertEquals(root, WebsiteModeUpdater.effectiveBaseUrl("<base href=https://cdn.evil.com/>", root, root));
        assertEquals(root, WebsiteModeUpdater.effectiveBaseUrl("<base href=//cdn.evil.com/x/>", root, root));
        assertEquals(root, WebsiteModeUpdater.effectiveBaseUrl("<base href=http://app.example.com/x/>", root, root));
        assertEquals(root, WebsiteModeUpdater.effectiveBaseUrl("<base href=\"\">", root, root));
    }

    @Test
    public void rewriteAbsoluteAssetUrlsRewritesUnquotedBaseHref() throws Exception {
        final URL root = new URL("https://app.example.com/");
        assertEquals(
            "<base href=/static/>",
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls("<base href=https://app.example.com/static/>", root, root)
        );
        assertEquals(
            "<base href=/static/ target=_self>",
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls("<base href=https://app.example.com/static/ target=_self>", root, root)
        );
        assertEquals(
            "<base href=https://cdn.evil.com/static/>",
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls("<base href=https://cdn.evil.com/static/>", root, root)
        );
    }

    @Test
    public void downloadResolvesEntryAssetsAgainstUnquotedBaseHref() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/static/app.js", "export{}", "text/javascript");
        final String html = "<html><head><base href=https://app.example.com/static/></head><script src=\"app.js\"></script></html>";
        final File dir = tmp.newFolder("unquotedbase");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        assertTrue(new File(dir, "static/app.js").isFile());
        assertFalse(site.requested.contains("https://app.example.com/app.js"));
        assertEquals(
            "<html><head><base href=/static/></head><script src=\"app.js\"></script></html>",
            new String(Files.readAllBytes(new File(dir, "index.html").toPath()), StandardCharsets.UTF_8)
        );
    }

    @Test
    public void sameOriginUrlKeepsRawSpacePathAndUnderscoreHost() throws Exception {
        final URL root = new URL("https://app.example.com/");
        // A raw space is not dropped (toURI() used to throw on it): it is encoded and still maps to the same file.
        final URL spaced = WebsiteModeUpdater.sameOriginUrl("/assets/a b.js?x=1", root, root);
        assertNotNull(spaced);
        assertEquals("https://app.example.com/assets/a%20b.js?x=1", spaced.toString());
        assertEquals("assets/a b.js", WebsiteModeUpdater.localPath(spaced));
        // A host containing '_' keeps its host and explicit port (toURI() returned a null host).
        final URL underscore = new URL("https://my_app.example.com:8443/");
        assertEquals(
            "https://my_app.example.com:8443/x.js?v=%3D1",
            WebsiteModeUpdater.sameOriginUrl("https://u:p@my_app.example.com:8443/x.js?v=%3D1#f", underscore, underscore).toString()
        );
        assertNull(WebsiteModeUpdater.sameOriginUrl("https://other_app.example.com:8443/x.js", underscore, underscore));
        assertNull(WebsiteModeUpdater.sameOriginUrl("https://my_app.example.com/x.js", underscore, underscore));
        // A default explicit port is dropped; traversal hidden behind spaces or encoding is still rejected.
        assertEquals(
            "https://app.example.com/app.js",
            WebsiteModeUpdater.sameOriginUrl("https://app.example.com:443/app.js", root, root).toString()
        );
        assertThrows(IOException.class, () ->
            WebsiteModeUpdater.localPath(WebsiteModeUpdater.sameOriginUrl("/a b/%2e%2e/x.js", root, root))
        );
        assertThrows(IOException.class, () ->
            WebsiteModeUpdater.localPath(WebsiteModeUpdater.sameOriginUrl("/a b/%2F..%2Fx.js", root, root))
        );
    }

    @Test
    public void localPathKeepsMalformedEscapesRaw() throws Exception {
        // Same as iOS removingPercentEncoding: a malformed escape (or non-UTF-8 bytes) keeps the raw segment.
        assertEquals("img/100%.png", WebsiteModeUpdater.localPath(new URL("https://app.example.com/img/100%.png")));
        assertEquals("i18n/%lang%/a.json", WebsiteModeUpdater.localPath(new URL("https://app.example.com/i18n/%lang%/a.json")));
        assertEquals("x/%FF.js", WebsiteModeUpdater.localPath(new URL("https://app.example.com/x/%FF.js")));
        // '+' is not a space in a path; valid escapes in the same segment still decode.
        assertEquals("a+b c.js", WebsiteModeUpdater.localPath(new URL("https://app.example.com/a+b%20c.js")));
        assertEquals("caf\u00e9.js", WebsiteModeUpdater.localPath(new URL("https://app.example.com/caf%C3%A9.js")));
        // Supplementary characters (emoji, a surrogate pair) are kept whole next to an escape, as on iOS.
        assertEquals("\uD83D\uDE00 a.png", WebsiteModeUpdater.percentDecodeOrRaw("\uD83D\uDE00%20a.png"));
        assertEquals("\uD83D\uDE01 a.png", WebsiteModeUpdater.percentDecodeOrRaw("\uD83D\uDE01%20a.png"));
        assertEquals("a \uD83D\uDE00b\u00e9", WebsiteModeUpdater.percentDecodeOrRaw("a%20\uD83D\uDE00b%C3%A9"));
        assertEquals("\uD83D\uDE00 a.png", WebsiteModeUpdater.localPath(new URL("https://app.example.com/\uD83D\uDE00%20a.png")));
        assertEquals("\uD83D\uDE01 a.png", WebsiteModeUpdater.localPath(new URL("https://app.example.com/\uD83D\uDE01%20a.png")));
        assertEquals("\uD83D\uDE00 a.png", WebsiteModeUpdater.localPath(new URL("https://app.example.com/%F0%9F%98%80%20a.png")));
        // The raw fallback still goes through the traversal checks.
        assertThrows(IOException.class, () -> WebsiteModeUpdater.localPath(new URL("https://app.example.com/a/%2e%2e/%zz.js")));
        assertThrows(IOException.class, () -> WebsiteModeUpdater.localPath(new URL("https://app.example.com/%zz/../x.js")));
    }

    // ---- Review follow-ups ----

    @Test
    public void discoversUnquotedAttributeValues() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final String html =
            "<script src=/main.js></script><link rel=stylesheet href=/s.css><img srcset=/a.png\nalt=x>" +
            "<svg><use xlink:href=/sprite.svg#i></use></svg><img src=https://other.com/x.png>" +
            "<script>el.src=foo;var a=b<c&&d.src=e;if (i<n) {\n const src = item.js\n}a<b; var src = logo.png</script>" +
            "<IMG SRC=pic.png>";
        final List<WebsiteModeUpdater.Asset> assets = WebsiteModeUpdater.discoverMarkupAssets(html, root, root, true);
        final List<String> found = urls(assets);
        assertTrue(found.toString(), found.contains("https://app.example.com/main.js"));
        assertTrue(found.contains("https://app.example.com/s.css"));
        assertTrue(found.contains("https://app.example.com/a.png"));
        assertTrue(found.contains("https://app.example.com/sprite.svg"));
        assertTrue(found.contains("https://app.example.com/pic.png"));
        assertFalse(found.contains("https://other.com/x.png"));
        // Script code is not markup.
        assertFalse(found.contains("https://app.example.com/foo;var"));
        assertFalse(found.contains("https://app.example.com/e;"));
        assertFalse(found.contains("https://app.example.com/item.js"));
        assertFalse(found.contains("https://app.example.com/logo.png"));
        assertEquals(5, found.size());
        for (WebsiteModeUpdater.Asset asset : assets) {
            final boolean code = asset.url.getPath().endsWith(".js") || asset.url.getPath().endsWith(".css");
            assertEquals(asset.url.toString(), code, asset.required);
        }
    }

    @Test
    public void downloadSavesAndRewritesUnquotedRefs() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/main.js", "export{}", "text/javascript");
        site.put("https://app.example.com/a.css", "a{}", "text/css");
        final String html = "<script src=https://app.example.com/main.js></script><link rel=stylesheet href=/a.css>";
        final File dir = tmp.newFolder("unquoted");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        assertTrue(new File(dir, "main.js").isFile());
        assertTrue(new File(dir, "a.css").isFile());
        assertEquals(
            "<script src=/main.js></script><link rel=stylesheet href=/a.css>",
            new String(Files.readAllBytes(new File(dir, "index.html").toPath()), StandardCharsets.UTF_8)
        );
        // A missing unquoted script is required.
        final FakeSite missing = new FakeSite();
        assertThrows(IOException.class, () ->
            new WebsiteModeUpdater(null, missing, new MemoryStore()).downloadWebsite(
                "<script src=/main.js></script>".getBytes(StandardCharsets.UTF_8),
                new URL("https://app.example.com/"),
                null,
                tmp.newFolder()
            )
        );
    }

    @Test
    public void redirectedStylesheetAndScriptResolveAgainstTheFinalUrl() throws Exception {
        final FakeSite site = new FakeSite();
        site.redirect(
            "https://app.example.com/style.css",
            "https://app.example.com/theme/main.css",
            "@import \"base.css\";body{background:url(img/bg.png)}i{background:url(/root.png)}",
            "text/css"
        );
        site.put("https://app.example.com/theme/base.css", "b{}", "text/css");
        site.put("https://app.example.com/theme/img/bg.png", "PNG", "image/png");
        site.put("https://app.example.com/root.png", "PNG", "image/png");
        site.redirect("https://app.example.com/app.js", "https://app.example.com/js/app.js", "import('./chunk.js');", "text/javascript");
        site.put("https://app.example.com/js/chunk.js", "export{}", "text/javascript");
        final String html = "<link rel=stylesheet href=\"/style.css\"><script src=\"/app.js\"></script>";
        final File dir = tmp.newFolder("redirected");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        // Dependencies are saved where the browser requests them on the website...
        assertTrue(new File(dir, "theme/base.css").isFile());
        assertTrue(new File(dir, "theme/img/bg.png").isFile());
        assertTrue(new File(dir, "js/chunk.js").isFile());
        assertFalse(site.requested.contains("https://app.example.com/img/bg.png"));
        // ...and the relocated files point at them root-relative, since they are saved under the requested path.
        assertEquals(
            "@import \"/theme/base.css\";body{background:url(/theme/img/bg.png)}i{background:url(/root.png)}",
            new String(Files.readAllBytes(new File(dir, "style.css").toPath()), StandardCharsets.UTF_8)
        );
        assertEquals("import('/js/chunk.js');", new String(Files.readAllBytes(new File(dir, "app.js").toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void redirectedStylesheetMapsDownloadBaseBackToTheSitePath() throws Exception {
        final FakeSite site = new FakeSite();
        site.redirect(
            "https://cdn.example.com/v1/style.css?t=1",
            "https://cdn.example.com/v1/theme/main.css?t=1",
            "a{background:url(bg.png)}",
            "text/css"
        );
        site.put("https://cdn.example.com/v1/theme/bg.png?t=1", "PNG", "image/png");
        final File dir = tmp.newFolder("redirectedcdn");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            "<link rel=stylesheet href=\"/style.css\">".getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            new URL("https://cdn.example.com/v1?t=1"),
            dir
        );
        assertTrue(new File(dir, "theme/bg.png").isFile());
        assertEquals(
            "a{background:url(/theme/bg.png)}",
            new String(Files.readAllBytes(new File(dir, "style.css").toPath()), StandardCharsets.UTF_8)
        );

        final URL page = new URL("https://app.example.com/style.css");
        final URL base = new URL("https://cdn.example.com/v1?t=1");
        final URL transport = WebsiteModeUpdater.rebase(page, base);
        assertEquals(page, WebsiteModeUpdater.siteUrlForResponse(page, transport, null, base));
        assertEquals(page, WebsiteModeUpdater.siteUrlForResponse(page, transport, transport, base));
        assertEquals(
            "https://app.example.com/a/b.css?x=2",
            WebsiteModeUpdater.siteUrlForResponse(page, transport, new URL("https://cdn.example.com/v1/a/b.css?t=1&x=2"), base).toString()
        );
        // Outside the download base (or another origin): the requested site URL is kept.
        assertEquals(page, WebsiteModeUpdater.siteUrlForResponse(page, transport, new URL("https://cdn.example.com/v2/a.css"), base));
        assertEquals(page, WebsiteModeUpdater.siteUrlForResponse(page, transport, new URL("https://evil.example.com/v1/a.css"), base));
        assertEquals(
            "https://app.example.com/theme/a.css",
            WebsiteModeUpdater.siteUrlForResponse(page, page, new URL("https://app.example.com/theme/a.css"), null).toString()
        );
    }

    @Test
    public void fetchesAreLimitedToTheRemainingBudget() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/a.png", "0123456789", "image/png");
        site.put("https://app.example.com/b.png", "01234", "image/png");
        final byte[] html = "<img src=\"/a.png\"><img src=\"/b.png\">".getBytes(StandardCharsets.UTF_8);
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        updater.maxAssetBytes = 30;
        updater.maxTotalBytes = html.length + 25;
        updater.downloadWebsite(html, new URL("https://app.example.com/"), null, tmp.newFolder("limits"));
        // The per-file cap while the budget is larger, then what the budget has left.
        assertEquals(Long.valueOf(25), site.limits.get("https://app.example.com/a.png"));
        assertEquals(Long.valueOf(15), site.limits.get("https://app.example.com/b.png"));
    }

    @Test
    public void bodyOverTheRemainingBudgetFailsWithoutBeingBuffered() throws Exception {
        final byte[] html = "<img src=\"/a.png\"><img src=\"/b.png\">".getBytes(StandardCharsets.UTF_8);
        // Declared size over the remaining budget: rejected before reading, and the crawl is over budget.
        final FakeSite declared = new FakeSite();
        declared.put("https://app.example.com/a.png", "0123456789", "image/png");
        declared.errors.put("https://app.example.com/b.png", new WebsiteModeUpdater.TransferException("Asset too large", 0, true));
        final WebsiteModeUpdater budget = new WebsiteModeUpdater(null, declared, new MemoryStore());
        budget.maxTotalBytes = html.length + 20;
        final IOException error = assertThrows(IOException.class, () ->
            budget.downloadWebsite(html, new URL("https://app.example.com/"), null, tmp.newFolder("overbudget"))
        );
        assertTrue(error.getMessage(), error.getMessage().contains("budget"));

        // Over the per-file cap only (budget left): an optional asset is still skipped.
        final FakeSite perFile = new FakeSite();
        perFile.put("https://app.example.com/a.png", "0123456789", "image/png");
        perFile.errors.put("https://app.example.com/b.png", new WebsiteModeUpdater.TransferException("Asset too large", 0, true));
        final WebsiteModeUpdater skip = new WebsiteModeUpdater(null, perFile, new MemoryStore());
        skip.maxAssetBytes = 20;
        assertEquals(2, skip.downloadWebsite(html, new URL("https://app.example.com/"), null, tmp.newFolder("perfile")).fileCount);
    }

    @Test
    public void okHttpFetcherEnforcesLimitAndReportsFinalUrl() throws Exception {
        DownloadService.setHttpsOnly(false);
        try (okhttp3.mockwebserver.MockWebServer server = new okhttp3.mockwebserver.MockWebServer()) {
            server.setDispatcher(
                new okhttp3.mockwebserver.Dispatcher() {
                    @Override
                    public okhttp3.mockwebserver.MockResponse dispatch(okhttp3.mockwebserver.RecordedRequest request) {
                        switch (request.getPath()) {
                            case "/style.css":
                                return new okhttp3.mockwebserver.MockResponse()
                                    .setResponseCode(302)
                                    .setHeader("Location", "/theme/main.css");
                            case "/theme/main.css":
                                return new okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "text/css").setBody("a{}");
                            case "/declared.png":
                                return new okhttp3.mockwebserver.MockResponse().setBody(new String(new char[100]));
                            case "/chunked.png":
                                return new okhttp3.mockwebserver.MockResponse().setChunkedBody(new String(new char[100]), 10);
                            default:
                                return new okhttp3.mockwebserver.MockResponse().setResponseCode(404);
                        }
                    }
                }
            );
            server.start();
            final WebsiteModeUpdater.Fetcher fetcher = WebsiteModeUpdater.okHttpFetcher();
            final WebsiteModeUpdater.FetchResponse css = fetcher.fetch(server.url("/style.css").url(), true, 50);
            assertEquals("a{}", new String(css.data, StandardCharsets.UTF_8));
            assertEquals(server.url("/theme/main.css").url().toString(), css.finalUrl.toString());

            final WebsiteModeUpdater.TransferException declared = assertThrows(WebsiteModeUpdater.TransferException.class, () ->
                fetcher.fetch(server.url("/declared.png").url(), true, 50)
            );
            assertTrue(declared.tooLarge);
            assertEquals(0L, declared.receivedBytes);
            assertEquals(100, fetcher.fetch(server.url("/declared.png").url(), true, 100).data.length);

            final WebsiteModeUpdater.TransferException chunked = assertThrows(WebsiteModeUpdater.TransferException.class, () ->
                fetcher.fetch(server.url("/chunked.png").url(), true, 50)
            );
            assertTrue(chunked.tooLarge);
            assertTrue(chunked.receivedBytes > 50 && chunked.receivedBytes <= 100);
        } finally {
            DownloadService.setHttpsOnly(true);
        }
    }

    @Test
    public void readLimitedMarksOnlyOversizeBodiesTooLarge() throws Exception {
        final URL url = new URL("https://app.example.com/a.bin");
        assertTrue(
            assertThrows(WebsiteModeUpdater.TransferException.class, () ->
                WebsiteModeUpdater.readLimited(new java.io.ByteArrayInputStream(new byte[100]), url, 50)
            ).tooLarge
        );
        assertFalse(new WebsiteModeUpdater.TransferException("connection reset", 10).tooLarge);
    }

    @Test
    public void cancellationStopsTheCrawlBeforeTheNextFetch() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/a.png", "A", "image/png");
        site.put("https://app.example.com/b.png", "B", "image/png");
        site.put("https://app.example.com/c.png", "C", "image/png");
        final byte[] html = "<img src=\"/a.png\"><img src=\"/b.png\"><img src=\"/c.png\">".getBytes(StandardCharsets.UTF_8);
        final WebsiteModeUpdater updater = new WebsiteModeUpdater(null, site, new MemoryStore());
        final List<Integer> progress = new ArrayList<>();
        site.requested.clear();
        // Cancelled once the first asset was fetched: no further fetch and no further progress.
        assertThrows(WebsiteModeUpdater.CancelledException.class, () ->
            updater.downloadWebsite(
                html,
                new URL("https://app.example.com/"),
                null,
                tmp.newFolder("cancel"),
                progress::add,
                () -> !site.requested.isEmpty()
            )
        );
        assertEquals(Collections.singletonList("https://app.example.com/a.png"), site.requested);
        assertEquals(1, progress.size());

        // Cancelled from the progress callback: the fetch that follows it does not start.
        final FakeSite during = new FakeSite();
        final boolean[] cancelled = { false };
        assertThrows(WebsiteModeUpdater.CancelledException.class, () ->
            new WebsiteModeUpdater(null, during, new MemoryStore()).downloadWebsite(
                html,
                new URL("https://app.example.com/"),
                null,
                tmp.newFolder("canceldirect"),
                (percent) -> cancelled[0] = true,
                () -> cancelled[0]
            )
        );
        assertTrue(during.requested.isEmpty());

        // Cancelled before anything: not even the entry is fetched.
        final FakeSite entry = new FakeSite();
        assertThrows(WebsiteModeUpdater.CancelledException.class, () ->
            new WebsiteModeUpdater(null, entry, new MemoryStore()).fetchEntryHtml(new URL("https://app.example.com/"), null, () -> true)
        );
        assertTrue(entry.requested.isEmpty());

        // No check (null) or a check that stays false: the crawl completes as before.
        assertEquals(
            4,
            new WebsiteModeUpdater(null, site, new MemoryStore())
                .downloadWebsite(html, new URL("https://app.example.com/"), null, tmp.newFolder("nocancel"), null, () -> false)
                .fileCount
        );
    }

    // ---- Review round: tokenizer parity, relocated entries/pages, installed-bytes version ----

    @Test
    public void unquotedAttributeValuesKeepEqualsAndQuotesAfterTheFirstCharacter() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final List<String> found = urls(
            WebsiteModeUpdater.discoverMarkupAssets(
                "<script src=/main.js?rev=42></script><img alt=a=b src=/c.png?x=1&y=2><link rel=stylesheet href=/s.css?v=1>",
                root,
                root,
                true
            )
        );
        assertTrue(found.toString(), found.contains("https://app.example.com/main.js?rev=42"));
        assertTrue(found.toString(), found.contains("https://app.example.com/c.png?x=1&y=2"));
        assertTrue(found.toString(), found.contains("https://app.example.com/s.css?v=1"));
        assertFalse(found.contains("https://app.example.com/main.js?rev"));
        assertEquals(3, found.size());

        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/main.js?rev=42", "export{}", "text/javascript");
        final File dir = tmp.newFolder("unquotedequals");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            "<script src=https://app.example.com/main.js?rev=42></script>".getBytes(StandardCharsets.UTF_8),
            root,
            null,
            dir
        );
        assertTrue(site.requested.contains("https://app.example.com/main.js?rev=42"));
        assertEquals(
            "<script src=/main.js?rev=42></script>",
            new String(Files.readAllBytes(new File(dir, "index.html").toPath()), StandardCharsets.UTF_8)
        );
    }

    @Test
    public void entryRedirectWithinTheSameDirectoryIsAcceptedOtherwiseRejected() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final FakeSite same = new FakeSite();
        same.redirect("https://app.example.com/", "https://app.example.com/index.html", "<p>hi</p>", "text/html");
        assertEquals(
            "<p>hi</p>",
            new String(new WebsiteModeUpdater(null, same, new MemoryStore()).fetchEntryHtml(root, null), StandardCharsets.UTF_8)
        );

        final FakeSite moved = new FakeSite();
        moved.redirect("https://app.example.com/", "https://app.example.com/release/index.html", "<p>hi</p>", "text/html");
        final IOException error = assertThrows(IOException.class, () ->
            new WebsiteModeUpdater(null, moved, new MemoryStore()).fetchEntryHtml(root, null)
        );
        assertTrue(error.getMessage(), error.getMessage().contains("another directory"));

        // With download_base_url the transport URLs are compared.
        final URL base = new URL("https://cdn.example.com/v1?t=1");
        final FakeSite cdn = new FakeSite();
        cdn.redirect("https://cdn.example.com/v1/?t=1", "https://cdn.example.com/v1/index.html?t=1", "<p>cdn</p>", "text/html");
        assertEquals(
            "<p>cdn</p>",
            new String(new WebsiteModeUpdater(null, cdn, new MemoryStore()).fetchEntryHtml(root, base), StandardCharsets.UTF_8)
        );
        final FakeSite cdnMoved = new FakeSite();
        cdnMoved.redirect("https://cdn.example.com/v1/?t=1", "https://cdn.example.com/v2/index.html?t=1", "<p>cdn</p>", "text/html");
        assertThrows(IOException.class, () -> new WebsiteModeUpdater(null, cdnMoved, new MemoryStore()).fetchEntryHtml(root, base));

        assertTrue(WebsiteModeUpdater.isSameDirectory(root, null));
        assertTrue(WebsiteModeUpdater.isSameDirectory(new URL("https://app.example.com"), new URL("https://app.example.com/?a=1")));
        assertTrue(WebsiteModeUpdater.isSameDirectory(new URL("https://app.example.com/index.html"), root));
        assertFalse(WebsiteModeUpdater.isSameDirectory(root, new URL("https://app.example.com/app/")));
        assertFalse(WebsiteModeUpdater.isSameDirectory(root, new URL("https://other.example.com/")));
    }

    @Test
    public void versionRecordsHashTheInstalledBytes() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final byte[] html = "<script src=\"https://app.example.com/main.js\"></script>".getBytes(StandardCharsets.UTF_8);
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/main.js", "import('https://app.example.com/chunk.js')", "text/javascript");
        site.put("https://app.example.com/chunk.js", "export{}", "text/javascript");
        final File dir = tmp.newFolder("installed");
        final WebsiteModeUpdater.WebsiteDownloadResult result = new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html,
            root,
            null,
            dir
        );
        final byte[] installedHtml = Files.readAllBytes(new File(dir, "index.html").toPath());
        final byte[] installedJs = Files.readAllBytes(new File(dir, "main.js").toPath());
        assertEquals("<script src=\"/main.js\"></script>", new String(installedHtml, StandardCharsets.UTF_8));
        assertEquals("import('/chunk.js')", new String(installedJs, StandardCharsets.UTF_8));
        assertEquals(
            Arrays.asList(
                WebsiteModeUpdater.fileRecord("chunk.js", WebsiteModeUpdater.sha256Hex("export{}".getBytes(StandardCharsets.UTF_8))),
                WebsiteModeUpdater.fileRecord("index.html", WebsiteModeUpdater.sha256Hex(installedHtml)),
                WebsiteModeUpdater.fileRecord("main.js", WebsiteModeUpdater.sha256Hex(installedJs))
            ),
            result.fileDigests
        );
        // An identical crawl produces the same records, so the same version.
        final WebsiteModeUpdater.WebsiteDownloadResult again = new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html,
            root,
            null,
            tmp.newFolder("installedagain")
        );
        assertEquals(result.fileDigests, again.fileDigests);
        assertEquals(
            WebsiteModeUpdater.versionForWebsite(root, html, result.fileDigests),
            WebsiteModeUpdater.versionForWebsite(root, html, again.fileDigests)
        );
    }

    @Test
    public void baseHrefIsReadFromTheRealHrefAttribute() throws Exception {
        final URL root = new URL("https://app.example.com/");
        assertEquals(
            "https://app.example.com/static/",
            WebsiteModeUpdater.effectiveBaseUrl("<base data-href=\"https://cdn.evil.com/\" href=\"/static/\">", root, root).toString()
        );
        assertEquals(root, WebsiteModeUpdater.effectiveBaseUrl("<base data-href=\"/static/\">", root, root));
        assertFalse(WebsiteModeUpdater.hasForeignBase("<base data-href=\"https://cdn.evil.com/\" href=\"/\">", root, root));
        assertFalse(WebsiteModeUpdater.hasForeignBase("<base data-href=https://cdn.evil.com/ href=/>", root, root));
        assertTrue(WebsiteModeUpdater.hasForeignBase("<base data-href=\"/\" href=\"https://cdn.evil.com/\">", root, root));
        assertTrue(WebsiteModeUpdater.hasForeignBase("<base target=_blank href=https://cdn.evil.com/>", root, root));
        assertTrue(WebsiteModeUpdater.hasForeignBase("<base href='https://cdn.evil.com/'>", root, root));
        assertEquals(
            "<base data-href=\"https://app.example.com/x/\" href=\"/static/\">",
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(
                "<base data-href=\"https://app.example.com/x/\" href=\"https://app.example.com/static/\">",
                root,
                root
            )
        );
    }

    @Test
    public void htmlCommentsEndAtTheFirstDashDashGreaterOrDashDashBangGreater() {
        assertEquals("a b", WebsiteModeUpdater.stripHtmlComments("a<!-- x --!>b"));
        assertEquals(
            " <script src=\"/y.js\"></script>",
            WebsiteModeUpdater.stripHtmlComments("<!-- <script src=\"/x.js\"></script> --!><script src=\"/y.js\"></script>")
        );
        // Whichever comes first ends it.
        assertEquals("  b -->c", WebsiteModeUpdater.stripHtmlComments("<!-- a --!> b -->c"));
        assertEquals("  b --!>c", WebsiteModeUpdater.stripHtmlComments("<!-- a --> b --!>c"));
        assertEquals(" b", WebsiteModeUpdater.stripHtmlComments("<!----!>b"));
        // "--!" without ">" does not end it; unterminated runs to the end.
        assertEquals("a c", WebsiteModeUpdater.stripHtmlComments("a<!-- --!x -->c"));
        assertEquals("a ", WebsiteModeUpdater.stripHtmlComments("a<!-- --! <script src=\"/x.js\">"));
    }

    @Test
    public void redirectedLinkedPageResolvesAgainstItsFinalUrl() throws Exception {
        final FakeSite site = new FakeSite();
        site.redirect(
            "https://app.example.com/docs.html",
            "https://app.example.com/guide/docs.html",
            "<link rel=stylesheet href=\"style.css\"><img src=\"img/a.png\"><img src=\"/root.png\">",
            "text/html"
        );
        site.put("https://app.example.com/guide/style.css", "a{}", "text/css");
        site.put("https://app.example.com/guide/img/a.png", "PNG", "image/png");
        site.put("https://app.example.com/root.png", "PNG", "image/png");
        site.put("https://app.example.com/plain.html", "<img src=\"img/b.png\">", "text/html");
        site.put("https://app.example.com/img/b.png", "PNG", "image/png");
        final File dir = tmp.newFolder("redirectedpage");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            "<a href=\"docs.html\">Docs</a><a href=\"plain.html\">Plain</a>".getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        assertTrue(new File(dir, "guide/style.css").isFile());
        assertTrue(new File(dir, "guide/img/a.png").isFile());
        assertFalse(site.requested.contains("https://app.example.com/style.css"));
        // Saved under the linked path, with relative refs made root-relative for that location.
        assertEquals(
            "<link rel=stylesheet href=\"/guide/style.css\"><img src=\"/guide/img/a.png\"><img src=\"/root.png\">",
            new String(Files.readAllBytes(new File(dir, "docs.html").toPath()), StandardCharsets.UTF_8)
        );
        // A page that was not redirected is left as served.
        assertTrue(new File(dir, "img/b.png").isFile());
        assertEquals(
            "<img src=\"img/b.png\">",
            new String(Files.readAllBytes(new File(dir, "plain.html").toPath()), StandardCharsets.UTF_8)
        );
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void decodesHtmlCharacterReferencesOfAttributeValues() {
        assertEquals("/a.js?v=1&lang=en", WebsiteModeUpdater.decodeHtmlAttribute("/a.js?v=1&amp;lang=en"));
        assertEquals("&&&&", WebsiteModeUpdater.decodeHtmlAttribute("&#38;&#x26;&#X26&AMP;"));
        assertEquals("<>\"'\"", WebsiteModeUpdater.decodeHtmlAttribute("&lt;&gt;&quot;&apos;&QUOT;"));
        assertEquals("é1", WebsiteModeUpdater.decodeHtmlAttribute("&#233;1"));
        // Named references need their ";", unknown ones and lone "&" are kept.
        assertEquals("a&amp b&nbsp;c&d&#;&#x;", WebsiteModeUpdater.decodeHtmlAttribute("a&amp b&nbsp;c&d&#;&#x;"));
        assertEquals("���", WebsiteModeUpdater.decodeHtmlAttribute("&#0;&#x110000;&#xD800;"));
        assertEquals("�", WebsiteModeUpdater.decodeHtmlAttribute("&#99999999999999999999;"));
        assertEquals("&amp;&quot;&#39;&lt;&gt;", WebsiteModeUpdater.escapeHtmlAttribute("&\"'<>"));
    }

    @Test
    public void htmlAttributeUrlsAreFetchedDecodedButCssUrlsAreNot() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/main.js?v=1&lang=en", "console.log(1)", "text/javascript");
        site.put("https://app.example.com/s.css?a=1&b=2", "a{}", "text/css");
        site.put("https://app.example.com/abs.js?v=1&x=2", "1", "text/javascript");
        site.put("https://app.example.com/a.png?x=1&y=2", "PNG", "image/png");
        site.put("https://app.example.com/b.png", "PNG", "image/png");
        site.put("https://app.example.com/bg.png?a=1&amp;b=2", "PNG", "image/png");
        site.put("https://app.example.com/p.html?q=1&r=2", "<p>page</p>", "text/html");
        final String html =
            "<script src=\"/main.js?v=1&amp;lang=en\"></script><link rel=stylesheet href=/s.css?a=1&#38;b=2>" +
            "<script src='https://app.example.com/abs.js?v=1&#x26;x=2'></script>" +
            "<img srcset=\"/a.png?x=1&amp;y=2 1x, /b.png 2x\"><a href=\"/p.html?q=1&amp;r=2\">p</a>" +
            "<style>body{background:url(/bg.png?a=1&amp;b=2)}</style>";
        final File dir = tmp.newFolder("entities");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        for (String url : site.requested) {
            assertFalse(url, url.contains("&amp;") && !url.contains("bg.png"));
        }
        assertTrue(site.requested.contains("https://app.example.com/main.js?v=1&lang=en"));
        assertTrue(site.requested.contains("https://app.example.com/a.png?x=1&y=2"));
        assertTrue(site.requested.contains("https://app.example.com/p.html?q=1&r=2"));
        // CSS url() is CSS, not an attribute value: the reference is used as written.
        assertTrue(site.requested.contains("https://app.example.com/bg.png?a=1&amp;b=2"));
        // A rewritten attribute value is written back escaped, so it still reads as the same URL.
        assertTrue(read(new File(dir, "index.html")).contains("<script src='/abs.js?v=1&amp;x=2'></script>"));
        assertEquals(
            "<img src=\"/i.png?a=1&amp;b=2\">",
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(
                "<img src=\"https://app.example.com/i.png?a=1&#38;b=2\">",
                new URL("https://app.example.com/"),
                new URL("https://app.example.com/"),
                (u) -> true,
                false,
                true
            )
        );
        // Without the html flag (CSS) the value is not decoded.
        assertEquals(
            "a{background:url(/bg.png?a=1&amp;b=2)}",
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(
                "a{background:url(https://app.example.com/bg.png?a=1&amp;b=2)}",
                new URL("https://app.example.com/"),
                new URL("https://app.example.com/"),
                (u) -> true,
                false,
                false
            )
        );
        assertEquals(
            "https://app.example.com/v2/?a=1&b=2",
            WebsiteModeUpdater.effectiveBaseUrl(
                "<base href=\"/v2/?a=1&amp;b=2\">",
                new URL("https://app.example.com/"),
                new URL("https://app.example.com/")
            ).toString()
        );
    }

    @Test
    public void reusedInstalledPathRequiresTheSameRedirectDirectory() throws Exception {
        final FakeSite conflict = new FakeSite();
        conflict.redirect(
            "https://app.example.com/style.css?v=1",
            "https://app.example.com/a/style.css",
            "b{background:url(./logo.png)}",
            "text/css"
        );
        conflict.redirect(
            "https://app.example.com/style.css?v=2",
            "https://app.example.com/b/style.css",
            "b{background:url(./logo.png)}",
            "text/css"
        );
        conflict.put("https://app.example.com/a/logo.png", "A", "image/png");
        conflict.put("https://app.example.com/b/logo.png", "B", "image/png");
        final IOException error = assertThrows(IOException.class, () ->
            new WebsiteModeUpdater(null, conflict, new MemoryStore()).downloadWebsite(
                "<link rel=stylesheet href=\"/style.css?v=1\"><link rel=stylesheet href=\"/style.css?v=2\">".getBytes(
                    StandardCharsets.UTF_8
                ),
                new URL("https://app.example.com/"),
                null,
                tmp.newFolder("redirectconflict")
            )
        );
        assertTrue(error.getMessage(), error.getMessage().startsWith("Redirect conflict: /style.css is installed as style.css"));

        // Query variants served from the same directory (redirected or not) reuse the installed file.
        final FakeSite same = new FakeSite();
        same.put("https://app.example.com/style.css?v=1", "b{background:url(./logo.png)}", "text/css");
        same.redirect(
            "https://app.example.com/style.css?v=2",
            "https://app.example.com/style.css",
            "b{background:url(./logo.png)}",
            "text/css"
        );
        same.put("https://app.example.com/logo.png", "L", "image/png");
        final File dir = tmp.newFolder("redirectsame");
        final WebsiteModeUpdater.WebsiteDownloadResult result = new WebsiteModeUpdater(null, same, new MemoryStore()).downloadWebsite(
            "<link rel=stylesheet href=\"/style.css?v=1\"><link rel=stylesheet href=\"/style.css?v=2\">".getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        assertEquals(3, result.fileCount);
        assertEquals("b{background:url(./logo.png)}", read(new File(dir, "style.css")));

        // A non-parsed file (image) has no relative refs: its redirect directory does not matter.
        final FakeSite image = new FakeSite();
        image.redirect("https://app.example.com/i.png?v=1", "https://app.example.com/a/i.png", "PNG", "image/png");
        image.redirect("https://app.example.com/i.png?v=2", "https://app.example.com/b/i.png", "PNG", "image/png");
        new WebsiteModeUpdater(null, image, new MemoryStore()).downloadWebsite(
            "<img src=\"/i.png?v=1\"><img src=\"/i.png?v=2\">".getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            tmp.newFolder("redirectimage")
        );
    }

    private static String sri(String algorithm, byte[] data) throws Exception {
        return (
            algorithm.toLowerCase(java.util.Locale.ROOT).replace("-", "") +
            "-" +
            java.util.Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance(algorithm).digest(data))
        );
    }

    @Test
    public void integrityIsRecomputedForRewrittenFilesAndKeptOtherwise() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/app.js", "import(\"https://app.example.com/chunk.js\");", "text/javascript");
        site.put("https://app.example.com/chunk.js", "export{}", "text/javascript");
        site.put("https://app.example.com/plain.css", "a{}", "text/css");
        site.put("https://app.example.com/theme.css", "a{background:url(https://app.example.com/bg.png)}", "text/css");
        site.put("https://app.example.com/bg.png", "PNG", "image/png");
        final String html =
            "<script type=module src=\"https://app.example.com/app.js\" integrity=\"sha384-OLD\" crossorigin></script>" +
            "<link rel=stylesheet href=\"/plain.css\" integrity=\"sha256-KEEP\">" +
            "<link integrity='sha256-a sha512-b' rel=stylesheet href=/theme.css>" +
            "<link rel=modulepreload href=\"/app.js\" integrity=\"md5-x\">";
        final File dir = tmp.newFolder("sri");
        final WebsiteModeUpdater.WebsiteDownloadResult result = new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        final byte[] app = Files.readAllBytes(new File(dir, "app.js").toPath());
        final byte[] theme = Files.readAllBytes(new File(dir, "theme.css").toPath());
        assertEquals("import(\"/chunk.js\");", new String(app, StandardCharsets.UTF_8));
        assertEquals("a{background:url(/bg.png)}", new String(theme, StandardCharsets.UTF_8));
        final String installed = read(new File(dir, "index.html"));
        assertEquals(
            "<script type=module src=\"/app.js\" integrity=\"" +
                sri("SHA-384", app) +
                "\" crossorigin></script>" +
                "<link rel=stylesheet href=\"/plain.css\" integrity=\"sha256-KEEP\">" +
                "<link integrity='" +
                sri("SHA-512", theme) +
                "' rel=stylesheet href=/theme.css>" +
                "<link rel=modulepreload href=\"/app.js\" integrity=\"md5-x\">",
            installed
        );
        // The version records hash the installed index.html, integrity included.
        assertTrue(
            result.fileDigests.contains(
                WebsiteModeUpdater.fileRecord("index.html", WebsiteModeUpdater.sha256Hex(installed.getBytes(StandardCharsets.UTF_8)))
            )
        );
        assertEquals("AAEC", WebsiteModeUpdater.base64(new byte[] { 0, 1, 2 }));
        assertEquals("AAE=", WebsiteModeUpdater.base64(new byte[] { 0, 1 }));
        assertEquals("AA==", WebsiteModeUpdater.base64(new byte[] { 0 }));
        assertEquals("", WebsiteModeUpdater.base64(new byte[0]));
    }

    @Test
    public void integrityOfAnUnchangedFileReferencedBeforeItIsCrawledIsKept() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/a.js", "1", "text/javascript");
        final String html = "<script src=\"/a.js\" integrity=\"sha384-ORIGINAL\"></script>";
        final File dir = tmp.newFolder("srikeep");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        assertEquals(html, read(new File(dir, "index.html")));
    }

    @Test
    public void integrityIsOnlyUpdatedInRealStartTags() throws Exception {
        final URL root = new URL("https://app.example.com/");
        final String html =
            "<textarea><script src=\"/app.js\" integrity=\"sha384-OLD\"></script></textarea>" +
            "<!-- <link rel=stylesheet href=\"/app.css\" integrity=\"sha384-OLD\"> -->" +
            "<script>var s='<script src=\"/app.js\" integrity=\"sha384-OLD\">';</script>" +
            "<p>&lt;script src=/app.js integrity=sha384-OLD&gt;</p>" +
            "<script src=\"/app.js\" integrity=\"sha384-OLD\"></script>" +
            "<link href=/app.css rel=stylesheet integrity=sha256-OLD>";
        final String updated = WebsiteModeUpdater.updateSubresourceIntegrity(
            html,
            root,
            root,
            (url, algorithm) -> algorithm + "-NEW" + url.getPath()
        );
        assertEquals(
            "<textarea><script src=\"/app.js\" integrity=\"sha384-OLD\"></script></textarea>" +
                "<!-- <link rel=stylesheet href=\"/app.css\" integrity=\"sha384-OLD\"> -->" +
                "<script>var s='<script src=\"/app.js\" integrity=\"sha384-OLD\">';</script>" +
                "<p>&lt;script src=/app.js integrity=sha384-OLD&gt;</p>" +
                "<script src=\"/app.js\" integrity=\"sha384-NEW/app.js\"></script>" +
                "<link href=/app.css rel=stylesheet integrity=sha256-NEW/app.css>",
            updated
        );
        final List<int[]> tags = WebsiteModeUpdater.htmlStartTagRanges(
            "<a><!-- <b> --><textarea><i></textarea></x><!doctype html><p class='>'>"
        );
        final List<String> names = new ArrayList<>();
        for (int[] tag : tags) {
            names.add("<a><!-- <b> --><textarea><i></textarea></x><!doctype html><p class='>'>".substring(tag[0], tag[1]));
        }
        assertEquals(Arrays.asList("<a>", "<textarea>", "<p class='>'>"), names);
    }

    @Test
    public void fileDigestStreamsTheFile() throws Exception {
        final File file = tmp.newFile("digest.bin");
        final byte[] data = new byte[200 * 1024 + 7];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i * 31);
        }
        Files.write(file.toPath(), data);
        for (String algorithm : new String[] { "sha256", "sha384", "sha512" }) {
            assertTrue(
                Arrays.equals(
                    java.security.MessageDigest.getInstance("SHA-" + algorithm.substring(3)).digest(data),
                    WebsiteModeUpdater.fileDigest(file, algorithm)
                )
            );
        }
        assertEquals("sha512", WebsiteModeUpdater.strongestIntegrityAlgorithm("sha256-a  SHA512-b sha384-c"));
        assertNull(WebsiteModeUpdater.strongestIntegrityAlgorithm("md5-a"));
    }

    @Test
    public void unquotedStyleAttributeKeepsItsDeclarationsAfterRewrite() throws Exception {
        final URL root = new URL("https://app.example.com/");
        // The decoded space must not end the unquoted value once written back.
        assertEquals(
            "<div style=background:&#32;url(/a.png)></div><p style=\"background: url(/b.png)\">",
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(
                "<div style=background:&#32;url(https://app.example.com/a.png)></div>" +
                    "<p style=\"background:&#32;url(https://app.example.com/b.png)\">",
                root,
                root,
                (u) -> true,
                false,
                true
            )
        );
        assertEquals("a&#32;b&#9;c&#61;d&#96;&amp;", WebsiteModeUpdater.escapeHtmlAttribute("a b\tc=d`&", true));
        assertEquals("a b\tc=d`&amp;", WebsiteModeUpdater.escapeHtmlAttribute("a b\tc=d`&", false));
    }

    @Test
    public void styleAttributeCssIsDecodedButStyleElementsAreNot() throws Exception {
        final FakeSite site = new FakeSite();
        site.put("https://app.example.com/hero.png?v=1&theme=dark", "PNG", "image/png");
        site.put("https://app.example.com/abs.png?a=1&b=2", "PNG", "image/png");
        site.put("https://app.example.com/bg.png?a=1&amp;b=2", "PNG", "image/png");
        final String html =
            "<div style=\"background:url(/hero.png?v=1&amp;theme=dark)\"></div>" +
            "<i style='background:url(https://app.example.com/abs.png?a=1&amp;b=2)'></i>" +
            "<style>body{background:url(/bg.png?a=1&amp;b=2)}</style>";
        final File dir = tmp.newFolder("styleattr");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            html.getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        assertTrue(site.requested.contains("https://app.example.com/hero.png?v=1&theme=dark"));
        assertTrue(site.requested.contains("https://app.example.com/abs.png?a=1&b=2"));
        assertFalse(site.requested.contains("https://app.example.com/hero.png?v=1&amp;theme=dark"));
        assertTrue(site.requested.contains("https://app.example.com/bg.png?a=1&amp;b=2"));
        assertEquals(
            "<div style=\"background:url(/hero.png?v=1&amp;theme=dark)\"></div>" +
                "<i style='background:url(/abs.png?a=1&amp;b=2)'></i>" +
                "<style>body{background:url(/bg.png?a=1&amp;b=2)}</style>",
            read(new File(dir, "index.html"))
        );
        final URL root = new URL("https://app.example.com/");
        assertEquals(
            "<style>a{background:url(/x.png?a=1&amp;b=2)}</style><p style=\"background:url(/y.png?a=1&amp;b=2)\">",
            WebsiteModeUpdater.rewriteAbsoluteAssetUrls(
                "<style>a{background:url(https://app.example.com/x.png?a=1&amp;b=2)}</style>" +
                    "<p style=\"background:url(https://app.example.com/y.png?a=1&#38;b=2)\">",
                root,
                root,
                (u) -> true,
                false,
                true
            )
        );
    }

    @Test
    public void redirectedCopiesWithTheSameDependenciesAreReused() throws Exception {
        final FakeSite site = new FakeSite();
        site.redirect("https://app.example.com/style.css?v=1", "https://app.example.com/a/style.css", "body{color:red}", "text/css");
        site.redirect("https://app.example.com/style.css?v=2", "https://app.example.com/b/style.css", "body{color:red}", "text/css");
        site.redirect(
            "https://app.example.com/root.css?v=1",
            "https://app.example.com/a/root.css",
            "i{background:url(/r.png)}",
            "text/css"
        );
        site.redirect(
            "https://app.example.com/root.css?v=2",
            "https://app.example.com/b/root.css",
            "i{background:url(/r.png)}",
            "text/css"
        );
        site.put("https://app.example.com/r.png", "PNG", "image/png");
        final File dir = tmp.newFolder("redirectreuse");
        new WebsiteModeUpdater(null, site, new MemoryStore()).downloadWebsite(
            (
                "<link rel=stylesheet href=\"/style.css?v=1\"><link rel=stylesheet href=\"/style.css?v=2\">" +
                "<link rel=stylesheet href=\"/root.css?v=1\"><link rel=stylesheet href=\"/root.css?v=2\">"
            ).getBytes(StandardCharsets.UTF_8),
            new URL("https://app.example.com/"),
            null,
            dir
        );
        assertEquals("body{color:red}", read(new File(dir, "style.css")));
        assertTrue(new File(dir, "r.png").isFile());
    }
}
