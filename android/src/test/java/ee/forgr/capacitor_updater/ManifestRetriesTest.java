package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.content.Context;
import androidx.work.Data;
import ee.forgr.capacitor_updater.Compat.BooleanSupplier;
import ee.forgr.capacitor_updater.Compat.LongSupplier;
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
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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

/** Manifest downloads against a server that is down for a while. Waits advance a virtual clock, so nothing sleeps. */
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
    public void shortServerErrorRecovers() throws Exception {
        assertRecovers(503, 3_000);
    }

    @Test
    public void permanentServerErrorStaysBounded() throws Exception {
        // Each worker thread has its own time here: parallel waits overlap instead of adding up.
        ThreadLocal<Long> threadTime = ThreadLocal.withInitial(() -> 0L);
        AtomicLong longest = new AtomicLong();
        ManifestRetries.clock = threadTime::get;
        ManifestRetries.pause = (ms) -> {
            threadTime.set(threadTime.get() + ms);
            longest.accumulateAndGet(threadTime.get(), Math::max);
        };
        serve((path) -> 503);

        assertFails(manifest(200), false);

        int limit = DownloadService.manifestMaxConcurrentFiles() * ManifestRetries.MAX_ATTEMPTS;
        assertTrue("requests " + requests.get(), requests.get() <= limit);
        assertTrue("waited " + longest.get(), longest.get() <= 9_700);
    }

    @Test
    public void workManagerRetryKeepsTheQuickAttemptsOnly() throws Exception {
        serve((path) -> 503);
        assertFails(manifest(1), true);
        assertEquals(ManifestRetries.QUICK_ATTEMPTS, requests.get());
    }

    @Test
    public void slowTimeoutsAddOneAttemptAtMost() throws Exception {
        // Every request hangs until a 20 s read timeout.
        serve((path) -> {
            now.addAndGet(20_000);
            return DROP;
        });
        assertFails(manifest(1), false);
        // The first longer wait opens the window and the next timeout uses it up.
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
    public void permanentErrorOfOneFileEndsTheWaitOfAnother() throws Exception {
        CountDownLatch longWait = new CountDownLatch(1);
        ManifestRetries.pause = (ms) -> {
            // Past the two quick waits: the file is riding out the outage.
            if (now.addAndGet(ms) > 1_000) {
                longWait.countDown();
                Thread.sleep(ms);
            }
        };
        serve((path) -> {
            if (!path.endsWith("/file-1.js")) return 503;
            longWait.await(10, TimeUnit.SECONDS);
            return 404;
        });

        assertFails(manifest(2), false);

        assertEquals(0, longWait.getCount());
        assertTrue("requests " + requests.get(), requests.get() <= 1 + ManifestRetries.QUICK_ATTEMPTS + 1);
    }

    @Test
    public void stopDuringAWaitEndsItWithinOneStep() throws Exception {
        AtomicInteger pausesAfterStop = new AtomicInteger();
        ManifestRetries.pause = (ms) -> {
            assertTrue(ms <= 50);
            if (stopped.get()) pausesAfterStop.incrementAndGet();
            if (now.addAndGet(ms) > 1_000) stopped.set(true);
        };
        serve((path) -> 503);

        assertFails(manifest(1), false);

        assertTrue(stopped.get());
        assertEquals(0, pausesAfterStop.get());
        assertEquals(ManifestRetries.QUICK_ATTEMPTS, requests.get());
    }

    @Test
    public void flappingFilesShareOneWindow() throws Exception {
        ManifestRetries retries = new ManifestRetries(ManifestRetries.MAX_ATTEMPTS, () -> false, () -> false);
        long longWaits = 0;
        for (int file = 0; file < 500; file++) {
            // The quick attempts never depend on the window.
            assertTrue(fails(retries, ManifestRetries.QUICK_ATTEMPTS - 1));
            long start = now.get();
            for (int attempt = ManifestRetries.QUICK_ATTEMPTS; retries.await(attempt, () -> false); attempt++);
            longWaits += now.get() - start;
        }
        assertTrue("waited " + longWaits, longWaits >= 7_000 && longWaits <= ManifestRetries.LONG_WAIT_WINDOW_MS);
    }

    @Test(timeout = 60_000)
    public void filesThatFinishDuringALongWaitDoNotExtendTheWindow() throws Exception {
        // File 0 always fails, 4.2 s per request. In each of its two long waits another file is saved.
        AtomicInteger flakyRequests = new AtomicInteger();
        AtomicInteger seen = new AtomicInteger();
        AtomicInteger overlaps = new AtomicInteger();
        CountDownLatch[] open = { new CountDownLatch(1), new CountDownLatch(1) };
        ManifestRetries.pause = (ms) -> {
            now.addAndGet(ms);
            int request = flakyRequests.get();
            int other = request - ManifestRetries.QUICK_ATTEMPTS;
            if (other < 0 || other >= open.length || seen.getAndSet(request) == request) return;
            // Drop progress from before this wait.
            progress.drainPermits();
            open[other].countDown();
            // Progress is reported after the worker is done with its file.
            if (progress.tryAcquire(10, TimeUnit.SECONDS)) overlaps.incrementAndGet();
        };
        serve((path) -> {
            if (!path.endsWith("/file-0.js")) {
                open[path.endsWith("/file-1.js") ? 0 : 1].await(10, TimeUnit.SECONDS);
                return 200;
            }
            flakyRequests.incrementAndGet();
            now.addAndGet(4_200);
            return 503;
        });

        assertFails(manifest(1 + open.length), false);

        assertEquals("files saved during a long wait", open.length, overlaps.get());
        // The window opened after request 3 has no room for the 4 s wait after request 5.
        assertEquals(5, flakyRequests.get());
    }

    @Test
    public void clockJumpDuringALongWaitSendsNoMoreRequests() throws Exception {
        ManifestRetries.pause = (ms) -> now.addAndGet(requests.get() == ManifestRetries.QUICK_ATTEMPTS ? 20_000 : ms);
        serve((path) -> 503);
        assertFails(manifest(1), false);
        assertEquals(ManifestRetries.QUICK_ATTEMPTS, requests.get());
    }

    @Test
    public void clockJumpKeepsTheQuickWaits() throws Exception {
        ManifestRetries.pause = (ms) -> now.addAndGet(20_000);
        ManifestRetries retries = new ManifestRetries(ManifestRetries.MAX_ATTEMPTS, () -> false, () -> false);
        assertTrue(retries.await(1, () -> false));
        assertFalse(retries.await(ManifestRetries.QUICK_ATTEMPTS, () -> false));
        assertTrue(retries.await(2, () -> false));
    }

    @Test
    public void failureOfAnotherFileInTheLastPauseSendsNoMoreRequests() throws Exception {
        AtomicBoolean otherFailed = new AtomicBoolean();
        ManifestRetries.pause = (ms) -> {
            now.addAndGet(ms);
            // Only the last pause of a wait is shorter than a full step.
            if (requests.get() == ManifestRetries.QUICK_ATTEMPTS && ms < 50) otherFailed.set(true);
        };
        serve((path) -> 503);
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
            ManifestRetries retries = new ManifestRetries(ManifestRetries.MAX_ATTEMPTS, otherFailed::get, () -> false);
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
        serve((path) -> 503);
        for (int run = 0; run < 10 && !stopped.get(); run++) {
            requests.set(0);
            assertFails(manifest(1), false);
        }
        assertTrue(stopped.get());
        assertEquals(ManifestRetries.QUICK_ATTEMPTS, requests.get());
    }

    @Test
    public void launchThatJoinsDuringALongWaitEndsItWithinOneStep() throws Exception {
        for (int attempt = ManifestRetries.QUICK_ATTEMPTS; attempt < ManifestRetries.MAX_ATTEMPTS; attempt++) {
            // First step, mid wait, and the last full step of the shortest wait.
            for (long joinsAfter : new long[] { 1, 500, (250L << (attempt - 1)) - 1 }) {
                long start = now.get();
                ManifestRetries retries = new ManifestRetries(
                    ManifestRetries.MAX_ATTEMPTS,
                    () -> false,
                    () -> now.get() >= start + joinsAfter
                );
                assertFalse(retries.await(attempt, () -> false));
                long waited = now.get() - start;
                assertTrue("joined after " + joinsAfter + ", waited " + waited, waited >= joinsAfter && waited < joinsAfter + 50);
            }
        }
    }

    @Test
    public void launchThatJoinsDuringALongWaitSendsNoMoreRequests() throws Exception {
        AtomicBoolean launch = new AtomicBoolean();
        AtomicInteger pausesAfterJoin = new AtomicInteger();
        ManifestRetries.pause = (ms) -> {
            if (launch.get()) pausesAfterJoin.incrementAndGet();
            // Past the two quick waits: the file is riding out the outage.
            if (now.addAndGet(ms) > 1_000) launch.set(true);
        };
        serve((path) -> 503);
        withPlugin((plugin) -> {
            when(plugin.isLaunchWaitingForUpdate()).thenAnswer((call) -> launch.get());
            assertFails(manifest(1), false);
        });
        assertTrue(launch.get());
        assertEquals(0, pausesAfterJoin.get());
        assertEquals(ManifestRetries.QUICK_ATTEMPTS, requests.get());
    }

    @Test
    public void quickWaitsNeverReadTheLaunch() throws Exception {
        ManifestRetries retries = new ManifestRetries(
            ManifestRetries.MAX_ATTEMPTS,
            () -> false,
            () -> {
                throw new AssertionError("read during a quick wait");
            }
        );
        assertTrue(fails(retries, ManifestRetries.QUICK_ATTEMPTS - 1));
    }

    @Test
    public void waitsWithoutALaunchKeepTheirLength() throws Exception {
        ManifestRetries retries = new ManifestRetries(ManifestRetries.MAX_ATTEMPTS, () -> false, () -> false);
        for (int attempt = 1; attempt < ManifestRetries.MAX_ATTEMPTS; attempt++) {
            long start = now.get();
            assertTrue(retries.await(attempt, () -> false));
            long base = 250L << (attempt - 1);
            long waited = now.get() - start;
            assertTrue("attempt " + attempt + " waited " + waited, waited >= base && waited <= base + base / 4);
        }
        assertFalse(retries.await(ManifestRetries.MAX_ATTEMPTS, () -> false));
    }

    @Test
    public void waitingLaunchKeepsTheQuickAttemptsOnlyAndIsNeverChanged() throws Exception {
        withPlugin((plugin) -> {
            when(plugin.isLaunchWaitingForUpdate()).thenReturn(true);
            serve((path) -> 503);
            assertFails(manifest(1), false);
            assertEquals(ManifestRetries.QUICK_ATTEMPTS, requests.get());
            verify(plugin, times(1)).isLaunchWaitingForUpdate();
            verifyNoMoreInteractions(plugin);

            when(plugin.isLaunchWaitingForUpdate()).thenReturn(false);
            now.set(0);
            assertRecovers(DROP, 5_000);
        });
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

    /** Fails tries 1..n of one file in a row; false once the policy gives up. */
    private static boolean fails(ManifestRetries retries, int tries) throws Exception {
        for (int attempt = 1; attempt <= tries; attempt++) {
            if (!retries.await(attempt, () -> false)) return false;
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
