package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import androidx.appcompat.app.AppCompatActivity;
import androidx.work.Configuration;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import androidx.work.WorkQuery;
import androidx.work.testing.TestDriver;
import androidx.work.testing.WorkManagerTestInitHelper;
import com.getcapacitor.CapConfig;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginConfig;
import com.getcapacitor.plugin.WebView;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedStatic;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Counts what a server really sends when an update never calls notifyAppReady and keeps being offered.
 * Real plugin, updater, WorkManager and DownloadService; every launch is a new plugin instance. Only the
 * WebView reload is stubbed.
 */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class RollbackRedownloadCapTest {

    private static final String BROKEN = "2.0.0";
    private static final int MAX_DOWNLOADS = 1 + CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES;
    private static final long HOUR_MS = TimeUnit.HOURS.toMillis(1);
    private static final long START_MS = 1_800_000_000_000L;

    private final Map<String, Integer> requests = new ConcurrentHashMap<>();
    private final Map<String, Integer> events = new ConcurrentHashMap<>();
    private final Map<String, byte[]> files = Map.of(
        "index.html",
        "<html></html>".getBytes(StandardCharsets.UTF_8),
        "app.js",
        "broken()".getBytes(StandardCharsets.UTF_8)
    );
    private ExecutorService workers;
    private ExecutorService workTasks;
    private MockWebServer server;
    private byte[] zip;
    private volatile String offer;
    private TestPlugin plugin;
    private boolean channelCleanupPending;
    private volatile long now = START_MS;
    /** Served for manifest files instead of their content when set. */
    private volatile MockResponse fileResponse;

    private static final class TestPlugin extends CapacitorUpdaterPlugin {

        private final PluginConfig testConfig;
        private final Map<String, Integer> events;
        private final AtomicInteger runningThreads = new AtomicInteger();

        TestPlugin(final PluginConfig testConfig, final Map<String, Integer> events) {
            this.testConfig = testConfig;
            this.events = events;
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
            this.events.merge(event, 1, Integer::sum);
        }

        @Override
        protected boolean _reload() {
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
        CapgoUpdater.retryWallClock = () -> this.now;
        this.workers = Executors.newFixedThreadPool(2);
        this.workTasks = Executors.newSingleThreadExecutor();
        WorkManagerTestInitHelper.initializeTestWorkManager(
            RuntimeEnvironment.getApplication(),
            new Configuration.Builder().setExecutor(this.workers).setTaskExecutor(this.workTasks).build(),
            WorkManagerTestInitHelper.ExecutorsMode.PRESERVE_EXECUTORS
        );
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            for (final Map.Entry<String, byte[]> file : this.files.entrySet()) {
                out.putNextEntry(new ZipEntry(file.getKey()));
                out.write(file.getValue());
                out.closeEntry();
            }
        }
        this.zip = bytes.toByteArray();
        this.server = new MockWebServer();
        this.server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(final RecordedRequest request) {
                    final String path = request.getRequestUrl().encodedPath();
                    if (path.equals("/updates")) {
                        return new MockResponse().setBody(RollbackRedownloadCapTest.this.offer);
                    }
                    if (path.equals("/stats")) {
                        final String body = request.getBody().readUtf8();
                        for (final String action : new String[] { "update_fail", "download_fail", "download_manifest_start" }) {
                            final int count = body.split("\"action\":\"" + action + "\"", -1).length - 1;
                            RollbackRedownloadCapTest.this.requests.merge(action, count, Integer::sum);
                        }
                        return new MockResponse().setBody("{\"status\":\"ok\"}");
                    }
                    if (path.equals("/bundle.zip")) {
                        RollbackRedownloadCapTest.this.requests.merge("zip", 1, Integer::sum);
                        return new MockResponse().setBody(new Buffer().write(RollbackRedownloadCapTest.this.zip));
                    }
                    final byte[] file = RollbackRedownloadCapTest.this.files.get(path.substring(path.lastIndexOf('/') + 1));
                    if (file == null) {
                        return new MockResponse().setResponseCode(404);
                    }
                    RollbackRedownloadCapTest.this.requests.merge("file", 1, Integer::sum);
                    final MockResponse replacement = RollbackRedownloadCapTest.this.fileResponse;
                    return replacement != null ? replacement.clone() : new MockResponse().setBody(new Buffer().write(file));
                }
            }
        );
        this.server.start();
    }

    @After
    public void tearDown() throws Exception {
        CapgoUpdater.retryWallClock = System::currentTimeMillis;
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

    private void offer(final String version, final boolean manifest) throws Exception {
        final JSONObject response = new JSONObject()
            .put("version", version)
            .put("url", this.server.url("/bundle.zip").toString())
            .put("checksum", sha256(this.zip));
        if (manifest) {
            final JSONArray entries = new JSONArray();
            for (final Map.Entry<String, byte[]> file : this.files.entrySet()) {
                entries.put(
                    new JSONObject()
                        .put("file_name", file.getKey())
                        .put("file_hash", sha256(file.getValue()))
                        .put("download_url", this.server.url("/files/" + file.getKey()).toString())
                );
            }
            response.put("manifest", entries);
        }
        this.offer = response.toString();
    }

    private PluginConfig config(final boolean autoDeleteFailed) throws Exception {
        final Constructor<PluginConfig> constructor = PluginConfig.class.getDeclaredConstructor(JSONObject.class);
        constructor.setAccessible(true);
        return constructor.newInstance(
            new JSONObject()
                .put("httpsOnly", false)
                .put("updateUrl", this.server.url("/updates").toString())
                .put("statsUrl", this.server.url("/stats").toString())
                .put("version", "1.0.0")
                .put("appId", "com.example.app")
                .put("autoDeleteFailed", autoDeleteFailed)
                // Only bounds how long "appReady" waits for a page that never reports: the watchdog is called by hand.
                .put("appReadyTimeout", 1000)
        );
    }

    private void startApp(final boolean autoDeleteFailed) throws Exception {
        this.plugin = new TestPlugin(this.config(autoDeleteFailed), this.events);
        // As after a default channel cleanup that failed: the stored native build stays the previous one.
        final Field cleanupMustRetry = CapacitorUpdaterPlugin.class.getDeclaredField("defaultChannelCleanupMustRetry");
        cleanupMustRetry.setAccessible(true);
        cleanupMustRetry.set(this.plugin, this.channelCleanupPending);
        this.plugin.load();
    }

    /** Runs the background update worker while the app is closed and returns its result. */
    private String runBackgroundWorker() throws Exception {
        this.stopApp();
        final CapConfig appConfig = mock(CapConfig.class);
        final PluginConfig pluginConfig = this.config(true);
        when(appConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(pluginConfig);
        final FutureTask<String> worker = new FutureTask<>(() -> {
            // Static mocks only apply to the thread that opens them.
            try (MockedStatic<CapConfig> config = mockStatic(CapConfig.class)) {
                config.when(() -> CapConfig.loadDefault(any(Context.class))).thenReturn(appConfig);
                return HeadlessUpdateWorker.run(RuntimeEnvironment.getApplication(), new Logger("test"));
            }
        });
        new Thread(worker).start();
        this.settle(worker::isDone);
        return worker.get();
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

    private String currentVersion() {
        return this.plugin.implementation.getCurrentBundle().getVersionName();
    }

    private int count(final String key) {
        return this.requests.getOrDefault(key, 0);
    }

    /** The stubbed reload never records its page; null makes the plugin treat the current page as loaded. */
    private void markPageLoaded() throws Exception {
        final Field page = CapacitorUpdaterPlugin.class.getDeclaredField("liveReadyPage");
        page.setAccessible(true);
        page.set(this.plugin, null);
    }

    /** Like the JavaScript side, reports the generation of the page that is loaded. */
    private void reportReady() throws Exception {
        this.markPageLoaded();
        final Field generation = CapacitorUpdaterPlugin.class.getDeclaredField("readyGeneration");
        generation.setAccessible(true);
        final PluginCall call = mock(PluginCall.class);
        when(call.getData()).thenReturn(new JSObject().put("loadGeneration", generation.getInt(this.plugin)));
        this.plugin.notifyAppReady(call);
    }

    private void runWatchdog() throws Exception {
        this.markPageLoaded();
        final Method check = CapacitorUpdaterPlugin.class.getDeclaredMethod("checkRevert", BundleInfo.class);
        check.setAccessible(true);
        check.invoke(this.plugin, this.plugin.implementation.getCurrentBundle());
    }

    /**
     * Foreground (check and download on the builtin page), background (install), foreground (the new bundle either
     * reports ready or is rolled back). The app is restarted first.
     */
    private void openTwice(final boolean bundleStarts, final boolean autoDeleteFailed) throws Exception {
        this.stopApp();
        this.startApp(autoDeleteFailed);
        for (int foreground = 0; foreground < 2; foreground++) {
            this.plugin.appMovedToForeground();
            if (this.plugin.implementation.getCurrentBundle().isBuiltin() || bundleStarts) {
                this.reportReady();
                this.settle();
            } else {
                this.settle();
                this.runWatchdog();
                this.settle();
                assertTrue("a bundle that never reports ready is rolled back", this.plugin.implementation.getCurrentBundle().isBuiltin());
            }
            this.plugin.appMovedToBackground();
            this.settle();
        }
    }

    private static SharedPreferences prefs() {
        return RuntimeEnvironment.getApplication().getSharedPreferences(WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
    }

    private void failUntilCapped() throws Exception {
        for (int launch = 0; launch < MAX_DOWNLOADS + 2; launch++) {
            this.openTwice(false, true);
        }
    }

    @Test
    public void brokenZipStopsDownloadingAfterTheRetryCap() throws Exception {
        this.offer(BROKEN, false);

        this.failUntilCapped();

        assertEquals(MAX_DOWNLOADS, this.count("zip"));
        assertEquals(MAX_DOWNLOADS, this.events.get("updateFailed").intValue());
        // A capped check starts no transfer: it must not add a stat for every foreground.
        assertEquals(MAX_DOWNLOADS, this.count("update_fail"));
        assertEquals(0, this.count("download_fail"));
    }

    @Test
    public void brokenManifestStopsDownloadingAfterTheRetryCap() throws Exception {
        this.offer(BROKEN, true);

        this.failUntilCapped();

        // Count started downloads: the delta cache can serve the files of a repeated one.
        assertEquals(MAX_DOWNLOADS, this.count("download_manifest_start"));
        assertEquals(0, this.count("zip"));
    }

    @Test
    public void newVersionInstallsWhileTheBrokenOneIsCapped() throws Exception {
        this.offer(BROKEN, false);
        this.failUntilCapped();
        this.offer("3.0.0", false);

        this.openTwice(true, true);

        assertEquals(MAX_DOWNLOADS + 1, this.count("zip"));
        assertEquals("3.0.0", this.currentVersion());
        assertEquals(BundleStatus.SUCCESS, this.plugin.implementation.getCurrentBundle().getStatus());
    }

    @Test
    public void successAfterTwoRollbacksRestoresTheFullBudget() throws Exception {
        this.offer(BROKEN, false);
        this.openTwice(false, true);
        this.openTwice(false, true);

        this.openTwice(true, true);

        assertEquals(3, this.count("zip"));
        assertEquals(BROKEN, this.currentVersion());
        assertEquals(BundleStatus.SUCCESS, this.plugin.implementation.getCurrentBundle().getStatus());
        assertEquals(0, this.plugin.implementation.incompleteDownloadRetryCount(BROKEN));
        assertFalse(this.plugin.implementation.hasIncompleteDownloadRetryReservation(BROKEN));
    }

    @Test
    public void manualDownloadStillWorksAfterTheCapAndClearsItOnSuccess() throws Exception {
        this.offer(BROKEN, false);
        this.failUntilCapped();
        final PluginCall call = mock(PluginCall.class);
        when(call.getString("url")).thenReturn(this.server.url("/bundle.zip").toString());
        when(call.getString("version")).thenReturn(BROKEN);
        when(call.getString(eq("checksum"), anyString())).thenReturn(sha256(this.zip));
        when(call.getString(eq("sessionKey"), anyString())).thenReturn("");
        when(call.getData()).thenReturn(new JSObject());
        final CountDownLatch finished = new CountDownLatch(1);
        final AtomicReference<JSObject> downloaded = new AtomicReference<>();
        doAnswer((invocation) -> {
            downloaded.set(invocation.getArgument(0));
            finished.countDown();
            return null;
        })
            .when(call)
            .resolve(any(JSObject.class));

        this.plugin.download(call);
        this.settle(() -> finished.getCount() == 0);

        assertEquals(MAX_DOWNLOADS + 1, this.count("zip"));
        assertTrue(this.plugin.implementation.set(downloaded.get().getString("id")));
        this.reportReady();
        assertEquals(BROKEN, this.currentVersion());
        assertEquals(0, this.plugin.implementation.incompleteDownloadRetryCount(BROKEN));
    }

    @Test
    public void nativeAppUpdateGivesTheCappedVersionANewBudget() throws Exception {
        this.offer(BROKEN, false);
        this.failUntilCapped();
        this.plugin.implementation.markIntegrityBlockedVersion("9.9.9");
        this.stopApp();
        prefs().edit().putString("LatestNativeBuildVersion", "previous-build").commit();

        this.openTwice(true, true);

        assertEquals(MAX_DOWNLOADS + 1, this.count("zip"));
        assertEquals(BROKEN, this.currentVersion());
        assertTrue("integrity blocks are not a retry budget", this.plugin.implementation.isIntegrityBlockedVersion("9.9.9"));
    }

    @Test
    public void pendingChannelCleanupDoesNotRenewTheBudgetOnEveryLaunch() throws Exception {
        this.offer(BROKEN, false);
        prefs().edit().putString("LatestNativeBuildVersion", "previous-build").commit();
        this.channelCleanupPending = true;

        this.failUntilCapped();

        assertEquals("previous-build", prefs().getString("LatestNativeBuildVersion", ""));
        assertEquals(MAX_DOWNLOADS, this.count("zip"));

        final Context context = RuntimeEnvironment.getApplication();
        shadowOf(context.getPackageManager()).getInternalMutablePackageInfo(context.getPackageName()).setLongVersionCode(77);
        this.openTwice(false, true);
        this.openTwice(false, true);

        assertEquals("a new native build renews it once", MAX_DOWNLOADS + 2, this.count("zip"));
        assertEquals(1, this.plugin.implementation.incompleteDownloadRetryCount(BROKEN));
    }

    @Test
    public void budgetIsRenewedOncePerNativeBuild() throws Exception {
        this.startApp(true);
        final CapgoUpdater updater = this.plugin.implementation;
        updater.incrementIncompleteDownloadRetryCount(BROKEN);

        updater.resetRetryBudgetsForNativeBuild("1", false);
        assertEquals("first install or unchanged build", 1, updater.incompleteDownloadRetryCount(BROKEN));

        updater.resetRetryBudgetsForNativeBuild("2", true);
        assertEquals("first native update with this plugin", 0, updater.incompleteDownloadRetryCount(BROKEN));

        updater.incrementIncompleteDownloadRetryCount(BROKEN);
        updater.resetRetryBudgetsForNativeBuild("2", true);
        assertEquals("same build, cleanup pending", 1, updater.incompleteDownloadRetryCount(BROKEN));

        // The pending cleanup still stores build 1, so going back to it does not look like a change.
        updater.resetRetryBudgetsForNativeBuild("1", false);
        assertEquals("downgrade", 0, updater.incompleteDownloadRetryCount(BROKEN));
    }

    @Test
    public void backgroundWorkerSharesTheBudgetOfARolledBackVersion() throws Exception {
        this.offer(BROKEN, false);
        this.openTwice(false, true);

        assertEquals("installed", this.runBackgroundWorker());
        assertEquals(2, this.count("zip"));

        this.failUntilCapped();
        assertEquals(MAX_DOWNLOADS, this.count("zip"));
        assertEquals("failed", this.runBackgroundWorker());
        assertEquals(MAX_DOWNLOADS, this.count("zip"));
    }

    @Test
    public void keptFailedBundleIsStillDownloadedOnce() throws Exception {
        this.offer(BROKEN, false);

        for (int launch = 0; launch < 3; launch++) {
            this.openTwice(false, false);
        }

        assertEquals(1, this.count("zip"));
    }

    @Test
    public void killBeforeTheErrorStatusIsWrittenStillChargesOneRetry() throws Exception {
        this.offer(BROKEN, false);
        this.stopApp();
        this.startApp(true);
        this.plugin.appMovedToForeground();
        this.settle();
        this.plugin.appMovedToBackground();
        this.settle();
        assertEquals(BROKEN, this.currentVersion());
        // The process dies in checkRevert right after the reservation: the bundle is still current and PENDING.
        this.plugin.implementation.reserveIncompleteDownloadRetry(BROKEN);

        this.openTwice(false, true);

        assertEquals(2, this.count("zip"));
        assertEquals(1, this.plugin.implementation.incompleteDownloadRetryCount(BROKEN));
    }

    /** Opens the app twice {@code hours} after the last charge and returns how many archives that downloaded. */
    private int zipsAfter(final double hours, final boolean bundleStarts) throws Exception {
        final int before = this.count("zip");
        this.now += (long) (hours * HOUR_MS);
        this.openTwice(bundleStarts, true);
        this.openTwice(bundleStarts, true);
        return this.count("zip") - before;
    }

    @Test
    public void cappedVersionGetsOneTryPerDay() throws Exception {
        this.offer(BROKEN, false);
        this.failUntilCapped();
        assertEquals(MAX_DOWNLOADS, this.count("zip"));

        assertEquals("before 24 h", 0, this.zipsAfter(23.9, false));
        assertEquals("after 24 h, once", 1, this.zipsAfter(0.1, false));
        assertEquals("right after the daily try", 0, this.zipsAfter(23.9, false));
        assertEquals("missed days are not saved up", 1, this.zipsAfter(24 * 30, false));
        // Every try is reported like any other rollback; refused checks add nothing.
        assertEquals(MAX_DOWNLOADS + 2, this.count("update_fail"));
    }

    @Test
    public void brokenVersionCostsOneDownloadPerDayAfterTheCap() throws Exception {
        this.offer(BROKEN, false);
        final int[] perDay = new int[7];

        for (int day = 0; day < perDay.length; day++) {
            final int before = this.count("zip");
            this.now = START_MS + day * 24 * HOUR_MS;
            for (int launch = 0; launch < 6; launch++) {
                this.openTwice(false, true);
                this.now += 2 * HOUR_MS;
            }
            perDay[day] = this.count("zip") - before;
        }

        assertEquals("[4, 1, 1, 1, 1, 1, 1]", java.util.Arrays.toString(perDay));
    }

    @Test
    public void slowDeviceRecoversOnTheDailyTry() throws Exception {
        this.offer(BROKEN, false);
        this.failUntilCapped();

        assertEquals(1, this.zipsAfter(24, true));

        assertEquals(BROKEN, this.currentVersion());
        assertEquals(BundleStatus.SUCCESS, this.plugin.implementation.getCurrentBundle().getStatus());
        assertEquals(0, this.plugin.implementation.incompleteDownloadRetryCount(BROKEN));
        for (final String key : prefs().getAll().keySet()) {
            assertFalse(key, key.startsWith("capgo_incomplete_retry_"));
        }
    }

    @Test
    public void killBetweenTheDailyChargeAndTheDownloadStillSpendsTheTry() throws Exception {
        this.offer(BROKEN, false);
        this.failUntilCapped();
        this.now += 24 * HOUR_MS;
        // The process dies right after the charge: nothing is settled or refunded.
        final CapgoUpdater updater = this.plugin.implementation;
        assertEquals(CapgoUpdater.RETRY_CHARGED, updater.chargeIncompleteDownloadRetry(BROKEN, true));
        assertEquals("a concurrent check", CapgoUpdater.RETRY_REFUSED, updater.chargeIncompleteDownloadRetry(BROKEN, true));

        assertEquals(0, this.zipsAfter(23.9, false));
        assertEquals(1, this.zipsAfter(0.1, false));
    }

    @Test
    public void clockSetBackNeverGrantsATry() throws Exception {
        this.offer(BROKEN, false);
        this.failUntilCapped();

        for (int step = 0; step < 3; step++) {
            assertEquals("one second back", 0, this.zipsAfter(-1 / 3600.0, false));
        }
        assertEquals("the wait restarted", 0, this.zipsAfter(23.9, false));
        assertEquals("recovers 24 h later", 1, this.zipsAfter(0.1, false));

        assertEquals("ten years back", 0, this.zipsAfter(-24 * 3650, false));
        assertEquals("not blocked until the old time", 0, this.zipsAfter(23.9, false));
        assertEquals(1, this.zipsAfter(0.1, false));
        assertEquals("ten years forward grants one", 1, this.zipsAfter(24 * 3650, false));
        assertEquals(0, this.zipsAfter(23.9, false));
        assertEquals("back by less than the time waited", 0, this.zipsAfter(-2, false));
        assertEquals(1, this.zipsAfter(2.1, false));
    }

    @Test
    public void setBackClockAlsoRestartsTheWaitForTheBackgroundWorker() throws Exception {
        this.offer(BROKEN, false);
        this.failUntilCapped();

        this.now -= 1000;
        assertEquals("failed", this.runBackgroundWorker());
        this.now += 23 * HOUR_MS;
        assertEquals("failed", this.runBackgroundWorker());
        assertEquals(MAX_DOWNLOADS, this.count("zip"));
        this.now += HOUR_MS;
        assertEquals("installed", this.runBackgroundWorker());
        assertEquals(MAX_DOWNLOADS + 1, this.count("zip"));
    }

    @Test
    public void versionCappedBeforeTheTimeWasRecordedGetsOneTry() throws Exception {
        this.offer(BROKEN, false);
        this.failUntilCapped();
        prefs()
            .edit()
            .remove("capgo_incomplete_retry_time_" + BROKEN)
            .commit();

        assertEquals("once", 1, this.zipsAfter(0, false));
        assertEquals(0, this.zipsAfter(23.9, false));
    }

    @Test
    public void zipThatFailsItsChecksumGetsNoDailyTry() throws Exception {
        this.offer(BROKEN, false);
        this.offer = new JSONObject(this.offer).put("checksum", sha256(new byte[] { 1 })).toString();
        this.failUntilCapped();
        assertEquals(MAX_DOWNLOADS, this.count("zip"));
        assertTrue(this.plugin.implementation.isIntegrityBlockedVersion(BROKEN));

        assertEquals(0, this.zipsAfter(24 * 30, false));
    }

    @Test
    public void manifestThatFailsVerificationGetsNoDailyTry() throws Exception {
        this.offer(BROKEN, true);
        this.fileResponse = new MockResponse().setBody("tampered");
        this.failUntilCapped();
        assertEquals(MAX_DOWNLOADS, this.count("download_manifest_start"));

        this.now += 24 * 30 * HOUR_MS;
        this.openTwice(false, true);

        assertEquals(MAX_DOWNLOADS, this.count("download_manifest_start"));
    }

    @Test
    public void interruptedManifestGetsADailyTry() throws Exception {
        this.offer(BROKEN, true);
        this.fileResponse = new MockResponse().setResponseCode(404);
        this.failUntilCapped();
        assertEquals(MAX_DOWNLOADS, this.count("download_manifest_start"));

        this.now += 24 * HOUR_MS;
        this.openTwice(false, true);
        this.openTwice(false, true);

        assertEquals(MAX_DOWNLOADS + 1, this.count("download_manifest_start"));
    }

    @Test
    public void backgroundWorkerFollowsTheDailyRule() throws Exception {
        this.offer(BROKEN, false);
        this.failUntilCapped();
        this.now += 24 * HOUR_MS;

        assertEquals("installed", this.runBackgroundWorker());
        assertEquals(MAX_DOWNLOADS + 1, this.count("zip"));

        // The next launch rolls it back. Neither the plugin nor the worker gets another try that day.
        this.openTwice(false, true);
        this.now += 23 * HOUR_MS;
        this.openTwice(false, true);
        assertEquals("failed", this.runBackgroundWorker());
        assertEquals(MAX_DOWNLOADS + 1, this.count("zip"));
        assertTrue("nothing is scheduled for the next try", unfinishedWork(System.nanoTime() + TimeUnit.SECONDS.toNanos(30)).isEmpty());
    }

    @Test
    public void refundOfADailyTryReturnsOnlyThatTry() throws Exception {
        this.startApp(true);
        final CapgoUpdater updater = this.plugin.implementation;
        for (int retry = 0; retry < CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES; retry++) {
            updater.chargeIncompleteDownloadRetry(BROKEN, true);
        }
        this.now += 24 * HOUR_MS;
        assertEquals(CapgoUpdater.RETRY_CHARGED, updater.chargeIncompleteDownloadRetry(BROKEN, true));
        // The worker can refuse days later, when the next daily try is already due.
        this.now += 48 * HOUR_MS;
        updater.settleIncompleteDownloadRetry(BROKEN, true, false, false);

        assertEquals(CapgoUpdater.RETRY_CHARGED, updater.chargeIncompleteDownloadRetry(BROKEN, true));
        assertEquals(CapgoUpdater.RETRY_REFUSED, updater.chargeIncompleteDownloadRetry(BROKEN, true));
    }

    @Test
    public void previewSessionKeepsItsOwnDailyTry() throws Exception {
        this.startApp(true);
        final CapgoUpdater updater = this.plugin.implementation;
        for (final boolean preview : new boolean[] { false, true }) {
            updater.previewSession = preview;
            for (int retry = 0; retry < CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES; retry++) {
                updater.chargeIncompleteDownloadRetry(BROKEN, true);
            }
        }
        this.now += 24 * HOUR_MS;

        assertEquals(CapgoUpdater.RETRY_CHARGED, updater.chargeIncompleteDownloadRetry(BROKEN, true));
        assertEquals(CapgoUpdater.RETRY_REFUSED, updater.chargeIncompleteDownloadRetry(BROKEN, true));
        updater.previewSession = false;
        assertEquals(CapgoUpdater.RETRY_CHARGED, updater.chargeIncompleteDownloadRetry(BROKEN, true));
    }

    @Test
    public void verificationFailuresAreToldApartFromInterruptions() {
        for (final String message : new String[] {
            CryptoCipher.CIPHERTEXT_CHECKSUM_MISMATCH,
            "Checksum verification failed expected: a calculated: b",
            "AES file decryption failed: bad key",
            "Empty decrypted data"
        }) {
            final Exception bad = new java.io.IOException(message);
            assertTrue(message, DownloadService.isVerificationFailure(new java.io.IOException("Error in downloadAndVerify", bad)));
            // A damaged resume is an interruption, as on iOS.
            assertFalse(message, DownloadService.isVerificationFailure(new DownloadService.DownloadRetryException("resumed", bad)));
        }
        assertFalse(DownloadService.isVerificationFailure(new java.net.SocketTimeoutException("timeout")));
        assertFalse(DownloadService.isVerificationFailure(new java.io.IOException("Unexpected response code: 404")));
    }
}
