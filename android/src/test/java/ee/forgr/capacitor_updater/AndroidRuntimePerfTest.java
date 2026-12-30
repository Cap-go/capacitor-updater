package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import androidx.work.Data;
import androidx.work.WorkerParameters;
import com.getcapacitor.Bridge;
import com.getcapacitor.PluginConfig;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class AndroidRuntimePerfTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @After
    public void tearDown() {
        DownloadService.resetTempCleanupThrottleForTests();
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                final Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (final NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static int referenceCompareCoreVersionStrings(final String left, final String right) {
        final BigInteger[] a = CapgoUpdater.parseCoreVersionComponents(left);
        final BigInteger[] b = CapgoUpdater.parseCoreVersionComponents(right);
        if (a == null || b == null) {
            return Integer.MIN_VALUE;
        }
        for (int i = 0; i < 3; i++) {
            final int cmp = a[i].compareTo(b[i]);
            if (cmp != 0) {
                return cmp;
            }
        }
        return 0;
    }

    private static File createAgedFile(final File dir, final String name, final long lastModifiedMs) throws Exception {
        final File file = new File(dir, name);
        assertTrue(file.createNewFile());
        assertTrue(file.setLastModified(lastModifiedMs));
        return file;
    }

    private static Context mockCacheContext(final File cacheDir) {
        final Context context = mock(Context.class);
        when(context.getApplicationContext()).thenReturn(context);
        when(context.getCacheDir()).thenReturn(cacheDir);
        return context;
    }

    @Test
    public void startConfiguredUpdaterOffloadsAppExitReasonsOffCallerThreadAndDeliversStats() throws Exception {
        final CountDownLatch ipcEntered = new CountDownLatch(1);
        final CountDownLatch allowIpcFinish = new CountDownLatch(1);
        final CountDownLatch statsDelivered = new CountDownLatch(1);
        final AtomicReference<Thread> ipcThread = new AtomicReference<>();
        final AtomicReference<String> deliveredAction = new AtomicReference<>();
        final AtomicReference<String> deliveredVersion = new AtomicReference<>();
        final AtomicReference<Map<String, String>> deliveredMetadata = new AtomicReference<>();

        final ApplicationExitInfo exitInfo = mock(ApplicationExitInfo.class);
        when(exitInfo.getTimestamp()).thenReturn(987_654_321L);
        when(exitInfo.getReason()).thenReturn(ApplicationExitInfo.REASON_CRASH);
        when(exitInfo.getStatus()).thenReturn(11);
        when(exitInfo.getImportance()).thenReturn(100);
        when(exitInfo.getPid()).thenReturn(4242);
        when(exitInfo.getPss()).thenReturn(512L);
        when(exitInfo.getRss()).thenReturn(1024L);
        when(exitInfo.getProcessName()).thenReturn("com.example.perf");
        when(exitInfo.getDescription()).thenReturn("NullPointerException");

        final ActivityManager activityManager = mock(ActivityManager.class);
        when(activityManager.getHistoricalProcessExitReasons(anyString(), anyInt(), anyInt())).thenAnswer((inv) -> {
            ipcThread.set(Thread.currentThread());
            ipcEntered.countDown();
            if (!allowIpcFinish.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for test to release ActivityManager IPC");
            }
            return Collections.singletonList(exitInfo);
        });

        final Context baseContext = RuntimeEnvironment.getApplication();
        final Context wrappedContext = new ContextWrapper(baseContext) {
            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public Object getSystemService(final String name) {
                if (Context.ACTIVITY_SERVICE.equals(name)) {
                    return activityManager;
                }
                return super.getSystemService(name);
            }
        };

        final SharedPreferences prefs = baseContext.getSharedPreferences("perf_exit_reporter_async", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();

        final Logger logger = new Logger("perf-test");
        final CapgoUpdater updater = new CapgoUpdater(logger) {
            @Override
            public void autoReset(final String currentNativeBuildVersion, final boolean resetWhenNativeVersionChanged) {
                // Skip WorkManager reset in Robolectric unit test.
            }

            @Override
            public BundleInfo getCurrentBundle() {
                return new BundleInfo("bundle-1", "1.2.3", BundleStatus.SUCCESS, "", "");
            }

            @Override
            public void sendStats(
                final String action,
                final String versionName,
                final String oldVersionName,
                final Map<String, String> metadata
            ) {
                if ("app_crash".equals(action)) {
                    deliveredAction.set(action);
                    deliveredVersion.set(versionName);
                    deliveredMetadata.set(metadata);
                    statsDelivered.countDown();
                }
            }
        };
        updater.statsUrl = "https://stats.example.invalid";
        updater.appId = "com.example.perf";
        updater.versionBuild = "1.0.0";
        updater.versionCode = "100";
        updater.pluginVersion = "9.1.9";
        updater.prefs = prefs;
        updater.editor = prefs.edit();
        updater.appContext = wrappedContext;

        final PluginConfig pluginConfig = mock(PluginConfig.class);
        when(pluginConfig.getBoolean(anyString(), anyBoolean())).thenAnswer((inv) -> inv.getArgument(1));
        when(pluginConfig.getString(anyString(), anyString())).thenAnswer((inv) -> inv.getArgument(1));
        when(pluginConfig.getInt(anyString(), anyInt())).thenAnswer((inv) -> inv.getArgument(1));
        when(pluginConfig.getBoolean("autoUpdate", true)).thenReturn(false);
        when(pluginConfig.getBoolean("resetWhenUpdate", true)).thenReturn(false);
        when(pluginConfig.getConfigJSON()).thenReturn(new JSONObject());
        final Bridge bridge = mock(Bridge.class);
        when(bridge.getContext()).thenReturn(wrappedContext);

        final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
            @Override
            public Context getContext() {
                return wrappedContext;
            }

            @Override
            public PluginConfig getConfig() {
                return pluginConfig;
            }
        };
        plugin.implementation = updater;
        setField(plugin, "bridge", bridge);
        setField(plugin, "logger", logger);
        setField(plugin, "prefs", prefs);
        setField(plugin, "editor", prefs.edit());
        setField(plugin, "currentVersionNative", new Version("1.0.0"));
        setField(plugin, "currentBuildVersion", "1.0.0");
        setField(plugin, "pluginVersion", "9.1.9");
        setField(plugin, "delayUpdateUtils", new DelayUpdateUtils(prefs, prefs.edit(), new Version("1.0.0"), logger));

        try {
            final Method startConfiguredUpdater = CapacitorUpdaterPlugin.class.getDeclaredMethod("startConfiguredUpdater");
            startConfiguredUpdater.setAccessible(true);

            // Must return while ActivityManager IPC is still blocked on allowIpcFinish.
            startConfiguredUpdater.invoke(plugin);

            assertTrue("ActivityManager IPC should start on background executor", ipcEntered.await(5, TimeUnit.SECONDS));
            assertNotNull(ipcThread.get());
            assertNotEquals("Exit reporter must not run on caller thread", Thread.currentThread(), ipcThread.get());

            allowIpcFinish.countDown();
            assertTrue("Exit stats should be delivered asynchronously", statsDelivered.await(5, TimeUnit.SECONDS));
            assertEquals("app_crash", deliveredAction.get());
            assertEquals("1.2.3", deliveredVersion.get());
            assertEquals("crash", deliveredMetadata.get().get("exit_reason"));
            assertEquals("4242", deliveredMetadata.get().get("pid"));
            assertEquals("987654321", deliveredMetadata.get().get("exit_timestamp"));

            // Poll briefly for prefs.edit().apply() right after sendStats on the same background thread.
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (prefs.getLong("CapacitorUpdater.lastReportedAppExitTimestamp", 0L) != 987_654_321L && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(987_654_321L, prefs.getLong("CapacitorUpdater.lastReportedAppExitTimestamp", 0L));
        } finally {
            allowIpcFinish.countDown();
            updater.shutdown();
        }
    }

    @Test
    public void reportPreviousAppExitReasonsSkipsIpcWhenDestroyedBeforeExecution() throws Exception {
        final ActivityManager activityManager = mock(ActivityManager.class);
        final Context context = mock(Context.class);
        when(context.getApplicationContext()).thenReturn(context);
        when(context.getPackageName()).thenReturn("com.example.destroyed");
        when(context.getSystemService(Context.ACTIVITY_SERVICE)).thenReturn(activityManager);

        final SharedPreferences prefs = RuntimeEnvironment.getApplication().getSharedPreferences(
            "perf_exit_reporter_destroyed",
            Context.MODE_PRIVATE
        );
        final CapgoUpdater updater = new CapgoUpdater(new Logger("perf-test"));
        updater.statsUrl = "https://stats.example.invalid";

        final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
            @Override
            public Context getContext() {
                return context;
            }
        };
        plugin.implementation = updater;
        setField(plugin, "prefs", prefs);
        setField(plugin, "logger", new Logger("perf-test"));
        setField(plugin, "destroyed", true);

        final Method reportMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("reportPreviousAppExitReasons");
        reportMethod.setAccessible(true);
        reportMethod.invoke(plugin);

        verify(activityManager, never()).getHistoricalProcessExitReasons(anyString(), anyInt(), anyInt());
        updater.shutdown();
    }

    @Test
    public void downloadServiceTempCleanupThrottlesPerDirectoryAndResweepsAfterOneHour() throws Exception {
        DownloadService.resetTempCleanupThrottleForTests();
        final long baseNowMs = 1_700_000_000_000L;
        final AtomicLong fakeClockMs = new AtomicLong(baseNowMs);
        DownloadService.tempCleanupClockMs = fakeClockMs::get;

        final WorkerParameters params = mock(WorkerParameters.class);
        when(params.getInputData()).thenReturn(Data.EMPTY);

        final File cacheA = temporary.newFolder("cacheA");
        final File downloadsA = new File(cacheA, "capgo_downloads");
        assertTrue(downloadsA.mkdirs());
        final long expiredTs = baseNowMs - DownloadService.TEMP_CLEANUP_INTERVAL_MS - 10_000L;
        final long freshTs = baseNowMs - 60_000L;

        final File expiredRootTmp = createAgedFile(cacheA, "legacy.tmp", expiredTs);
        final File expiredDeltaTmp = createAgedFile(downloadsA, "partial_1.tmp", expiredTs);
        final File expiredDat = createAgedFile(downloadsA, "update_1.dat", expiredTs);
        final File recentTmp = createAgedFile(downloadsA, "active.tmp", freshTs);

        final Context ctxA = mockCacheContext(cacheA);

        // 1. First init cleans expired .tmp and update_*.dat files while preserving recent files.
        new DownloadService(ctxA, params);
        assertFalse(expiredRootTmp.exists());
        assertFalse(expiredDeltaTmp.exists());
        assertFalse(expiredDat.exists());
        assertTrue(recentTmp.exists());

        // 2. Immediate repeat init within 1h skips rescanning the same directories.
        final File droppedAfterFirstSweep = createAgedFile(downloadsA, "late_expired.tmp", expiredTs);
        fakeClockMs.set(baseNowMs + TimeUnit.MINUTES.toMillis(30));
        new DownloadService(ctxA, params);
        assertTrue("Repeat init within 1h window must skip rescan", droppedAfterFirstSweep.exists());

        // 3. A distinct directory path is NOT throttled by cacheA's sweep timestamp.
        final File cacheB = temporary.newFolder("cacheB");
        final File downloadsB = new File(cacheB, "capgo_downloads");
        assertTrue(downloadsB.mkdirs());
        final File expiredInB = createAgedFile(downloadsB, "other_dir.tmp", expiredTs);
        new DownloadService(mockCacheContext(cacheB), params);
        assertFalse("Distinct directory path must still sweep immediately", expiredInB.exists());

        // 4. After the 1-hour throttle window elapses, cacheA sweeps again.
        fakeClockMs.set(baseNowMs + DownloadService.TEMP_CLEANUP_INTERVAL_MS);
        new DownloadService(ctxA, params);
        assertFalse("Sweep must run again once 1h window expires", droppedAfterFirstSweep.exists());
    }

    @Test
    public void compareCoreVersionStringsMatchesBigIntegerReferenceAcrossEdgeCases() {
        final String[] samples = {
            null,
            "",
            "   ",
            "\t\n\r",
            "\u2003\u00A0",
            "0",
            "0.0.0",
            "00.000.0000",
            "1",
            "1.0",
            "1.0.0",
            "01.002.0003",
            "1.2.3",
            "1.2.4",
            "1.2.3.4",
            "1.2.3.0",
            "1.2.3.99999",
            "2.0.0",
            "10.20.30",
            "1.2-rc.7",
            "1.2.0-beta.1",
            "1.2.3-alpha.1+build.42",
            "1.2.3+build.42",
            "1.2.3+build with spaces",
            "1.2.3-rc with spaces",
            "1.2-",
            "1..2",
            "1..",
            "1.2.",
            "1.a.2",
            "1a.2b.3c",
            "1.-2.3",
            "1.+2.3",
            "1.9223372036854775807.0",
            "1.9223372036854775808.0",
            "999999999999999999999999999999.0.1",
            "999999999999999999999999999999.0.2",
            "0000000000000000000000009223372036854775808.1.0",
            " 1.2.3",
            "1.2.3 ",
            "1 .2.3",
            "1. 2.3",
            "1 2.3.4",
            "1.2 3.4",
            "1.2.3 4",
            "1\t2.0.0",
            "1\u00A02.0.0",
            "1\u20032.0.0",
            "2.\u00851.0",
            "2.\u001C1.0",
            "\uFF11.0.0",
            "1.\uFF12.0",
            "1.2\uFF10.0",
            "1.2.3\uD83D\uDE00",
            "v1.2.3",
            "-1.2.3",
            "+1.2.3",
            ".1.2.3",
            "abc",
            "\u00001.2.3"
        };

        final List<String> corpus = new ArrayList<>();
        Collections.addAll(corpus, samples);
        // 60 * 60 = 3,600 ordered pairs covering every cross-combination of fast path, fallback, and invalid inputs.
        int checkedPairs = 0;
        for (final String left : corpus) {
            for (final String right : corpus) {
                final int expected = referenceCompareCoreVersionStrings(left, right);
                final int actual = CapgoUpdater.compareCoreVersionStrings(left, right);
                assertEquals("Mismatch for pair (" + left + ", " + right + ")", expected, actual);
                checkedPairs++;
            }
        }
        assertTrue("Expected >500 checked pairs, got " + checkedPairs, checkedPairs >= 3600);
    }
}
