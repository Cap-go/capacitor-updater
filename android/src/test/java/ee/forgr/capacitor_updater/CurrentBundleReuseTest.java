package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.work.Data;
import com.getcapacitor.plugin.WebView;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import okio.Buffer;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/** The delta cache is purgeable: a manifest update must then reuse the installed bundle instead of the network. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, shadows = CurrentBundleReuseTest.RealLink.class)
public class CurrentBundleReuseTest {

    // Robolectric's Os.link silently does nothing. Give it link(2) semantics.
    @Implements(android.system.Os.class)
    public static class RealLink {

        @Implementation
        protected static void link(String from, String to) throws android.system.ErrnoException {
            try {
                Files.createLink(Paths.get(to), Paths.get(from));
            } catch (FileAlreadyExistsException e) {
                throw new android.system.ErrnoException("link", 17);
            } catch (IOException e) {
                throw new android.system.ErrnoException("link", 2);
            }
        }
    }

    private final Map<String, byte[]> remote = new ConcurrentHashMap<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private volatile Runnable onRequest = () -> {};
    private volatile boolean dropConnections;
    private MockWebServer server;
    private Context context;
    private File current;
    private File cache;

    @Before
    public void setUp() throws Exception {
        java.util.logging.Logger.getLogger(MockWebServer.class.getName()).setLevel(java.util.logging.Level.OFF);
        server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    String name = request.getRequestUrl().encodedPath().substring(1);
                    requests.add(name);
                    onRequest.run();
                    if (dropConnections) return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START);
                    byte[] body = remote.get(name);
                    return body == null ? new MockResponse().setResponseCode(404) : new MockResponse().setBody(new Buffer().write(body));
                }
            }
        );
        server.start();
        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(mock(Logger.class));
        CryptoCipher.setLogger(mock(Logger.class));
        context = RuntimeEnvironment.getApplication();
        cache = new File(context.getCacheDir(), "capgo_downloads");
        current = new File(context.getFilesDir(), "versions/current001");
        assertTrue(current.mkdirs());
        setCurrentPath(current.getPath());
    }

    @After
    public void tearDown() throws Exception {
        DownloadService.setHttpsOnly(true);
        server.shutdown();
    }

    @Test
    public void workerReusesLateCachePublicationOffline() throws Exception {
        dropConnections = true;
        JSONArray manifest = new JSONArray().put(entry("late.js", "late", null));
        File installed = install(manifest, "latecache", () -> cacheFile("late.js", "late"));
        assertContent(installed, "late.js", "late");
        assertRequests();
    }

    @Test
    public void purgedCacheDownloadsOnlyChangedFiles() throws Exception {
        JSONArray manifest = new JSONArray();
        for (int i = 0; i < 40; i++) manifest.put(entry("assets/" + i + ".js", "same " + i, "same " + i));
        manifest.put(entry("index.html", "new", "old"));
        manifest.put(entry("assets/new.js", "added", null));

        File installed = install(manifest);

        assertRequests("index.html", "assets/new.js");
        for (int i = 0; i < 40; i++) assertContent(installed, "assets/" + i + ".js", "same " + i);
        assertContent(installed, "index.html", "new");
        assertContent(current, "index.html", "old");
    }

    @Test
    public void partialPurgeFillsOnlyTheHoles() throws Exception {
        JSONArray manifest = new JSONArray();
        manifest.put(entry("cached.js", "cached", "cached"));
        manifest.put(entry("purged.js", "purged", "purged"));
        manifest.put(entry("changed.js", "new", "old"));
        cacheFile("cached.js", "cached");

        File installed = install(manifest);

        assertRequests("changed.js");
        assertContent(installed, "cached.js", "cached");
        assertContent(installed, "purged.js", "purged");
    }

    @Test
    public void healthyCacheNeverTouchesCurrentBundle() throws Exception {
        Logger logger = mock(Logger.class);
        DownloadService.setLogger(logger);
        JSONArray manifest = new JSONArray();
        for (int i = 0; i < 20; i++) {
            manifest.put(entry(i + ".js", "v" + i, "v" + i));
            cacheFile(i + ".js", "v" + i);
        }

        install(manifest);

        assertRequests();
        verify(logger, times(20)).debug(startsWith("already cached"));
        verify(logger, never()).debug(startsWith("using current bundle"));
    }

    @Test
    public void tamperedCurrentFileIsDownloaded() throws Exception {
        // Same path and same length: only the content tells.
        JSONArray manifest = new JSONArray().put(entry("index.html", "good", "evil")).put(entry("empty.js", "code", ""));

        File installed = install(manifest);

        assertRequests("index.html", "empty.js");
        assertContent(installed, "index.html", "good");
        assertContent(current, "index.html", "evil");
        assertNoTemporaryFiles(installed);
    }

    @Test
    public void brotliEntryReusesTheDecodedFile() throws Exception {
        JSONArray manifest = new JSONArray().put(entry("app.js.br", "decoded", null));
        write(new File(current, "app.js"), "decoded");

        File installed = install(manifest);

        assertRequests();
        assertContent(installed, "app.js", "decoded");
    }

    @Test
    public void linksAreNeverFollowed() throws Exception {
        File outside = new File(context.getFilesDir(), "outside");
        write(new File(outside, "a.js"), "linked file");
        write(new File(outside, "b.js"), "linked directory");
        Files.createSymbolicLink(new File(current, "a.js").toPath(), new File(outside, "a.js").toPath());
        Files.createSymbolicLink(new File(current, "dir").toPath(), outside.toPath());
        JSONArray manifest = new JSONArray().put(entry("a.js", "linked file", null)).put(entry("dir/b.js", "linked directory", null));

        install(manifest);

        assertRequests("a.js", "dir/b.js");
    }

    @Test
    public void traversalIsStillRejected() throws Exception {
        write(new File(context.getFilesDir(), "versions/secret.js"), "secret");
        JSONArray manifest = new JSONArray().put(entry("../secret.js", "secret", null));

        assertThrows(InvocationTargetException.class, () -> install(manifest));
        assertRequests();
    }

    @Test
    public void onlyAnInstalledBundleDirectoryIsASource() throws Exception {
        File foreign = new File(context.getFilesDir(), "foreign/current001");
        write(new File(foreign, "a.js"), "same");
        JSONArray manifest = new JSONArray().put(entry("a.js", "same", "same"));
        String[] paths = {
            "public",
            "",
            "current001",
            foreign.getPath(),
            new File(context.getFilesDir(), "versions").getPath(),
            new File(context.getFilesDir(), "versions/missing001").getPath()
        };
        for (String path : paths) {
            setCurrentPath(path);
            deleteTree(cache);
            requests.clear();
            install(manifest);
            assertEquals(path, List.of("a.js"), requests);
        }
    }

    @Test
    public void bundleDeletedMidwayFallsBackToTheNetwork() throws Exception {
        JSONArray manifest = new JSONArray();
        manifest.put(entry("first.js", "new", null));
        for (int i = 0; i < 300; i++) manifest.put(entry(i + ".js", "same " + i, "same " + i));
        onRequest = () -> deleteTree(current);

        File installed = install(manifest);

        assertTrue(requests.contains("first.js"));
        for (int i = 0; i < 300; i++) assertContent(installed, i + ".js", "same " + i);
    }

    @Test
    public void droppedConnectionRetryStillReusesCurrentBundle() throws Exception {
        JSONArray manifest = new JSONArray().put(entry("index.html", "new", "old"));
        for (int i = 0; i < 20; i++) manifest.put(entry(i + ".js", "same " + i, "same " + i));
        dropConnections = true;
        assertThrows(InvocationTargetException.class, () -> install(manifest));
        dropConnections = false;

        File installed = install(manifest);

        assertTrue(requests.toString(), requests.stream().allMatch("index.html"::equals));
        assertContent(installed, "index.html", "new");
        assertContent(installed, "19.js", "same 19");
    }

    @Test
    public void hugeManifestReusesEveryUnchangedFile() throws Exception {
        JSONArray manifest = new JSONArray().put(entry("index.html", "new", "old"));
        for (int i = 1; i < 5000; i++) manifest.put(entry("assets/" + i + ".js", "same " + i, "same " + i));

        install(manifest);

        assertRequests("index.html");
    }

    @Test
    public void missingFilesApiAgreesWithTheDownload() throws Exception {
        JSONArray manifest = new JSONArray();
        manifest.put(entry("same.js", "same", "same"));
        manifest.put(entry("packed.js.br", "packed", null));
        manifest.put(entry("changed.js", "new", "old"));
        write(new File(current, "packed.js"), "packed");
        CapgoUpdater updater = newUpdater();

        JSONArray missing = updater.getMissingBundleFiles(manifest, "");

        assertEquals(1, missing.length());
        assertEquals("changed.js", missing.getJSONObject(0).getString("file_name"));
        install(manifest);
        assertRequests("changed.js");
    }

    @Test
    public void fileOverTheSizeLimitIsNeitherReportedNorReused() throws Exception {
        long limit = DownloadService.MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES;
        File root = DownloadService.resolveCurrentBundleRoot(context.getFilesDir(), current.getPath());
        File big = new File(root, "big.bin");
        // Sparse, so it takes no disk space. The hash is the real one of limit + 1 zero bytes.
        String hash = "7c40fe5ce847740d0f0d0cdde3949d6585804cdec3ae61a15b923165699c8137";
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(big, "rw")) {
            file.setLength(limit + 1);
        }
        JSONArray manifest = new JSONArray().put(
            new JSONObject().put("file_name", "big.bin").put("file_hash", hash).put("download_url", server.url("/big.bin").toString())
        );
        CapgoUpdater updater = newUpdater();

        assertEquals(1, updater.getMissingBundleFiles(manifest, "").length());
        assertFalse(DownloadService.tryCopyCurrentBundleFile(root, "big.bin", new File(cache, "copy.bin"), hash, null));

        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(big, "rw")) {
            file.setLength(limit);
        }
        assertEquals(big, DownloadService.resolveCurrentBundleFile(root, "big.bin"));
    }

    @Test
    public void retryAfterKillRemovesTemporaryFilesOfTheDeadProcess() throws Exception {
        JSONArray manifest = new JSONArray().put(entry("assets/a.js", "same", "same"));
        File assets = new File(context.getFilesDir(), "staging_killed/assets");
        File dead = new File(assets, "capgo_asset_dead.tmp");
        File live = new File(assets, "capgo_asset_live.tmp");
        write(dead, "partial");
        write(live, "partial");
        // Under the one hour limit, but older than this process.
        assertTrue(dead.setLastModified(System.currentTimeMillis() - 50 * 60_000));

        install(manifest, "killed");

        assertFalse(dead.exists());
        assertTrue(live.exists());
        assertContent(assets, "a.js", "same");
    }

    /** Serves {@code content}; the installed bundle holds {@code installed} at the same path, or nothing when null. */
    private JSONObject entry(String name, String content, String installed) throws Exception {
        remote.put(name, content.getBytes(StandardCharsets.UTF_8));
        if (installed != null) write(new File(current, name), installed);
        return new JSONObject()
            .put("file_name", name)
            .put("file_hash", sha256(content))
            .put("download_url", server.url("/").toString() + name);
    }

    private File install(JSONArray manifest) throws Exception {
        return install(manifest, UUID.randomUUID().toString());
    }

    private File install(JSONArray manifest, String id) throws Exception {
        return install(manifest, id, null);
    }

    private File install(JSONArray manifest, String id, org.junit.function.ThrowingRunnable beforeTransfer) throws Exception {
        DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
        doReturn(context).when(worker).getApplicationContext();
        doReturn(UUID.randomUUID()).when(worker).getId();
        doReturn(new Data.Builder().putString(DownloadService.VERSION, "2.0.0").putString(DownloadService.ID, id).build())
            .when(worker)
            .getInputData();
        // The first worker cancellation check runs after manifest preparation, before cache lookup.
        Thread caller = Thread.currentThread();
        AtomicBoolean published = new AtomicBoolean();
        doAnswer((invocation) -> {
            if (beforeTransfer != null && Thread.currentThread() != caller && published.compareAndSet(false, true)) {
                beforeTransfer.run();
            }
            return false;
        })
            .when(worker)
            .isStopped();
        doReturn(null).when(worker).setProgressAsync(any());
        Method download = DownloadService.class.getDeclaredMethod(
            "handleManifestDownload",
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            JSONArray.class
        );
        download.setAccessible(true);
        download.invoke(worker, id, context.getFilesDir().getPath(), "staging_" + id, "2.0.0", "", "", manifest);
        return new File(context.getFilesDir(), "staging_" + id);
    }

    private CapgoUpdater newUpdater() {
        CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.appContext = context;
        updater.documentsDir = context.getFilesDir();
        updater.prefs = prefs();
        updater.CAP_SERVER_PATH = WebView.CAP_SERVER_PATH;
        return updater;
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences(WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
    }

    private void setCurrentPath(String path) {
        assertTrue(prefs().edit().putString(WebView.CAP_SERVER_PATH, path).commit());
    }

    private void cacheFile(String name, String content) throws Exception {
        write(new File(cache, sha256(content) + "_" + new File(name).getName()), content);
    }

    private void assertRequests(String... names) {
        assertEquals(Arrays.stream(names).sorted().toList(), requests.stream().sorted().toList());
    }

    private static void assertContent(File root, String name, String content) throws IOException {
        assertEquals(content, new String(Files.readAllBytes(new File(root, name).toPath()), StandardCharsets.UTF_8));
    }

    private static void assertNoTemporaryFiles(File root) throws IOException {
        try (var files = Files.walk(root.toPath())) {
            assertTrue(files.map(Path::toString).noneMatch((path) -> path.endsWith(".tmp")));
        }
    }

    private static String sha256(String content) throws Exception {
        return CryptoCipher.calcChecksumOrThrow(new java.io.ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
    }

    private static void write(File file, String content) throws IOException {
        Files.createDirectories(file.getParentFile().toPath());
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }
}
