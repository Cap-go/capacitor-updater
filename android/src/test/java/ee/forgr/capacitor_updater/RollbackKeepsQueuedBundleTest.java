package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;
import androidx.work.Operation;
import androidx.work.impl.WorkManagerImpl;
import androidx.work.impl.utils.futures.SettableFuture;
import com.getcapacitor.Bridge;
import com.getcapacitor.CapConfig;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginConfig;
import com.getcapacitor.PluginHandle;
import com.getcapacitor.WebViewLocalServer;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

/** An automatic rollback of a broken bundle keeps the next update that is already downloaded and queued. */
@RunWith(RobolectricTestRunner.class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(manifest = Config.NONE, sdk = 34)
public class RollbackKeepsQueuedBundleTest {

    private static final int TIMEOUT_MS = 1500;

    private Context context;
    private SharedPreferences prefs;
    private final WorkManagerImpl workManager = mock(WorkManagerImpl.class);
    private final List<PagePlugin> plugins = new ArrayList<>();

    /** Real plugin over stored state. Only the WebView load is replaced: pages of {@code readyVersions} report ready. */
    private final class PagePlugin extends CapacitorUpdaterPlugin {

        final List<String> rolledBack = Collections.synchronizedList(new ArrayList<>());
        final Set<String> readyVersions;

        PagePlugin(final Set<String> readyVersions) {
            this.readyVersions = readyVersions;
        }

        @Override
        public Context getContext() {
            return context;
        }

        @Override
        public androidx.appcompat.app.AppCompatActivity getActivity() {
            return null;
        }

        @Override
        public void notifyListeners(final String event, final JSObject data) {}

        @Override
        public void notifyListeners(final String event, final JSObject data, final boolean retain) {
            if (event.equals("updateFailed")) this.rolledBack.add(this.implementation.getCurrentBundle().getVersionName());
        }

        /** A page that never reports ready is a page that hangs, throws or crashes at load. */
        void pageLoaded() {
            if (!this.readyVersions.contains(this.implementation.getCurrentBundle().getVersionName())) return;
            this.reportReady();
        }

        void reportReady() {
            final PluginCall call = mock(PluginCall.class);
            final JSObject data = new JSObject();
            data.put("loadGeneration", (Integer) field(this, "readyGeneration"));
            when(call.getData()).thenReturn(data);
            new Thread(() -> this.notifyAppReady(call)).start();
        }
    }

    private static Object field(final CapacitorUpdaterPlugin plugin, final String name) {
        try {
            final Field field = CapacitorUpdaterPlugin.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(plugin);
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static void setField(final CapacitorUpdaterPlugin plugin, final String name, final Object value) throws Exception {
        final Field field = CapacitorUpdaterPlugin.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(plugin, value);
    }

    @Before
    public void setUp() {
        final Operation cancelled = mock(Operation.class);
        final SettableFuture<Operation.State.SUCCESS> done = SettableFuture.create();
        done.set(Operation.SUCCESS);
        when(cancelled.getResult()).thenReturn(done);
        when(workManager.cancelAllWorkByTag(anyString())).thenReturn(cancelled);
        WorkManagerImpl.setDelegate(workManager);
        context = RuntimeEnvironment.getApplication();
        prefs = context.getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
    }

    @After
    public void tearDown() throws Exception {
        for (final PagePlugin plugin : plugins) {
            final Thread check = (Thread) field(plugin, "appReadyCheck");
            if (check != null) check.interrupt();
        }
        CapacitorUpdaterPlugin.registerLoadedPlugin(null);
        WorkManagerImpl.setDelegate(null);
    }

    private CapgoUpdater updater() {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.appContext = context;
        updater.prefs = prefs;
        updater.editor = prefs.edit();
        updater.documentsDir = context.getFilesDir();
        updater.noBackupDir = context.getNoBackupFilesDir();
        updater.CAP_SERVER_PATH = "serverBasePath";
        updater.statsUrl = "";
        updater.versionBuild = "1.0.0";
        updater.appId = "app.test";
        updater.pluginVersion = "1";
        updater.versionOs = "14";
        return updater;
    }

    private static File folder(final CapgoUpdater updater, final String id) throws Exception {
        final Method method = CapgoUpdater.class.getDeclaredMethod("getBundleDirectory", String.class);
        method.setAccessible(true);
        return (File) method.invoke(updater, id);
    }

    private void install(final String id, final String version, final BundleStatus status) throws Exception {
        final CapgoUpdater updater = updater();
        final File folder = folder(updater, id);
        assertTrue(folder.isDirectory() || folder.mkdirs());
        Files.write(new File(folder, "index.html").toPath(), "<html></html>".getBytes());
        updater.saveBundleInfo(id, new BundleInfo(id, version, status, new Date(), "abc"));
    }

    private void run(final String id, final String fallback) throws Exception {
        prefs.edit().putString("serverBasePath", folder(updater(), id).getPath()).putString("pastVersion", fallback).commit();
    }

    /** A new activity (or a cold start) over the stored state, in the foreground, with its first page loaded. */
    private PagePlugin launch(final String... readyVersions) throws Exception {
        final PagePlugin plugin = new PagePlugin(Set.of(readyVersions));
        plugins.add(plugin);
        plugin.implementation = updater();
        plugin.setLoggerForTesting(mock(Logger.class));
        final PluginConfig config = mock(PluginConfig.class);
        when(config.getBoolean(anyString(), anyBoolean())).thenAnswer((call) -> call.getArgument(1));
        when(config.getString(anyString(), any())).thenAnswer((call) -> call.getArgument(1));
        when(config.getInt(anyString(), anyInt())).thenAnswer((call) -> call.getArgument(1));
        final CapConfig capConfig = mock(CapConfig.class);
        when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(config);
        final Bridge bridge = mock(Bridge.class);
        final WebView webView = mock(WebView.class);
        when(bridge.getConfig()).thenReturn(capConfig);
        when(bridge.getWebView()).thenReturn(webView);
        when(bridge.getContext()).thenReturn(context);
        when(bridge.getLocalServer()).thenReturn(mock(WebViewLocalServer.class));
        when(bridge.getAppUrl()).thenReturn("http://localhost");
        when(webView.post(any())).thenAnswer((call) -> new Handler(Looper.getMainLooper()).post(call.getArgument(0)));
        doAnswer((call) -> new Handler(Looper.getMainLooper()).post(call.getArgument(0)))
            .when(bridge)
            .executeOnMainThread(any());
        doAnswer((call) -> {
            plugin.pageLoaded();
            return null;
        })
            .when(webView)
            .loadUrl(anyString());
        final PluginHandle handle = mock(PluginHandle.class);
        when(handle.getId()).thenReturn("CapacitorUpdater");
        plugin.setPluginHandle(handle);
        plugin.setBridge(bridge);
        setField(plugin, "prefs", prefs);
        setField(plugin, "editor", prefs.edit());
        setField(plugin, "delayUpdateUtils", new DelayUpdateUtils(prefs, prefs.edit(), new Version("1.0.0"), mock(Logger.class)));
        setField(plugin, "appReadyTimeout", TIMEOUT_MS);
        setField(plugin, "autoDeleteFailed", false);
        plugin.setAutoUpdateModeForTesting("off");
        CapacitorUpdaterPlugin.registerLoadedPlugin(plugin);
        final Method initialPage = CapacitorUpdaterPlugin.class.getDeclaredMethod("captureInitialReadyPage");
        initialPage.setAccessible(true);
        initialPage.invoke(plugin);
        plugin.appMovedToForeground();
        plugin.pageLoaded();
        return plugin;
    }

    /** Runs {@code work} off the main thread, like the plugin does, while the main looper keeps running. */
    private static void runWhileMainLoops(final Runnable work) throws Exception {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread thread = new Thread(work);
        thread.setUncaughtExceptionHandler((ignored, error) -> failure.set(error));
        thread.start();
        final long end = System.nanoTime() + 20_000_000_000L;
        while (thread.isAlive()) {
            assertTrue("work did not finish", System.nanoTime() < end);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(2);
        }
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    /** The readiness deadline of the page {@code plugin} currently shows expires now. */
    private static void readyCheckExpires(final PagePlugin plugin, final String armedFor) throws Exception {
        final Method check = CapacitorUpdaterPlugin.class.getDeclaredMethod("runDeferredAppReadyCheck", String.class, int.class);
        check.setAccessible(true);
        final int generation = (Integer) field(plugin, "readyGeneration");
        runWhileMainLoops(() -> {
            try {
                check.invoke(plugin, armedFor, generation);
            } catch (final ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        });
    }

    private String shown() {
        return updater().getCurrentBundle().getVersionName();
    }

    private static final String QUEUE = "nextVersion";

    private void seed(final String fallback) throws Exception {
        install("rollback-A", "1.0.1", BundleStatus.SUCCESS);
        install("rollback-B", "2.0.0", BundleStatus.PENDING);
        install("rollback-C", "3.0.0", BundleStatus.PENDING);
        run("rollback-B", fallback);
        prefs.edit().putString(QUEUE, "rollback-C").commit();
    }

    private void moveToBackgroundAndInstall(final PagePlugin plugin, final String expected) throws Exception {
        plugin.appMovedToBackground();
        final long end = System.nanoTime() + 10_000_000_000L;
        while (!expected.equals(shown()) || prefs.contains(QUEUE)) {
            assertTrue("shows " + shown(), System.nanoTime() < end);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(2);
        }
    }

    @Test
    public void rollbackKeepsTheQueuedHotfixAndTheNextBackgroundInstallsIt() throws Exception {
        seed("rollback-A");
        readyCheckExpires(launch("1.0.1"), "rollback-B");
        assertEquals("1.0.1", shown());
        assertEquals("rollback-C", prefs.getString(QUEUE, null));

        moveToBackgroundAndInstall(launch("1.0.1", "3.0.0"), "3.0.0");
    }

    @Test
    public void rollbackToBuiltinKeepsTheQueuedHotfix() throws Exception {
        seed(BundleInfo.ID_BUILTIN);
        readyCheckExpires(launch("1.0.0", "builtin"), "rollback-B");
        assertTrue(updater().getCurrentBundle().isBuiltin());
        assertEquals("rollback-C", prefs.getString(QUEUE, null));
    }

    @Test
    public void brokenHotfixRollsBackWithoutReturningToTheFirstBrokenBundle() throws Exception {
        seed("rollback-A");
        readyCheckExpires(launch("1.0.1"), "rollback-B");
        moveToBackgroundAndInstall(launch("1.0.1"), "3.0.0");

        // The page of C throws or crashes at load, then the app restarts: it never reports ready either way.
        final PagePlugin restarted = launch("1.0.1");
        final long start = System.nanoTime();
        while (!"1.0.1".equals(shown()) && System.nanoTime() - start < 10_000L * 1_000_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(5);
        }
        final long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        assertTrue("rolled back after " + elapsedMs + "ms", elapsedMs < TIMEOUT_MS + 1000);
        assertEquals(List.of("3.0.0"), restarted.rolledBack);
        assertEquals("1.0.1", shown());
        assertNull(prefs.getString(QUEUE, null));
        assertEquals(BundleStatus.ERROR, updater().getBundleInfo("rollback-B").getStatus());
        assertEquals(BundleStatus.ERROR, updater().getBundleInfo("rollback-C").getStatus());
    }

    private interface Arrange {
        void run() throws Exception;
    }

    private void assertDropped(final String name, final Arrange arrange) throws Exception {
        seed("rollback-A");
        arrange.run();
        readyCheckExpires(launch("1.0.1"), "rollback-B");
        assertEquals(name, "1.0.1", shown());
        assertNull(name, prefs.getString(QUEUE, null));
    }

    private void queue(final String id) {
        prefs.edit().putString(QUEUE, id).commit();
    }

    @Test
    public void rollbackDropsAQueueThatMustNotBeInstalled() throws Exception {
        assertDropped("the failed bundle", () -> queue("rollback-B"));
        assertDropped("the fallback", () -> queue("rollback-A"));
        assertDropped("builtin", () -> queue(BundleInfo.ID_BUILTIN));
        assertDropped("the failed version under another id", () -> install("rollback-C", "2.0.0", BundleStatus.PENDING));
        assertDropped("a bundle in error", () -> install("rollback-C", "3.0.0", BundleStatus.ERROR));
        assertDropped("a deleted bundle", () -> install("rollback-C", "3.0.0", BundleStatus.DELETED));
        assertDropped("a bundle being deleted", () -> install("rollback-C", "3.0.0", BundleStatus.DELETING));
        assertDropped("a version below the native floor", () -> install("rollback-C", "0.9.0", BundleStatus.PENDING));
        assertDropped("missing files", () -> assertTrue(new File(folder(updater(), "rollback-C"), "index.html").delete()));
    }

    @Test
    public void rollbackStillRevokesDownloadsInProgress() throws Exception {
        seed("rollback-A");
        final long before = CapgoUpdater.manifestGeneration(context);
        readyCheckExpires(launch("1.0.1"), "rollback-B");
        assertEquals("rollback-C", prefs.getString(QUEUE, null));
        assertEquals(before + 2, CapgoUpdater.manifestGeneration(context));
        verify(workManager).cancelAllWorkByTag("capacitor_updater_download");
    }

    @Test
    public void userResetStillClearsTheQueue() throws Exception {
        final Method reset = CapacitorUpdaterPlugin.class.getDeclaredMethod("_reset", Boolean.class, Boolean.class);
        reset.setAccessible(true);
        for (final boolean toLastSuccessful : new boolean[] { true, false }) {
            seed("rollback-A");
            final PagePlugin plugin = launch("1.0.1", "1.0.0", "builtin");
            runWhileMainLoops(() -> {
                try {
                    assertEquals(CapacitorUpdaterPlugin.ResetOutcome.APPLIED, reset.invoke(plugin, toLastSuccessful, false));
                } catch (final ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
            });
            assertNull(prefs.getString(QUEUE, null));
        }
    }
}
