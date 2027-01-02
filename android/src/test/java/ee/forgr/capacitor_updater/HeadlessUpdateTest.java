package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Looper;
import com.getcapacitor.PluginConfig;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.LooperMode;

@RunWith(RobolectricTestRunner.class)
public class HeadlessUpdateTest {

    @After
    public void resetInstanceFlag() {
        synchronized (CapacitorUpdaterPlugin.INSTANCE_LOADED_LOCK) {
            CapacitorUpdaterPlugin.registerLoadedPlugin(null);
        }
        Http3.resetForTest();
        DownloadService.setHttpsOnly(true);
        DownloadService.setAllowHttpsToHttpRedirect(false);
        DownloadService.setLogger(null);
        DownloadWorkerManager.setLogger(null);
    }

    private static PluginConfig config(final String autoUpdate, final boolean autoUpdateBool, final String directUpdate) throws Exception {
        final PluginConfig config = mock(PluginConfig.class);
        when(config.getString("autoUpdate", null)).thenReturn(autoUpdate);
        when(config.getBoolean("autoUpdate", true)).thenReturn(autoUpdateBool);
        final JSONObject raw = new JSONObject();
        if (directUpdate != null) {
            raw.put("directUpdate", directUpdate);
        }
        when(config.getConfigJSON()).thenReturn(raw);
        return config;
    }

    @Test
    public void autoUpdateModeMatchesThePluginConfig() throws Exception {
        assertEquals("onlyDownload", CapacitorUpdaterPlugin.autoUpdateModeFromConfig(config("onlyDownload", true, null), null));
        assertEquals("off", CapacitorUpdaterPlugin.autoUpdateModeFromConfig(config("false", true, null), null));
        assertEquals("atBackground", CapacitorUpdaterPlugin.autoUpdateModeFromConfig(config(null, true, null), null));
        assertEquals("atInstall", CapacitorUpdaterPlugin.autoUpdateModeFromConfig(config("atInstall", true, null), null));
        assertEquals("off", CapacitorUpdaterPlugin.autoUpdateModeFromConfig(config(null, false, null), null));
    }

    @Test
    public void removedDirectUpdateConfigIsIgnoredWithAnError() throws Exception {
        final Logger logger = mock(Logger.class);
        assertEquals("atBackground", CapacitorUpdaterPlugin.autoUpdateModeFromConfig(config(null, true, "atInstall"), logger));
        verify(logger).error(CapacitorUpdaterPlugin.REMOVED_DIRECT_UPDATE_CONFIG_MESSAGE);

        final Logger quietLogger = mock(Logger.class);
        assertEquals("always", CapacitorUpdaterPlugin.autoUpdateModeFromConfig(config("always", true, null), quietLogger));
        verify(quietLogger, never()).error(CapacitorUpdaterPlugin.REMOVED_DIRECT_UPDATE_CONFIG_MESSAGE);
    }

    private static CapgoUpdater updaterWithDelays(final String delays) {
        final CapgoUpdater updater = mock(CapgoUpdater.class);
        final SharedPreferences prefs = mock(SharedPreferences.class);
        when(prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]")).thenReturn(delays);
        updater.prefs = prefs;
        return updater;
    }

    @Test
    public void installsTheBundleWhenNoUiRuns() {
        final CapgoUpdater updater = updaterWithDelays("[]");
        final BundleInfo bundle = new BundleInfo("id1", "1.0.1", BundleStatus.PENDING, "", "");
        when(updater.set(bundle)).thenReturn(true);

        assertTrue(HeadlessUpdateWorker.applyIfNoUi(updater, bundle, new Logger("test")));
        verify(updater).setNextBundle(null);
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    public void completedHeadlessDownloadDelegatesToCurrentBackgroundInstallGuard() {
        CapacitorUpdaterPlugin plugin = mock(CapacitorUpdaterPlugin.class);
        when(plugin.getConfig()).thenReturn(mock(PluginConfig.class));
        CapacitorUpdaterPlugin.registerLoadedPlugin(plugin);
        CapgoUpdater owner = updaterWithDelays("[]");
        BundleInfo bundle = new BundleInfo("id1", "1.0.1", BundleStatus.PENDING, "", "");
        CapgoUpdater.deleteLock.lock();
        try {
            assertFalse(HeadlessUpdateWorker.applyIfNoUi(owner, bundle, new Logger("test")));
            verify(plugin, never()).installNextIfInBackground();
        } finally {
            CapgoUpdater.deleteLock.unlock();
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        verify(plugin).installNextIfInBackground();
        verify(owner, never()).set(any(BundleInfo.class));
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    public void queuedNotificationUsesThePluginStillLoadedAtDispatch() {
        CapacitorUpdaterPlugin previous = mock(CapacitorUpdaterPlugin.class);
        CapacitorUpdaterPlugin current = mock(CapacitorUpdaterPlugin.class);
        when(previous.getConfig()).thenReturn(mock(PluginConfig.class));
        when(current.getConfig()).thenReturn(mock(PluginConfig.class));
        CapacitorUpdaterPlugin.registerLoadedPlugin(previous);
        BundleInfo bundle = new BundleInfo("id1", "1.0.1", BundleStatus.PENDING, "", "");
        assertFalse(HeadlessUpdateWorker.applyIfNoUi(updaterWithDelays("[]"), bundle, new Logger("test")));
        CapacitorUpdaterPlugin.registerLoadedPlugin(current);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        verify(previous, never()).installNextIfInBackground();
        verify(current).installNextIfInBackground();
    }

    @Test
    public void keepsTheBundleAsNextWhenThePluginRuns() {
        synchronized (CapacitorUpdaterPlugin.INSTANCE_LOADED_LOCK) {
            CapacitorUpdaterPlugin.instanceLoaded = true;
        }
        final CapgoUpdater updater = updaterWithDelays("[]");
        final BundleInfo bundle = new BundleInfo("id1", "1.0.1", BundleStatus.PENDING, "", "");

        assertFalse(HeadlessUpdateWorker.applyIfNoUi(updater, bundle, new Logger("test")));
        verify(updater, never()).set(any(BundleInfo.class));
    }

    @Test
    public void keepsTheBundleAsNextWhenDelayConditionsAreSet() {
        final CapgoUpdater updater = updaterWithDelays("[{\"kind\":\"kill\"}]");
        final BundleInfo bundle = new BundleInfo("id1", "1.0.1", BundleStatus.PENDING, "", "");

        assertFalse(HeadlessUpdateWorker.applyIfNoUi(updater, bundle, new Logger("test")));
        verify(updater, never()).set(any(BundleInfo.class));
    }

    @Test
    public void readsTheManifestFromTheUpdateResponse() throws Exception {
        final Map<String, Object> latest = new HashMap<>();
        assertNull(HeadlessUpdateWorker.manifestOf(latest));
        latest.put("manifest", new JSONArray("[{\"file_name\":\"a.js\"}]"));
        assertEquals(1, HeadlessUpdateWorker.manifestOf(latest).length());
        latest.put("manifest", "[{\"file_name\":\"a.js\"},{\"file_name\":\"b.js\"}]");
        assertEquals(2, HeadlessUpdateWorker.manifestOf(latest).length());
    }

    @Test
    public void reusedBundleBelowTheNativeVersionIsNotQueued() throws Exception {
        final CapgoUpdater updater = updaterWithDelays("[]");
        final BundleInfo existing = new BundleInfo("id1", "1.0.0", BundleStatus.SUCCESS, new Date(), "");
        doThrow(new IOException("Bundle version 1.0.0 is below native version 2.0.0 (builtinMinimum)"))
            .when(updater)
            .requireVersionNotBelowBuiltin("1.0.0");

        assertEquals("skipped", HeadlessUpdateWorker.reuseDownloadedBundle(updater, existing, "1.0.0", true, new Logger("test")));
        verify(updater, never()).setNextBundle(any());
        verify(updater, never()).set(any(BundleInfo.class));
    }

    @Test
    public void reusedBundleAllowedByTheGateIsQueuedAndInstalled() throws Exception {
        final CapgoUpdater updater = updaterWithDelays("[]");
        final BundleInfo existing = new BundleInfo("id1", "2.0.0", BundleStatus.SUCCESS, new Date(), "");
        when(updater.canSet(existing)).thenReturn(true);
        when(updater.setNextBundle("id1")).thenReturn(true);
        when(updater.set(existing)).thenReturn(true);

        assertEquals("installed", HeadlessUpdateWorker.reuseDownloadedBundle(updater, existing, "2.0.0", true, new Logger("test")));
        verify(updater).requireVersionNotBelowBuiltin("2.0.0");
        assertEquals("downloaded", HeadlessUpdateWorker.reuseDownloadedBundle(updater, existing, "2.0.0", false, new Logger("test")));
    }

    @Test
    public void onlyDownloadedBundlesAreReused() {
        final CapgoUpdater updater = updaterWithDelays("[]");
        final Logger logger = new Logger("test");
        assertNull(HeadlessUpdateWorker.reuseDownloadedBundle(updater, null, "2.0.0", true, logger));
        final BundleInfo downloading = new BundleInfo("id1", "2.0.0", BundleStatus.DOWNLOADING, new Date(), "");
        assertNull(HeadlessUpdateWorker.reuseDownloadedBundle(updater, downloading, "2.0.0", true, logger));
    }

    /** Runs HeadlessUpdateWorker#configure with a config that returns each key's default unless overridden. */
    private static CapgoUpdater configuredUpdater(final Boolean builtinMinimum) throws Exception {
        final PluginConfig config = mock(PluginConfig.class);
        when(config.getBoolean(anyString(), anyBoolean())).thenAnswer((invocation) -> invocation.getArgument(1));
        when(config.getString(anyString(), any())).thenAnswer((invocation) -> invocation.getArgument(1));
        when(config.getInt(anyString(), anyInt())).thenAnswer((invocation) -> invocation.getArgument(1));
        if (builtinMinimum != null) {
            when(config.getBoolean("builtinMinimum", true)).thenReturn(builtinMinimum);
        }
        final Logger logger = new Logger("test");
        final CapgoUpdater updater = new CapgoUpdater(logger);
        invokeHeadlessConfigureWith("headless-config-test", config, logger, updater);
        return updater;
    }

    @Test
    public void configureAppliesTheBuiltinMinimumDefaultAndOptOut() throws Exception {
        assertTrue(configuredUpdater(null).builtinMinimum);
        assertFalse(configuredUpdater(false).builtinMinimum);
    }

    @Test
    public void detectsAPendingNativeUpdate() {
        final SharedPreferences prefs = mock(SharedPreferences.class);
        when(prefs.getString("LatestNativeBuildVersion", "")).thenReturn("41");
        assertTrue(HeadlessUpdateWorker.nativeBuildChanged(prefs, "42"));
        assertFalse(HeadlessUpdateWorker.nativeBuildChanged(prefs, "41"));

        final SharedPreferences fresh = mock(SharedPreferences.class);
        when(fresh.getString("LatestNativeBuildVersion", "")).thenReturn("");
        when(fresh.getString("LatestVersionNative", "")).thenReturn("");
        assertFalse(HeadlessUpdateWorker.nativeBuildChanged(fresh, "42"));
    }

    @Test
    public void configureMirrorsDownloadSecurityFlagsFromPluginConfig() throws Exception {
        DownloadService.setHttpsOnly(true);
        DownloadService.setAllowHttpsToHttpRedirect(false);
        final PluginConfig config = mockHeadlessPluginConfig();
        when(config.getBoolean("allowHttpsToHttpRedirect", false)).thenReturn(true);
        when(config.getBoolean("httpsOnly", true)).thenReturn(false);
        when(config.getBoolean("builtinMinimum", true)).thenReturn(true);
        final Logger headlessLogger = new Logger("headless-config-test");
        final CapgoUpdater updater = new CapgoUpdater(headlessLogger);
        invokeHeadlessConfigureWith("headless-config-test", config, headlessLogger, updater);

        assertTrue(updater.builtinMinimum);
        assertFalse(updater.httpsOnly);
        assertFalse(DownloadService.httpsOnly);
        assertTrue(DownloadService.isAllowHttpsToHttpRedirect());
    }

    @Test
    public void configureUsesPackageFallbackForBlankAppIdAndTrimsPluginOverrides() throws Exception {
        final Logger logger = new Logger("headless-app-id");
        final CapgoUpdater updater = new CapgoUpdater(logger);
        final var constructor = PluginConfig.class.getDeclaredConstructor(JSONObject.class);
        constructor.setAccessible(true);
        final PluginConfig blank = constructor.newInstance(new JSONObject().put("appId", "   "));
        invokeHeadlessConfigureWith("headless-app-id", blank, logger, updater);
        assertEquals(RuntimeEnvironment.getApplication().getPackageName(), updater.appId);

        final PluginConfig override = constructor.newInstance(new JSONObject().put("appId", "  com.example.plugin  "));
        invokeHeadlessConfigureWith("headless-app-id", override, logger, updater);
        assertEquals("com.example.plugin", updater.appId);
    }

    @Test
    public void configureDefaultsBuiltinMinimumOffForPreviewContainerApps() throws Exception {
        final PluginConfig config = mockHeadlessPluginConfig();
        when(config.getBoolean("allowPreview", false)).thenReturn(true);
        when(config.getBoolean("builtinMinimum", false)).thenReturn(false);
        when(config.getBoolean("builtinMinimum", true)).thenReturn(true);
        final Logger headlessLogger = new Logger("headless-preview-config-test");
        final CapgoUpdater updater = new CapgoUpdater(headlessLogger);
        invokeHeadlessConfigureWith("headless-preview-config-test", config, headlessLogger, updater);

        assertFalse(updater.builtinMinimum);
    }

    @Test
    public void builtinMinimumSkipsExistingBundleBelowNativeInHeadlessPath() {
        final CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.builtinMinimum = true;
        updater.versionBuild = "2.0.0";
        final Logger logger = new Logger("test");
        assertTrue(HeadlessUpdateWorker.builtinMinimumBlocksExistingBundle(updater, "1.0.0", logger));
        assertFalse(HeadlessUpdateWorker.builtinMinimumBlocksExistingBundle(updater, "2.0.0", logger));
    }

    @Test
    public void builtinMinimumBlocksExistingBundleRejectsOversizedCoreBelowNative() {
        final CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.builtinMinimum = true;
        updater.versionBuild = "2.0.0";
        final Logger logger = new Logger("test");
        assertTrue(HeadlessUpdateWorker.builtinMinimumBlocksExistingBundle(updater, "1.9223372036854775808.0", logger));
        assertFalse(HeadlessUpdateWorker.builtinMinimumBlocksExistingBundle(updater, "9223372036854775808.0.0", logger));
    }

    @Test
    public void configureInitializesDownloadLoggerWhenUnset() throws Exception {
        DownloadService.setLogger(null);
        DownloadWorkerManager.setLogger(null);
        final Logger headlessLogger = new Logger("configure-logger-test");
        invokeHeadlessConfigure("headless-logger-test", headlessLogger);
        org.junit.Assert.assertSame(headlessLogger, DownloadService.getLogger());
        org.junit.Assert.assertSame(headlessLogger, DownloadWorkerManager.getLogger());
    }

    @Test
    public void configureInitializesWorkerManagerLoggerWhenServiceAlreadySet() throws Exception {
        final Logger preset = new Logger("preset-service");
        DownloadService.setLogger(preset);
        DownloadWorkerManager.setLogger(null);
        final Logger headlessLogger = new Logger("configure-partial-logger-test");
        invokeHeadlessConfigure("headless-partial-logger-test", headlessLogger);
        org.junit.Assert.assertSame(preset, DownloadService.getLogger());
        org.junit.Assert.assertSame(headlessLogger, DownloadWorkerManager.getLogger());
    }

    private static void invokeHeadlessConfigure(final String prefsName, final Logger headlessLogger) throws Exception {
        final CapgoUpdater updater = new CapgoUpdater(headlessLogger);
        invokeHeadlessConfigureWith(prefsName, mockHeadlessPluginConfig(), headlessLogger, updater);
    }

    private static void invokeHeadlessConfigureWith(
        final String prefsName,
        final PluginConfig config,
        final Logger headlessLogger,
        final CapgoUpdater updater
    ) throws Exception {
        final Context context = RuntimeEnvironment.getApplication();
        final SharedPreferences prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE);
        final PackageInfo packageInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);

        final Method configure = HeadlessUpdateWorker.class.getDeclaredMethod(
            "configure",
            CapgoUpdater.class,
            Context.class,
            PluginConfig.class,
            SharedPreferences.class,
            PackageInfo.class,
            String.class,
            Logger.class
        );
        configure.setAccessible(true);
        configure.invoke(null, updater, context, config, prefs, packageInfo, "42", headlessLogger);
    }

    private static PluginConfig mockHeadlessPluginConfig() {
        final PluginConfig config = mock(PluginConfig.class);
        when(config.getString("publicKey", "")).thenReturn("");
        when(config.getBoolean("allowHttpsToHttpRedirect", false)).thenReturn(false);
        when(config.getBoolean("httpsOnly", true)).thenReturn(true);
        when(config.getBoolean("builtinMinimum", true)).thenReturn(false);
        when(config.getBoolean("persistModifyUrl", false)).thenReturn(false);
        when(config.getString("statsUrl", CapacitorUpdaterPlugin.statsUrlDefault)).thenReturn(CapacitorUpdaterPlugin.statsUrlDefault);
        when(config.getString("channelUrl", CapacitorUpdaterPlugin.channelUrlDefault)).thenReturn(CapacitorUpdaterPlugin.channelUrlDefault);
        when(config.getString("defaultChannel", "")).thenReturn("");
        when(config.getBoolean("persistCustomId", true)).thenReturn(false);
        when(config.getInt("responseTimeout", 20)).thenReturn(20);
        when(config.getString("version", "2.0.0")).thenReturn("2.0.0");
        when(config.getString("appId")).thenReturn("app");
        return config;
    }
}
