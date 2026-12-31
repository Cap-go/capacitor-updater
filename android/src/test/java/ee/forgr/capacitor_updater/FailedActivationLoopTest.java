package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import androidx.work.Data;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import com.getcapacitor.CapConfig;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginConfig;
import com.getcapacitor.plugin.WebView;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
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
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

/**
 * Regression tests for the rollback re-download loop under default autoDeleteFailed = true: the exact bundle
 * (version + checksum) that failed notifyAppReady is not downloaded again automatically, and every recovery path
 * (new offer, explicit set/next/reset/setChannel, native update) still works.
 */
@RunWith(RobolectricTestRunner.class)
public class FailedActivationLoopTest {

    private Context appContext;
    private SharedPreferences prefs;
    private File tempDocsDir;
    private File tempNoBackupDir;
    private Logger quietLogger;

    @Before
    public void setUp() throws Exception {
        appContext = RuntimeEnvironment.getApplication();
        prefs = appContext.getSharedPreferences(WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        tempDocsDir = Files.createTempDirectory("capgo-rollback-docs").toFile();
        tempNoBackupDir = Files.createTempDirectory("capgo-rollback-nobackup").toFile();
        quietLogger = new Logger("FailedActivationLoopTest", new Logger.Options(false));
        synchronized (CapacitorUpdaterPlugin.INSTANCE_LOADED_LOCK) {
            CapacitorUpdaterPlugin.registerLoadedPlugin(null);
        }
        Http3.resetForTest();
        DownloadService.setHttpsOnly(false);
        DownloadService.setAllowHttpsToHttpRedirect(true);
    }

    @After
    public void tearDown() {
        synchronized (CapacitorUpdaterPlugin.INSTANCE_LOADED_LOCK) {
            CapacitorUpdaterPlugin.registerLoadedPlugin(null);
        }
        Http3.resetForTest();
        DownloadService.setHttpsOnly(true);
        DownloadService.setAllowHttpsToHttpRedirect(false);
        prefs.edit().clear().commit();
        deleteRecursively(tempDocsDir);
        deleteRecursively(tempNoBackupDir);
        deleteRecursively(new File(appContext.getFilesDir(), "versions"));
    }

    private static void deleteRecursively(final File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            final File[] children = file.listFiles();
            if (children != null) {
                for (final File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        file.delete();
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        Class<?> cls = target.getClass();
        while (cls != null) {
            try {
                final Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (final NoSuchFieldException ignored) {
                cls = cls.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Map<String, Object> offer(final String version, final String checksum) {
        final Map<String, Object> map = new HashMap<>();
        map.put("version", version);
        map.put("url", "https://updates.example.com/" + version + ".zip");
        map.put("checksum", checksum);
        return map;
    }

    private static final class RecordingUpdater extends CapgoUpdater {

        final AtomicReference<Map<String, Object>> latestResponse = new AtomicReference<>(new HashMap<>());
        final AtomicInteger downloads = new AtomicInteger();
        /** Number of next background downloads that stop mid-transfer (network drop, kill, timeout). */
        final AtomicInteger interruptNext = new AtomicInteger();
        final List<String> stats = Collections.synchronizedList(new ArrayList<>());
        CapacitorUpdaterPlugin ownerPlugin;

        RecordingUpdater(final Logger logger, final SharedPreferences prefs, final File docsDir, final File noBackupDir) {
            super(logger);
            this.prefs = prefs;
            this.editor = prefs.edit();
            this.documentsDir = docsDir;
            this.noBackupDir = noBackupDir;
            this.CAP_SERVER_PATH = WebView.CAP_SERVER_PATH;
            this.versionBuild = "1.0.0";
            this.builtinMinimum = false;
            this.httpsOnly = false;
            this.statsUrl = "";
        }

        @Override
        public void getLatest(final String updateUrl, final String channel, final Callback callback) {
            callback.callback(new HashMap<>(latestResponse.get()));
        }

        @Override
        public void sendStats(
            final String action,
            final String versionName,
            final String oldVersionName,
            final Map<String, String> metadata,
            final Runnable onSent
        ) {
            stats.add(action);
        }

        int statCount(final String action) {
            int count = 0;
            synchronized (stats) {
                for (final String s : stats) {
                    if (action.equals(s)) {
                        count++;
                    }
                }
            }
            return count;
        }

        @Override
        public BackgroundDownloadResult downloadBackground(
            final String url,
            final String version,
            final String sessionKey,
            final String checksum,
            final JSONArray manifest,
            final boolean setNext,
            final BackgroundDownloadContext downloadContext
        ) {
            downloads.incrementAndGet();
            final String id = randomString();
            if (interruptNext.getAndUpdate((n) -> Math.max(0, n - 1)) > 0) {
                saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(), checksum));
                markInterruptedDownloadBundle(id);
                return BackgroundDownloadResult.started(id);
            }
            try {
                final File dir = new File(new File(documentsDir, "versions"), id);
                dir.mkdirs();
                try (FileOutputStream out = new FileOutputStream(new File(dir, "index.html"))) {
                    out.write("<html><body>bundle</body></html>".getBytes(StandardCharsets.UTF_8));
                }
                final BundleInfo info = new BundleInfo(id, version, BundleStatus.PENDING, new Date(), checksum);
                saveBundleInfo(id, info);
                if (setNext) {
                    setNextBundle(id);
                }
                if (ownerPlugin != null) {
                    ownerPlugin.emitLaunchDownloadReady(info, "update downloaded", downloadContext);
                }
                return BackgroundDownloadResult.started(id);
            } catch (final IOException e) {
                throw new RuntimeException(e);
            }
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
            final Map<String, Object> ok = new HashMap<>();
            ok.put("status", "ok");
            callback.callback(ok);
        }

        @Override
        public BundleInfo download(
            final String url,
            final String version,
            final String sessionKey,
            final String checksum
        ) throws IOException {
            downloads.incrementAndGet();
            final String id = randomString();
            final File dir = new File(new File(documentsDir, "versions"), id);
            dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(new File(dir, "index.html"))) {
                out.write("<html><body>manual</body></html>".getBytes(StandardCharsets.UTF_8));
            }
            final BundleInfo info = new BundleInfo(id, version, BundleStatus.PENDING, new Date(), checksum);
            saveBundleInfo(id, info);
            return info;
        }
    }

    private static final class InlinePlugin extends CapacitorUpdaterPlugin {

        boolean reloadResult = true;

        @Override
        public PluginConfig getConfig() {
            final PluginConfig config = mock(PluginConfig.class);
            when(config.getString(anyString(), any())).thenAnswer((inv) -> inv.getArgument(1));
            return config;
        }

        @Override
        public void notifyListeners(final String eventName, final JSObject data) {}

        @Override
        public void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {}

        @Override
        public Thread startNewThread(final Runnable function, final Number waitTime) {
            function.run();
            return new Thread();
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            function.run();
            return new Thread();
        }

        @Override
        protected boolean _reload() {
            return reloadResult;
        }

        @Override
        boolean isVersionDownloadInProgress(final String version) {
            return false;
        }
    }

    private InlinePlugin createPlugin(final RecordingUpdater updater) throws Exception {
        final InlinePlugin plugin = new InlinePlugin();
        plugin.implementation = updater;
        updater.ownerPlugin = plugin;
        plugin.setLoggerForTesting(quietLogger);
        setField(plugin, "prefs", prefs);
        setField(plugin, "editor", prefs.edit());
        setField(plugin, "delayUpdateUtils", new DelayUpdateUtils(prefs, prefs.edit(), new Version("1.0.0"), quietLogger));
        setField(plugin, "updateUrl", "https://updates.example.com/latest");
        setField(plugin, "autoUpdate", true);
        setField(plugin, "autoUpdateMode", "atBackground");
        setField(plugin, "cleanupComplete", true);
        // Keep default autoDeleteFailed = true!
        return plugin;
    }

    private static void invokeBackgroundDownload(final CapacitorUpdaterPlugin plugin) throws Exception {
        final Method m = CapacitorUpdaterPlugin.class.getDeclaredMethod("backgroundDownload");
        m.setAccessible(true);
        m.invoke(plugin);
    }

    private static void invokeCheckRevert(final CapacitorUpdaterPlugin plugin, final BundleInfo current) throws Exception {
        setField(plugin, "liveReadyPage", null);
        final Method m = CapacitorUpdaterPlugin.class.getDeclaredMethod("checkRevert", BundleInfo.class);
        m.setAccessible(true);
        m.invoke(plugin, current);
    }

    private static BundleInfo invokeDownloadBundle(
        final CapacitorUpdaterPlugin plugin,
        final String url,
        final String version,
        final String checksum
    ) throws Exception {
        final Method m = CapacitorUpdaterPlugin.class.getDeclaredMethod(
            "downloadBundle",
            String.class,
            String.class,
            String.class,
            String.class,
            JSONArray.class
        );
        m.setAccessible(true);
        return (BundleInfo) m.invoke(plugin, url, version, "", checksum, null);
    }

    private static byte[] buildMinimalZip() throws Exception {
        final File tmp = File.createTempFile("capgo-minimal", ".zip");
        try {
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tmp))) {
                zos.putNextEntry(new ZipEntry("index.html"));
                zos.write("<html><body>headless</body></html>".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            return Files.readAllBytes(tmp.toPath());
        } finally {
            tmp.delete();
        }
    }

    private static String sha256Hex(final byte[] data) throws Exception {
        final MessageDigest md = MessageDigest.getInstance("SHA-256");
        final byte[] digest = md.digest(data);
        final StringBuilder hex = new StringBuilder();
        for (final byte b : digest) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }

    private static final long BUNDLE_BYTES = 5L * 1024 * 1024;

    private static PluginCall callWith(final String key, final String value) {
        final PluginCall call = mock(PluginCall.class);
        when(call.getString(key)).thenReturn(value);
        when(call.getBoolean(anyString(), any())).thenAnswer((inv) -> inv.getArgument(1));
        return call;
    }

    /** One auto-update cycle: check, install what was queued, then roll it back (broken) or confirm it (healthy). */
    private static int cycle(final InlinePlugin plugin, final RecordingUpdater updater, final boolean broken) throws Exception {
        invokeBackgroundDownload(plugin);
        final BundleInfo next = updater.getNextBundle();
        if (next == null || next.isBuiltin()) {
            return 0;
        }
        updater.set(next);
        updater.setNextBundle(null);
        if (broken) {
            invokeCheckRevert(plugin, updater.getCurrentBundle());
        } else {
            updater.setSuccess(updater.getCurrentBundle(), true);
        }
        return 1;
    }

    private void rollBackOnce(
        final InlinePlugin plugin,
        final RecordingUpdater updater,
        final String version,
        final String checksum
    ) throws Exception {
        updater.latestResponse.set(offer(version, checksum));
        assertEquals(1, cycle(plugin, updater, true));
        assertFalse(version.equals(updater.getCurrentBundle().getVersionName()));
        assertTrue(updater.isFailedActivationOffer(version, checksum));
    }

    @Test
    public void healthyBundleDownloadsOnce() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        updater.latestResponse.set(offer("2.0.0", "goodchecksum"));
        for (int i = 0; i < 20; i++) {
            cycle(plugin, updater, false);
        }
        assertEquals(1, updater.downloads.get());
        assertEquals("2.0.0", updater.getCurrentBundle().getVersionName());
        assertNull(prefs.getString(CapgoUpdater.FAILED_ACTIVATION_KEY, null));
    }

    @Test
    public void brokenBundleIsDownloadedOnceAcrossTwentyCycles() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        updater.latestResponse.set(offer("2.0.0", "brokenchecksum"));
        int rollbacks = 0;
        for (int i = 0; i < 20; i++) {
            rollbacks += cycle(plugin, updater, true);
        }
        System.out.println(
            "[10WH] android foreground broken bundle, 20 cycles: downloads=" +
                updater.downloads.get() +
                " rollbacks=" +
                rollbacks +
                " bytes=" +
                updater.downloads.get() * BUNDLE_BYTES
        );
        assertEquals(1, updater.downloads.get());
        assertEquals(1, rollbacks);
        assertEquals(BundleInfo.ID_BUILTIN, updater.getCurrentBundle().getId());
        assertEquals(0, updater.statCount("download_fail"));
        assertEquals(0, updater.incompleteDownloadRetryCount("2.0.0"));
    }

    @Test
    public void failureSurvivesProcessRestart() throws Exception {
        final RecordingUpdater first = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        rollBackOnce(createPlugin(first), first, "2.0.0", "brokenchecksum");

        final RecordingUpdater restarted = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(restarted);
        restarted.latestResponse.set(offer("2.0.0", "brokenchecksum"));
        for (int i = 0; i < 5; i++) {
            cycle(plugin, restarted, true);
        }
        assertEquals(0, restarted.downloads.get());
    }

    @Test
    public void differentVersionOrChecksumClearsTheRecordAndDownloads() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        rollBackOnce(plugin, updater, "2.0.0", "brokenchecksum");

        // Same version id, re-uploaded with new content: downloaded again.
        updater.latestResponse.set(offer("2.0.0", "fixedchecksum"));
        assertEquals(1, cycle(plugin, updater, false));
        assertEquals(2, updater.downloads.get());
        assertNull(prefs.getString(CapgoUpdater.FAILED_ACTIVATION_KEY, null));

        // A failure of another version replaces the single record (storage stays bounded to one key).
        rollBackOnce(plugin, updater, "2.0.1", "otherbroken");
        updater.latestResponse.set(offer("2.0.2", "newer"));
        assertEquals(1, cycle(plugin, updater, false));
        assertEquals("2.0.2", updater.getCurrentBundle().getVersionName());
        assertNull(prefs.getString(CapgoUpdater.FAILED_ACTIVATION_KEY, null));
    }

    @Test
    public void serverMovingToBuiltinThenRepromotingTheBundleDownloadsAgain() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        rollBackOnce(plugin, updater, "2.0.0", "brokenchecksum");

        final Map<String, Object> builtin = new HashMap<>();
        builtin.put("version", BundleInfo.ID_BUILTIN);
        updater.latestResponse.set(builtin);
        invokeBackgroundDownload(plugin);
        assertNull(prefs.getString(CapgoUpdater.FAILED_ACTIVATION_KEY, null));

        updater.latestResponse.set(offer("2.0.0", "brokenchecksum"));
        assertEquals(1, cycle(plugin, updater, false));
        assertEquals(2, updater.downloads.get());
    }

    @Test
    public void recordMatchingRules() {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        assertFalse(updater.isFailedActivationOffer("2.0.0", "abc"));
        updater.markFailedActivation(new BundleInfo("bundle1", "2.0.0", BundleStatus.ERROR, new Date(), "ABC"));
        assertTrue(updater.isFailedActivationOffer("2.0.0", "abc"));
        assertTrue("manifest offers (no ZIP checksum) match on version", updater.isFailedActivationOffer("2.0.0", null));
        updater.markFailedActivation(new BundleInfo("builtin", "builtin", BundleStatus.ERROR, new Date(), ""));
        assertTrue("builtin is never recorded", updater.isFailedActivationOffer("2.0.0", "abc"));
        updater.markFailedActivation(new BundleInfo("bundle2", "3.0.0", BundleStatus.ERROR, new Date(), ""));
        assertTrue("an empty recorded checksum matches on version", updater.isFailedActivationOffer("3.0.0", "anything"));
        assertEquals(1, countFailedActivationKeys());
    }

    private int countFailedActivationKeys() {
        int count = 0;
        for (final String key : prefs.getAll().keySet()) {
            if (key.startsWith(CapgoUpdater.FAILED_ACTIVATION_KEY)) {
                count++;
            }
        }
        return count;
    }

    @Test
    public void explicitSetOfTheFailedVersionClearsTheRecord() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        rollBackOnce(plugin, updater, "2.0.0", "brokenchecksum");
        final BundleInfo manual = updater.download("https://updates.example.com/2.0.0.zip", "2.0.0", "", "brokenchecksum");
        assertTrue("download() alone keeps the record", updater.isFailedActivationOffer("2.0.0", "brokenchecksum"));

        plugin.set(callWith("id", manual.getId()));

        assertEquals(manual.getId(), updater.getCurrentBundle().getId());
        assertNull(prefs.getString(CapgoUpdater.FAILED_ACTIVATION_KEY, null));
    }

    @Test
    public void explicitNextResetAndChannelChangeClearTheRecord() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        rollBackOnce(plugin, updater, "2.0.0", "brokenchecksum");
        final BundleInfo manual = updater.download("https://updates.example.com/2.0.0.zip", "2.0.0", "", "brokenchecksum");
        plugin.next(callWith("id", manual.getId()));
        assertNull(prefs.getString(CapgoUpdater.FAILED_ACTIVATION_KEY, null));

        updater.setNextBundle(null);
        updater.markFailedActivation(manual);
        plugin.reset(callWith("unused", null));
        assertNull(prefs.getString(CapgoUpdater.FAILED_ACTIVATION_KEY, null));

        updater.markFailedActivation(manual);
        plugin.setChannel(callWith("channel", "beta"));
        assertNull(prefs.getString(CapgoUpdater.FAILED_ACTIVATION_KEY, null));

        updater.markFailedActivation(manual);
        plugin.unsetChannel(callWith("unused", null));
        assertNull(prefs.getString(CapgoUpdater.FAILED_ACTIVATION_KEY, null));
    }

    @Test
    public void internalRollbackResetKeepsTheRecord() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        rollBackOnce(createPlugin(updater), updater, "2.0.0", "brokenchecksum");
        updater.reset(true);
        assertTrue(updater.isFailedActivationOffer("2.0.0", "brokenchecksum"));
    }

    @Test
    public void nativeAppUpdateClearsTheRecord() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        rollBackOnce(plugin, updater, "2.0.0", "brokenchecksum");

        // Same native build: kept.
        prefs.edit().putString("LatestNativeBuildVersion", "1").commit();
        plugin.setCurrentBuildVersionForTesting("1");
        invokeCleanup(plugin);
        assertTrue(updater.isFailedActivationOffer("2.0.0", "brokenchecksum"));

        // New native build: cleared, so the offer is downloaded again.
        plugin.setCurrentBuildVersionForTesting("2");
        invokeCleanup(plugin);
        assertNull(prefs.getString(CapgoUpdater.FAILED_ACTIVATION_KEY, null));
    }

    // MARK: - Daily retry of a bundle that failed activation (FailedActivationRetryPolicy)

    private static final long HOUR_MS = 60L * 60 * 1000;
    private static final long T0 = 1_800_000_000_000L;

    /** Injected clocks: wall time, monotonic time and boot id move independently, like on a device. */
    private static final class TestClock {

        long wallMs = T0;
        long monotonicMs = HOUR_MS;
        String bootId = "1";

        void advance(final long ms) {
            wallMs += ms;
            monotonicMs += ms;
        }

        void reboot(final long wallMs, final String bootId) {
            this.wallMs = wallMs;
            this.monotonicMs = 60_000L;
            this.bootId = bootId;
        }
    }

    private static TestClock installClock(final RecordingUpdater updater) {
        final TestClock clock = new TestClock();
        updater.retryClock = () -> new FailedActivationRetryPolicy.Instant(clock.wallMs, clock.monotonicMs, clock.bootId);
        return clock;
    }

    private static int brokenCycles(final InlinePlugin plugin, final RecordingUpdater updater, final int count) throws Exception {
        final int before = updater.downloads.get();
        for (int i = 0; i < count; i++) {
            cycle(plugin, updater, true);
        }
        return updater.downloads.get() - before;
    }

    @Test
    public void brokenBundleIsRetriedOncePerDayOverAWeek() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        final TestClock clock = installClock(updater);
        updater.latestResponse.set(offer("2.0.0", "brokenchecksum"));
        final int[] perDay = new int[7];
        for (int day = 0; day < 7; day++) {
            // 20 automatic checks spread over the day.
            for (int check = 0; check < 20; check++) {
                perDay[day] += brokenCycles(plugin, updater, 1);
                clock.advance(HOUR_MS + 6 * 60_000L);
            }
        }
        System.out.println(
            "[10WH] android broken bundle, 20 checks/day x 7 days: downloads per day=" +
                java.util.Arrays.toString(perDay) +
                " total=" +
                updater.downloads.get() +
                " bytes=" +
                updater.downloads.get() * BUNDLE_BYTES
        );
        assertEquals(1, perDay[0]);
        for (int day = 1; day < 7; day++) {
            assertEquals("day " + day, 1, perDay[day]);
        }
    }

    @Test
    public void realRollbackStaysCappedUntilTwentyFourHours() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        final TestClock clock = installClock(updater);
        rollBackOnce(plugin, updater, "2.0.0", "brokenchecksum");
        clock.advance(24 * HOUR_MS - 1);
        assertEquals(0, brokenCycles(plugin, updater, 10));
        clock.advance(1);
        assertEquals("one retry once the 24 h are over", 1, brokenCycles(plugin, updater, 10));
        assertTrue("the retry rolled back again, so the wait restarts", updater.isFailedActivationOffer("2.0.0", "brokenchecksum"));
    }

    @Test
    public void slowDeviceRecoversOnTheDailyRetry() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        final TestClock clock = installClock(updater);
        rollBackOnce(plugin, updater, "2.0.0", "slowchecksum");
        clock.advance(24 * HOUR_MS);
        assertEquals(1, cycle(plugin, updater, false));
        assertEquals("2.0.0", updater.getCurrentBundle().getVersionName());
        assertNull(prefs.getString(CapgoUpdater.FAILED_ACTIVATION_KEY, null));
    }

    @Test
    public void clockSetIntoTheFutureAtFailureDoesNotBlockForever() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        final TestClock clock = installClock(updater);
        clock.wallMs = T0 + 10 * 24 * HOUR_MS;
        rollBackOnce(plugin, updater, "2.0.0", "brokenchecksum");

        // The user fixes the clock and the phone reboots.
        clock.reboot(T0, "2");
        assertEquals(0, brokenCycles(plugin, updater, 5));
        clock.advance(23 * HOUR_MS);
        assertEquals(0, brokenCycles(plugin, updater, 5));
        clock.advance(HOUR_MS);
        assertEquals("the wait is bounded to 24 h after the correction", 1, brokenCycles(plugin, updater, 5));
    }

    @Test
    public void clockMovedBackwardsDoesNotCauseARetryLoop() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        final TestClock clock = installClock(updater);
        rollBackOnce(plugin, updater, "2.0.0", "brokenchecksum");

        // Same boot: the wall clock jumps back three days, then forward two days. Only uptime counts.
        clock.wallMs -= 3 * 24 * HOUR_MS;
        assertEquals(0, brokenCycles(plugin, updater, 5));
        clock.wallMs += 5 * 24 * HOUR_MS;
        assertEquals(0, brokenCycles(plugin, updater, 5));

        // After a reboot with the clock set back, every check keeps waiting.
        clock.reboot(T0 - 3 * 24 * HOUR_MS, "2");
        for (int i = 0; i < 10; i++) {
            assertEquals(0, brokenCycles(plugin, updater, 1));
            clock.advance(HOUR_MS);
        }
        clock.advance(14 * HOUR_MS);
        assertEquals("one retry 24 h after the clock moved back", 1, brokenCycles(plugin, updater, 5));
    }

    /** The app is killed mid-download and relaunched once the network is back: a new process, same storage. */
    private RecordingUpdater relaunch(final TestClock clock) {
        final RecordingUpdater restarted = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        restarted.retryClock = () -> new FailedActivationRetryPolicy.Instant(clock.wallMs, clock.monotonicMs, clock.bootId);
        return restarted;
    }

    @Test
    public void interruptedDownloadIsRetriedPromptlyAndNeverCapped() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final TestClock clock = installClock(updater);
        updater.latestResponse.set(offer("2.0.0", "goodchecksum"));
        updater.interruptNext.set(1);
        invokeBackgroundDownload(createPlugin(updater));
        assertEquals(1, updater.downloads.get());
        assertNull("an interruption is not a failed activation", prefs.getString(CapgoUpdater.FAILED_ACTIVATION_KEY, null));

        // Relaunch on reconnect a minute later: retried right away and installed.
        clock.advance(60_000L);
        final RecordingUpdater restarted = relaunch(clock);
        restarted.latestResponse.set(offer("2.0.0", "goodchecksum"));
        assertEquals(1, cycle(createPlugin(restarted), restarted, false));
        assertEquals(1, restarted.downloads.get());
        assertEquals("2.0.0", restarted.getCurrentBundle().getVersionName());
    }

    @Test
    public void interruptedDailyRetryIsRetriedPromptly() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        final TestClock clock = installClock(updater);
        rollBackOnce(plugin, updater, "2.0.0", "slowchecksum");
        clock.advance(24 * HOUR_MS);

        updater.interruptNext.set(1);
        invokeBackgroundDownload(plugin);
        assertEquals(2, updater.downloads.get());

        clock.advance(60_000L);
        final RecordingUpdater restarted = relaunch(clock);
        restarted.latestResponse.set(offer("2.0.0", "slowchecksum"));
        assertEquals("the interrupted retry does not start a new 24 h wait", 1, cycle(createPlugin(restarted), restarted, false));
        assertEquals(1, restarted.downloads.get());
        assertEquals("2.0.0", restarted.getCurrentBundle().getVersionName());
    }

    @Test
    public void newVersionOrChecksumIsNotCapped() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        installClock(updater);
        rollBackOnce(plugin, updater, "2.0.0", "brokenchecksum");
        updater.latestResponse.set(offer("2.0.0", "reuploaded"));
        assertEquals(1, cycle(plugin, updater, true));
        updater.latestResponse.set(offer("2.0.1", "newer"));
        assertEquals(1, cycle(plugin, updater, false));
        assertEquals(3, updater.downloads.get());
        assertEquals("2.0.1", updater.getCurrentBundle().getVersionName());
    }

    @Test
    public void integrityFailureStaysBlockedAfterTheDailyWindow() throws Exception {
        final RecordingUpdater updater = new RecordingUpdater(quietLogger, prefs, tempDocsDir, tempNoBackupDir);
        final InlinePlugin plugin = createPlugin(updater);
        final TestClock clock = installClock(updater);
        rollBackOnce(plugin, updater, "2.0.0", "brokenchecksum");
        // The version also failed its checksum until the retry budget was spent.
        updater.markIntegrityBlockedVersion("2.0.0");
        for (int i = 0; i < CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES; i++) {
            updater.incrementIncompleteDownloadRetryCount("2.0.0");
        }
        clock.advance(7 * 24 * HOUR_MS);
        assertEquals(0, brokenCycles(plugin, updater, 10));
        assertTrue(updater.isIntegrityBlockedVersion("2.0.0"));
    }

    private static void invokeCleanup(final CapacitorUpdaterPlugin plugin) throws Exception {
        final Method cleanup = CapacitorUpdaterPlugin.class.getDeclaredMethod("cleanupObsoleteVersions", boolean.class);
        cleanup.setAccessible(true);
        cleanup.invoke(plugin, true);
    }

    @Test
    public void headlessWorkerDownloadsBrokenBundleOnceAndRecoversOnNewerVersion() throws Exception {
        final byte[] zipBytes = buildMinimalZip();
        final String zipSha = sha256Hex(zipBytes);
        final File headlessFilesDir = appContext.getFilesDir();
        deleteRecursively(new File(headlessFilesDir, "versions"));

        final AtomicReference<String> offeredVersion = new AtomicReference<>("2.0.0");
        final ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        final int port = serverSocket.getLocalPort();
        final Thread httpThread = new Thread(() -> {
            while (!serverSocket.isClosed()) {
                try (Socket client = serverSocket.accept()) {
                    final BufferedReader reader = new BufferedReader(
                        new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8)
                    );
                    String line;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {}
                    final String json =
                        "{\"version\":\"" +
                        offeredVersion.get() +
                        "\",\"url\":\"http://127.0.0.1:" +
                        port +
                        "/bundle.zip\",\"checksum\":\"" +
                        zipSha +
                        "\"}";
                    final byte[] body = json.getBytes(StandardCharsets.UTF_8);
                    final String headers =
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " +
                        body.length +
                        "\r\nConnection: close\r\n\r\n";
                    final OutputStream os = client.getOutputStream();
                    os.write(headers.getBytes(StandardCharsets.UTF_8));
                    os.write(body);
                    os.flush();
                } catch (final IOException ignored) {
                    if (serverSocket.isClosed()) {
                        break;
                    }
                }
            }
        });
        httpThread.setDaemon(true);
        httpThread.start();

        try {
            final CapConfig capConfig = mock(CapConfig.class);
            final PluginConfig pluginConfig = mock(PluginConfig.class);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(pluginConfig);
            when(capConfig.getServerUrl()).thenReturn(null);
            when(pluginConfig.getString(anyString(), any())).thenAnswer((inv) -> {
                final String key = inv.getArgument(0);
                if ("updateUrl".equals(key)) return "http://127.0.0.1:" + port + "/latest";
                if ("statsUrl".equals(key)) return "";
                if ("autoUpdate".equals(key)) return "atBackground";
                return inv.getArgument(1);
            });
            when(pluginConfig.getBoolean(anyString(), anyBoolean())).thenAnswer((inv) -> {
                final String key = inv.getArgument(0);
                if ("httpsOnly".equals(key)) return false;
                if ("builtinMinimum".equals(key)) return false;
                if ("autoUpdate".equals(key)) return true;
                return inv.getArgument(1);
            });
            when(pluginConfig.getInt(anyString(), anyInt())).thenAnswer((inv) -> inv.getArgument(1));
            when(pluginConfig.getConfigJSON()).thenReturn(new org.json.JSONObject());

            final CapgoUpdater launchUpdater = new CapgoUpdater(quietLogger);
            launchUpdater.prefs = prefs;
            launchUpdater.editor = prefs.edit();
            launchUpdater.documentsDir = headlessFilesDir;
            launchUpdater.noBackupDir = appContext.getNoBackupFilesDir();
            launchUpdater.CAP_SERVER_PATH = WebView.CAP_SERVER_PATH;
            launchUpdater.versionBuild = "1.0.0";
            launchUpdater.builtinMinimum = false;
            launchUpdater.statsUrl = "";
            final InlinePlugin launchPlugin = new InlinePlugin();
            launchPlugin.implementation = launchUpdater;
            launchPlugin.setLoggerForTesting(quietLogger);
            setField(launchPlugin, "prefs", prefs);
            setField(launchPlugin, "editor", prefs.edit());
            setField(launchPlugin, "delayUpdateUtils", new DelayUpdateUtils(prefs, prefs.edit(), new Version("1.0.0"), quietLogger));
            setField(launchPlugin, "cleanupComplete", true);

            final AtomicInteger headlessDownloads = new AtomicInteger();
            final Map<String, Data> completedData = Collections.synchronizedMap(new HashMap<>());

            try (
                MockedConstruction<Handler> handlerMock = mockConstruction(Handler.class, (handler, ctx) -> {
                    doAnswer((inv) -> {
                        inv.<Runnable>getArgument(0).run();
                        return true;
                    })
                        .when(handler)
                        .post(any(Runnable.class));
                });
                MockedStatic<CapConfig> capConfigMock = mockStatic(CapConfig.class);
                MockedStatic<WorkManager> wmMock = mockStatic(WorkManager.class);
                MockedStatic<DownloadWorkerManager> dwmMock = mockStatic(DownloadWorkerManager.class, (inv) -> {
                    final String name = inv.getMethod().getName();
                    if ("getVersionDownloadState".equals(name)) {
                        return DownloadWorkerManager.ActiveDownloadState.INACTIVE;
                    }
                    if ("hasUnfinishedRequest".equals(name)) {
                        return false;
                    }
                    if ("cancelBundleDownloadAndAwait".equals(name)) {
                        return true;
                    }
                    if ("enqueueDownload".equals(name) && inv.getArguments().length >= 25) {
                        final String id = inv.getArgument(2);
                        final String dest = inv.getArgument(4);
                        final String version = inv.getArgument(5);
                        final String sessionKey = inv.getArgument(6);
                        final String checksum = inv.getArgument(7);
                        final String workName = DownloadWorkerManager.ObservedWork.name(id, version);
                        @SuppressWarnings("unchecked")
                        final java.util.function.Consumer<DownloadWorkerManager.ObservedWork> onObserved = inv.getArgument(24);
                        headlessDownloads.incrementAndGet();
                        final File zipDest = new File(headlessFilesDir, dest);
                        try (FileOutputStream fos = new FileOutputStream(zipDest)) {
                            fos.write(zipBytes);
                        }
                        final Data out = new Data.Builder()
                            .putString(DownloadService.FILEDEST, dest)
                            .putString(DownloadService.VERSION, version)
                            .putString(DownloadService.SESSIONKEY, sessionKey)
                            .putString(DownloadService.CHECKSUM, checksum)
                            .putString(DownloadService.STREAMED_SHA256, zipSha)
                            .putBoolean(DownloadService.IS_MANIFEST, false)
                            .build();
                        completedData.put(workName, out);
                        onObserved.accept(new DownloadWorkerManager.ObservedWork(workName, null));
                        return null;
                    }
                    return org.mockito.Mockito.RETURNS_DEFAULTS.answer(inv);
                })
            ) {
                capConfigMock.when(() -> CapConfig.loadDefault(any())).thenReturn(capConfig);
                final WorkManager mockWm = mock(WorkManager.class);
                wmMock.when(() -> WorkManager.getInstance(any())).thenReturn(mockWm);
                when(mockWm.getWorkInfosForUniqueWorkLiveData(anyString())).thenAnswer((inv) -> {
                    final String workName = inv.getArgument(0);
                    @SuppressWarnings("unchecked")
                    final LiveData<List<WorkInfo>> ld = mock(LiveData.class);
                    doAnswer((obsInv) -> {
                        final Observer<List<WorkInfo>> obs = obsInv.getArgument(0);
                        final Data data = completedData.remove(workName);
                        if (data != null) {
                            final WorkInfo wi = mock(WorkInfo.class);
                            when(wi.getState()).thenReturn(WorkInfo.State.SUCCEEDED);
                            when(wi.getOutputData()).thenReturn(data);
                            when(wi.getId()).thenReturn(UUID.randomUUID());
                            obs.onChanged(Collections.singletonList(wi));
                        }
                        return null;
                    })
                        .when(ld)
                        .observeForever(any());
                    return ld;
                });

                int installs = 0;
                int rollbacks = 0;
                int keysAfterFirstCycle = -1;
                for (int i = 0; i < 20; i++) {
                    final String status = HeadlessUpdateWorker.run(appContext, quietLogger);
                    // Every install of the broken bundle is rolled back at the next launch.
                    if ("installed".equals(status)) {
                        installs++;
                        invokeCheckRevert(launchPlugin, launchUpdater.getCurrentBundle());
                        rollbacks++;
                    }
                    if (i == 0) {
                        keysAfterFirstCycle = prefs.getAll().size();
                    }
                }
                System.out.println(
                    "[10WH] android headless broken bundle, 20 triggers: downloads=" +
                        headlessDownloads.get() +
                        " installs=" +
                        installs +
                        " rollbacks=" +
                        rollbacks +
                        " bytes=" +
                        headlessDownloads.get() * BUNDLE_BYTES
                );

                assertEquals(1, headlessDownloads.get());
                assertEquals(1, installs);
                assertEquals(1, rollbacks);
                assertEquals("Blocked headless runs must not add SharedPreferences keys", keysAfterFirstCycle, prefs.getAll().size());
                assertEquals(0, launchUpdater.incompleteDownloadRetryCount("2.0.0"));

                // Shipping fixed version 2.0.1 immediately recovers via headless worker.
                offeredVersion.set("2.0.1");
                final String recoveryStatus = HeadlessUpdateWorker.run(appContext, quietLogger);
                assertEquals("installed", recoveryStatus);
                assertEquals(2, headlessDownloads.get());
                assertEquals("2.0.1", launchUpdater.getCurrentBundle().getVersionName());
            }
        } finally {
            serverSocket.close();
        }
    }
}
