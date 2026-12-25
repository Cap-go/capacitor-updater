package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import com.getcapacitor.PluginCall;
import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import okhttp3.Interceptor;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** httpsOnly and builtinMinimum download gates. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class HttpsOnlyBuiltinMinimumTest {

    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @After
    public void tearDown() {
        DownloadService.setHttpsOnly(true);
        DownloadService.setAllowHttpsToHttpRedirect(false);
    }

    private static final class StatsCapturingUpdater extends CapgoUpdater {

        final List<String> stats = new ArrayList<>();

        @Override
        public void sendStats(final String action, final String versionName, final String oldVersionName) {
            stats.add(action + ":" + versionName);
        }

        StatsCapturingUpdater() {
            super(mock(Logger.class));
        }

        @Override
        public void sendStats(final String action, final String versionName) {
            this.stats.add(action + ":" + versionName);
        }
    }

    // --- defaults ---

    @Test
    public void defaultsAreHttpsOnlyOnAndBuiltinMinimumOff() throws Exception {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        assertTrue(updater.httpsOnly);
        assertFalse(updater.builtinMinimum);
        assertTrue(DownloadService.httpsOnly);
        updater.versionBuild = "2.0.0";
        updater.runPreDownloadSecurityGates("https://example.com/a.zip", "1.0.0", null);
        assertThrows(IOException.class, () -> updater.runPreDownloadSecurityGates("http://example.com/a.zip", "3.0.0", null));
        assertTrue(updater.stats.isEmpty());
    }

    // --- builtinMinimum ---

    @Test
    public void builtinMinimumAcceptsEqualOrHigher() throws Exception {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "1.2.3";
        updater.requireVersionNotBelowBuiltin("1.2.3");
        updater.requireVersionNotBelowBuiltin("1.2.4");
        updater.requireVersionNotBelowBuiltin("2.0.0-beta.1");
        // Prerelease at the native version is not a rollback: only major.minor.patch are compared.
        updater.requireVersionNotBelowBuiltin("1.2.3-beta.1");
        // Fourth components and build metadata are ignored.
        updater.versionBuild = "1.2.3.4";
        updater.requireVersionNotBelowBuiltin("1.2.3.3");
        updater.requireVersionNotBelowBuiltin("1.2.3+build.42");
        assertTrue(updater.stats.isEmpty());
        updater.versionBuild = "2.0.0";
        assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.9.9+build.42"));
    }

    @Test
    public void floorNumericCoreMatchesIosGrammar() {
        BigInteger[] leadingWhitespace = CapgoUpdater.parseCoreVersionComponents(" 1.9.9");
        assertEquals(BigInteger.ONE, leadingWhitespace[0]);
        assertEquals(BigInteger.valueOf(9), leadingWhitespace[1]);
        assertEquals(BigInteger.valueOf(9), leadingWhitespace[2]);
        assertEquals(-1, CapgoUpdater.compareCoreVersionStrings(" 1.9.9", "2.0.0"));

        BigInteger[] prereleaseSuffix = CapgoUpdater.parseCoreVersionComponents("1.2-beta.4");
        assertEquals(BigInteger.ONE, prereleaseSuffix[0]);
        assertEquals(BigInteger.valueOf(2), prereleaseSuffix[1]);
        assertEquals(BigInteger.ZERO, prereleaseSuffix[2]);
        assertEquals(-1, CapgoUpdater.compareCoreVersionStrings("1.2-beta.4", "2.0.0"));
        assertEquals(0, CapgoUpdater.compareCoreVersionStrings("2.0.0-beta.1", "2.0.0"));

        BigInteger[] nbspLeading = CapgoUpdater.parseCoreVersionComponents("\u00a01.9.9");
        assertEquals(BigInteger.ONE, nbspLeading[0]);
        assertEquals(BigInteger.valueOf(9), nbspLeading[1]);
        assertEquals(BigInteger.valueOf(9), nbspLeading[2]);
        assertEquals(-1, CapgoUpdater.compareCoreVersionStrings("\u00a01.9.9", "2.0.0"));
        assertNull(CapgoUpdater.parseCoreVersionComponents("\uff11.0.0"));

        assertEquals(0, CapgoUpdater.compareCoreVersionStrings("2.\u00851.0", "2.1.0"));
        assertEquals(0, CapgoUpdater.compareCoreVersionStrings("2.1\u0301.0", "2.1.0"));
        assertEquals(-1, CapgoUpdater.compareCoreVersionStrings("2.\u001c1.0", "2.1.0"));

        // ASCII-led versions with non-ASCII Unicode decimal digits in later components preserve base numeric values.
        BigInteger[] fullwidthMinor = CapgoUpdater.parseCoreVersionComponents("1.\uff12.0");
        assertEquals(BigInteger.ONE, fullwidthMinor[0]);
        assertEquals(BigInteger.valueOf(2), fullwidthMinor[1]);
        assertEquals(BigInteger.ZERO, fullwidthMinor[2]);
        BigInteger[] mixedMinor = CapgoUpdater.parseCoreVersionComponents("1.2\uff10.0");
        assertEquals(BigInteger.valueOf(20), mixedMinor[1]);
        assertEquals(0, CapgoUpdater.compareCoreVersionStrings("1.\uff12.0", "1.2.0"));
    }

    @Test
    public void builtinMinimumRejectsLower() {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "1.2.3";
        IOException error = assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.2.2"));
        assertEquals("Bundle version 1.2.2 is below native version 1.2.3 (builtinMinimum)", error.getMessage());
        assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("0.9.0"));
        assertEquals(List.of("version_below_native:1.2.2", "version_below_native:0.9.0"), updater.stats);
    }

    @Test
    public void builtinMinimumRejectsBundleBelowNativeByMajor() throws Exception {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "2.0.0";
        IOException error = assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.9223372036854775808.0"));
        assertEquals("Bundle version 1.9223372036854775808.0 is below native version 2.0.0 (builtinMinimum)", error.getMessage());
    }

    @Test
    public void builtinMinimumAcceptsBundleWhenMinorComponentExceedsLongMax() throws Exception {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "1.0.0";
        updater.requireVersionNotBelowBuiltin("1.9223372036854775808.0");
        updater.versionBuild = "2.0.0";
        updater.requireVersionNotBelowBuiltin("9223372036854775808.0.0");
        assertTrue(updater.stats.isEmpty());
    }

    @Test
    public void builtinMinimumSkipsUnparseableAndDisabled() throws Exception {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "1.2.3";
        updater.requireVersionNotBelowBuiltin("builtin");
        updater.requireVersionNotBelowBuiltin("");
        updater.requireVersionNotBelowBuiltin(null);
        updater.versionBuild = "";
        updater.requireVersionNotBelowBuiltin("0.0.1");
        updater.versionBuild = "dev-build";
        updater.requireVersionNotBelowBuiltin("0.0.1");
        updater.versionBuild = "1.2.3";
        updater.builtinMinimum = false;
        updater.requireVersionNotBelowBuiltin("0.0.1");
        assertTrue(updater.stats.isEmpty());
    }

    /** Creates isolated persistent updater state with the native version already upgraded to 2.0.0. */
    private StatsCapturingUpdater activationUpdater() throws IOException {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.documentsDir = this.temporaryFolder.newFolder();
        updater.CAP_SERVER_PATH = "server-path";
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("activation-floor", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();
        updater.versionBuild = "2.0.0";
        return updater;
    }

    /** Installs a real on-disk bundle and its metadata as if it survived a native upgrade. */
    private BundleInfo retainedBundle(final CapgoUpdater updater, final String id, final String version) throws IOException {
        File directory = CapgoUpdater.resolveBundleDirectory(updater.documentsDir, id);
        assertTrue(directory.mkdirs());
        Files.write(new File(directory, "index.html").toPath(), "<html></html>".getBytes(StandardCharsets.UTF_8));
        BundleInfo bundle = new BundleInfo(id, version, BundleStatus.SUCCESS, new Date(), "checksum");
        assertTrue(updater.saveBundleInfo(id, bundle));
        return bundle;
    }

    @Test
    public void previewFallbackStagingRejectsOldBundle() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        BundleInfo old = retainedBundle(updater, "retained01", "1.9.9");
        assertNull(updater.stagePreviewFallbackReloadPath(old));
        assertTrue(updater.isUsingBuiltin());
    }

    @Test
    public void startupFloorEndsOnlyRejectedPreview() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        assertTrue(updater.stagePendingReload(retainedBundle(updater, "preview001", "1.9.9")));
        updater.previewSession = true;
        updater.appId = "preview";
        updater.editor.putString("CapacitorUpdater.previewPreviousAppId", "live").commit();
        CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
            @Override
            public com.getcapacitor.PluginConfig getConfig() {
                return mock(com.getcapacitor.PluginConfig.class);
            }
        };
        plugin.setBridge(mock(com.getcapacitor.Bridge.class));
        plugin.setLoggerForTesting(mock(Logger.class));
        plugin.implementation = updater;
        plugin.previewSessionEnabled = true;
        for (String name : List.of("prefs", "editor")) {
            var field = CapacitorUpdaterPlugin.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(plugin, name.equals("prefs") ? updater.prefs : updater.editor);
        }
        plugin.resetStartupBundleAndReportAppLaunchStartForTesting(false, false);
        assertTrue(plugin.hasActivePreviewSession());
        updater.builtinMinimum = true;
        plugin.resetStartupBundleAndReportAppLaunchStartForTesting(false, false);
        assertTrue(updater.isUsingBuiltin());
        assertFalse(plugin.hasActivePreviewSession());
        assertFalse(updater.previewSession);
        assertEquals("live", updater.appId);
    }

    @Test
    public void nativeUpgradeRejectingPreviewPreservesSetChannel() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "1.0.0";
        assertTrue(updater.stagePendingReload(retainedBundle(updater, "preview001", "1.9.9")));
        updater.previewSession = true;
        updater.defaultChannel = "preview";
        updater.editor
            .putBoolean(CapacitorUpdaterPlugin.PREVIEW_SESSION_PREF_KEY, true)
            .putString("CapacitorUpdater.previewSessions", new JSONObject().put("preview001", new JSONObject()).toString())
            .putString(CapacitorUpdaterPlugin.DEFAULT_CHANNEL_PREF_KEY, "preview")
            .putBoolean(CapacitorUpdaterPlugin.DEFAULT_CHANNEL_FROM_SET_CHANNEL_PREF_KEY, true)
            .putBoolean("CapacitorUpdater.previewPreviousDefaultChannelWasSet", true)
            .putString("CapacitorUpdater.previewPreviousDefaultChannel", "beta")
            .commit();
        var config = mock(com.getcapacitor.PluginConfig.class);
        when(config.getString("defaultChannel", "")).thenReturn("production");
        CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
            @Override
            public com.getcapacitor.PluginConfig getConfig() {
                return config;
            }
        };
        plugin.setBridge(mock(com.getcapacitor.Bridge.class));
        plugin.setLoggerForTesting(mock(Logger.class));
        plugin.implementation = updater;
        plugin.previewSessionEnabled = true;
        var allowPreview = CapacitorUpdaterPlugin.class.getDeclaredField("allowPreview");
        allowPreview.setAccessible(true);
        allowPreview.set(plugin, true);
        for (String name : List.of("prefs", "editor")) {
            var field = CapacitorUpdaterPlugin.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(plugin, name.equals("prefs") ? updater.prefs : updater.editor);
        }

        updater.versionBuild = "2.0.0";
        plugin.resetStartupBundleAndReportAppLaunchStartForTesting(false, true);

        assertTrue(updater.isUsingBuiltin());
        assertFalse(plugin.hasActivePreviewSession());
        assertEquals("beta", updater.defaultChannel);
        assertEquals("beta", updater.prefs.getString(CapacitorUpdaterPlugin.DEFAULT_CHANNEL_PREF_KEY, null));
        assertTrue(updater.prefs.getBoolean(CapacitorUpdaterPlugin.DEFAULT_CHANNEL_FROM_SET_CHANNEL_PREF_KEY, false));
        assertFalse(updater.prefs.contains("CapacitorUpdater.previewSessions"));
    }

    @Test
    public void nativeUpgradeResetTakesPrecedenceOverFloor() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        assertTrue(updater.stagePendingReload(retainedBundle(updater, "retained01", "1.9.9")));
        assertTrue(updater.setNextBundle(retainedBundle(updater, "queued0001", "2.1.0").getId()));
        updater.editor.putString("LatestNativeBuildVersion", "7").commit();
        updater.builtinMinimum = true;
        updater.autoReset("8", true);
        assertTrue(updater.isUsingBuiltin());
        assertNull(updater.getNextBundle());
    }

    @Test
    public void previewFallbackRefusesOld() throws Exception {
        for (String exit : List.of("leavePreviewSessionWithoutReload", "leavePreviewSessionFromShakeMenu")) {
            StatsCapturingUpdater updater = activationUpdater();
            updater.builtinMinimum = true;
            updater.versionBuild = "1.0.0";
            BundleInfo old = retainedBundle(updater, "retained01", "1.9.9");
            BundleInfo preview = retainedBundle(updater, "preview001", "2.1.0");
            assertTrue(updater.setPreviewFallbackBundle(old.getId()));
            assertTrue(updater.stagePendingReload(preview));
            updater.previewSession = true;
            CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public com.getcapacitor.PluginConfig getConfig() {
                    return mock(com.getcapacitor.PluginConfig.class);
                }

                @Override
                protected boolean reloadWithoutWaitingForAppReady() {
                    return true;
                }
            };
            plugin.setBridge(mock(com.getcapacitor.Bridge.class));
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.implementation = updater;
            plugin.previewSessionEnabled = true;
            for (String name : List.of("prefs", "editor")) {
                var field = CapacitorUpdaterPlugin.class.getDeclaredField(name);
                field.setAccessible(true);
                field.set(plugin, name.equals("prefs") ? updater.prefs : updater.editor);
            }
            updater.versionBuild = "2.0.0";
            var method = CapacitorUpdaterPlugin.class.getDeclaredMethod(exit);
            method.setAccessible(true);
            assertEquals(exit, true, method.invoke(plugin));
            assertTrue(exit, updater.isUsingBuiltin());
            assertFalse(plugin.hasActivePreviewSession());
        }
    }

    @Test
    public void startupPreservesValidNext() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "1.0.0";
        assertTrue(updater.stagePendingReload(retainedBundle(updater, "retained01", "1.9.9")));
        assertTrue(updater.setNextBundle(retainedBundle(updater, "queued0001", "2.1.0").getId()));
        updater.versionBuild = "2.0.0";
        updater.appContext = RuntimeEnvironment.getApplication();
        try (var downloads = mockStatic(DownloadWorkerManager.class)) {
            updater.autoReset("8", false);
            downloads.verify(() -> DownloadWorkerManager.cancelAllDownloads(any(Context.class)), never());
        }
        assertTrue(updater.stats.contains("reset:" + updater.getCurrentBundle().getVersionName()));
        assertTrue(updater.isUsingBuiltin());
        assertEquals("queued0001", updater.getNextBundle().getId());
    }

    @Test
    public void startupRejectsOldCurrentAndQueue() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "1.0.0";
        assertTrue(updater.stagePendingReload(retainedBundle(updater, "retained01", "1.9.9")));
        assertTrue(updater.setNextBundle(retainedBundle(updater, "queued0001", "1.9.8").getId()));
        updater.versionBuild = "2.0.0";
        updater.autoReset("8", false);
        assertTrue(updater.isUsingBuiltin());
        assertNull(updater.getNextBundle());
    }

    @Test
    public void staleQueueRemoved() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "1.0.0";
        BundleInfo old = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.setNextBundle(old.getId()));
        updater.versionBuild = "2.0.0";
        updater.autoReset("8", false);
        assertNull(updater.getNextBundle());
        assertTrue(updater.setNextBundle(retainedBundle(updater, "queued0001", "2.1.0").getId()));
        assertFalse(updater.stagePendingReload(old));
        assertEquals("queued0001", updater.getNextBundle().getId());
        assertFalse(updater.setNextBundle(old.getId()));
        assertEquals("queued0001", updater.getNextBundle().getId());
    }

    @Test
    public void manualActivationDiscardsOnlyRejectedQueueEntry() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo old = retainedBundle(updater, "retained01", "1.9.9");
        BundleInfo newer = retainedBundle(updater, "queued0001", "2.1.0");
        assertTrue(updater.setNextBundle(old.getId()));
        updater.builtinMinimum = true;
        assertFalse(updater.set(old));
        assertNull(updater.getNextBundle());
        assertTrue(updater.setNextBundle(newer.getId()));
        assertFalse(updater.set(old));
        assertFalse(updater.stagePendingReload(old));
        assertEquals(newer.getId(), updater.getNextBundle().getId());
    }

    @Test
    public void resetToLastSuccessfulUsesBuiltinWhenFallbackIsBelowMinimum() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo fallback = retainedBundle(updater, "fallback01", "1.9.9");
        updater.setSuccess(fallback, false);
        BundleInfo live = retainedBundle(updater, "current001", "2.1.0");
        assertTrue(updater.stagePendingReload(live));
        updater.builtinMinimum = true;
        assertEquals(fallback.getId(), updater.getFallbackBundle().getId());
        assertTrue(updater.canSet(fallback));
        assertFalse(updater.set(fallback));
        assertEquals(live.getId(), updater.getCurrentBundle().getId());

        CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
            @Override
            public Thread startNewThread(final Runnable function) {
                function.run();
                return Thread.currentThread();
            }

            @Override
            protected boolean _reload() {
                return updater.isUsingBuiltin();
            }
        };
        plugin.setLoggerForTesting(mock(Logger.class));
        plugin.implementation = updater;
        PluginCall call = mock(PluginCall.class);
        when(call.getBoolean("toLastSuccessful", false)).thenReturn(true);
        plugin.reset(call);

        verify(call).resolve();
        verify(call, never()).reject("Reset failed");
        assertTrue(updater.isUsingBuiltin());
        assertTrue(updater.getFallbackBundle().isBuiltin());
        assertTrue(updater.stats.contains("reset:" + updater.getCurrentBundle().getVersionName()));
    }

    @Test
    public void pendingResetRejectsBeforeClearingLiveState() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo live = retainedBundle(updater, "current001", "2.2.0");
        assertTrue(updater.stagePendingReload(live));
        assertTrue(updater.setNextBundle(retainedBundle(updater, "retained01", "1.9.9").getId()));
        updater.builtinMinimum = true;
        CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
        plugin.setLoggerForTesting(mock(Logger.class));
        plugin.implementation = updater;
        var reset = CapacitorUpdaterPlugin.class.getDeclaredMethod("_reset", Boolean.class, Boolean.class);
        reset.setAccessible(true);
        assertEquals(false, reset.invoke(plugin, false, true));
        assertNull(updater.getNextBundle());
        assertEquals(live.getId(), updater.getCurrentBundle().getId());
    }

    @Test
    public void reloadDoesNotRestoreRejectedQueueEntry() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo old = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.setNextBundle(old.getId()));
        updater.builtinMinimum = true;
        CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
            @Override
            public Thread startNewThread(final Runnable function) {
                function.run();
                return Thread.currentThread();
            }
        };
        plugin.setLoggerForTesting(mock(Logger.class));
        plugin.implementation = updater;
        PluginCall call = mock(PluginCall.class);
        plugin.reload(call);
        verify(call).reject("Pending bundle is below the native version", "VERSION_BELOW_NATIVE");
        assertNull(updater.getNextBundle());
        assertTrue(updater.isUsingBuiltin());
    }

    @Test
    public void publicSetReportsBelowNativeAndClearsRejectedQueue() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo old = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.setNextBundle(old.getId()));
        updater.builtinMinimum = true;
        CapacitorUpdaterPlugin plugin = activationPlugin(updater);
        PluginCall call = mock(PluginCall.class);
        when(call.getString("id")).thenReturn(old.getId());
        plugin.set(call);

        assertTrue(updater.isUsingBuiltin());
        assertNull(updater.getNextBundle());
        verify(call).reject("Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum)", "VERSION_BELOW_NATIVE");
        verify(call, never()).resolve();
    }

    @Test
    public void publicNextReportsBelowNativeAndPreservesQueue() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo old = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.setNextBundle(retainedBundle(updater, "queued0001", "2.1.0").getId()));
        updater.builtinMinimum = true;
        CapacitorUpdaterPlugin plugin = activationPlugin(updater);
        PluginCall call = mock(PluginCall.class);
        when(call.getString("id")).thenReturn(old.getId());
        plugin.next(call);

        assertTrue(updater.isUsingBuiltin());
        assertEquals("queued0001", updater.getNextBundle().getId());
        verify(call).reject("Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum)", "VERSION_BELOW_NATIVE");
        verify(call, never()).resolve(any(com.getcapacitor.JSObject.class));
    }

    @Test
    public void publicActivationKeepsMissingBundleErrors() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        CapacitorUpdaterPlugin plugin = activationPlugin(updater);
        PluginCall set = mock(PluginCall.class);
        PluginCall next = mock(PluginCall.class);
        when(set.getString("id")).thenReturn("missing001");
        when(next.getString("id")).thenReturn("missing001");
        plugin.set(set);
        plugin.next(next);
        verify(set).reject("Update failed, id missing001 does not exist.");
        verify(next).reject("Set next id failed. Bundle missing001 does not exist.");
    }

    private CapacitorUpdaterPlugin activationPlugin(StatsCapturingUpdater updater) {
        CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
            @Override
            public Thread startNewThread(final Runnable function) {
                function.run();
                return Thread.currentThread();
            }
        };
        plugin.setLoggerForTesting(mock(Logger.class));
        plugin.implementation = updater;
        return plugin;
    }

    @Test
    public void storedBundleBelowNativeRejectedBySet() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        updater.builtinMinimum = true;

        assertFalse(updater.set(retained));
        assertTrue(updater.isUsingBuiltin());
        assertEquals(BundleStatus.SUCCESS, updater.getBundleInfo(retained.getId()).getStatus());
    }

    @Test
    public void storedBundleBelowNativeRejectedByPendingReload() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        updater.builtinMinimum = true;

        assertFalse(updater.stagePendingReload(retained));
        assertTrue(updater.isUsingBuiltin());
    }

    @Test
    public void storedBundleBelowNativeResetsToBuiltinOnStartup() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo fallback = retainedBundle(updater, "fallback01", "2.1.0");
        updater.setSuccess(fallback, false);
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.stagePendingReload(retained));
        updater.autoReset("8", false);
        assertEquals(retained.getId(), updater.getCurrentBundle().getId());

        updater.builtinMinimum = true;
        updater.autoReset("8", false);
        assertTrue(updater.isUsingBuiltin());
        assertTrue(updater.stats.contains("version_below_native:1.9.9"));
        assertEquals(fallback.getId(), updater.getFallbackBundle().getId());
    }

    /**
     * A preview exit compares a newer load against the path its staging stored, captured with the
     * staging: the returned path is the stored one, and a failed staging returns null and stores nothing.
     */
    @Test
    public void previewFallbackStagingReturnsThePathItStored() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "2.0.0");

        final String retainedPath = updater.stagePreviewFallbackReloadPath(retained);
        assertEquals(updater.getCurrentBundlePath(), retainedPath);
        assertEquals(retained.getId(), updater.getCurrentBundle().getId());

        final String builtinPath = updater.stagePreviewFallbackReloadPath(updater.getBundleInfo(BundleInfo.ID_BUILTIN));
        assertEquals("public", builtinPath);
        assertEquals(builtinPath, updater.getCurrentBundlePath());

        BundleInfo missing = new BundleInfo("missing001", "2.0.0", BundleStatus.SUCCESS, new java.util.Date(), "");
        assertNull(updater.stagePreviewFallbackReloadPath(missing));
        assertEquals("a failed staging leaves the current bundle as it was", builtinPath, updater.getCurrentBundlePath());
    }

    // --- httpsOnly ---

    @Test
    public void updaterRejectsHttpUrlsBeforeNetwork() throws Exception {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.httpsOnly = true;
        IOException error = assertThrows(IOException.class, () -> updater.requireHttpsUrls("http://example.com/a.zip", null));
        assertEquals("httpsOnly is enabled and http://example.com/a.zip is not https", error.getMessage());
        updater.requireHttpsUrls("https://example.com/a.zip", null);
        JSONArray manifest = new JSONArray().put(new JSONObject().put("file_name", "a").put("download_url", "http://cdn.example/a"));
        assertThrows(IOException.class, () -> updater.requireHttpsUrls("https://example.com/a.zip", manifest));
        updater.httpsOnly = false;
        updater.requireHttpsUrls("http://example.com/a.zip", manifest);
        assertTrue(updater.stats.isEmpty());
    }

    private static Response response(String requestUrl, int code, String location) {
        Response.Builder builder = new Response.Builder()
            .request(new Request.Builder().url(requestUrl).build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("status")
            .body(ResponseBody.create(new byte[0], null));
        if (location != null) {
            builder.header("Location", location);
        }
        return builder.build();
    }

    private static Response runNetworkInterceptor(Response upstream) throws IOException {
        Interceptor.Chain chain = mock(Interceptor.Chain.class);
        when(chain.request()).thenReturn(upstream.request());
        when(chain.proceed(any(Request.class))).thenReturn(upstream);
        Interceptor interceptor = DownloadService.sharedClient.networkInterceptors().get(0);
        return interceptor.intercept(chain);
    }

    private static Response runAppInterceptor(Response upstream) throws IOException {
        Interceptor.Chain chain = mock(Interceptor.Chain.class);
        when(chain.request()).thenReturn(upstream.request());
        when(chain.proceed(any(Request.class))).thenReturn(upstream);
        Interceptor interceptor = DownloadService.sharedClient.interceptors().get(0);
        return interceptor.intercept(chain);
    }

    @Test
    public void interceptorsRejectHttpWhenHttpsOnly() throws IOException {
        DownloadService.setHttpsOnly(true);
        Response plain = response("http://api.capgo.app/updates", 200, null);
        IOException network = assertThrows(IOException.class, () -> runNetworkInterceptor(plain));
        assertEquals("httpsOnly is enabled and http://api.capgo.app/updates is not https", network.getMessage());
        IOException app = assertThrows(IOException.class, () -> runAppInterceptor(plain));
        assertEquals("httpsOnly is enabled and http://api.capgo.app/updates is not https", app.getMessage());

        Response secure = response("https://api.capgo.app/updates", 200, null);
        assertEquals(secure, runNetworkInterceptor(secure));

        DownloadService.setHttpsOnly(false);
        assertEquals(plain, runNetworkInterceptor(plain));
    }

    @Test
    public void httpsOnlyOverridesAllowHttpsToHttpRedirect() throws IOException {
        DownloadService.setHttpsOnly(true);
        DownloadService.setAllowHttpsToHttpRedirect(true);
        Response downgrade = response("https://api.capgo.app/a", 302, "http://example.com/bundle.zip");
        IOException error = assertThrows(IOException.class, () -> runNetworkInterceptor(downgrade));
        assertEquals("httpsOnly is enabled and http://example.com/bundle.zip is not https", error.getMessage());
    }

    @Test
    public void downloadEntryPointsRejectHttpBeforeAnyWork() {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.httpsOnly = true;
        IOException error = assertThrows(IOException.class, () -> updater.download("http://example.com/a.zip", "1.0.0", "", "abc"));
        assertEquals("httpsOnly is enabled and http://example.com/a.zip is not https", error.getMessage());
        assertThrows(IOException.class, () -> updater.downloadManifest("http://example.com/a.zip", "1.0.0", "", "abc", null));
    }

    @Test
    public void downloadEntryPointsRejectVersionBelowNative() {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "3.0.0";
        IOException error = assertThrows(IOException.class, () -> updater.download("https://example.com/a.zip", "2.0.0", "", "abc"));
        assertEquals("Bundle version 2.0.0 is below native version 3.0.0 (builtinMinimum)", error.getMessage());
        assertEquals(List.of("version_below_native:2.0.0"), updater.stats);
    }
}
