package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageManager;
import java.io.File;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class StatsCachingAndIdleTimerTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private File directory;
    private MockWebServer server;

    @Before
    public void setUp() throws Exception {
        DownloadService.setHttpsOnly(false);
        setStatic("rateLimitBlockedUntilMs", 0L);
        setStatic("rateLimitStatisticSent", true);
        directory = temporary.newFolder("stats-caching-timer");
    }

    @After
    public void tearDown() throws Exception {
        CapgoUpdater.resetStatsFlushForTests();
        DownloadService.setHttpsOnly(true);
        setStatic("rateLimitBlockedUntilMs", 0L);
        setStatic("rateLimitStatisticSent", false);
        if (server != null) {
            server.shutdown();
            server = null;
        }
    }

    @Test
    public void enqueueStatsCachesInstallSourceAndIsProdAndSkipsGetCurrentBundle() throws Exception {
        CapgoUpdater.configureStatsFlushForTests(null, false);

        final AtomicInteger installSourceIpcCalls = new AtomicInteger();
        final AtomicInteger applicationInfoCalls = new AtomicInteger();
        final AtomicInteger getCurrentBundleCalls = new AtomicInteger();

        final PackageManager pm = mock(PackageManager.class);
        final InstallSourceInfo installSourceInfo = mock(InstallSourceInfo.class);
        when(installSourceInfo.getInstallingPackageName()).thenReturn("com.android.vending");
        when(pm.getInstallSourceInfo(anyString())).thenAnswer((invocation) -> {
            installSourceIpcCalls.incrementAndGet();
            return installSourceInfo;
        });

        final ApplicationInfo appInfo = new ApplicationInfo();
        appInfo.flags = 0; // release / prod build

        final Context ctx = mock(Context.class);
        when(ctx.getApplicationContext()).thenReturn(ctx);
        when(ctx.getPackageManager()).thenReturn(pm);
        when(ctx.getPackageName()).thenReturn("com.example.cached");
        when(ctx.getApplicationInfo()).thenAnswer((invocation) -> {
            applicationInfoCalls.incrementAndGet();
            return appInfo;
        });

        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public BundleInfo getCurrentBundle() {
                getCurrentBundleCalls.incrementAndGet();
                return new BundleInfo("bundle-1", "9.9.9", BundleStatus.SUCCESS, new Date(), "sum");
            }
        };
        try {
            updater.appContext = ctx;
            updater.documentsDir = directory;
            updater.statsUrl = "https://example.invalid/stats";
            updater.httpsOnly = false;

            for (int i = 0; i < 1000; i++) {
                assertTrue(updater.enqueueStats("evt_" + i, "1.2.3", "", Collections.emptyMap(), null));
            }

            assertEquals("PackageManager.getInstallSourceInfo must be called once across 1,000 events", 1, installSourceIpcCalls.get());
            assertEquals("Context.getApplicationInfo must be called once across 1,000 events", 1, applicationInfoCalls.get());
            assertEquals("getCurrentBundle must be skipped when versionName is supplied", 0, getCurrentBundleCalls.get());

            // Verify createInfoObject still resolves version_name when override is null and reuses cached env probes.
            final JSONObject infoWithoutOverride = updater.createInfoObject(null, null);
            assertEquals("9.9.9", infoWithoutOverride.getString("version_name"));
            assertEquals("google_play", infoWithoutOverride.getString("install_source"));
            assertTrue(infoWithoutOverride.getBoolean("is_prod"));
            assertEquals(1, getCurrentBundleCalls.get());
            assertEquals(1, installSourceIpcCalls.get());
            assertEquals(1, applicationInfoCalls.get());
        } finally {
            updater.shutdown(false);
        }
    }

    @Test
    public void idleStatsTimerStopsWhenQueueDrainsAndRestartsOnNewEventOrRetryBackoff() throws Exception {
        final AtomicInteger statusCode = new AtomicInteger(200);
        final List<List<String>> receivedBatches = new CopyOnWriteArrayList<>();
        final AtomicInteger requestCount = new AtomicInteger();
        final AtomicReference<CountDownLatch> responseGate = new AtomicReference<>();

        server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(final RecordedRequest request) {
                    requestCount.incrementAndGet();
                    try {
                        final JSONArray arr = new JSONArray(request.getBody().readUtf8());
                        final java.util.ArrayList<String> actions = new java.util.ArrayList<>();
                        for (int i = 0; i < arr.length(); i++) {
                            actions.add(arr.getJSONObject(i).getString("action"));
                        }
                        receivedBatches.add(actions);
                    } catch (final Exception e) {
                        throw new IllegalStateException(e);
                    }
                    final CountDownLatch gate = responseGate.get();
                    if (gate != null) {
                        try {
                            gate.await(5, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return new MockResponse().setResponseCode(statusCode.get()).setBody("{}");
                }
            }
        );
        server.start();

        CapgoUpdater.configureStatsFlushForTests(40L, true);
        final Context app = RuntimeEnvironment.getApplication();
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        try {
            updater.appContext = app;
            updater.prefs = app.getSharedPreferences("idle-timer-test", Context.MODE_PRIVATE);
            updater.editor = updater.prefs.edit();
            updater.documentsDir = directory;
            updater.statsUrl = server.url("/stats").toString();
            updater.httpsOnly = false;

            assertFalse("Timer must not run before any event is enqueued", updater.isStatsFlushTimerActiveForTests());

            // 1. Enqueue event -> timer starts, delivers batch, and stops once drained.
            final CountDownLatch firstResponseGate = new CountDownLatch(1);
            responseGate.set(firstResponseGate);
            final CountDownLatch firstSent = new CountDownLatch(1);
            assertTrue(updater.enqueueStats("first_launch", "1.0.0", "", Collections.emptyMap(), firstSent::countDown));
            assertTrue("Timer must start when an event is queued", updater.isStatsFlushTimerActiveForTests());
            firstResponseGate.countDown();
            responseGate.compareAndSet(firstResponseGate, null);
            assertTrue("First stat must flush", firstSent.await(5, TimeUnit.SECONDS));

            waitUntil("Timer must stop once queue drains", 2000L, () -> !updater.isStatsFlushTimerActiveForTests());
            assertEquals(0, updater.pendingStatsCount());

            // Wait several flush intervals while idle and confirm timer stays stopped with zero extra requests.
            final int requestsAfterFirstDrain = requestCount.get();
            Thread.sleep(200L);
            assertFalse("Timer must stay stopped while idle", updater.isStatsFlushTimerActiveForTests());
            assertEquals(requestsAfterFirstDrain, requestCount.get());

            // 2. Enqueue a new event after idle stop -> timer restarts, delivers, and stops again.
            final CountDownLatch secondResponseGate = new CountDownLatch(1);
            responseGate.set(secondResponseGate);
            final CountDownLatch secondSent = new CountDownLatch(1);
            assertTrue(updater.enqueueStats("after_idle", "1.0.0", "", Collections.emptyMap(), secondSent::countDown));
            assertTrue("Timer must restart on new event", updater.isStatsFlushTimerActiveForTests());
            secondResponseGate.countDown();
            responseGate.compareAndSet(secondResponseGate, null);
            assertTrue("Second stat must flush", secondSent.await(5, TimeUnit.SECONDS));
            waitUntil("Timer must stop again after second drain", 2000L, () -> !updater.isStatsFlushTimerActiveForTests());

            // 3. Transient 500 failure -> timer stays active during retry backoff, recovers on 200, then stops.
            statusCode.set(500);
            final int beforeFailureRequests = requestCount.get();
            final CountDownLatch recoveredSent = new CountDownLatch(1);
            assertTrue(updater.enqueueStats("transient_retry", "1.0.0", "", Collections.emptyMap(), recoveredSent::countDown));
            waitUntil("Failed attempt must execute", 2000L, () -> requestCount.get() > beforeFailureRequests);
            waitUntil("Failed batch must be requeued", 2000L, () -> updater.pendingStatsCount() == 1);
            assertTrue("Timer must remain active while retry backoff is pending", updater.isStatsFlushTimerActiveForTests());

            statusCode.set(200);
            updater.resetStatsBackoff();
            assertTrue("Retried stat must deliver after recovery", recoveredSent.await(5, TimeUnit.SECONDS));
            waitUntil("Timer must stop once recovered batch drains", 2000L, () -> !updater.isStatsFlushTimerActiveForTests());

            // 4. Permanent 400 rejection -> batch dropped and timer stops immediately.
            statusCode.set(400);
            final int beforePermanentRequests = requestCount.get();
            assertTrue(updater.enqueueStats("permanent_drop", "1.0.0", "", Collections.emptyMap(), null));
            waitUntil("Permanent failure request must execute", 2000L, () -> requestCount.get() > beforePermanentRequests);
            waitUntil("Timer must stop after permanent drop drains queue", 2000L, () -> !updater.isStatsFlushTimerActiveForTests());
            assertEquals(0, updater.pendingStatsCount());
        } finally {
            final CountDownLatch pendingGate = responseGate.getAndSet(null);
            if (pendingGate != null) {
                pendingGate.countDown();
            }
            updater.shutdown(false);
        }
    }

    private interface Condition {
        boolean check();
    }

    private static void waitUntil(final String message, final long timeoutMs, final Condition condition) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.check()) {
            assertTrue(message, System.nanoTime() < deadline);
            Thread.sleep(10L);
        }
    }

    private static void setStatic(final String name, final Object value) throws Exception {
        final Field field = CapgoUpdater.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }
}
