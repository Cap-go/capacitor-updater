package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;
import androidx.lifecycle.ProcessLifecycleOwner;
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

/** A readiness check that outlives its activity must not judge the page of the recreated activity. */
@RunWith(RobolectricTestRunner.class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(manifest = Config.NONE, sdk = 34)
public class RecreatedActivityRollbackTest {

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

    // The hand-over is remembered per bundle for the life of the process, so each test uses its own bundles.
    private final String bundleA = "A-" + System.nanoTime();
    private final String bundleB = "B-" + System.nanoTime();

    private void destroy(final PagePlugin plugin) {
        plugin.handleOnDestroy();
    }

    private void waitForStatus(final String id, final BundleStatus status) throws Exception {
        final long end = System.nanoTime() + 10_000_000_000L;
        while (updater().getBundleInfo(id).getStatus() != status) {
            assertTrue("status is " + updater().getBundleInfo(id).getStatus(), System.nanoTime() < end);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(2);
        }
    }

    private void seed() throws Exception {
        install(bundleA, "1.0.1", BundleStatus.SUCCESS);
        install(bundleB, "2.0.0", BundleStatus.PENDING);
        run(bundleB, bundleA);
    }

    /** ProcessLifecycleOwner reports no background for a recreation, so the destroyed activity still counts as foreground. */
    @Test
    public void recreationSendsNoBackgroundEventToTheOldActivity() throws Exception {
        final List<String> events = new ArrayList<>();
        final AppLifecycleObserver observer = new AppLifecycleObserver(
            new AppLifecycleObserver.AppLifecycleListener() {
                @Override
                public void onAppMovedToForeground() {
                    events.add("foreground");
                }

                @Override
                public void onAppMovedToBackground() {
                    events.add("background");
                }
            },
            mock(Logger.class)
        );
        // The startup initializer calls this internal method. Its name ends with the library's module name.
        for (final Method method : ProcessLifecycleOwner.class.getDeclaredMethods()) {
            if (method.getName().startsWith("init$")) method.invoke(null, context);
        }
        ProcessLifecycleOwner.get().getLifecycle().addObserver(observer);
        try (var activity = org.robolectric.Robolectric.buildActivity(android.app.Activity.class).setup()) {
            activity.recreate();
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2));
            assertEquals(List.of("foreground"), events);
        } finally {
            ProcessLifecycleOwner.get().getLifecycle().removeObserver(observer);
        }
    }

    @Test
    public void oldActivityCheckDoesNotRollBackAGoodBundleTheNewActivityIsLoading() throws Exception {
        seed();
        final PagePlugin old = launch();
        destroy(old);
        final PagePlugin recreated = launch();

        readyCheckExpires(old, bundleB);
        assertEquals(List.of(), old.rolledBack);
        assertEquals("2.0.0", shown());

        recreated.reportReady();
        waitForStatus(bundleB, BundleStatus.SUCCESS);
        readyCheckExpires(recreated, bundleB);
        assertEquals(List.of(), recreated.rolledBack);
        assertEquals("2.0.0", shown());
    }

    @Test
    public void brokenBundleIsRolledBackByTheRecreatedActivity() throws Exception {
        seed();
        final PagePlugin old = launch();
        destroy(old);
        final PagePlugin recreated = launch("1.0.1");

        readyCheckExpires(old, bundleB);
        readyCheckExpires(recreated, bundleB);
        assertEquals(List.of("2.0.0"), recreated.rolledBack);
        assertEquals("1.0.1", shown());
    }

    /** Only one expired check is handed over, so repeated recreations cannot keep a broken bundle. */
    @Test
    public void repeatedRecreationsDoNotKeepABrokenBundle() throws Exception {
        seed();
        final PagePlugin first = launch("1.0.1");
        destroy(first);
        final PagePlugin second = launch("1.0.1");
        readyCheckExpires(first, bundleB);
        assertEquals("2.0.0", shown());

        destroy(second);
        launch("1.0.1");
        readyCheckExpires(second, bundleB);
        assertEquals(List.of("2.0.0"), second.rolledBack);
        assertEquals("1.0.1", shown());
    }

    @Test
    public void repeatedRecreationsRollBackABrokenBundleWithinTwoTimeouts() throws Exception {
        seed();
        final long start = System.nanoTime();
        PagePlugin plugin = launch("1.0.1");
        long recreateAt = start;
        while (!"1.0.1".equals(shown()) && System.nanoTime() - start < 10_000L * 1_000_000L) {
            if (System.nanoTime() - recreateAt > TIMEOUT_MS * 400_000L) {
                destroy(plugin);
                plugin = launch("1.0.1");
                recreateAt = System.nanoTime();
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(5);
        }
        final long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        assertEquals("1.0.1", shown());
        assertTrue("rolled back after " + elapsedMs + "ms", elapsedMs >= TIMEOUT_MS && elapsedMs < 2 * TIMEOUT_MS + 500);
    }

    @Test
    public void closedActivityStillRollsBackABrokenBundle() throws Exception {
        seed();
        final PagePlugin closed = launch("1.0.1");
        destroy(closed);
        readyCheckExpires(closed, bundleB);
        assertEquals(List.of("2.0.0"), closed.rolledBack);
        assertEquals("1.0.1", shown());
    }

    @Test
    public void newActivityWithoutItsOwnCheckDoesNotStopTheRollback() throws Exception {
        seed();
        final PagePlugin old = launch("1.0.1");
        destroy(old);
        final PagePlugin recreated = launch("1.0.1");
        ((Thread) field(recreated, "appReadyCheck")).interrupt();
        setField(recreated, "appReadyCheck", null);
        readyCheckExpires(old, bundleB);
        assertEquals("1.0.1", shown());
    }
}
