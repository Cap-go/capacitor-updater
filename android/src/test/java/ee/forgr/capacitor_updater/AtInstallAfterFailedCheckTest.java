package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.os.Looper;
import androidx.appcompat.app.AppCompatActivity;
import androidx.work.Configuration;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import androidx.work.WorkQuery;
import androidx.work.testing.TestDriver;
import androidx.work.testing.WorkManagerTestInitHelper;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginConfig;
import com.getcapacitor.plugin.WebView;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import okio.Buffer;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * "atInstall" applies the first update of a native build at once. A first check that failed (offline, server error,
 * app closed before the answer) must not use that up, and must not cause a reload later in the same session either.
 * Real plugin, updater, WorkManager and DownloadService; every open is a new plugin instance. Only the WebView
 * reload is stubbed.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class AtInstallAfterFailedCheckTest {

    private static final String UP_TO_DATE =
        "{\"kind\":\"up_to_date\",\"error\":\"no_new_version_available\",\"message\":\"No new version available\"}";

    private ExecutorService workers;
    private ExecutorService workTasks;
    private MockWebServer server;
    private byte[] zip;
    private volatile MockResponse checkResponse;
    private String mode = "atInstall";
    private TestPlugin plugin;

    private static final class TestPlugin extends CapacitorUpdaterPlugin {

        private final PluginConfig testConfig;
        private final AtomicInteger runningThreads = new AtomicInteger();
        private int reloads;

        TestPlugin(final PluginConfig testConfig) {
            this.testConfig = testConfig;
        }

        @Override
        public AppCompatActivity getActivity() {
            return null;
        }

        @Override
        public Context getContext() {
            return RuntimeEnvironment.getApplication();
        }

        @Override
        public PluginConfig getConfig() {
            return this.testConfig;
        }

        @Override
        protected void notifyListeners(final String event, final JSObject data, final boolean retain) {
            // No JavaScript side.
        }

        @Override
        protected boolean _reload() {
            this.reloads++;
            return true;
        }

        @Override
        public Thread startNewThread(final Runnable function, final Number waitTime) {
            if (function.getClass().getSimpleName().equals("DeferredNotifyAppReadyCheck")) {
                // Tests call the watchdog themselves: on a slow machine its real timer must not fire first.
                return new Thread(function);
            }
            this.runningThreads.incrementAndGet();
            return super.startNewThread(() -> {
                try {
                    function.run();
                } finally {
                    this.runningThreads.decrementAndGet();
                }
            }, waitTime);
        }
    }

    @Before
    public void setUp() throws Exception {
        this.workers = Executors.newFixedThreadPool(2);
        this.workTasks = Executors.newSingleThreadExecutor();
        WorkManagerTestInitHelper.initializeTestWorkManager(
            RuntimeEnvironment.getApplication(),
            new Configuration.Builder().setExecutor(this.workers).setTaskExecutor(this.workTasks).build(),
            WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS
        );
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            out.putNextEntry(new ZipEntry("index.html"));
            out.write("<html></html>".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        this.zip = bytes.toByteArray();
        this.server = new MockWebServer();
        this.server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(final RecordedRequest request) {
                    final String path = request.getRequestUrl().encodedPath();
                    if (path.equals("/updates")) {
                        return AtInstallAfterFailedCheckTest.this.checkResponse.clone();
                    }
                    if (path.equals("/bundle.zip")) {
                        return new MockResponse().setBody(new Buffer().write(AtInstallAfterFailedCheckTest.this.zip));
                    }
                    return new MockResponse().setBody("{\"status\":\"ok\"}");
                }
            }
        );
        this.server.start();
    }

    @After
    public void tearDown() throws Exception {
        try {
            this.stopApp();
        } finally {
            try {
                WorkManagerTestInitHelper.closeWorkDatabase();
            } finally {
                this.workers.shutdownNow();
                this.workTasks.shutdownNow();
                this.server.shutdown();
            }
        }
    }

    private static String sha256(final byte[] data) throws Exception {
        final StringBuilder hex = new StringBuilder();
        for (final byte value : MessageDigest.getInstance("SHA-256").digest(data)) {
            hex.append(String.format("%02x", value));
        }
        return hex.toString();
    }

    private MockResponse offer(final String version) throws Exception {
        return new MockResponse().setBody(
            new JSONObject()
                .put("version", version)
                .put("url", this.server.url("/bundle.zip").toString())
                .put("checksum", sha256(this.zip))
                .toString()
        );
    }

    private PluginConfig config() throws Exception {
        final Constructor<PluginConfig> constructor = PluginConfig.class.getDeclaredConstructor(JSONObject.class);
        constructor.setAccessible(true);
        return constructor.newInstance(
            new JSONObject()
                .put("httpsOnly", false)
                .put("updateUrl", this.server.url("/updates").toString())
                .put("statsUrl", this.server.url("/stats").toString())
                .put("version", "1.0.0")
                .put("appId", "com.example.app")
                .put("autoUpdate", this.mode)
                // Only bounds how long "appReady" waits for a page that never reports: the watchdog is called by hand.
                .put("appReadyTimeout", 1000)
        );
    }

    /** The app starts in a new process: everything that only lived in memory is gone. */
    private void startApp() throws Exception {
        final Field handled = CapacitorUpdaterPlugin.class.getDeclaredField("atInstallHandledInProcess");
        handled.setAccessible(true);
        handled.setBoolean(null, false);
        this.startActivity();
    }

    /** Only the activity, and with it the plugin, starts again. */
    private void startActivity() throws Exception {
        this.stopApp();
        this.plugin = new TestPlugin(this.config());
        this.plugin.load();
    }

    private void stopApp() throws Exception {
        if (this.plugin == null) {
            return;
        }
        final Method destroy = CapacitorUpdaterPlugin.class.getDeclaredMethod("handleOnDestroy");
        destroy.setAccessible(true);
        destroy.invoke(this.plugin);
        this.plugin = null;
        this.settle();
    }

    private static boolean isUpdateCheckRunning(final CapacitorUpdaterPlugin plugin) throws Exception {
        // True from the start of a check until its download is finalized or it ends without one.
        final Method running = CapacitorUpdaterPlugin.class.getDeclaredMethod("isDownloadStuckOrTimedOut");
        running.setAccessible(true);
        return (boolean) running.invoke(plugin);
    }

    /** Sends queued stats now instead of at the next periodic flush. Returns true once the server has them all. */
    private static boolean areStatsSent(final CapgoUpdater updater) throws Exception {
        final Method flush = CapgoUpdater.class.getDeclaredMethod("flushStatsQueue");
        flush.setAccessible(true);
        flush.invoke(updater);
        final Field inFlight = CapgoUpdater.class.getDeclaredField("statsFlushInFlight");
        inFlight.setAccessible(true);
        final Field queue = CapgoUpdater.class.getDeclaredField("statsQueue");
        queue.setAccessible(true);
        return !((AtomicBoolean) inFlight.get(updater)).get() && ((List<?>) queue.get(updater)).isEmpty();
    }

    private static List<WorkInfo> unfinishedWork(final long deadline) throws Exception {
        final var query = WorkManager.getInstance(RuntimeEnvironment.getApplication()).getWorkInfos(
            WorkQuery.fromStates(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING)
        );
        while (!query.isDone()) {
            if (System.nanoTime() - deadline > 0) {
                throw new AssertionError("WorkManager did not answer a query before the settle deadline");
            }
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(1);
        }
        return query.get();
    }

    private static void releaseQueuedDownloads(final long deadline) throws Exception {
        final TestDriver driver = WorkManagerTestInitHelper.getTestDriver(RuntimeEnvironment.getApplication());
        for (final WorkInfo info : unfinishedWork(deadline)) {
            if (info.getState() == WorkInfo.State.ENQUEUED) {
                try {
                    driver.setAllConstraintsMet(info.getId());
                } catch (final IllegalArgumentException ignored) {
                    // Finished since the query.
                }
            }
        }
    }

    /** In the order work is handed over: check, plugin threads, HTTP calls and their callbacks, downloads, stats. */
    private boolean isIdle(final long deadline) throws Exception {
        shadowOf(Looper.getMainLooper()).idle();
        final var http = DownloadService.sharedClient.dispatcher();
        return (
            (this.plugin == null || (!isUpdateCheckRunning(this.plugin) && this.plugin.runningThreads.get() == 0)) &&
            http.queuedCallsCount() + http.runningCallsCount() == 0 &&
            unfinishedWork(deadline).isEmpty() &&
            (this.plugin == null || areStatsSent(this.plugin.implementation))
        );
    }

    private void settle() throws Exception {
        this.settle(() -> true);
    }

    /** Runs the main looper until {@code finished} and all work the plugin started has ended. */
    private void settle(final BooleanSupplier finished) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            releaseQueuedDownloads(deadline);
            // Twice: the last work to end can have posted to the main looper.
            if (this.isIdle(deadline) && finished.getAsBoolean() && this.isIdle(deadline)) {
                return;
            }
            Thread.sleep(2);
        }
        throw new AssertionError("Background work did not settle");
    }

    private void foreground(final MockResponse response) throws Exception {
        this.checkResponse = response;
        this.plugin.appMovedToForeground();
        this.settle();
    }

    private void background() throws Exception {
        this.plugin.appMovedToBackground();
        this.settle();
    }

    private String currentVersion() {
        return this.plugin.implementation.getCurrentBundle().getVersionName();
    }

    private String queuedVersion() {
        final BundleInfo next = this.plugin.implementation.getNextBundle();
        return next == null ? null : next.getVersionName();
    }

    private void assertInstalledNow() {
        assertEquals("2.0.0", this.currentVersion());
        assertEquals(1, this.plugin.reloads);
    }

    private void assertOnlyQueued() {
        assertTrue(this.plugin.implementation.getCurrentBundle().isBuiltin());
        assertEquals("2.0.0", this.queuedVersion());
        assertEquals(0, this.plugin.reloads);
    }

    private static MockResponse unavailable() {
        return new MockResponse().setResponseCode(503);
    }

    private static MockResponse offline() {
        return new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START);
    }

    @Test
    public void firstCheckInstallsAtOnce() throws Exception {
        this.startApp();
        this.foreground(this.offer("2.0.0"));
        this.assertInstalledNow();
    }

    @Test
    public void nextStartInstallsAtOnceAfterAServerError() throws Exception {
        this.startApp();
        this.foreground(unavailable());
        this.startApp();
        this.foreground(this.offer("2.0.0"));
        this.assertInstalledNow();
    }

    @Test
    public void nextStartInstallsAtOnceAfterSeveralOfflineStarts() throws Exception {
        for (int start = 0; start < 3; start++) {
            this.startApp();
            this.foreground(offline());
        }
        this.startApp();
        this.foreground(this.offer("2.0.0"));
        this.assertInstalledNow();
    }

    @Test
    public void nextStartInstallsAtOnceWhenTheAppWasClosedBeforeTheAnswer() throws Exception {
        this.startApp();
        this.checkResponse = new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE);
        this.plugin.appMovedToForeground();
        assertNotNull(this.server.takeRequest(10, TimeUnit.SECONDS));
        DownloadService.sharedClient.dispatcher().cancelAll();
        this.startApp();
        this.foreground(this.offer("2.0.0"));
        this.assertInstalledNow();
    }

    // Never a reload later in the session.

    @Test
    public void laterForegroundOfTheSameSessionOnlyQueues() throws Exception {
        this.startApp();
        this.foreground(unavailable());
        this.background();
        this.foreground(this.offer("2.0.0"));
        this.assertOnlyQueued();

        this.background();
        this.assertInstalledNow();
    }

    @Test
    public void recreatedActivityOnlyQueues() throws Exception {
        this.startApp();
        this.foreground(unavailable());
        this.startActivity();
        this.foreground(this.offer("2.0.0"));
        this.assertOnlyQueued();
    }

    // Any answer uses it up.

    @Test
    public void nextStartOnlyQueuesAfterAnUpToDateAnswer() throws Exception {
        this.startApp();
        this.foreground(new MockResponse().setBody(UP_TO_DATE));
        this.startApp();
        this.foreground(this.offer("2.0.0"));
        this.assertOnlyQueued();
    }

    @Test
    public void nextStartOnlyQueuesWhenALaterCheckOfTheSessionWasAnswered() throws Exception {
        this.startApp();
        this.foreground(unavailable());
        this.background();
        this.foreground(new MockResponse().setBody(UP_TO_DATE));
        this.startApp();
        this.foreground(this.offer("2.0.0"));
        this.assertOnlyQueued();
    }

    @Test
    public void nextStartOnlyQueuesAfterTheInstallTimeUpdate() throws Exception {
        this.startApp();
        this.foreground(unavailable());
        this.startApp();
        this.foreground(this.offer("2.0.0"));
        this.assertInstalledNow();
        this.plugin.implementation.setSuccess(this.plugin.implementation.getCurrentBundle(), false);
        this.startApp();
        this.foreground(this.offer("3.0.0"));
        assertEquals("2.0.0", this.currentVersion());
        assertEquals("3.0.0", this.queuedVersion());
        assertEquals(0, this.plugin.reloads);
    }

    @Test
    public void backgroundModeNeverInstallsAtOnce() throws Exception {
        this.mode = "atBackground";
        this.startApp();
        this.foreground(unavailable());
        this.startApp();
        this.foreground(this.offer("2.0.0"));
        this.assertOnlyQueued();
    }
}
