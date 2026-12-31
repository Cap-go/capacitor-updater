package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.content.Context;
import androidx.work.Data;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/** Unit tests for content-addressed manifest hash deduplication / singleflight coalescing. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, shadows = ManifestHashSingleflightTest.RealLink.class)
public class ManifestHashSingleflightTest {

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

    private static String fixturePublicKey;

    private final Map<String, byte[]> remote = new ConcurrentHashMap<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger inFlight = new AtomicInteger(0);
    private final AtomicInteger maxInFlight = new AtomicInteger(0);
    private volatile long responseDelayMs = 0L;
    private volatile CountDownLatch parallelBarrier = null;
    private MockWebServer server;
    private Context context;
    private File cache;

    @BeforeClass
    public static void loadCryptoFixture() throws Exception {
        CryptoCipher.setLogger(new Logger("ManifestHashSingleflightTest", new Logger.Options(Logger.LogLevel.silent)));
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve("native-contract-tests/crypto-rsa.json");
            if (Files.exists(candidate)) {
                fixturePublicKey = new JSONObject(new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8)).getString(
                    "publicKeyPem"
                );
                return;
            }
            dir = dir.getParent();
        }
        throw new IOException("native-contract-tests/crypto-rsa.json not found");
    }

    @Before
    public void setUp() throws Exception {
        java.util.logging.Logger.getLogger(MockWebServer.class.getName()).setLevel(java.util.logging.Level.OFF);
        server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    int current = inFlight.incrementAndGet();
                    maxInFlight.accumulateAndGet(current, Math::max);
                    try {
                        String path = request.getRequestUrl().encodedPath().substring(1);
                        requests.add(path);
                        CountDownLatch barrier = parallelBarrier;
                        if (barrier != null) {
                            barrier.countDown();
                            try {
                                barrier.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        long delay = responseDelayMs;
                        if (delay > 0) {
                            try {
                                Thread.sleep(delay);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        byte[] body = remote.get(path);
                        return body == null
                            ? new MockResponse().setResponseCode(404)
                            : new MockResponse().setBody(new Buffer().write(body));
                    } finally {
                        inFlight.decrementAndGet();
                    }
                }
            }
        );
        server.start();
        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(mock(Logger.class));
        CryptoCipher.setLogger(mock(Logger.class));
        context = RuntimeEnvironment.getApplication();
        cache = new File(context.getCacheDir(), "capgo_downloads");
        deleteTree(cache);
    }

    @After
    public void tearDown() throws Exception {
        DownloadService.setHttpsOnly(true);
        server.shutdown();
    }

    @Test
    public void duplicateHashesIssueSingleHttpRequestMaterializeAllFilesAndReportProgress() throws Exception {
        byte[] sharedBytes = ("shared-localized-asset-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        String sharedHash = sha256(sharedBytes);
        remote.put("blobs/shared-logo.png", sharedBytes);
        String sharedUrl = server.url("/blobs/shared-logo.png").toString();

        JSONArray manifest = new JSONArray();
        int duplicateCount = 20;
        for (int i = 0; i < duplicateCount; i++) {
            String hash = i % 2 == 0 ? sharedHash : sharedHash.toUpperCase(Locale.US);
            String fileName = i < 18 ? "locales/l" + i + "/logo.png" : "alt/alias_" + i + ".png";
            manifest.put(new JSONObject().put("file_name", fileName).put("file_hash", hash).put("download_url", sharedUrl));
        }

        List<Integer> progressUpdates = new CopyOnWriteArrayList<>();
        File installed = install(manifest, "", "", progressUpdates);

        assertEquals("Expected exactly 1 HTTP request for 20 duplicate entries", 1, requests.size());
        assertEquals("blobs/shared-logo.png", requests.get(0));

        for (int i = 0; i < duplicateCount; i++) {
            String fileName = i < 18 ? "locales/l" + i + "/logo.png" : "alt/alias_" + i + ".png";
            File target = new File(installed, fileName);
            assertTrue("Missing materialized file: " + fileName, target.isFile());
            assertArrayEquals(sharedBytes, Files.readAllBytes(target.toPath()));
        }

        assertTrue("Expected leader delta cache file", new File(cache, sharedHash + "_logo.png").isFile());
        assertTrue("Expected follower distinct-basename cache file", new File(cache, sharedHash + "_alias_18.png").isFile());

        assertFalse("Expected progress updates", progressUpdates.isEmpty());
        for (int i = 1; i < progressUpdates.size(); i++) {
            assertTrue("Progress must be strictly increasing", progressUpdates.get(i) > progressUpdates.get(i - 1));
        }
        assertEquals(
            "Progress must reach manifest download ceiling (70%)",
            Integer.valueOf(70),
            progressUpdates.get(progressUpdates.size() - 1)
        );
    }

    @Test
    public void distinctHashesStillDownloadIndependentlyInParallel() throws Exception {
        int fileCount = 6;
        parallelBarrier = new CountDownLatch(fileCount);
        JSONArray manifest = new JSONArray();
        List<byte[]> payloads = new ArrayList<>();
        for (int i = 0; i < fileCount; i++) {
            byte[] data = ("distinct-file-" + i + "-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
            payloads.add(data);
            String path = "assets/f" + i + ".js";
            remote.put(path, data);
            manifest.put(
                new JSONObject()
                    .put("file_name", path)
                    .put("file_hash", sha256(data))
                    .put("download_url", server.url("/" + path).toString())
            );
        }

        File installed = install(manifest, "", "", new CopyOnWriteArrayList<>());

        assertEquals(fileCount, requests.size());
        assertTrue("Expected parallel execution across distinct hashes, maxInFlight=" + maxInFlight.get(), maxInFlight.get() >= 2);
        for (int i = 0; i < fileCount; i++) {
            assertArrayEquals(payloads.get(i), Files.readAllBytes(new File(installed, "assets/f" + i + ".js").toPath()));
        }
    }

    @Test(timeout = 10_000)
    public void leaderFailureCleanlyFailsFollowersWithoutDeadlock() throws Exception {
        String missingHash = sha256("never-served".getBytes(StandardCharsets.UTF_8));
        String missingUrl = server.url("/blobs/missing.bin").toString();

        JSONArray manifest = new JSONArray();
        for (int i = 0; i < 10; i++) {
            manifest.put(
                new JSONObject()
                    .put("file_name", "dup/file_" + i + ".bin")
                    .put("file_hash", missingHash)
                    .put("download_url", missingUrl)
            );
        }

        assertThrows(InvocationTargetException.class, () -> install(manifest, "", "", new CopyOnWriteArrayList<>()));
        assertEquals("Only leader should attempt HTTP fetch on permanent 404", 1, requests.size());
    }

    @Test
    public void encryptedManifestWithMissingSessionKeyIsRejectedBeforeAnyRequest() throws Exception {
        byte[] payload = "encrypted-payload".getBytes(StandardCharsets.UTF_8);
        String hash = sha256(payload);
        remote.put("enc/blob.bin", payload);
        String url = server.url("/enc/blob.bin").toString();

        JSONArray manifest = new JSONArray();
        for (int i = 0; i < 5; i++) {
            manifest.put(
                new JSONObject()
                    .put("file_name", "enc/f" + i + ".bin")
                    .put("file_hash", hash)
                    .put("download_url", url)
            );
        }

        InvocationTargetException thrown = assertThrows(InvocationTargetException.class, () ->
            install(manifest, "", fixturePublicKey, new CopyOnWriteArrayList<>())
        );
        assertTrue(
            "Expected session key error, got: " + thrown.getCause(),
            thrown.getCause() != null && thrown.getCause().getMessage().contains("Session key required")
        );
        assertEquals("Must not issue HTTP requests when sessionKey is missing", 0, requests.size());

        assertNull(
            "Encrypted singleflight key must reject empty sessionKey",
            DownloadService.ManifestSingleflightKey.create(hash, url, "", null, false, true)
        );
        assertNull(
            "Encrypted singleflight key must reject malformed sessionKey",
            DownloadService.ManifestSingleflightKey.create(hash, url, "invalid-no-colon", null, false, true)
        );
    }

    @Test
    public void distinctSessionKeyOrDownloadUrlAreNotImproperlyCoalesced() throws Exception {
        byte[] sharedBytes = ("same-bytes-two-urls-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        String sharedHash = sha256(sharedBytes);
        remote.put("origin-a/asset.js", sharedBytes);
        remote.put("origin-b/asset.js", sharedBytes);

        // Use distinct basenames so delta-cache reuse cannot mask group separation.
        JSONArray manifest = new JSONArray()
            .put(
                new JSONObject()
                    .put("file_name", "a/asset-a.js")
                    .put("file_hash", sharedHash)
                    .put("download_url", server.url("/origin-a/asset.js").toString())
            )
            .put(
                new JSONObject()
                    .put("file_name", "b/asset-b.js")
                    .put("file_hash", sharedHash)
                    .put("download_url", server.url("/origin-b/asset.js").toString())
            );

        File installed = install(manifest, "", "", new CopyOnWriteArrayList<>());

        assertEquals("Distinct downloadUrl must not coalesce", 2, requests.size());
        assertArrayEquals(sharedBytes, Files.readAllBytes(new File(installed, "a/asset-a.js").toPath()));
        assertArrayEquals(sharedBytes, Files.readAllBytes(new File(installed, "b/asset-b.js").toPath()));

        String urlA = "https://cdn.example.com/a";
        String urlB = "https://cdn.example.com/b";
        DownloadService.ManifestSingleflightKey keySessionA = DownloadService.ManifestSingleflightKey.create(
            sharedHash,
            urlA,
            "ivA:keyA",
            sharedHash,
            false,
            true
        );
        DownloadService.ManifestSingleflightKey keySessionB = DownloadService.ManifestSingleflightKey.create(
            sharedHash,
            urlA,
            "ivB:keyB",
            sharedHash,
            false,
            true
        );
        DownloadService.ManifestSingleflightKey keyUrlB = DownloadService.ManifestSingleflightKey.create(
            sharedHash,
            urlB,
            "ivA:keyA",
            sharedHash,
            false,
            true
        );
        DownloadService.ManifestSingleflightKey keyBrotli = DownloadService.ManifestSingleflightKey.create(
            sharedHash,
            urlA,
            "ivA:keyA",
            sharedHash,
            true,
            true
        );
        DownloadService.ManifestSingleflightKey keyOtherCiphertext = DownloadService.ManifestSingleflightKey.create(
            sharedHash,
            urlA,
            "ivA:keyA",
            sha256("other-ciphertext".getBytes(StandardCharsets.UTF_8)),
            false,
            true
        );

        assertNotNull(keySessionA);
        assertNotEquals("Distinct sessionKey must not coalesce", keySessionA, keySessionB);
        assertNotEquals("Distinct downloadUrl must not coalesce", keySessionA, keyUrlB);
        assertNotEquals("Distinct isBrotli must not coalesce", keySessionA, keyBrotli);
        assertNotEquals("Distinct ciphertextHash must not coalesce", keySessionA, keyOtherCiphertext);
        assertNull(
            "Non-SHA256 (8-char CRC32) must not coalesce",
            DownloadService.ManifestSingleflightKey.create("deadbeef", urlA, "", null, false, false)
        );
    }

    @Test
    public void pathTraversalInFollowerIsRejectedEvenWhenLeaderIsValid() throws Exception {
        byte[] sharedBytes = ("safe-leader-evil-follower-" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        String sharedHash = sha256(sharedBytes);
        remote.put("blobs/logo.png", sharedBytes);
        String sharedUrl = server.url("/blobs/logo.png").toString();

        JSONArray manifest = new JSONArray()
            .put(new JSONObject().put("file_name", "locales/en/logo.png").put("file_hash", sharedHash).put("download_url", sharedUrl))
            .put(new JSONObject().put("file_name", "../escape.png").put("file_hash", sharedHash).put("download_url", sharedUrl));

        assertThrows(InvocationTargetException.class, () -> install(manifest, "", "", new CopyOnWriteArrayList<>()));
        assertEquals("Traversal in follower must reject before any HTTP request", 0, requests.size());
        assertFalse(new File(context.getFilesDir(), "escape.png").exists());
    }

    @Test
    public void groupManifestTasksPreservesOrderAndNeverCoalescesNonSha256() {
        String hash = "a".repeat(64);
        String url = "https://cdn.example.com/blob";
        File dummy = new File("/tmp/dummy");
        DownloadService.ManifestDownloadTask t1 = new DownloadService.ManifestDownloadTask(
            "a.js",
            hash,
            null,
            url,
            false,
            dummy,
            dummy,
            null,
            null
        );
        DownloadService.ManifestDownloadTask t2 = new DownloadService.ManifestDownloadTask(
            "b.js",
            hash.toUpperCase(Locale.US),
            null,
            url,
            false,
            dummy,
            dummy,
            null,
            null
        );
        DownloadService.ManifestDownloadTask crc1 = new DownloadService.ManifestDownloadTask(
            "c.js",
            "1234abcd",
            null,
            url,
            false,
            dummy,
            dummy,
            null,
            null
        );
        DownloadService.ManifestDownloadTask crc2 = new DownloadService.ManifestDownloadTask(
            "d.js",
            "1234abcd",
            null,
            url,
            false,
            dummy,
            dummy,
            null,
            null
        );

        List<List<DownloadService.ManifestDownloadTask>> groups = DownloadService.groupManifestTasks(
            Arrays.asList(t1, crc1, t2, crc2),
            "",
            false
        );

        assertEquals(3, groups.size());
        assertEquals(Arrays.asList(t1, t2), groups.get(0));
        assertEquals(Collections.singletonList(crc1), groups.get(1));
        assertEquals(Collections.singletonList(crc2), groups.get(2));
    }

    private File install(JSONArray manifest, String sessionKey, String publicKey, List<Integer> progressUpdates) throws Exception {
        String id = UUID.randomUUID().toString();
        DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
        doReturn(context).when(worker).getApplicationContext();
        doReturn(UUID.randomUUID()).when(worker).getId();
        doReturn(new Data.Builder().putString(DownloadService.VERSION, "2.0.0").putString(DownloadService.ID, id).build())
            .when(worker)
            .getInputData();
        doReturn(false).when(worker).isStopped();
        doAnswer((invocation) -> {
            Data progress = invocation.getArgument(0);
            int percent = progress.getInt(DownloadService.PERCENT, -1);
            if (percent >= 0) {
                progressUpdates.add(percent);
            }
            return DownloadProgressTest.ProgressWrite.done();
        })
            .when(worker)
            .setProgressAsync(any(Data.class));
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
        download.invoke(worker, id, context.getFilesDir().getPath(), "staging_" + id, "2.0.0", sessionKey, publicKey, manifest);
        return new File(context.getFilesDir(), "staging_" + id);
    }

    private static String sha256(byte[] content) throws Exception {
        return CryptoCipher.calcChecksumOrThrow(new ByteArrayInputStream(content));
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteTree(child);
            }
        }
        file.delete();
    }
}
