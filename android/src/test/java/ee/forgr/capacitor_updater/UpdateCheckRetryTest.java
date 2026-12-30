package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import androidx.appcompat.app.AppCompatActivity;
import com.getcapacitor.Bridge;
import com.getcapacitor.CapConfig;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginConfig;
import com.getcapacitor.PluginHandle;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import org.json.JSONArray;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

/** Silent retries of the automatic foreground update check. */
public class UpdateCheckRetryTest {

    /** Delayed tasks run only when the test says so. */
    private static final class FakeScheduler implements UpdateCheckRetry.Scheduler {

        final List<Long> delays = new ArrayList<>();
        final Deque<Runnable> waiting = new ArrayDeque<>();

        @Override
        public Runnable schedule(final Runnable task, final long delayMs) {
            this.delays.add(delayMs);
            this.waiting.add(task);
            return () -> this.waiting.remove(task);
        }

        void runNext() {
            this.waiting.remove().run();
        }
    }

    private static final class RetryUpdater extends CapgoUpdater {

        BundleInfo current = new BundleInfo("current-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");
        final Deque<Map<String, Object>> responses = new ArrayDeque<>();
        final List<String> stats = new ArrayList<>();
        BundleInfo stored;
        Runnable beforeTransfer = () -> {};
        Runnable duringTransfer = () -> {};
        boolean refuseTransfer;
        int checks;
        int retries;
        int cancelledRetries;
        boolean holdRetry;
        boolean allowSet;
        Callback heldRetry;
        BackgroundDownloadContext download;

        RetryUpdater() {
            super(mock(Logger.class));
            this.prefs = AndroidPluginHardeningTest.createInMemoryPrefs(new java.util.concurrent.ConcurrentHashMap<>());
            this.editor = this.prefs.edit();
        }

        /** The real next queue, on in-memory preferences. */
        String queued() {
            return this.prefs.getString("nextVersion", null);
        }

        @Override
        public boolean bundleExists(final String id) {
            return true;
        }

        @Override
        void requireVersionNotBelowBuiltin(final String version) {
            this.beforeTransfer.run();
        }

        @Override
        public void getLatest(final String updateUrl, final String channel, final Callback callback) {
            this.checks++;
            callback.callback(this.responses.remove());
        }

        @Override
        Runnable getLatestCancellable(final String updateUrl, final Callback callback) {
            this.retries++;
            if (this.holdRetry) {
                this.heldRetry = callback;
            } else {
                callback.callback(this.responses.remove());
            }
            return () -> this.cancelledRetries++;
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.current;
        }

        @Override
        public BundleInfo getBundleInfo(final String id) {
            if (id != null && id.equals("chosen-id")) {
                return new BundleInfo(id, "3.0.0", BundleStatus.PENDING, new Date(), "abc123");
            }
            return this.stored != null && this.stored.getId().equals(id) ? this.stored : this.current;
        }

        @Override
        public BundleInfo getBundleInfoByName(final String version) {
            return this.stored;
        }

        @Override
        public BundleInfo findRegistryBundleByVersionName(final String version) {
            return null;
        }

        @Override
        boolean isBundleOnDisk(final String id) {
            return this.stored != null && this.stored.getId().equals(id);
        }

        @Override
        public Boolean set(final BundleInfo bundle) {
            if (this.allowSet) {
                return false;
            }
            throw new AssertionError("A recovered check must not install");
        }

        @Override
        public void setChannel(
            final String channel,
            final SharedPreferences.Editor editor,
            final String defaultChannelKey,
            final boolean allowSetDefaultChannel,
            final String configDefaultChannel,
            final Callback callback
        ) {
            callback.callback(new HashMap<>(Map.of("status", "ok")));
        }

        @Override
        public void persistPendingStats() {}

        @Override
        public void sendStats(
            final String action,
            final String versionName,
            final String oldVersionName,
            final Map<String, String> metadata,
            final Runnable onSent
        ) {
            this.stats.add(action);
        }

        @Override
        BackgroundDownloadResult downloadBackground(
            final String url,
            final String version,
            final String sessionKey,
            final String checksum,
            final JSONArray manifest,
            final boolean setNext,
            final BackgroundDownloadContext downloadContext
        ) {
            this.download = downloadContext;
            this.duringTransfer.run();
            if (this.refuseTransfer) {
                return BackgroundDownloadResult.NOT_STARTED;
            }
            return BackgroundDownloadResult.started("downloaded-id");
        }
    }

    private static final class RetryPlugin extends CapacitorUpdaterPlugin {

        final List<String> events = new ArrayList<>();
        final List<Runnable> heldThreads = new ArrayList<>();
        boolean holdThreads;
        int reloads;
        PluginConfig config = mock(PluginConfig.class);

        @Override
        public void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {
            this.events.add(eventName);
        }

        @Override
        public Thread startNewThread(final Runnable function, final Number waitTime) {
            return this.startNewThread(function);
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            if (function.getClass().getSimpleName().equals("DeferredNotifyAppReadyCheck")) {
                return new Thread();
            }
            if (this.holdThreads) {
                this.heldThreads.add(function);
            } else {
                function.run();
            }
            return new Thread();
        }

        void runHeldThread() {
            this.heldThreads.remove(0).run();
        }

        @Override
        public AppCompatActivity getActivity() {
            return null;
        }

        @Override
        public PluginConfig getConfig() {
            return this.config;
        }

        @Override
        protected boolean _reload() {
            this.reloads++;
            return true;
        }

        @Override
        boolean isVersionDownloadInProgress(final String version) {
            return false;
        }

        int count(final String event) {
            return Collections.frequency(this.events, event);
        }
    }

    private MockedStatic<Looper> looperMock;
    private MockedConstruction<Handler> handlerMock;
    private final FakeScheduler scheduler = new FakeScheduler();
    private RetryPlugin plugin;
    private RetryUpdater updater;
    private final DelayUpdateUtils delays = mock(DelayUpdateUtils.class);

    @Before
    public void setUp() throws Exception {
        this.looperMock = mockStatic(Looper.class);
        this.looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
        this.handlerMock = mockConstruction(Handler.class);
        this.plugin = new RetryPlugin();
        this.updater = new RetryUpdater();
        this.plugin.implementation = this.updater;
        this.plugin.setLoggerForTesting(mock(Logger.class));
        this.plugin.updateCheckRetry = new UpdateCheckRetry(this.scheduler, () -> 0d);
        final Bridge bridge = mock(Bridge.class);
        when(bridge.getConfig()).thenReturn(mock(CapConfig.class));
        this.plugin.setBridge(bridge);
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class, RETURNS_SELF);
        when(prefs.edit()).thenReturn(editor);
        when(prefs.getString(anyString(), nullable(String.class))).thenAnswer((invocation) -> invocation.getArgument(1));
        when(this.delays.parseDelayConditions(anyString())).thenReturn(new ArrayList<>());
        this.setField("prefs", prefs);
        this.setField("editor", editor);
        this.setField("delayUpdateUtils", this.delays);
        this.setField("updateUrl", "https://example.com/updates");
        this.plugin.setAutoUpdateModeForTesting("atBackground");
    }

    @After
    public void tearDown() {
        this.handlerMock.close();
        this.looperMock.close();
    }

    private void setField(final String name, final Object value) throws Exception {
        final Field field = CapacitorUpdaterPlugin.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(this.plugin, value);
    }

    private Object getField(final String name) throws Exception {
        final Field field = CapacitorUpdaterPlugin.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(this.plugin);
    }

    private static Map<String, Object> noResponse() {
        final Map<String, Object> result = new CapgoUpdater.NoResponseResult();
        result.put("error", "network_error");
        result.put("message", "Request failed");
        result.put("kind", "failed");
        return result;
    }

    private static Map<String, Object> refused(final String error, final String kind, final int statusCode) {
        final Map<String, Object> result = new HashMap<>();
        result.put("error", error);
        result.put("message", error);
        result.put("kind", kind);
        result.put("statusCode", statusCode);
        return result;
    }

    private static Map<String, Object> update() {
        final Map<String, Object> result = new HashMap<>();
        result.put("version", "2.0.0");
        result.put("url", "https://example.com/update.zip");
        result.put("checksum", "abc123");
        return result;
    }

    @SafeVarargs
    private final void foregroundWith(final Map<String, Object>... responses) {
        this.updater.responses.addAll(Arrays.asList(responses));
        this.plugin.appMovedToForeground();
    }

    @Test
    public void delaysSpreadOutWithUpToHalfJitter() {
        assertEquals(2_000L, UpdateCheckRetry.delayMs(0, 0d));
        assertEquals(3_000L, UpdateCheckRetry.delayMs(0, 1d));
        assertEquals(8_000L, UpdateCheckRetry.delayMs(1, 0d));
        assertEquals(12_000L, UpdateCheckRetry.delayMs(1, 1d));
        assertEquals(30_000L, UpdateCheckRetry.delayMs(2, 0d));
        assertEquals(45_000L, UpdateCheckRetry.delayMs(2, 1d));
    }

    @Test
    public void recoversAfterAnOutageAndUsesTheRetryResponse() {
        foregroundWith(noResponse(), noResponse(), update());
        assertEquals(1, this.plugin.count("downloadFailed"));
        this.scheduler.runNext();
        assertNull(this.updater.download);
        this.scheduler.runNext();

        assertNotNull(this.updater.download);
        assertFalse(this.updater.download.directUpdate);
        assertEquals(Arrays.asList(2_000L, 8_000L), this.scheduler.delays);
        assertEquals("The retry answer is used without a second request", 1, this.updater.checks);
        assertEquals(2, this.updater.retries);
        assertTrue(this.scheduler.waiting.isEmpty());
    }

    @Test
    public void stopsAfterThreeSilentRetries() {
        foregroundWith(noResponse(), noResponse(), noResponse(), noResponse());
        final List<String> events = new ArrayList<>(this.plugin.events);
        final List<String> stats = new ArrayList<>(this.updater.stats);
        assertEquals(1, this.plugin.count("updateCheckResult"));
        assertEquals(1, this.plugin.count("downloadFailed"));
        while (!this.scheduler.waiting.isEmpty()) {
            this.scheduler.runNext();
        }
        assertEquals(Arrays.asList(2_000L, 8_000L, 30_000L), this.scheduler.delays);
        assertEquals(3, this.updater.retries);
        assertEquals("Failed retries are silent", events, this.plugin.events);
        assertEquals("Failed retries send no stats", stats, this.updater.stats);
    }

    @Test
    public void everyForegroundGetsANewBudget() {
        foregroundWith(noResponse(), noResponse());
        this.scheduler.runNext();
        this.plugin.appMovedToBackground();
        foregroundWith(noResponse());
        assertEquals(Long.valueOf(2_000L), this.scheduler.delays.get(2));
    }

    @Test
    public void neverRetriesOnceTheServerAnswered() {
        for (final Map<String, Object> answer : Arrays.asList(
            refused("response_error", "failed", 500),
            refused("too_many_requests", "failed", 429),
            refused("parse_error", "failed", 200),
            refused("network_error", "failed", 200),
            refused("disable_auto_update", "blocked", 200),
            refused("no_new_version_available", "up_to_date", 200)
        )) {
            foregroundWith(answer);
            assertTrue(answer.toString(), this.scheduler.delays.isEmpty());
        }
    }

    @Test
    public void aRefusedRetryStopsSilently() {
        for (final int status : new int[] { 500, 429 }) {
            foregroundWith(noResponse(), refused("response_error", "failed", status));
            final List<String> events = new ArrayList<>(this.plugin.events);
            this.scheduler.runNext();
            assertEquals(events, this.plugin.events);
            assertTrue(this.scheduler.waiting.isEmpty());
        }
    }

    @Test
    public void anUpToDateRetryReportsANormalResult() {
        foregroundWith(noResponse(), refused("no_new_version_available", "up_to_date", 200));
        this.scheduler.runNext();
        assertEquals(2, this.plugin.count("updateCheckResult"));
        assertEquals(1, this.plugin.count("downloadFailed"));
        assertEquals(2, this.plugin.count("noNeedUpdate"));
        assertTrue(this.scheduler.waiting.isEmpty());
    }

    @Test
    public void onlyTheForegroundCheckIsRetried() {
        this.updater.responses.add(noResponse());
        assertEquals("queued", this.plugin.triggerBackgroundUpdateCheck());
        assertTrue(this.scheduler.delays.isEmpty());
    }

    @Test
    public void manualModeNeverRetries() {
        this.plugin.setAutoUpdateModeForTesting("off");
        this.plugin.appMovedToForeground();
        assertEquals(0, this.updater.checks);
        assertTrue(this.scheduler.delays.isEmpty());
    }

    @Test
    public void everyCancellationCauseDropsAWaitingRetry() throws Exception {
        final PluginCall call = mock(PluginCall.class);
        when(call.getString("url")).thenReturn("https://example.com/other");
        when(call.getString("version")).thenReturn("3.0.0");
        when(call.getString("appId")).thenReturn(null);
        when(call.getString(anyString(), nullable(String.class))).thenReturn("");
        when(call.getBoolean(anyString(), anyBoolean())).thenReturn(false);
        when(call.getData()).thenReturn(new JSObject());
        when(this.plugin.config.getBoolean(anyString(), anyBoolean())).thenReturn(true);
        final PluginCall appIdCall = mock(PluginCall.class);
        when(appIdCall.getString("appId")).thenReturn("com.example.other");

        final Map<String, Runnable> causes = new HashMap<>();
        causes.put("background", this.plugin::appMovedToBackground);
        causes.put("user check", () -> {
            this.updater.responses.add(refused("response_error", "failed", 500));
            this.plugin.triggerBackgroundUpdateCheck();
        });
        causes.put("periodic check", () -> {
            this.updater.responses.add(refused("response_error", "failed", 500));
            this.plugin.runPeriodicUpdateCheck();
        });
        causes.put("getLatest", () -> {
            this.updater.responses.add(refused("response_error", "failed", 500));
            this.plugin.getLatest(call);
        });
        causes.put("download", () -> this.plugin.download(call));
        causes.put("updateUrl", () -> this.plugin.setUpdateUrl(call));
        causes.put("appId", () -> this.plugin.setAppId(appIdCall));
        causes.put("unsetChannel", () -> {
            this.plugin.allowSetDefaultChannel = true;
            this.plugin.unsetChannel(call);
        });
        causes.put("setChannel", () -> {
            when(call.getString("channel")).thenReturn("beta");
            this.plugin.setChannel(call);
        });
        causes.put("customId", () -> {
            when(call.getString("customId")).thenReturn("user-2");
            this.plugin.setCustomId(call);
        });
        causes.put("next", () -> {
            when(call.getString("id")).thenReturn("chosen-id");
            this.plugin.next(call);
        });
        causes.put("set", () -> {
            when(call.getString("id")).thenReturn("unknown-id");
            this.updater.allowSet = true;
            this.plugin.set(call);
        });
        causes.put("reload", () -> this.plugin.reload(call));
        causes.put("reset", () -> this.plugin.reset(call));
        for (final Map.Entry<String, Runnable> cause : causes.entrySet()) {
            foregroundWith(noResponse());
            assertEquals(cause.getKey(), 1, this.scheduler.waiting.size());
            cause.getValue().run();
            assertTrue(cause.getKey(), this.scheduler.waiting.isEmpty());
            this.updater.responses.clear();
        }
        assertEquals(0, this.updater.retries);

        foregroundWith(noResponse());
        this.plugin.handleOnDestroy();
        assertTrue("destroy", this.scheduler.waiting.isEmpty());
    }

    @Test
    public void changedChannelOrPreviewSessionStopsTheRetryBeforeItsRequest() {
        foregroundWith(noResponse());
        this.updater.defaultChannel = "beta";
        this.scheduler.runNext();
        this.updater.defaultChannel = "";

        foregroundWith(noResponse());
        this.updater.previewSession = true;
        this.scheduler.runNext();
        assertEquals(0, this.updater.retries);
    }

    @Test
    public void userCheckAbortsARunningRetryAndItsLateAnswerIsIgnored() {
        this.updater.holdRetry = true;
        foregroundWith(noResponse());
        this.scheduler.runNext();
        assertEquals(0, this.updater.cancelledRetries);

        this.updater.responses.add(refused("no_new_version_available", "up_to_date", 200));
        assertEquals("queued", this.plugin.triggerBackgroundUpdateCheck());
        assertEquals(1, this.updater.cancelledRetries);
        final List<String> events = new ArrayList<>(this.plugin.events);
        this.updater.heldRetry.callback(update());
        this.updater.heldRetry.callback(noResponse());
        assertNull(this.updater.download);
        assertEquals(events, this.plugin.events);
        assertTrue(this.scheduler.waiting.isEmpty());
    }

    @Test
    public void userActionDuringTheFirstCheckLeavesNothingToRetry() {
        this.plugin.updateCheckRetry.openSession();
        this.plugin.updateCheckRetry.close();
        assertEquals(-1L, this.plugin.updateCheckRetry.schedule("id", (token) -> {}));
    }

    @Test
    public void aRecoveredCheckOnlyQueuesInEveryDirectMode() throws Exception {
        for (final String mode : new String[] { "always", "atInstall", "onLaunch" }) {
            this.plugin.setAutoUpdateModeForTesting(mode);
            this.updater.setNextBundle(null);
            // The first check spends the one-time state exactly as before; what is left must survive the retry.
            this.setField("wasRecentlyInstalledOrUpdated", false);
            foregroundWith(noResponse(), update());
            this.setField("wasRecentlyInstalledOrUpdated", true);
            this.setField("onLaunchDirectUpdateUsed", false);
            this.scheduler.runNext();
            assertFalse(mode, this.updater.directUpdate);
            assertTrue(mode, (Boolean) this.getField("wasRecentlyInstalledOrUpdated"));
            assertFalse(mode, this.plugin.hasConsumedOnLaunchDirectUpdateForTesting());

            // The transfer ends while the app is still in the foreground.
            final BundleInfo downloaded = new BundleInfo("downloaded-id", "2.0.0", BundleStatus.PENDING, new Date(), "abc123");
            this.plugin.scheduleDirectUpdateFinish(downloaded, this.updater.download);
            assertEquals(mode, "downloaded-id", this.updater.queued());
            assertEquals(mode, 0, this.plugin.reloads);
            this.plugin.appMovedToBackground();
        }
    }

    @Test
    public void aRecoveredCheckQueuesAStoredBundleWithoutReloading() {
        this.plugin.setAutoUpdateModeForTesting("always");
        this.updater.stored = new BundleInfo("stored-id", "2.0.0", BundleStatus.PENDING, new Date(), "abc123");
        foregroundWith(noResponse(), update());
        this.scheduler.runNext();
        assertEquals("stored-id", this.updater.queued());
        assertEquals(1, this.plugin.count("updateAvailable"));
        assertEquals(0, this.plugin.reloads);
    }

    @Test
    public void onlyDownloadModeNeverQueues() {
        this.plugin.setAutoUpdateModeForTesting("onlyDownload");
        this.updater.stored = new BundleInfo("stored-id", "2.0.0", BundleStatus.PENDING, new Date(), "abc123");
        foregroundWith(noResponse(), update());
        this.scheduler.runNext();
        assertEquals(1, this.plugin.count("updateAvailable"));
        assertNull(this.updater.queued());
    }

    @Test
    public void appReadyStaysWithTheFailedCheck() {
        foregroundWith(noResponse(), update());
        assertEquals(1, this.plugin.count("appReady"));
        this.scheduler.runNext();
        final BundleInfo downloaded = new BundleInfo("downloaded-id", "2.0.0", BundleStatus.PENDING, new Date(), "abc123");
        this.plugin.scheduleDirectUpdateFinish(downloaded, this.updater.download);
        assertEquals(1, this.plugin.count("appReady"));
    }

    @Test
    public void aRecoveredCheckDoesNotSwallowAPendingAppReady() throws Exception {
        // The page has not called notifyAppReady yet: the failed check waits for it on its own thread.
        final java.lang.reflect.Method arm = CapacitorUpdaterPlugin.class.getDeclaredMethod("armPendingNotifyAppReadyWait");
        arm.setAccessible(true);
        arm.invoke(this.plugin);
        this.plugin.holdThreads = true;
        foregroundWith(noResponse(), update());
        this.plugin.runHeldThread(); // The check itself; it fails and starts the appReady wait.
        assertEquals(0, this.plugin.count("appReady"));
        final Runnable appReadyWait = this.plugin.heldThreads.remove(this.plugin.heldThreads.size() - 1);
        this.plugin.heldThreads.clear();
        this.plugin.holdThreads = false;

        this.scheduler.runNext();
        assertNotNull(this.updater.download);
        assertEquals("The retry does not report readiness early", 0, this.plugin.count("appReady"));
        this.setField("appReadyTimeout", 1);
        appReadyWait.run();
        assertEquals("The first check still reports it", 1, this.plugin.count("appReady"));
    }

    @Test
    public void aRecoveryKeepsABundleQueuedAfterTheOriginalFailure() {
        final PluginCall call = mock(PluginCall.class);
        when(call.getString("id")).thenReturn("chosen-id");
        final BundleInfo downloaded = new BundleInfo("downloaded-id", "2.0.0", BundleStatus.PENDING, new Date(), "abc123");

        // The app calls next() while the recovered transfer runs.
        foregroundWith(noResponse(), update());
        this.scheduler.runNext();
        this.plugin.next(call);
        this.plugin.scheduleDirectUpdateFinish(downloaded, this.updater.download);
        assertEquals("chosen-id", this.updater.queued());

        // Queued between the failure and the retry by a path that does not end the session.
        this.updater.setNextBundle(null);
        foregroundWith(noResponse(), update());
        this.updater.setNextBundle("chosen-id");
        this.scheduler.runNext();
        this.plugin.scheduleDirectUpdateFinish(downloaded, this.updater.download);
        assertEquals("chosen-id", this.updater.queued());

        // A bundle that was already waiting when the check failed is replaced, like by any other check.
        foregroundWith(noResponse(), update());
        this.scheduler.runNext();
        this.plugin.scheduleDirectUpdateFinish(downloaded, this.updater.download);
        assertEquals("downloaded-id", this.updater.queued());
    }

    @Test
    public void anAnswerForAnotherUserOrBundleIsIgnored() {
        this.updater.holdRetry = true;
        final List<Runnable> changes = Arrays.asList(
            () -> this.updater.customId = "user-2",
            () -> this.updater.current = new BundleInfo("other-id", "1.5.0", BundleStatus.SUCCESS, new Date(), "abc123")
        );
        for (final Runnable change : changes) {
            foregroundWith(noResponse());
            this.scheduler.runNext();
            change.run();
            this.updater.heldRetry.callback(update());
            assertNull(this.updater.download);
        }
    }

    @Test
    public void cancellationAfterTheAnswerStillStopsTheTransfer() {
        // Paused before the recovered check runs.
        foregroundWith(noResponse(), update());
        List<String> events = new ArrayList<>(this.plugin.events);
        this.plugin.holdThreads = true;
        this.scheduler.runNext();
        this.plugin.runHeldThread(); // The retry request: its answer starts the recovered check.
        this.plugin.appMovedToBackground();
        this.plugin.holdThreads = false;
        this.plugin.runHeldThread();
        assertNull("background", this.updater.download);
        assertEquals(events, this.plugin.events);
        this.plugin.heldThreads.clear();

        // Cancelled at the last moment, for a transfer and for a stored bundle.
        for (final Runnable cause : Arrays.<Runnable>asList(
            this.plugin::appMovedToBackground,
            () -> this.updater.customId = "user-2",
            () -> this.plugin.updateCheckRetry.close(),
            () -> {
                this.updater.stored = new BundleInfo("stored-id", "2.0.0", BundleStatus.PENDING, new Date(), "abc123");
                this.plugin.updateCheckRetry.close();
            }
        )) {
            foregroundWith(noResponse(), update());
            events = new ArrayList<>(this.plugin.events);
            this.updater.beforeTransfer = cause;
            this.scheduler.runNext();
            this.updater.beforeTransfer = () -> {};
            assertNull(this.updater.download);
            assertNull(this.updater.queued());
            assertEquals("dropped silently", events, this.plugin.events);
        }

        final int checks = this.updater.checks;
        foregroundWith(refused("no_new_version_available", "up_to_date", 200));
        assertEquals("The download state was released", checks + 1, this.updater.checks);
    }

    @Test
    public void aDelayedRecoveryDoesNotSpendTheOnLaunchInstall() throws Exception {
        this.plugin.setAutoUpdateModeForTesting("onLaunch");
        foregroundWith(noResponse(), update());
        this.setField("onLaunchDirectUpdateUsed", false);
        this.scheduler.runNext();
        when(this.delays.parseDelayConditions(anyString())).thenReturn(
            new ArrayList<>(Collections.singletonList(mock(DelayCondition.class)))
        );
        final BundleInfo downloaded = new BundleInfo("downloaded-id", "2.0.0", BundleStatus.PENDING, new Date(), "abc123");
        this.plugin.scheduleDirectUpdateFinish(downloaded, this.updater.download);
        assertEquals("downloaded-id", this.updater.queued());
        assertFalse(this.plugin.hasConsumedOnLaunchDirectUpdateForTesting());
    }

    // A foreground that finds a recovered check running relies on it for its appReady.

    private void backgroundThenForeground() {
        this.plugin.appMovedToBackground();
        this.plugin.appMovedToForeground();
    }

    private void finishDownload(final CapgoUpdater.BackgroundDownloadContext download) {
        this.plugin.scheduleDirectUpdateFinish(
            new BundleInfo("downloaded-id", "2.0.0", BundleStatus.PENDING, new Date(), "abc123"),
            download
        );
    }

    @Test
    public void aForegroundDuringARecoveredDownloadGetsOneAppReadyAndHidesTheSplash() throws Exception {
        final Looper main = mock(Looper.class);
        this.looperMock.when(Looper::getMainLooper).thenReturn(main);
        this.looperMock.when(Looper::myLooper).thenReturn(main);
        final PluginHandle splash = mock(PluginHandle.class);
        when(this.plugin.getBridge().getPlugin("SplashScreen")).thenReturn(splash);
        this.setField("autoSplashscreen", true);
        for (final String mode : new String[] { "atBackground", "always", "onLaunch" }) {
            for (final boolean success : new boolean[] { true, false }) {
                final String name = mode + " " + success;
                this.plugin.setAutoUpdateModeForTesting(mode);
                this.updater.setNextBundle(null);
                foregroundWith(noResponse(), update());
                this.setField("onLaunchDirectUpdateUsed", false);
                this.scheduler.runNext();
                this.plugin.events.clear();
                backgroundThenForeground();
                clearInvocations(splash);
                assertEquals(name, 0, this.plugin.count("appReady"));
                if (success) {
                    finishDownload(this.updater.download);
                } else {
                    this.plugin.emitLaunchDownloadReady(null, "Error downloading file", this.updater.download);
                }
                assertEquals(name, 1, this.plugin.count("appReady"));
                verify(splash).invoke(eq("hide"), any());
                assertEquals(name, success ? "downloaded-id" : null, this.updater.queued());
                assertEquals(name, 0, this.plugin.reloads);
            }
        }
    }

    @Test
    public void aForegroundDuringARefusedRecoveredTransferGetsOneAppReady() {
        foregroundWith(noResponse(), update());
        this.updater.refuseTransfer = true;
        this.updater.duringTransfer = this::backgroundThenForeground;
        this.plugin.events.clear();
        this.scheduler.runNext();
        assertEquals(1, this.plugin.count("downloadFailed"));
        assertEquals(1, this.plugin.count("appReady"));
    }

    @Test
    public void aForegroundBeforeADroppedTransferGetsOneAppReady() {
        foregroundWith(noResponse(), update());
        this.updater.beforeTransfer = this::backgroundThenForeground;
        this.plugin.events.clear();
        this.scheduler.runNext();
        assertNull(this.updater.download);
        assertEquals(1, this.plugin.count("appReady"));
    }

    @Test
    public void aForegroundBeforeACoalescedRecoveryGetsOneAppReady() {
        for (final boolean foreground : new boolean[] { true, false }) {
            foregroundWith(noResponse(), update());
            this.scheduler.runNext();
            this.plugin.events.clear();
            if (foreground) {
                backgroundThenForeground();
            }
            this.plugin.reuseBackgroundDownload(new CapgoUpdater.BackgroundDownloadContext(0, false), this.updater.download);
            assertEquals(foreground ? 1 : 0, this.plugin.count("appReady"));
        }
    }

    @Test
    public void aRecoveredDownloadStaysSilentWithoutANewForeground() {
        for (final boolean success : new boolean[] { true, false }) {
            foregroundWith(noResponse(), update());
            this.scheduler.runNext();
            this.plugin.events.clear();
            if (success) {
                finishDownload(this.updater.download);
            } else {
                this.plugin.emitLaunchDownloadReady(null, "Error downloading file", this.updater.download);
            }
            assertEquals(0, this.plugin.count("appReady"));
        }
    }

    @Test
    public void twoForegroundsDuringOneDownloadBehaveLikeWithANormalCheck() {
        for (final boolean recovered : new boolean[] { false, true }) {
            if (recovered) {
                foregroundWith(noResponse(), update());
                this.scheduler.runNext();
            } else {
                foregroundWith(update());
            }
            this.plugin.events.clear();
            backgroundThenForeground();
            backgroundThenForeground();
            finishDownload(this.updater.download);
            assertEquals("recovered: " + recovered, 1, this.plugin.count("appReady"));
        }
    }

    @Test
    public void aNormalCheckThatAdoptsARecoveredDownloadGetsOneAppReady() throws Exception {
        for (final boolean foregroundFirst : new boolean[] { false, true }) {
            foregroundWith(noResponse(), update());
            this.scheduler.runNext();
            final CapgoUpdater.BackgroundDownloadContext original = this.updater.download;
            if (foregroundFirst) {
                backgroundThenForeground();
            }
            this.plugin.events.clear();
            this.setField("downloadStartTimeMs", 1L); // Past the download timeout: the next check may start.
            this.plugin.holdThreads = true;
            this.plugin.appMovedToForeground();
            this.plugin.holdThreads = false;
            this.plugin.heldThreads.clear();
            this.plugin.reuseBackgroundDownload(
                original,
                (CapgoUpdater.BackgroundDownloadContext) this.getField("backgroundDownloadContext")
            );
            assertEquals(0, this.plugin.count("appReady"));
            finishDownload(original);
            assertEquals(1, this.plugin.count("appReady"));
            assertEquals("downloaded-id", this.updater.queued());
            assertEquals(0, this.plugin.reloads);
        }
    }

    // Classification of real transport failures.

    private static CapgoUpdater realUpdater() {
        return new CapgoUpdater(mock(Logger.class)) {
            @Override
            public BundleInfo getCurrentBundle() {
                return new BundleInfo("current-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");
            }

            @Override
            public void sendStats(final String action) {}
        };
    }

    private static Map<String, Object> check(final String url) throws Exception {
        final CompletableFuture<Map<String, Object>> result = new CompletableFuture<>();
        realUpdater().getLatest(url, null, result::complete);
        return result.get(10, TimeUnit.SECONDS);
    }

    @Test
    public void onlyFailuresWithoutAnHttpResponseAreRetryable() throws Exception {
        DownloadService.setHttpsOnly(false);
        final int previousTimeout = DownloadService.httpTimeoutMs();
        DownloadService.applyHttpTimeouts(500);
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            final String url = server.url("/updates").toString();

            server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
            assertTrue("timeout", check(url) instanceof CapgoUpdater.NoResponseResult);

            server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
            server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
            assertTrue("dropped", check(url) instanceof CapgoUpdater.NoResponseResult);
        }
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            final String url = server.url("/updates").toString();
            server.enqueue(new MockResponse().setResponseCode(302).addHeader("Location", "/moved"));
            server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
            server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
            assertFalse("a redirect is an answer", check(url) instanceof CapgoUpdater.NoResponseResult);
        }
        DownloadService.applyHttpTimeouts(5_000);
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
            final CompletableFuture<Map<String, Object>> cancelled = new CompletableFuture<>();
            final Runnable cancel = realUpdater().getLatestCancellable(server.url("/updates").toString(), cancelled::complete);
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS));
            cancel.run();
            assertFalse("cancelled", cancelled.get(4, TimeUnit.SECONDS) instanceof CapgoUpdater.NoResponseResult);
        }
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            final String url = server.url("/updates").toString();
            server.enqueue(
                new MockResponse().setBody("{\"version\":\"2.0.0\"}").setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            );
            final Map<String, Object> truncated = check(url);
            assertEquals("network_error", truncated.get("error"));
            assertFalse("headers were received", truncated instanceof CapgoUpdater.NoResponseResult);

            server.enqueue(new MockResponse().setResponseCode(500));
            assertFalse(check(url) instanceof CapgoUpdater.NoResponseResult);
            server.enqueue(new MockResponse().setBody("not json"));
            assertFalse(check(url) instanceof CapgoUpdater.NoResponseResult);
        } finally {
            DownloadService.applyHttpTimeouts(previousTimeout);
            DownloadService.setHttpsOnly(true);
        }

        assertTrue(CapgoUpdater.isTransientNetworkFailure(new java.net.UnknownHostException("offline")));
        assertTrue(CapgoUpdater.isTransientNetworkFailure(new java.net.ConnectException("refused")));
        assertTrue(CapgoUpdater.isTransientNetworkFailure(new java.net.NoRouteToHostException("no route")));
        assertTrue(CapgoUpdater.isTransientNetworkFailure(new java.net.SocketException("Connection reset")));
        assertTrue(CapgoUpdater.isTransientNetworkFailure(new IOException("unexpected end of stream", new java.io.EOFException())));
        assertFalse(CapgoUpdater.isTransientNetworkFailure(new IOException("anything else")));
        final IOException handshake = new javax.net.ssl.SSLHandshakeException("closed");
        handshake.initCause(new java.io.EOFException());
        assertFalse(CapgoUpdater.isTransientNetworkFailure(handshake));
        assertFalse(CapgoUpdater.isTransientNetworkFailure(new javax.net.ssl.SSLException("reset")));
        assertFalse(CapgoUpdater.isTransientNetworkFailure(new java.net.UnknownServiceException("cleartext")));
        assertFalse(CapgoUpdater.isTransientNetworkFailure(new java.net.ProtocolException("bad status line")));
        assertFalse(CapgoUpdater.isTransientNetworkFailure(new IOException(new java.security.cert.CertificateException("untrusted"))));
    }
}
