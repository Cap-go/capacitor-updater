package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.content.Context;
import androidx.work.Data;
import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** Manifest downloads against a server that is down for a while. Single-file cases use a virtual clock. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ManifestRetriesTest {

    private static final int DROP = 0;

    private final AtomicLong now = new AtomicLong();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final Semaphore progress = new Semaphore(0);
    private final LongSupplier realClock = ManifestRetries.clock;
    private final ManifestRetries.Pause realPause = ManifestRetries.pause;
    private Context context;
    private MockWebServer server;
    private Method download;

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        DownloadService.setLogger(mock(Logger.class));
        DownloadService.setHttpsOnly(false);
        ManifestRetries.clock = now::get;
        ManifestRetries.pause = now::addAndGet;
        server = new MockWebServer();
        download = DownloadService.class.getDeclaredMethod(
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
    }

    @After
    public void tearDown() throws Exception {
        ManifestRetries.clock = realClock;
        ManifestRetries.pause = realPause;
        DownloadService.setHttpsOnly(true);
        server.shutdown();
    }

    @Test
    public void oneSecondDropRecovers() throws Exception {
        assertRecovers(DROP, 1_000);
    }

    @Test
    public void fiveSecondDropRecovers() throws Exception {
        assertRecovers(DROP, 5_000);
    }

    @Test
    public void offlineThenOnlineRecovers() throws Exception {
        // Nothing listens on the port for 3 s, so every connection is refused, then the server comes up.
        int port;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        String run = UUID.randomUUID().toString();
        byte[] body = "file-0".getBytes(StandardCharsets.UTF_8);
        JSONArray manifest = new JSONArray().put(
            new JSONObject()
                .put("file_name", "file-0.js")
                .put("file_hash", CryptoCipher.sha256Hex(body, 0, body.length))
                .put("download_url", "http://127.0.0.1:" + port + "/" + run + "/file-0.js")
        );
        serve((path) -> 200);
        AtomicBoolean online = new AtomicBoolean();
        ManifestRetries.pause = (ms) -> {
            if (now.addAndGet(ms) >= 3_000 && online.compareAndSet(false, true)) {
                try {
                    server.start(java.net.InetAddress.getByName("127.0.0.1"), port);
                } catch (java.io.IOException e) {
                    throw new AssertionError(e);
                }
            }
        };
        File staging = run(manifest, false);
        assertEquals("file-0", new String(Files.readAllBytes(new File(staging, "file-0.js").toPath()), StandardCharsets.UTF_8));
        assertTrue("recovered at " + now.get(), now.get() <= 2.5 * 3_000 + 500);
    }

    @Test
    public void serverErrorKeepsTheQuickAttemptsOnly() throws Exception {
        // HTTP errors are answers from the server: they never start the longer waits.
        for (int status : new int[] { 500, 503, 504 }) {
            requests.set(0);
            now.set(0);
            serve((path) -> now.get() < 3_000 ? status : 200);
            assertFails(manifest(1), false);
            assertEquals("status " + status, ManifestRetries.QUICK_ATTEMPTS, requests.get());
            assertEquals("status " + status, 750, now.get());
        }
    }

    @Test
    public void deadServerGetsNoMoreRequestsThanBefore() throws Exception {
        serve((path) -> 503);
        assertFails(manifest(200), false);
        int before = DownloadService.manifestMaxConcurrentFiles() * ManifestRetries.QUICK_ATTEMPTS;
        assertTrue("requests " + requests.get(), requests.get() <= before);
    }

    @Test
    public void deadNetworkCostsAtMostThreeProbes() throws Exception {
        serve((path) -> DROP);
        assertFails(manifest(1), false);
        assertEquals(ManifestRetries.QUICK_ATTEMPTS + ManifestRetries.MAX_PROBES, requests.get());
        // 0.75 s of quick waits, then 1, 2 and 4 s with up to 25% jitter.
        assertTrue("gave up at " + now.get(), now.get() >= 7_750 && now.get() <= 9_500);
    }

    @Test
    public void deadNetworkWithManyFilesCostsAtMostThreeProbes() throws Exception {
        serve((path) -> DROP);
        assertFails(manifest(200), false);
        int before = DownloadService.manifestMaxConcurrentFiles() * ManifestRetries.QUICK_ATTEMPTS;
        assertTrue("requests " + requests.get(), requests.get() <= before + ManifestRetries.MAX_PROBES);
    }

    @Test
    public void manyFilesRideOutADrop() throws Exception {
        // Concurrent waits overlap. Summing 32 workers' sleeps can expire a 15 s window in milliseconds.
        ManifestRetries.clock = realClock;
        ManifestRetries.pause = realPause;
        AtomicLong firstRequest = new AtomicLong(-1);
        serve((path) -> {
            long arrived = realClock.getAsLong();
            firstRequest.compareAndSet(-1, arrived);
            if (arrived - firstRequest.get() < 3_000) {
                if (!path.endsWith("/file-0.js")) Thread.sleep(100);
                return DROP;
            }
            Thread.sleep(250);
            return 200;
        });
        File staging = run(manifest(40), false);
        for (int i = 0; i < 40; i++) {
            assertEquals(
                "file-" + i,
                new String(Files.readAllBytes(new File(staging, "file-" + i + ".js").toPath()), StandardCharsets.UTF_8)
            );
        }
        // The drop was hit: some requests failed and were tried again.
        assertTrue("requests " + requests.get(), requests.get() > 40);
    }

    @Test
    public void serverErrorAfterADropEndsTheOutage() throws Exception {
        serve((path) -> now.get() < 1_000 ? DROP : 503);
        assertFails(manifest(1), false);
        // Three quick tries in the drop, then the first probe gets a 503 and the download fails.
        assertEquals(ManifestRetries.QUICK_ATTEMPTS + 1, requests.get());
    }

    @Test
    public void workManagerRetryKeepsTheQuickAttemptsOnly() throws Exception {
        serve((path) -> DROP);
        assertFails(manifest(1), true);
        assertEquals(ManifestRetries.QUICK_ATTEMPTS, requests.get());
    }

    @Test
    public void slowTimeoutsAddOneProbeAtMost() throws Exception {
        // Every request hangs until a 20 s read timeout.
        serve((path) -> {
            now.addAndGet(20_000);
            return DROP;
        });
        assertFails(manifest(1), false);
        // The first probe wait opens the window and the next timeout uses it up.
        assertEquals(ManifestRetries.QUICK_ATTEMPTS + 1, requests.get());
    }

    @Test
    public void permanentErrorFailsWithoutWaiting() throws Exception {
        for (int status : new int[] { 404, 403, 429 }) {
            requests.set(0);
            serve((path) -> status);
            assertFails(manifest(1), false);
            assertEquals(1, requests.get());
            assertEquals(0, now.get());
        }
    }

    @Test(timeout = 20_000)
    public void permanentErrorOfOneFileEndsTheProbeOfAnother() throws Exception {
        CountDownLatch probing = new CountDownLatch(1);
        ManifestRetries.pause = (ms) -> {
            // Past the two quick waits: the file probes the outage.
            if (now.addAndGet(ms) > 1_000) {
                probing.countDown();
                Thread.sleep(ms);
            }
        };
        serve((path) -> {
            if (!path.endsWith("/file-1.js")) return DROP;
            probing.await(10, TimeUnit.SECONDS);
            return 404;
        });

        assertFails(manifest(2), false);

        assertEquals(0, probing.getCount());
        assertTrue("requests " + requests.get(), requests.get() <= 1 + ManifestRetries.QUICK_ATTEMPTS + 1);
    }

    @Test
    public void stopDuringAProbeWaitEndsItWithinOneStep() throws Exception {
        AtomicInteger pausesAfterStop = new AtomicInteger();
        ManifestRetries.pause = (ms) -> {
            assertTrue(ms <= 50);
            if (stopped.get()) pausesAfterStop.incrementAndGet();
            if (now.addAndGet(ms) > 1_000) stopped.set(true);
        };
        serve((path) -> DROP);

        assertFails(manifest(1), false);

        assertTrue(stopped.get());
        assertEquals(0, pausesAfterStop.get());
        assertEquals(ManifestRetries.QUICK_ATTEMPTS, requests.get());
    }

    @Test(timeout = 20_000)
    public void filesWaitForTheProbeWithoutRequests() throws Exception {
        ManifestRetries retries = new ManifestRetries(true, () -> false, () -> false);
        // This thread used its quick tries on a drop and becomes the probe.
        assertTrue(fails(retries, ManifestRetries.QUICK_ATTEMPTS - 1));
        assertTrue(retries.await(ManifestRetries.QUICK_ATTEMPTS, true, true, () -> false));
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        ManifestRetries.pause = (ms) -> {
            holding.countDown();
            assertTrue(resume.await(5, TimeUnit.SECONDS));
        };
        FutureTask<Boolean> waiting = new FutureTask<>(() -> {
            assertTrue(retries.await(ManifestRetries.QUICK_ATTEMPTS, true, true, () -> false));
            return retries.beforeRequest(() -> false);
        });
        new Thread(waiting).start();
        try {
            assertTrue(holding.await(5, TimeUnit.SECONDS));
            assertFalse(waiting.isDone());
            assertTrue(retries.beforeRequest(() -> false));
            retries.succeeded();
        } finally {
            resume.countDown();
        }
        assertTrue(waiting.get(5, TimeUnit.SECONDS));
    }

    @Test
    public void watchdogCancelsOnlyAnUnrecoveredProbe() throws Exception {
        for (boolean recovered : new boolean[] { true, false }) {
            ManifestRetries retries = new ManifestRetries(true, () -> false, () -> false);
            assertTrue(retries.await(3, true, true, () -> false));
            AtomicBoolean cancelled = new AtomicBoolean();
            try (ManifestRetries.ProbeTimeout watchdog = retries.watchProbe(() -> cancelled.set(true))) {
                if (recovered) assertTrue(retries.succeeded());
                now.addAndGet(ManifestRetries.LONG_WAIT_WINDOW_MS);
                watchdog.timedOut();
                assertEquals(!recovered, cancelled.get());
                assertEquals(recovered, retries.succeeded());
            }
        }
    }

    @Test
    public void lateSuccessfulProbeCannotInstallAFile() throws Exception {
        serve((path) -> {
            if (requests.get() <= ManifestRetries.QUICK_ATTEMPTS) return DROP;
            now.addAndGet(ManifestRetries.LONG_WAIT_WINDOW_MS);
            return 200;
        });
        assertFails(manifest(1), false);
        assertEquals(ManifestRetries.QUICK_ATTEMPTS + 1, requests.get());
    }

    @Test
    public void inFlightProbeCannotOutliveTheSharedWindow() throws Exception {
        ManifestRetries retries = new ManifestRetries(true, () -> false, () -> false);
        assertTrue(retries.await(3, true, true, () -> false));
        assertEquals(ManifestRetries.LONG_WAIT_WINDOW_MS - now.get(), retries.remainingProbeMillis());
        now.set(ManifestRetries.LONG_WAIT_WINDOW_MS);
        FutureTask<Boolean> held = new FutureTask<>(() -> retries.beforeRequest(() -> false));
        new Thread(held).start();
        assertFalse(held.get(5, TimeUnit.SECONDS));
        assertFalse(retries.succeeded());
        assertFalse(retries.beforeRequest(() -> false));
    }

    @Test
    public void retryableAnswerAndRejectedResumeReleaseSiblings() throws Exception {
        for (boolean clean : new boolean[] { false, true }) {
            AtomicBoolean launch = new AtomicBoolean();
            ManifestRetries retries = new ManifestRetries(true, () -> false, launch::get);
            assertTrue(retries.await(3, true, true, () -> false));
            long start = now.get();
            assertTrue(retries.await(clean ? 4 : 1, true, false, clean, () -> false));
            assertEquals(clean ? 750 : 250, now.get() - start);
            launch.set(true);
            FutureTask<Boolean> held = new FutureTask<>(() -> retries.beforeRequest(() -> false));
            new Thread(held).start();
            assertTrue(held.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void probesAreSharedByAllFiles() throws Exception {
        ManifestRetries retries = new ManifestRetries(true, () -> false, () -> false);
        int probes = 0;
        for (int file = 0; file < 50; file++) {
            assertTrue(fails(retries, ManifestRetries.QUICK_ATTEMPTS - 1));
            // Each file probes, gets an answer, and fails again in a new drop.
            if (!retries.await(ManifestRetries.QUICK_ATTEMPTS, true, true, () -> false)) break;
            assertTrue(retries.beforeRequest(() -> false));
            retries.succeeded();
            probes++;
        }
        assertEquals(ManifestRetries.MAX_PROBES, probes);
    }

    @Test
    public void clockJumpDuringAProbeWaitSendsNoMoreRequests() throws Exception {
        ManifestRetries.pause = (ms) -> now.addAndGet(requests.get() == ManifestRetries.QUICK_ATTEMPTS ? 20_000 : ms);
        serve((path) -> DROP);
        assertFails(manifest(1), false);
        assertEquals(ManifestRetries.QUICK_ATTEMPTS, requests.get());
    }

    @Test
    public void clockJumpKeepsTheQuickWaits() throws Exception {
        ManifestRetries.pause = (ms) -> now.addAndGet(20_000);
        ManifestRetries retries = new ManifestRetries(true, () -> false, () -> false);
        assertTrue(retries.await(1, true, true, () -> false));
        assertFalse(retries.await(ManifestRetries.QUICK_ATTEMPTS, true, true, () -> false));
        assertTrue(new ManifestRetries(true, () -> false, () -> false).await(2, true, true, () -> false));
    }

    @Test
    public void failureOfAnotherFileInTheLastPauseSendsNoMoreRequests() throws Exception {
        AtomicBoolean otherFailed = new AtomicBoolean();
        ManifestRetries.pause = (ms) -> {
            now.addAndGet(ms);
            // Only the last pause of a wait is shorter than a full step.
            if (requests.get() == ManifestRetries.QUICK_ATTEMPTS && ms < 50) otherFailed.set(true);
        };
        serve((path) -> DROP);
        Method downloadFile = Arrays.stream(DownloadService.class.getDeclaredMethods())
            .filter((method) -> method.getName().equals("downloadAndVerify"))
            .filter((method) -> Arrays.asList(method.getParameterTypes()).contains(ManifestRetries.class))
            .findFirst()
            .get();
        downloadFile.setAccessible(true);
        DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
        doReturn(context).when(worker).getApplicationContext();
        doReturn(UUID.randomUUID()).when(worker).getId();
        doReturn(new Data.Builder().putString(DownloadService.VERSION, "2.0.0").putString(DownloadService.ID, "id").build())
            .when(worker)
            .getInputData();
        doReturn(false).when(worker).isStopped();
        // A wait without a shorter last pause (1 in 50) cannot be recognised: try again.
        for (int run = 0; run < 10 && !otherFailed.get(); run++) {
            requests.set(0);
            ManifestRetries retries = new ManifestRetries(true, otherFailed::get, () -> false);
            File target = new File(context.getFilesDir(), "last-pause.js");
            String url = server.url("/file-0.js").toString();
            BooleanSupplier running = () -> false;
            CryptoCipher.DecryptionSession session = new CryptoCipher.DecryptionSession("", "");
            assertThrows(InvocationTargetException.class, () ->
                downloadFile.invoke(worker, url, target, null, "hash", null, session, false, "file-0.js", null, running, retries)
            );
        }
        assertTrue(otherFailed.get());
        assertEquals(ManifestRetries.QUICK_ATTEMPTS, requests.get());
    }

    @Test
    public void stopInTheLastPauseSendsNoMoreRequests() throws Exception {
        ManifestRetries.pause = (ms) -> {
            now.addAndGet(ms);
            if (requests.get() == ManifestRetries.QUICK_ATTEMPTS && ms < 50) stopped.set(true);
        };
        serve((path) -> DROP);
        for (int run = 0; run < 10 && !stopped.get(); run++) {
            requests.set(0);
            assertFails(manifest(1), false);
        }
        assertTrue(stopped.get());
        assertEquals(ManifestRetries.QUICK_ATTEMPTS, requests.get());
    }

    @Test
    public void launchThatJoinsDuringAProbeWaitEndsItWithinOneStep() throws Exception {
        for (int probe = 0; probe < ManifestRetries.MAX_PROBES; probe++) {
            // First step, mid wait, and the last full step of the shortest wait.
            for (long joinsAfter : new long[] { 1, 500, (1_000L << probe) - 1 }) {
                AtomicBoolean launch = new AtomicBoolean();
                ManifestRetries joining = new ManifestRetries(true, () -> false, launch::get);
                // Use up the earlier probes of this download.
                for (int used = 0; used < probe; used++) {
                    assertTrue(joining.await(ManifestRetries.QUICK_ATTEMPTS, true, true, () -> false));
                    joining.succeeded();
                }
                long start = now.get();
                ManifestRetries.pause = (ms) -> {
                    if (now.addAndGet(ms) >= start + joinsAfter) launch.set(true);
                };
                assertFalse(joining.await(ManifestRetries.QUICK_ATTEMPTS, true, true, () -> false));
                long waited = now.get() - start;
                assertTrue("joined after " + joinsAfter + ", waited " + waited, waited >= joinsAfter && waited < joinsAfter + 50);
                ManifestRetries.pause = now::addAndGet;
            }
        }
    }

    @Test
    public void launchThatJoinsDuringAProbeWaitSendsNoMoreRequests() throws Exception {
        AtomicBoolean launch = new AtomicBoolean();
        AtomicInteger pausesAfterJoin = new AtomicInteger();
        ManifestRetries.pause = (ms) -> {
            if (launch.get()) pausesAfterJoin.incrementAndGet();
            // Past the two quick waits: the file probes the outage.
            if (now.addAndGet(ms) > 1_000) launch.set(true);
        };
        serve((path) -> DROP);
        withPlugin((plugin) -> {
            when(plugin.isLaunchWaitingForUpdate()).thenAnswer((call) -> launch.get());
            assertFails(manifest(1), false);
        });
        assertTrue(launch.get());
        assertEquals(0, pausesAfterJoin.get());
        assertEquals(ManifestRetries.QUICK_ATTEMPTS, requests.get());
    }

    @Test
    public void quickWaitsAndServerErrorsNeverReadTheLaunch() throws Exception {
        ManifestRetries retries = new ManifestRetries(
            true,
            () -> false,
            () -> {
                throw new AssertionError("launch read outside an outage");
            }
        );
        assertTrue(fails(retries, ManifestRetries.QUICK_ATTEMPTS - 1));
        assertFalse(retries.await(ManifestRetries.QUICK_ATTEMPTS, true, false, () -> false));
        assertTrue(retries.beforeRequest(() -> false));
    }

    @Test
    public void quickWaitsKeepTheirLengthAndProbesDouble() throws Exception {
        ManifestRetries retries = new ManifestRetries(true, () -> false, () -> false);
        for (int attempt = 1; attempt < ManifestRetries.QUICK_ATTEMPTS; attempt++) {
            long start = now.get();
            assertTrue(retries.await(attempt, true, true, () -> false));
            // Exactly the waits from before this change, without jitter.
            assertEquals(250L * attempt, now.get() - start);
        }
        for (int probe = 0; probe < ManifestRetries.MAX_PROBES; probe++) {
            long start = now.get();
            assertTrue(retries.await(ManifestRetries.QUICK_ATTEMPTS + probe, true, true, () -> false));
            long base = 1_000L << probe;
            long waited = now.get() - start;
            assertTrue("probe " + probe + " waited " + waited, waited >= base && waited <= base + base / 4);
        }
        assertFalse(retries.await(ManifestRetries.MAX_ATTEMPTS, true, true, () -> false));
    }

    @Test
    public void waitingLaunchKeepsTheQuickAttemptsOnlyAndIsNeverChanged() throws Exception {
        withPlugin((plugin) -> {
            when(plugin.isLaunchWaitingForUpdate()).thenReturn(true);
            serve((path) -> DROP);
            assertFails(manifest(1), false);
            assertEquals(ManifestRetries.QUICK_ATTEMPTS, requests.get());
            verify(plugin, times(1)).isLaunchWaitingForUpdate();
            verifyNoMoreInteractions(plugin);

            when(plugin.isLaunchWaitingForUpdate()).thenReturn(false);
            now.set(0);
            assertRecovers(DROP, 5_000);
        });
    }

    @Test
    public void onlyRequestsWithoutAnAnswerAreDrops() {
        assertTrue(DownloadService.isNetworkDrop(new java.net.SocketTimeoutException("timeout")));
        assertTrue(DownloadService.isNetworkDrop(new java.net.ConnectException("refused")));
        assertTrue(DownloadService.isNetworkDrop(new java.net.UnknownHostException("offline")));
        assertTrue(DownloadService.isNetworkDrop(new java.io.IOException("unexpected end of stream", new java.io.EOFException())));
        assertTrue(DownloadService.isNetworkDrop(new java.net.ProtocolException("unexpected end of stream")));
        assertTrue(DownloadService.isNetworkDrop(new javax.net.ssl.SSLException("abort", new java.net.SocketException("reset"))));
        assertTrue(DownloadService.isNetworkDrop(new java.io.InterruptedIOException("timeout")));
        assertFalse(
            DownloadService.isNetworkDrop(new okhttp3.internal.http2.StreamResetException(okhttp3.internal.http2.ErrorCode.REFUSED_STREAM))
        );
        assertFalse(DownloadService.isNetworkDrop(new javax.net.ssl.SSLHandshakeException("bad certificate")));
        assertTrue(
            DownloadService.isNetworkDrop(
                new javax.net.ssl.SSLException("Read error: ssl=0x7b: I/O error during system call, Connection reset by peer")
            )
        );
        assertFalse(DownloadService.isNetworkDrop(new javax.net.ssl.SSLException("Unrecognized SSL message, plaintext connection?")));
        assertFalse(DownloadService.isNetworkDrop(new java.net.ProtocolException("Too many follow-up requests")));
        assertFalse(DownloadService.isNetworkDrop(new DownloadService.DownloadRetryException("Unexpected response code: 503")));
        assertFalse(
            DownloadService.isNetworkDrop(
                new DownloadService.DownloadRetryException("resumed_partial_failed_verification", new java.net.SocketException())
            )
        );
        assertFalse(DownloadService.isNetworkDrop(new java.io.IOException("Unexpected response code: 404")));
        // A body that stopped before its advertised length lost the connection; a short but whole range did not.
        assertTrue(DownloadService.isNetworkDrop(DownloadService.DownloadRetryException.incompleteBody(true)));
        assertFalse(DownloadService.isNetworkDrop(DownloadService.DownloadRetryException.incompleteBody(false)));
        assertTrue(DownloadService.isManifestBodyCut(400, 200, null, 0, 1000));
        assertFalse(DownloadService.isManifestBodyCut(1000, 200, null, 0, 1000));
        assertFalse(DownloadService.isManifestBodyCut(400, 200, null, 0, -1));
        assertTrue(DownloadService.isManifestBodyCut(700, 206, "bytes 500-999/1000", 500, 500));
        assertFalse(DownloadService.isManifestBodyCut(800, 206, "bytes 500-799/1000", 500, 300));
        assertTrue(DownloadService.isManifestBodyCut(700, 206, null, 500, 500));
    }

    @Test
    public void rejectedResumeAfterTheQuickTriesGetsOneCleanRetry() throws Exception {
        assertTrue(
            DownloadService.isResumedManifestRejection(
                new DownloadService.DownloadRetryException("resumed_partial_failed_verification", null, true)
            )
        );
        assertFalse(
            DownloadService.isResumedManifestRejection(new DownloadService.DownloadRetryException("Unexpected response code: 503"))
        );
        ManifestRetries retries = new ManifestRetries(
            true,
            () -> false,
            () -> {
                throw new AssertionError("launch read outside an outage");
            }
        );
        long start = now.get();
        assertTrue(retries.await(ManifestRetries.QUICK_ATTEMPTS + 1, true, false, true, () -> false));
        assertEquals(750, now.get() - start);
        assertFalse(retries.await(ManifestRetries.QUICK_ATTEMPTS + 2, true, false, false, () -> false));
    }

    @Test
    public void answerDuringAProbeWaitEndsItAndALaterLaunchKeepsTheFilesGoing() throws Exception {
        AtomicBoolean launch = new AtomicBoolean();
        ManifestRetries retries = new ManifestRetries(true, () -> false, launch::get);
        ManifestRetries.pause = (ms) -> {
            // Another file's request gets an answer 200 ms into the probe wait; then a launch joins.
            if (now.addAndGet(ms) >= 950 && now.get() < 1_000) {
                retries.succeeded();
                launch.set(true);
            }
        };
        assertTrue(fails(retries, ManifestRetries.QUICK_ATTEMPTS - 1));
        assertTrue(retries.await(ManifestRetries.QUICK_ATTEMPTS, true, true, () -> false));
        assertTrue("waited " + now.get(), now.get() < 1_100);
        assertTrue(retries.beforeRequest(() -> false));
    }

    @Test(timeout = 20_000)
    public void heldFileLetsTheProbeReportItsErrorFirst() throws Exception {
        AtomicBoolean failed = new AtomicBoolean();
        ManifestRetries retries = new ManifestRetries(true, failed::get, () -> false);
        assertTrue(retries.await(ManifestRetries.QUICK_ATTEMPTS, true, true, () -> false));
        AtomicInteger heldSteps = new AtomicInteger();
        ManifestRetries.pause = (ms) -> {
            now.addAndGet(ms);
            if (heldSteps.incrementAndGet() == 5) failed.set(true);
        };
        FutureTask<Boolean> other = new FutureTask<>(() -> retries.beforeRequest(() -> false));
        // The probe gets a 503: the outage is lost, the held file waits until the download failed.
        assertFalse(retries.await(ManifestRetries.QUICK_ATTEMPTS + 1, true, false, () -> false));
        new Thread(other).start();
        assertFalse(other.get(5, TimeUnit.SECONDS));
        assertEquals(5, heldSteps.get());

        // Without a recorded failure it gives up after a bounded wait.
        ManifestRetries lost = new ManifestRetries(true, () -> false, () -> false);
        assertTrue(lost.await(ManifestRetries.QUICK_ATTEMPTS, true, true, () -> false));
        assertFalse(lost.await(ManifestRetries.QUICK_ATTEMPTS + 1, true, false, () -> false));
        FutureTask<Boolean> held = new FutureTask<>(() -> lost.beforeRequest(() -> false));
        heldSteps.set(0);
        ManifestRetries.pause = (ms) -> heldSteps.incrementAndGet();
        new Thread(held).start();
        assertFalse(held.get(5, TimeUnit.SECONDS));
        assertEquals(20, heldSteps.get());
    }

    @Test(timeout = 20_000)
    public void probeThatDiesReleasesTheHeldFiles() throws Exception {
        ManifestRetries retries = new ManifestRetries(true, () -> false, () -> false);
        assertTrue(retries.await(ManifestRetries.QUICK_ATTEMPTS, true, true, () -> false));
        retries.abandon();
        ManifestRetries.pause = (ms) -> now.addAndGet(ms);
        FutureTask<Boolean> held = new FutureTask<>(() -> retries.beforeRequest(() -> false));
        new Thread(held).start();
        assertFalse(held.get(5, TimeUnit.SECONDS));
    }

    @Test(timeout = 20_000)
    public void fileHeldByALostOutageFailsRetryablyWithoutARequest() throws Exception {
        serve((path) -> 200);
        Method downloadFile = Arrays.stream(DownloadService.class.getDeclaredMethods())
            .filter((method) -> method.getName().equals("downloadAndVerify"))
            .filter((method) -> Arrays.asList(method.getParameterTypes()).contains(ManifestRetries.class))
            .findFirst()
            .get();
        downloadFile.setAccessible(true);
        DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
        doReturn(context).when(worker).getApplicationContext();
        doReturn(UUID.randomUUID()).when(worker).getId();
        doReturn(new Data.Builder().putString(DownloadService.VERSION, "2.0.0").putString(DownloadService.ID, "id").build())
            .when(worker)
            .getInputData();
        doReturn(false).when(worker).isStopped();
        // This thread probes an outage, then a launch joins: the outage is lost while another file waits.
        AtomicBoolean launch = new AtomicBoolean();
        ManifestRetries retries = new ManifestRetries(true, () -> false, launch::get);
        assertTrue(retries.await(ManifestRetries.QUICK_ATTEMPTS, true, true, () -> false));
        launch.set(true);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread held = new Thread(() -> {
            File target = new File(context.getFilesDir(), "held.js");
            CryptoCipher.DecryptionSession session = new CryptoCipher.DecryptionSession("", "");
            BooleanSupplier running = () -> false;
            String url = server.url("/file-0.js").toString();
            try {
                downloadFile.invoke(worker, url, target, null, "hash", null, session, false, "held.js", null, running, retries);
            } catch (InvocationTargetException e) {
                thrown.set(e.getCause());
            } catch (IllegalAccessException e) {
                thrown.set(e);
            }
        });
        held.start();
        held.join(10_000);
        assertEquals(0, requests.get());
        assertTrue(String.valueOf(thrown.get()), thrown.get() instanceof DownloadService.DownloadRetryException);
        assertEquals(ManifestRetries.NETWORK_OUTAGE_ERROR, thrown.get().getMessage());
        // A WorkManager re-run can still pick the download up.
        assertTrue(DownloadService.isWorkManagerRetryableManifestError(thrown.get()));
    }

    private interface PluginTest {
        void run(CapacitorUpdaterPlugin plugin) throws Exception;
    }

    /** Runs a test with a mocked plugin as the loaded one. */
    private static void withPlugin(PluginTest test) throws Exception {
        CapacitorUpdaterPlugin plugin = mock(CapacitorUpdaterPlugin.class);
        Field loaded = CapacitorUpdaterPlugin.class.getDeclaredField("loadedPlugin");
        Field instance = CapacitorUpdaterPlugin.class.getDeclaredField("instanceLoaded");
        loaded.setAccessible(true);
        instance.setAccessible(true);
        Object oldLoaded = loaded.get(null);
        Object oldInstance = instance.get(null);
        loaded.set(null, new WeakReference<>(plugin));
        instance.set(null, true);
        try {
            test.run(plugin);
        } finally {
            loaded.set(null, oldLoaded);
            instance.set(null, oldInstance);
        }
    }

    /** Fails tries 1..n of one file in a row on a drop; false once the policy gives up. */
    private static boolean fails(ManifestRetries retries, int tries) throws Exception {
        for (int attempt = 1; attempt <= tries; attempt++) {
            if (!retries.await(attempt, true, true, () -> false)) return false;
        }
        return true;
    }

    private void assertRecovers(int failure, long downMs) throws Exception {
        serve((path) -> now.get() < downMs ? failure : 200);
        File staging = run(manifest(1), false);
        assertEquals("file-0", new String(Files.readAllBytes(new File(staging, "file-0.js").toPath()), StandardCharsets.UTF_8));
        // Doubling waits: the next try comes at most about one outage length after the network is back.
        assertTrue("recovered at " + now.get(), now.get() <= 2.5 * downMs + 500);
    }

    private void assertFails(JSONArray manifest, boolean workManagerRetry) throws Exception {
        assertThrows(InvocationTargetException.class, () -> run(manifest, workManagerRetry));
    }

    private interface Status {
        int of(String path) throws InterruptedException;
    }

    private void serve(Status status) {
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    requests.incrementAndGet();
                    String path = request.getPath();
                    int code = status.of(path);
                    if (code == DROP) return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST);
                    if (code != 200) return new MockResponse().setResponseCode(code);
                    return new MockResponse().setBody(path.substring(path.lastIndexOf('/') + 1).replace(".js", ""));
                }
            }
        );
    }

    private JSONArray manifest(int files) throws Exception {
        JSONArray manifest = new JSONArray();
        String run = UUID.randomUUID().toString();
        for (int i = 0; i < files; i++) {
            byte[] body = ("file-" + i).getBytes(StandardCharsets.UTF_8);
            manifest.put(
                new JSONObject()
                    .put("file_name", "file-" + i + ".js")
                    .put("file_hash", CryptoCipher.sha256Hex(body, 0, body.length))
                    .put("download_url", server.url("/" + run + "/file-" + i + ".js").toString())
            );
        }
        return manifest;
    }

    private File run(JSONArray manifest, boolean workManagerRetry) throws Exception {
        String id = UUID.randomUUID().toString();
        DownloadService worker = mock(DownloadService.class, CALLS_REAL_METHODS);
        doReturn(context).when(worker).getApplicationContext();
        doReturn(UUID.randomUUID()).when(worker).getId();
        doReturn(new Data.Builder().putString(DownloadService.VERSION, "2.0.0").putString(DownloadService.ID, id).build())
            .when(worker)
            .getInputData();
        doAnswer((call) -> stopped.get())
            .when(worker)
            .isStopped();
        doAnswer((call) -> {
            progress.release();
            return DownloadProgressTest.ProgressWrite.done();
        })
            .when(worker)
            .setProgressAsync(any());
        // Set by doWork() from getRunAttemptCount(), which a mocked worker does not have.
        Field retry = DownloadService.class.getDeclaredField("workManagerRetry");
        retry.setAccessible(true);
        retry.set(worker, workManagerRetry);
        download.invoke(worker, id, context.getFilesDir().getPath(), "staging_" + id, "2.0.0", "", "", manifest);
        return new File(context.getFilesDir(), "staging_" + id);
    }
}
