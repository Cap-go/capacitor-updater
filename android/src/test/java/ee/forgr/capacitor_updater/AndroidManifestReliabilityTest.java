package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import androidx.lifecycle.MutableLiveData;
import androidx.work.Data;
import androidx.work.ListenableWorker;
import androidx.work.ProgressUpdater;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import androidx.work.WorkerParameters;
import com.getcapacitor.PluginConfig;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLHandshakeException;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.internal.http2.ConnectionShutdownException;
import okhttp3.internal.http2.ErrorCode;
import okhttp3.internal.http2.StreamResetException;
import okio.Buffer;
import okio.Okio;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class AndroidManifestReliabilityTest {

    private static final String STATS_URL = "https://stats.example.test/stats";

    private Context appContext;
    private File tempRoot;
    private File docsDir;
    private OkHttpClient originalClient;
    private CapacitorUpdaterPlugin activePlugin;
    private final List<String> recordedStatsActions = Collections.synchronizedList(new ArrayList<>());
    private final List<JSONObject> recordedStatsPayloads = Collections.synchronizedList(new ArrayList<>());

    @Before
    public void setUp() throws Exception {
        appContext = RuntimeEnvironment.getApplication();
        tempRoot = Files.createTempDirectory("capgo-manifest-rel-test").toFile();
        docsDir = new File(tempRoot, "docs");
        assertTrue(docsDir.mkdirs());
        originalClient = DownloadService.sharedClient;
        recordedStatsActions.clear();
        recordedStatsPayloads.clear();
        DownloadService.setLogger(mock(Logger.class));
        CryptoCipher.setLogger(mock(Logger.class));
        DownloadService.setHttpsOnly(false);
    }

    @After
    public void tearDown() {
        DownloadService.sharedClient = originalClient;
        DownloadService.setHttpsOnly(true);
        CapacitorUpdaterPlugin.registerLoadedPlugin(null);
        activePlugin = null;
        DataManager.getInstance().clearAllManifests();
        Http3.resetForTest();
        deleteRecursively(tempRoot);
    }

    @Test
    public void retryableManifestErrorClassification() {
        assertTrue(DownloadService.isRetryableManifestError(new StreamResetException(ErrorCode.CANCEL)));
        assertTrue(DownloadService.isRetryableManifestError(new ConnectionShutdownException()));
        assertTrue(DownloadService.isRetryableManifestError(new InterruptedIOException("Read timeout")));

        assertFalse(DownloadService.isRetryableManifestError(new IOException("download_stopped")));
        assertFalse(DownloadService.isRetryableManifestError(new IOException("No space left on device")));
        assertFalse(DownloadService.isRetryableManifestError(new IOException("ENOSPC")));
        assertFalse(DownloadService.isRetryableManifestError(new InterruptedIOException("interrupted")));
        assertFalse(DownloadService.isRetryableManifestError(new InterruptedException("stopped")));
        assertFalse(DownloadService.isRetryableManifestError(new DownloadService.BlockedRedirectException()));
        assertFalse(DownloadService.isRetryableManifestError(new SSLHandshakeException("certificate")));
        assertFalse(DownloadService.isRetryableManifestError(new IOException("HttpEngine request failed: other")));
        assertEquals(1, DownloadService.classifyManifestTransferCompleteness(90, 206, "bytes 10-99/100", 0, 90));
    }

    @Test
    public void workManagerRetriesTransient503ReusesStagedTargetAndEmitsFailOnceWhenExhausted() throws Exception {
        byte[] fileA = "<html>file-a-content</html>".getBytes(StandardCharsets.UTF_8);
        byte[] fileB = "console.log('file-b-content');".getBytes(StandardCharsets.UTF_8);
        String hashA = sha256(fileA);
        String hashB = sha256(fileB);
        AtomicInteger hitsA = new AtomicInteger();
        AtomicInteger hitsB = new AtomicInteger();
        AtomicBoolean failB = new AtomicBoolean(true);

        try (
            LoopbackServer server = new LoopbackServer((path, headers, out) -> {
                if ("/a.html".equals(path)) {
                    hitsA.incrementAndGet();
                    writeResponse(out, 200, null, fileA.length, fileA);
                    return;
                }
                hitsB.incrementAndGet();
                if (failB.get()) {
                    writeResponse(out, 503, null, 0, new byte[0]);
                } else {
                    writeResponse(out, 200, null, fileB.length, fileB);
                }
            })
        ) {
            String id = "mretry0001";
            String dest = "capgo_manifest_" + id;
            UUID workId = UUID.randomUUID();
            JSONArray manifest = new JSONArray()
                .put(entry("a.html", hashA, server.url("/a.html")))
                .put(entry("b.js", hashB, server.url("/b.js")));
            DataManager.getInstance().setManifest(id, manifest);
            installStatsCapturePlugin(STATS_URL, false);

            // Attempt 0: a.html succeeds and is staged; b.js hits 503 -> Result.Retry, no download_manifest_file_fail, staging kept.
            ListenableWorker.Result attempt0 = createWorker(workId, id, dest, "1.0.0", 0, false).doWork();
            assertTrue("Expected Result.Retry on transient 503", attempt0 instanceof ListenableWorker.Result.Retry);
            assertEquals(1, hitsA.get());
            assertTrue(new File(docsDir, dest).isDirectory());
            assertTrue(new File(docsDir, dest + "/a.html").isFile());
            assertEquals(1, countStat("download_manifest_start"));
            assertEquals(0, countStat("download_manifest_file_fail"));

            // Clear cacheDir to prove attempt 1 reuses the verified staged file directly from destFolder.
            deleteRecursively(new File(appContext.getCacheDir(), "capgo_downloads"));

            // Attempt 1: b.js succeeds -> a.html is NOT re-requested, no duplicate start event, complete emitted.
            failB.set(false);
            ListenableWorker.Result attempt1 = createWorker(workId, id, dest, "1.0.0", 1, false).doWork();
            assertTrue("Expected Result.Success on retry", attempt1 instanceof ListenableWorker.Result.Success);
            assertEquals("Verified staged file must not be re-downloaded after cacheDir eviction", 1, hitsA.get());
            assertEquals(1, countStat("download_manifest_start"));
            assertEquals(0, countStat("download_manifest_file_fail"));
            assertEquals(1, countStat("download_manifest_complete"));

            // Exhausted retries: runAttemptCount == MAX_ZIP_WORK_RETRIES -> Result.Failure, staging removed, fail emitted once.
            recordedStatsActions.clear();
            recordedStatsPayloads.clear();
            failB.set(true);
            String id2 = "mretry0002";
            String dest2 = "capgo_manifest_" + id2;
            UUID workId2 = UUID.randomUUID();
            DataManager.getInstance().setManifest(id2, new JSONArray().put(entry("b.js", hashB, server.url("/b.js"))));
            ListenableWorker.Result exhausted = createWorker(
                workId2,
                id2,
                dest2,
                "1.0.1",
                DownloadService.MAX_ZIP_WORK_RETRIES,
                false
            ).doWork();
            assertTrue(exhausted instanceof ListenableWorker.Result.Failure);
            assertFalse("Staging must be deleted after exhausted retries", new File(docsDir, dest2).exists());
            assertEquals(1, countStat("download_manifest_file_fail"));
        }
    }

    @Test
    public void transient503CancelsSlowPeerAndRetriesWithoutPermanentFailure() throws Exception {
        byte[] slowBody = "slow-file-content".getBytes(StandardCharsets.UTF_8);
        String slowHash = sha256(slowBody);
        String failHash = sha256("unused".getBytes(StandardCharsets.UTF_8));
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);

        try (
            LoopbackServer slow = new LoopbackServer((path, headers, out) -> {
                slowStarted.countDown();
                try {
                    releaseSlow.await(8, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            LoopbackServer fail = new LoopbackServer((path, headers, out) -> {
                try {
                    slowStarted.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                writeResponse(out, 503, null, 0, new byte[0]);
            })
        ) {
            String id = "mretry503s";
            String dest = "capgo_manifest_" + id;
            UUID workId = UUID.randomUUID();
            DataManager.getInstance().setManifest(
                id,
                new JSONArray().put(entry("slow.js", slowHash, slow.url("/slow.js"))).put(entry("fail.js", failHash, fail.url("/fail.js")))
            );
            installStatsCapturePlugin(STATS_URL, false);

            ListenableWorker.Result result = createWorker(workId, id, dest, "1.0.0", 0, false).doWork();
            assertTrue("Transient 503 with a slow peer must retry", result instanceof ListenableWorker.Result.Retry);
            assertEquals(0, countStat("download_manifest_file_fail"));
            assertTrue(new File(docsDir, dest).isDirectory());
        } finally {
            releaseSlow.countDown();
        }
    }

    @Test
    public void workManagerRetriesHttp429ForManifest() throws Exception {
        byte[] content = "rate limited content".getBytes(StandardCharsets.UTF_8);
        String hash = sha256(content);
        AtomicInteger hits = new AtomicInteger();

        try (
            LoopbackServer server = new LoopbackServer((path, headers, out) -> {
                if (hits.incrementAndGet() == 1) {
                    writeResponse(out, 429, null, 0, new byte[0]);
                } else {
                    writeResponse(out, 200, null, content.length, content);
                }
            })
        ) {
            String id = "m429000001";
            String dest = "capgo_manifest_" + id;
            UUID workId = UUID.randomUUID();
            DataManager.getInstance().setManifest(id, new JSONArray().put(entry("app.js", hash, server.url("/app.js"))));
            installStatsCapturePlugin(STATS_URL, false);

            ListenableWorker.Result first = createWorker(workId, id, dest, "1.0.0", 0, false).doWork();
            assertTrue("HTTP 429 must return Result.Retry at WorkManager level", first instanceof ListenableWorker.Result.Retry);
            assertEquals(1, hits.get());
            assertEquals(0, countStat("download_manifest_file_fail"));

            ListenableWorker.Result second = createWorker(workId, id, dest, "1.0.0", 1, false).doWork();
            assertTrue(second instanceof ListenableWorker.Result.Success);
            assertEquals(2, hits.get());
            assertEquals(1, countStat("download_manifest_complete"));
        }
    }

    @Test
    public void stoppedManifestWorkerReturnsRetryWithoutFailStatAndKeepsStaging() throws Exception {
        byte[] content = "stop me".getBytes(StandardCharsets.UTF_8);
        String hash = sha256(content);
        String id = "mstop00001";
        String dest = "capgo_manifest_" + id;
        File staging = new File(docsDir, dest);
        assertTrue(staging.mkdirs());
        DataManager.getInstance().setManifest(id, new JSONArray().put(entry("app.js", hash, "http://127.0.0.1:1/app.js")));
        installStatsCapturePlugin(STATS_URL, false);

        DownloadService worker = createWorker(UUID.randomUUID(), id, dest, "1.0.0", 0, true);
        ListenableWorker.Result result = worker.doWork();
        assertTrue("Stopped manifest worker must return Result.Retry", result instanceof ListenableWorker.Result.Retry);
        assertTrue("Staging directory must be preserved when stopped", staging.isDirectory());
        assertEquals(0, countStat("download_manifest_file_fail"));
    }

    @Test
    public void manifestEnospcFailsTerminallyWithoutManifestFailAndObserverSkipsDuplicateDownloadFail() throws Exception {
        byte[] content = "disk full".getBytes(StandardCharsets.UTF_8);
        String hash = sha256(content);
        String id = "menospc001";
        String dest = "capgo_manifest_" + id;
        DataManager.getInstance().setManifest(id, new JSONArray().put(entry("big.js", hash, "https://cdn.example.test/big.js")));
        installStatsCapturePlugin(STATS_URL, false);

        DownloadService.sharedClient = originalClient
            .newBuilder()
            .addInterceptor((chain) -> {
                InputStream failingStream = new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException("No space left on device (ENOSPC)");
                    }
                };
                return new Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ResponseBody.create(Okio.buffer(Okio.source(failingStream)), MediaType.get("application/octet-stream"), 1024))
                    .build();
            })
            .build();

        ListenableWorker.Result result = createWorker(UUID.randomUUID(), id, dest, "1.0.0", 0, false).doWork();
        assertTrue(result instanceof ListenableWorker.Result.Failure);
        assertEquals("insufficient_disk_space", result.getOutputData().getString(DownloadService.ERROR));
        assertEquals(0, countStat("download_manifest_file_fail"));

        // Verify CapgoUpdater observer emits insufficient_disk_space without duplicate download_fail.
        CapgoUpdater updater = spy(new CapgoUpdater(new Logger("test")));
        updater.appContext = appContext;
        updater.documentsDir = docsDir;
        updater.prefs = appContext.getSharedPreferences("enospc-observer-test", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();
        List<String> observerStats = Collections.synchronizedList(new ArrayList<>());
        Mockito.doAnswer((inv) -> {
            observerStats.add(inv.getArgument(0));
            return null;
        })
            .when(updater)
            .sendStats(anyString(), anyString());
        Field ioField = CapgoUpdater.class.getDeclaredField("io");
        ioField.setAccessible(true);
        ioField.set(
            updater,
            new AbstractExecutorService() {
                @Override
                public void shutdown() {}

                @Override
                public List<Runnable> shutdownNow() {
                    return Collections.emptyList();
                }

                @Override
                public boolean isShutdown() {
                    return false;
                }

                @Override
                public boolean isTerminated() {
                    return false;
                }

                @Override
                public boolean awaitTermination(long timeout, TimeUnit unit) {
                    return true;
                }

                @Override
                public void execute(Runnable command) {
                    command.run();
                }
            }
        );
        updater.saveBundleInfo(id, new BundleInfo(id, "1.0.0", BundleStatus.DOWNLOADING, new Date(), ""));
        MutableLiveData<List<WorkInfo>> liveData = new MutableLiveData<>();
        WorkManager mockWm = mock(WorkManager.class);
        when(mockWm.getWorkInfosForUniqueWorkLiveData("bundle_" + id + "_1.0.0")).thenReturn(liveData);
        Method observe = CapgoUpdater.class.getDeclaredMethod(
            "observeWorkProgress",
            Context.class,
            String.class,
            String.class,
            boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class
        );
        observe.setAccessible(true);
        try (
            MockedStatic<WorkManager> wmStatic = Mockito.mockStatic(WorkManager.class);
            MockedStatic<DownloadWorkerManager> dwmStatic = Mockito.mockStatic(DownloadWorkerManager.class)
        ) {
            wmStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(mockWm);
            observe.invoke(updater, appContext, id, "1.0.0", false, null);
            ShadowLooper.runUiThreadTasksIncludingDelayedTasks();
            WorkInfo failed = mock(WorkInfo.class);
            when(failed.getState()).thenReturn(WorkInfo.State.FAILED);
            when(failed.getProgress()).thenReturn(Data.EMPTY);
            when(failed.getOutputData()).thenReturn(result.getOutputData());
            liveData.setValue(Collections.singletonList(failed));
            assertEquals(List.of("insufficient_disk_space"), observerStats);
        } finally {
            updater.shutdown(false);
        }
    }

    @Test
    public void resumedSmallResponseReservesFullBufferOrUsesLeanWriter() throws Exception {
        checkResumedBuffer(ManifestConcurrency.TRANSFER_BUFFER_BYTES, CryptoCipher.ioBufferBytes(), 0);
        // Enough for the declared tail, but not the normal disk writer. No permits should be taken.
        checkResumedBuffer(4096, ManifestConcurrency.LEAN_BUFFER_BYTES, 4096);
    }

    private void checkResumedBuffer(int available, int expectedBuffer, int remainingDuringRead) throws Exception {
        UUID id = UUID.randomUUID();
        DownloadService worker = createWorker(id, "resume", "capgo_manifest_resume", "1.0.0", 0, false);
        ManifestConcurrency policy = new ManifestConcurrency(false, 256);
        Field field = DownloadService.class.getDeclaredField("manifestConcurrency");
        field.setAccessible(true);
        field.set(worker, policy);
        String name = "resume-" + available + ".js";
        byte[] body = new byte[4097];
        body[0] = 1;
        body[4096] = 2;
        String hash = sha256(body);
        File cache = new File(appContext.getCacheDir(), "capgo_downloads");
        File partial = DownloadService.manifestPartialFile(cache, id.toString(), hash, name);
        try {
            assertTrue(policy.tryReserveMemory(policy.availableMemory() - available));
            Files.createDirectories(cache.toPath());
            Files.write(partial.toPath(), Arrays.copyOf(body, 1));
            InputStream tail = new java.io.ByteArrayInputStream(body, 1, 4096) {
                @Override
                public int read(byte[] buffer, int offset, int length) {
                    assertEquals(remainingDuringRead, policy.availableMemory());
                    return super.read(buffer, offset, length);
                }
            };
            DownloadService.sharedClient = originalClient
                .newBuilder()
                .addInterceptor((chain) -> {
                    assertEquals("bytes=1-", chain.request().header("Range"));
                    return new Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_2)
                        .code(206)
                        .message("Partial Content")
                        .header("Content-Range", "bytes 1-4096/4097")
                        .header("Content-Length", "4096")
                        .body(ResponseBody.create(Okio.buffer(Okio.source(tail)), MediaType.get("application/octet-stream"), 4096))
                        .build();
                })
                .build();
            File target = new File(tempRoot, name);
            int localSlots = policy.availableLocalWork();
            AtomicBoolean copied = new AtomicBoolean();
            try (
                MockedStatic<DownloadService> service = Mockito.mockStatic(DownloadService.class, (invocation) -> {
                    if (invocation.getMethod().getName().equals("writeFileAtomic")) {
                        assertEquals(available, policy.availableMemory());
                        assertEquals(localSlots - 1, policy.availableLocalWork());
                        copied.set(true);
                    }
                    return invocation.callRealMethod();
                })
            ) {
                invokeDownloadAndVerify(worker, "https://cdn.example.test/" + name, target, hash, false, name);
                service.verify(() ->
                    DownloadService.writeHttpBody(
                        eq(partial),
                        any(InputStream.class),
                        eq(206),
                        eq(1L),
                        any(),
                        any(),
                        Mockito.anyLong(),
                        eq(expectedBuffer)
                    )
                );
            }
            assertTrue(copied.get());
            assertEquals(localSlots, policy.availableLocalWork());
            assertArrayEquals(body, Files.readAllBytes(target.toPath()));
            assertEquals(available, policy.availableMemory());
        } finally {
            policy.executor().shutdownNow();
            Files.deleteIfExists(partial.toPath());
        }
    }

    @Test
    public void truncatedInlineBrotliPlainAndSubrange206ResumeWithoutFakeErrors() throws Exception {
        installStatsCapturePlugin(STATS_URL, false);

        // 1. Inline Brotli (quality-0 wrapper: 0x0b 0x02 0x80 <raw> 0x03) truncated HTTP 200 resumes cleanly.
        byte[] raw = "hello brotli manifest resume payload".getBytes(StandardCharsets.UTF_8);
        byte[] brotli = new byte[raw.length + 4];
        brotli[0] = 0x0b;
        brotli[1] = 0x02;
        brotli[2] = (byte) 0x80;
        System.arraycopy(raw, 0, brotli, 3, raw.length);
        brotli[brotli.length - 1] = 0x03;
        String rawHash = sha256(raw);
        AtomicInteger brotliReqs = new AtomicInteger();
        try (
            LoopbackServer server = new LoopbackServer((path, headers, out) -> {
                int req = brotliReqs.incrementAndGet();
                int offset = parseRangeStart(headers);
                if (req == 1) {
                    writeResponse(out, 200, null, brotli.length, Arrays.copyOf(brotli, 10));
                } else {
                    byte[] tail = Arrays.copyOfRange(brotli, offset, brotli.length);
                    writeResponse(out, 206, "bytes " + offset + "-" + (brotli.length - 1) + "/" + brotli.length, tail.length, tail);
                }
            })
        ) {
            File target = new File(tempRoot, "index.txt");
            invokeDownloadAndVerify(
                createWorker(UUID.randomUUID(), "mbr001", "capgo_manifest_mbr001", "1.0.0", 0, false),
                server.url("/index.txt.br"),
                target,
                rawHash,
                true,
                "index.txt.br"
            );
            assertArrayEquals(raw, Files.readAllBytes(target.toPath()));
            assertEquals(2, brotliReqs.get());
            assertEquals(0, countStat("download_manifest_brotli_fail"));
            assertEquals(0, countStat("download_manifest_checksum_fail"));
        }

        // 2. Plain truncated HTTP 200 resumes cleanly.
        byte[] plain = "plain manifest body that gets truncated".getBytes(StandardCharsets.UTF_8);
        String plainHash = sha256(plain);
        AtomicInteger plainReqs = new AtomicInteger();
        try (
            LoopbackServer server = new LoopbackServer((path, headers, out) -> {
                int req = plainReqs.incrementAndGet();
                int offset = parseRangeStart(headers);
                if (req == 1) {
                    writeResponse(out, 200, null, plain.length, Arrays.copyOf(plain, 12));
                } else {
                    byte[] tail = Arrays.copyOfRange(plain, offset, plain.length);
                    writeResponse(out, 206, "bytes " + offset + "-" + (plain.length - 1) + "/" + plain.length, tail.length, tail);
                }
            })
        ) {
            File target = new File(tempRoot, "plain.js");
            invokeDownloadAndVerify(
                createWorker(UUID.randomUUID(), "mpl001", "capgo_manifest_mpl001", "1.0.0", 0, false),
                server.url("/plain.js"),
                target,
                plainHash,
                false,
                "plain.js"
            );
            assertArrayEquals(plain, Files.readAllBytes(target.toPath()));
            assertEquals(2, plainReqs.get());
            assertEquals(0, countStat("download_manifest_checksum_fail"));
        }

        // 3. Server returning sub-range 206 (Content-Range: bytes 0-9/total, Content-Length: 10) resumes cleanly.
        byte[] sub = "0123456789abcdefghijKL".getBytes(StandardCharsets.UTF_8);
        String subHash = sha256(sub);
        AtomicInteger subReqs = new AtomicInteger();
        try (
            LoopbackServer server = new LoopbackServer((path, headers, out) -> {
                int req = subReqs.incrementAndGet();
                int offset = parseRangeStart(headers);
                if (req == 1) {
                    byte[] head = Arrays.copyOf(sub, 10);
                    writeResponse(out, 206, "bytes 0-9/" + sub.length, head.length, head);
                } else {
                    byte[] tail = Arrays.copyOfRange(sub, offset, sub.length);
                    writeResponse(out, 206, "bytes " + offset + "-" + (sub.length - 1) + "/" + sub.length, tail.length, tail);
                }
            })
        ) {
            File target = new File(tempRoot, "sub.js");
            invokeDownloadAndVerify(
                createWorker(UUID.randomUUID(), "msub01", "capgo_manifest_msub01", "1.0.0", 0, false),
                server.url("/sub.js"),
                target,
                subHash,
                false,
                "sub.js"
            );
            assertArrayEquals(sub, Files.readAllBytes(target.toPath()));
            assertEquals(2, subReqs.get());
            assertEquals(0, countStat("download_manifest_checksum_fail"));
        }
    }

    @Test
    public void resumedPartialRejectedOnAttemptThreeGetsFourthCleanGetFallback() throws Exception {
        byte[] body = "verified-after-clean-get-fallback!".getBytes(StandardCharsets.UTF_8);
        String hash = sha256(body);
        AtomicInteger requests = new AtomicInteger();
        List<Integer> offsets = Collections.synchronizedList(new ArrayList<>());

        try (
            LoopbackServer server = new LoopbackServer((path, headers, out) -> {
                int req = requests.incrementAndGet();
                int offset = parseRangeStart(headers);
                offsets.add(offset);
                if (req == 1) {
                    // Attempt 1: truncated 200 preserves 6 bytes in partial.
                    writeResponse(out, 200, null, body.length, Arrays.copyOf(body, 6));
                } else if (req == 2) {
                    // Attempt 2: truncated 206 appends 10 bytes (16 total in partial).
                    byte[] middle = Arrays.copyOfRange(body, offset, offset + 10);
                    writeResponse(out, 206, "bytes " + offset + "-" + (body.length - 1) + "/" + body.length, body.length - offset, middle);
                } else if (req == 3) {
                    // Attempt 3: complete-length 206 with corrupted byte triggers resume rejection.
                    byte[] corruptTail = Arrays.copyOfRange(body, offset, body.length);
                    corruptTail[0] ^= 0x01;
                    writeResponse(
                        out,
                        206,
                        "bytes " + offset + "-" + (body.length - 1) + "/" + body.length,
                        corruptTail.length,
                        corruptTail
                    );
                } else {
                    // Attempt 4: clean GET fallback with no Range header succeeds.
                    writeResponse(out, 200, null, body.length, body);
                }
            })
        ) {
            UUID workId = UUID.randomUUID();
            File target = new File(tempRoot, "fallback.js");
            invokeDownloadAndVerify(
                createWorker(workId, "mfb001", "capgo_manifest_mfb001", "1.0.0", 0, false),
                server.url("/fallback.js"),
                target,
                hash,
                false,
                "fallback.js"
            );
            assertArrayEquals(body, Files.readAllBytes(target.toPath()));
            assertEquals("Attempt 3 resume rejection must get a 4th clean GET fallback", 4, requests.get());
            assertEquals("Attempt 2 must resume from byte 6", Integer.valueOf(6), offsets.get(1));
            assertEquals("Attempt 3 must resume from byte 16", Integer.valueOf(16), offsets.get(2));
            assertEquals("4th attempt must be a clean GET without Range", Integer.valueOf(0), offsets.get(3));
        }
    }

    @Test
    public void httpEngineBodyFailureFallsBackToOkHttpOnRetry() throws Exception {
        byte[] body = "engine-fallback-payload-ok".getBytes(StandardCharsets.UTF_8);
        String hash = sha256(body);
        AtomicInteger engineCalls = new AtomicInteger();
        AtomicInteger okhttpCalls = new AtomicInteger();
        List<Boolean> okhttpHadDownloadTag = Collections.synchronizedList(new ArrayList<>());

        Http3.Transport failingEngine = (request, connectTimeoutMs, readTimeoutMs, call) -> {
            engineCalls.incrementAndGet();
            InputStream truncated = new InputStream() {
                int sent;

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (sent == 0) {
                        int n = Math.min(8, len);
                        System.arraycopy(body, 0, b, off, n);
                        sent += n;
                        return n;
                    }
                    throw new java.net.SocketException("simulated QUIC reset mid-body");
                }

                @Override
                public int read() throws IOException {
                    throw new java.net.SocketException("simulated QUIC reset mid-body");
                }
            };
            Request tagged = request.newBuilder().tag(Http3.ServedByEngine.class, Http3.ServedByEngine.TAG).build();
            return new Response.Builder()
                .request(tagged)
                .protocol(Protocol.QUIC)
                .code(200)
                .message("OK")
                .body(ResponseBody.create(Okio.buffer(Okio.source(truncated)), MediaType.get("application/octet-stream"), body.length))
                .build();
        };

        Http3.resetForTest();
        Http3.init(appContext, mock(Logger.class), 34, 7, (ctx, log) -> failingEngine);
        DownloadService.setHttpsOnly(true);
        DownloadService.sharedClient = originalClient
            .newBuilder()
            .addInterceptor((chain) -> {
                okhttpCalls.incrementAndGet();
                Request req = chain.request();
                okhttpHadDownloadTag.add(req.tag(Http3.Download.class) != null);
                String range = req.header("Range");
                if (range != null && range.startsWith("bytes=")) {
                    int start = Integer.parseInt(range.substring(6, range.length() - 1));
                    byte[] tail = Arrays.copyOfRange(body, start, body.length);
                    return new Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_2)
                        .code(206)
                        .message("Partial Content")
                        .header("Content-Range", "bytes " + start + "-" + (body.length - 1) + "/" + body.length)
                        .body(ResponseBody.create(tail, MediaType.get("application/octet-stream")))
                        .build();
                }
                return new Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_2)
                    .code(200)
                    .message("OK")
                    .body(ResponseBody.create(body, MediaType.get("application/octet-stream")))
                    .build();
            })
            .build();

        File target = new File(tempRoot, "engine.js");
        invokeDownloadAndVerify(
            createWorker(UUID.randomUUID(), "meng01", "capgo_manifest_meng01", "1.0.0", 0, false),
            "https://cdn.example.test/engine.js",
            target,
            hash,
            false,
            "engine.js"
        );
        assertArrayEquals(body, Files.readAllBytes(target.toPath()));
        assertEquals(1, engineCalls.get());
        assertEquals(1, okhttpCalls.get());
        assertEquals(List.of(false), okhttpHadDownloadTag);
    }

    @Test
    public void httpEnginePlainIoExceptionFallsBackToOkHttpOnRetry() throws Exception {
        byte[] body = "engine-plain-io-fallback".getBytes(StandardCharsets.UTF_8);
        String hash = sha256(body);
        AtomicInteger engineCalls = new AtomicInteger();
        AtomicInteger okhttpCalls = new AtomicInteger();

        Http3.Transport failingEngine = (request, connectTimeoutMs, readTimeoutMs, call) -> {
            engineCalls.incrementAndGet();
            InputStream broken = new InputStream() {
                int sent;

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (sent == 0) {
                        int n = Math.min(8, len);
                        System.arraycopy(body, 0, b, off, n);
                        sent += n;
                        return n;
                    }
                    throw new IOException("HttpEngine read failed");
                }

                @Override
                public int read() throws IOException {
                    throw new IOException("HttpEngine read failed");
                }
            };
            Request tagged = request.newBuilder().tag(Http3.ServedByEngine.class, Http3.ServedByEngine.TAG).build();
            return new Response.Builder()
                .request(tagged)
                .protocol(Protocol.QUIC)
                .code(200)
                .message("OK")
                .body(ResponseBody.create(Okio.buffer(Okio.source(broken)), MediaType.get("application/octet-stream"), body.length))
                .build();
        };

        Http3.resetForTest();
        Http3.init(appContext, mock(Logger.class), 34, 7, (ctx, log) -> failingEngine);
        DownloadService.setHttpsOnly(true);
        DownloadService.sharedClient = originalClient
            .newBuilder()
            .addInterceptor((chain) -> {
                okhttpCalls.incrementAndGet();
                Request req = chain.request();
                String range = req.header("Range");
                if (range != null && range.startsWith("bytes=")) {
                    int start = Integer.parseInt(range.substring(6, range.length() - 1));
                    byte[] tail = Arrays.copyOfRange(body, start, body.length);
                    return new Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_2)
                        .code(206)
                        .message("Partial Content")
                        .header("Content-Range", "bytes " + start + "-" + (body.length - 1) + "/" + body.length)
                        .body(ResponseBody.create(tail, MediaType.get("application/octet-stream")))
                        .build();
                }
                return new Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_2)
                    .code(200)
                    .message("OK")
                    .body(ResponseBody.create(body, MediaType.get("application/octet-stream")))
                    .build();
            })
            .build();

        File target = new File(tempRoot, "engine-plain.js");
        invokeDownloadAndVerify(
            createWorker(UUID.randomUUID(), "meng02", "capgo_manifest_meng02", "1.0.0", 0, false),
            "https://cdn.example.test/engine-plain.js",
            target,
            hash,
            false,
            "engine-plain.js"
        );
        assertArrayEquals(body, Files.readAllBytes(target.toPath()));
        assertEquals(1, engineCalls.get());
        assertEquals(1, okhttpCalls.get());
        assertTrue(DownloadService.canRetryAfterEngineBodyFailure(new IOException("HttpEngine read failed")));
        assertFalse(DownloadService.canRetryAfterEngineBodyFailure(new IOException("download_stopped")));
    }

    @Test
    public void liveProcessSendStatsAsyncRoutesThroughEnqueueStatsAndSkipsPreview() throws Exception {
        OkHttpClient mockClient = mock(OkHttpClient.class);
        DownloadService.sharedClient = mockClient;
        CapgoUpdater impl = installStatsCapturePlugin(STATS_URL, false);

        DownloadService worker = createWorker(UUID.randomUUID(), "mstat1", "capgo_manifest_mstat1", "2.0.0", 0, false);
        Method send = DownloadService.class.getDeclaredMethod("sendStatsAsync", String.class, String.class, Map.class);
        send.setAccessible(true);
        send.invoke(worker, "download_manifest_start", "2.0.0", Collections.singletonMap("attempt_id", "mstat1"));

        verify(impl).enqueueStats(
            eq("download_manifest_start"),
            eq("2.0.0"),
            eq(""),
            eq(Collections.singletonMap("attempt_id", "mstat1")),
            eq(null),
            eq("app.queued")
        );
        verify(mockClient, never()).newCall(any());

        // Preview session must suppress stats completely (neither enqueueStats nor direct HTTP call).
        impl.previewSession = true;
        Mockito.clearInvocations(impl, mockClient);
        send.invoke(worker, "download_manifest_complete", "2.0.0", Collections.singletonMap("attempt_id", "mstat1"));
        verify(impl, never()).enqueueStats(anyString(), anyString(), anyString(), any(), any(), any());
        verify(mockClient, never()).newCall(any());
    }

    private CapgoUpdater installStatsCapturePlugin(String statsUrl, boolean previewSession) {
        CapacitorUpdaterPlugin plugin = mock(CapacitorUpdaterPlugin.class);
        PluginConfig pluginConfig = mock(PluginConfig.class);
        when(pluginConfig.getBoolean("httpsOnly", true)).thenReturn(false);
        when(plugin.getConfig()).thenReturn(pluginConfig);
        CapgoUpdater impl = mock(CapgoUpdater.class);
        impl.appId = "app.changed";
        impl.statsUrl = statsUrl;
        impl.previewSession = previewSession;
        when(impl.enqueueStats(anyString(), anyString(), anyString(), any(), any(), any())).thenAnswer((inv) -> {
            String action = inv.getArgument(0);
            recordedStatsActions.add(action);
            JSONObject payload = new JSONObject();
            payload.put("action", action);
            payload.put("version_name", inv.getArgument(1));
            Map<String, String> meta = inv.getArgument(3);
            if (meta != null) payload.put("metadata", new JSONObject(meta));
            recordedStatsPayloads.add(payload);
            return true;
        });
        plugin.implementation = impl;
        activePlugin = plugin;
        CapacitorUpdaterPlugin.registerLoadedPlugin(plugin);
        return impl;
    }

    private DownloadService createWorker(UUID workId, String id, String dest, String version, int runAttemptCount, boolean stopped) {
        WorkerParameters params = mock(WorkerParameters.class);
        when(params.getId()).thenReturn(workId);
        when(params.getRunAttemptCount()).thenReturn(runAttemptCount);
        when(params.getProgressUpdater()).thenReturn(mock(ProgressUpdater.class));
        when(params.getInputData()).thenReturn(
            new Data.Builder()
                .putString(DownloadService.ID, id)
                .putString(DownloadService.DOCDIR, docsDir.getAbsolutePath())
                .putString(DownloadService.FILEDEST, dest)
                .putString(DownloadService.VERSION, version)
                .putString(DownloadService.SESSIONKEY, "")
                .putString(DownloadService.CHECKSUM, "")
                .putString(DownloadService.PUBLIC_KEY, "")
                .putString(DownloadService.APP_ID, "app.queued")
                .putString(DownloadService.STATS_URL, STATS_URL)
                .putBoolean(DownloadService.IS_MANIFEST, true)
                .putBoolean(DownloadService.HTTP3, false)
                .build()
        );
        DownloadService worker = spy(new DownloadService(appContext, params));
        if (stopped) {
            doReturn(true).when(worker).isStopped();
        }
        return worker;
    }

    private static void invokeDownloadAndVerify(
        DownloadService worker,
        String url,
        File target,
        String hash,
        boolean isBrotli,
        String fileName
    ) throws Exception {
        Method method = DownloadService.class.getDeclaredMethod(
            "downloadAndVerify",
            String.class,
            File.class,
            File.class,
            String.class,
            String.class,
            CryptoCipher.DecryptionSession.class,
            boolean.class,
            String.class
        );
        method.setAccessible(true);
        method.invoke(worker, url, target, null, hash, null, new CryptoCipher.DecryptionSession("", ""), isBrotli, fileName);
    }

    private int countStat(String action) {
        int count = 0;
        synchronized (recordedStatsActions) {
            for (String item : recordedStatsActions) {
                if (action.equals(item)) count++;
            }
        }
        return count;
    }

    private static JSONObject entry(String fileName, String hash, String url) throws Exception {
        return new JSONObject().put("file_name", fileName).put("file_hash", hash).put("download_url", url);
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(data);
        return CryptoCipher.digestToHex(digest);
    }

    private static int parseRangeStart(Map<String, String> headers) {
        String range = headers.get("range");
        if (range == null || !range.startsWith("bytes=")) return 0;
        int dash = range.indexOf('-', 6);
        return Integer.parseInt(range.substring(6, dash >= 0 ? dash : range.length()));
    }

    private static void writeResponse(
        OutputStream out,
        int status,
        String contentRange,
        int contentLength,
        byte[] body
    ) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(" test\r\n");
        if (contentRange != null) {
            sb.append("Content-Range: ").append(contentRange).append("\r\n");
        }
        sb.append("Content-Length: ").append(contentLength).append("\r\nConnection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        if (body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }

    private interface LoopbackHandler {
        void handle(String path, Map<String, String> headers, OutputStream out) throws IOException;
    }

    private static final class LoopbackServer implements AutoCloseable {

        private final ServerSocket socket;
        private final Thread thread;

        LoopbackServer(LoopbackHandler handler) throws IOException {
            socket = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
            thread = new Thread(() -> {
                while (!socket.isClosed()) {
                    try (Socket client = socket.accept()) {
                        BufferedReader reader = new BufferedReader(
                            new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII)
                        );
                        String requestLine = reader.readLine();
                        if (requestLine == null) continue;
                        String[] parts = requestLine.split(" ");
                        String path = parts.length > 1 ? parts[1] : "/";
                        Map<String, String> headers = new ConcurrentHashMap<>();
                        String line;
                        while ((line = reader.readLine()) != null && !line.isEmpty()) {
                            int colon = line.indexOf(':');
                            if (colon > 0) {
                                headers.put(
                                    line.substring(0, colon).trim().toLowerCase(java.util.Locale.US),
                                    line.substring(colon + 1).trim()
                                );
                            }
                        }
                        handler.handle(path, headers, client.getOutputStream());
                    } catch (IOException ignored) {
                        return;
                    }
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        String url(String path) {
            return "http://127.0.0.1:" + socket.getLocalPort() + path;
        }

        @Override
        public void close() throws IOException, InterruptedException {
            socket.close();
            thread.join(2000);
        }
    }
}
