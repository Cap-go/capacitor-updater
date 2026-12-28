package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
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
        // Android keeps v8's reading of digits after a dot in the suffix; iOS has always cut at the hyphen.
        assertEquals(BigInteger.valueOf(4), prereleaseSuffix[2]);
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
    public void rejectedStagingPreservesValidQueue() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "1.0.0";
        BundleInfo old = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.setNextBundle(old.getId()));
        updater.versionBuild = "2.0.0";
        assertTrue(updater.setNextBundle(retainedBundle(updater, "queued0001", "2.1.0").getId()));
        assertFalse(updater.stagePendingReload(old));
        assertEquals("queued0001", updater.getNextBundle().getId());
    }

    @Test
    public void nativeDigitSpacePreservesLaterFloorComponents() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "2.0 0.5";
        BundleInfo older = retainedBundle(updater, "older00001", "2.0.4");
        assertFalse(updater.set(older));
        assertTrue(updater.isUsingBuiltin());
        assertThrows(CapgoUpdater.VersionBelowNativeException.class, () ->
            updater.download("https://example.com/a.zip", "2.0.4", "", "abc")
        );
        updater.requireVersionNotBelowBuiltin("2.0.5");
    }

    @Test
    public void overlappingPreviewStartsPreserveLiveNextSelection() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo live = retainedBundle(updater, "live000001", "2.1.0");
        BundleInfo choice = retainedBundle(updater, "choice0001", "2.3.0");
        CapacitorUpdaterPlugin plugin = previewPlugin(updater, retainedBundle(updater, "preview001", "2.2.0"));
        org.mockito.Mockito.doReturn(mock(com.getcapacitor.PluginConfig.class)).when(plugin).getConfig();
        assertTrue(updater.set(live));
        PluginCall first = mock(PluginCall.class);
        PluginCall second = mock(PluginCall.class);
        PluginCall next = mock(PluginCall.class);
        when(next.getString("id")).thenReturn(choice.getId());
        when(first.getString("name")).thenAnswer((invocation) -> {
            assertFalse(plugin.previewSessionEnabled);
            assertEquals(live.getId(), updater.getPreviewFallbackBundle().getId());
            plugin.next(next);
            verify(next).resolve(any(com.getcapacitor.JSObject.class));
            plugin.startPreviewSession(second);
            verify(second).resolve();
            return "first";
        });
        plugin.startPreviewSession(first);
        verify(first).resolve();
        assertTrue(plugin.leavePreviewSessionFromShakeMenu());
        assertEquals(live.getId(), updater.getCurrentBundle().getId());
        assertNotNull(updater.getNextBundle());
        assertEquals(choice.getId(), updater.getNextBundle().getId());
    }

    @Test
    public void overlappingPreviewStartsPreserveAutomaticUpdate() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo live = retainedBundle(updater, "live000001", "2.1.0");
        BundleInfo older = retainedBundle(updater, "older00001", "2.2.0");
        BundleInfo update = retainedBundle(updater, "update0001", "2.3.0");
        CapacitorUpdaterPlugin plugin = previewPlugin(updater, retainedBundle(updater, "preview001", "2.4.0"));
        org.mockito.Mockito.doReturn(mock(com.getcapacitor.PluginConfig.class)).when(plugin).getConfig();
        assertTrue(updater.set(live));
        assertTrue(updater.setNextBundle(older.getId()));
        PluginCall first = mock(PluginCall.class);
        PluginCall second = mock(PluginCall.class);
        CapgoUpdater.BackgroundDownloadContext owner = new CapgoUpdater.BackgroundDownloadContext(0, false);
        org.robolectric.util.ReflectionHelpers.setField(plugin, "backgroundDownloadContext", owner);
        java.lang.reflect.Method queue = CapacitorUpdaterPlugin.class.getDeclaredMethod(
            "queueBackgroundUpdateResponse",
            String.class,
            boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class
        );
        queue.setAccessible(true);
        when(first.getString("name")).thenAnswer((invocation) -> {
            assertFalse(plugin.previewSessionEnabled);
            assertEquals(live.getId(), updater.getPreviewFallbackBundle().getId());
            assertEquals(Boolean.TRUE, queue.invoke(plugin, update.getId(), false, owner));
            assertEquals(update.getId(), updater.getNextBundle().getId());
            plugin.startPreviewSession(second);
            verify(second).resolve();
            return "first";
        });
        plugin.startPreviewSession(first);
        verify(first).resolve();
        assertTrue(plugin.leavePreviewSessionFromShakeMenu());
        assertEquals(live.getId(), updater.getCurrentBundle().getId());
        assertEquals(update.getId(), updater.getNextBundle().getId());
    }

    @Test
    public void queuedBundleInstalledDuringPreviewStartIsRestored() throws Exception {
        checkQueuedBundleInstalledDuringPreviewStart(false);
    }

    @Test
    public void queuedBundleInstalledDuringOverlappingPreviewStartsIsRestored() throws Exception {
        checkQueuedBundleInstalledDuringPreviewStart(true);
    }

    private void checkQueuedBundleInstalledDuringPreviewStart(boolean overlapping) throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo live = retainedBundle(updater, "live000001", "2.1.0");
        BundleInfo choice = retainedBundle(updater, "choice0001", "2.3.0");
        CapacitorUpdaterPlugin plugin = previewPlugin(updater, retainedBundle(updater, "preview001", "2.2.0"));
        org.mockito.Mockito.doReturn(mock(com.getcapacitor.PluginConfig.class)).when(plugin).getConfig();
        org.mockito.Mockito.doReturn(true).when(plugin)._reload();
        assertTrue(updater.set(live));
        PluginCall next = mock(PluginCall.class);
        when(next.getString("id")).thenReturn(choice.getId());
        plugin.next(next);
        verify(next).resolve(any(com.getcapacitor.JSObject.class));
        PluginCall reset = mock(PluginCall.class);
        when(reset.getBoolean("toLastSuccessful", false)).thenReturn(false);
        when(reset.getBoolean("usePendingBundle", false)).thenReturn(true);
        PluginCall first = mock(PluginCall.class);
        PluginCall second = mock(PluginCall.class);
        when(first.getString("name")).thenAnswer((invocation) -> {
            assertFalse(plugin.previewSessionEnabled);
            assertEquals(live.getId(), updater.getPreviewFallbackBundle().getId());
            plugin.reset(reset);
            verify(reset).resolve();
            assertEquals(choice.getId(), updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
            if (overlapping) {
                plugin.startPreviewSession(second);
                verify(second).resolve();
            }
            return "first";
        });
        plugin.startPreviewSession(first);
        verify(first).resolve();
        assertTrue(plugin.leavePreviewSessionFromShakeMenu());
        assertEquals(live.getId(), updater.getCurrentBundle().getId());
        assertNotNull("Queued bundle lost on preview exit", updater.getNextBundle());
        assertEquals(choice.getId(), updater.getNextBundle().getId());
    }

    @Test
    public void reloadFloorDiscardDuringPreviewStartStaysDiscarded() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo live = retainedBundle(updater, "live000001", "2.1.0");
        CapacitorUpdaterPlugin plugin = previewPlugin(updater, retainedBundle(updater, "preview001", "2.2.0"));
        org.mockito.Mockito.doReturn(mock(com.getcapacitor.PluginConfig.class)).when(plugin).getConfig();
        org.mockito.Mockito.doReturn(true).when(plugin)._reload();
        assertTrue(updater.set(live));
        assertTrue(updater.setNextBundle(retainedBundle(updater, "queued0001", "1.9.9").getId()));
        updater.builtinMinimum = true;
        PluginCall reload = mock(PluginCall.class);
        PluginCall start = mock(PluginCall.class);
        when(start.getString("name")).thenAnswer((invocation) -> {
            assertFalse(plugin.previewSessionEnabled);
            assertEquals("queued0001", updater.getNextBundle().getId());
            plugin.reload(reload);
            verify(reload).resolve();
            assertNull(updater.getNextBundle());
            return "preview";
        });
        plugin.startPreviewSession(start);
        verify(start).resolve();
        assertTrue(plugin.leavePreviewSessionFromShakeMenu());
        assertEquals(live.getId(), updater.getCurrentBundle().getId());
        assertNull("Preview exit restored a bundle discarded by reload", updater.getNextBundle());
    }

    @Test
    public void automaticUpdateInstalledDuringPreviewStartIsRestored() throws Exception {
        checkAutomaticUpdateDuringPreviewStart(false, false);
    }

    @Test
    public void automaticUpdateInstalledDuringOverlappingPreviewStartsIsRestored() throws Exception {
        checkAutomaticUpdateDuringPreviewStart(true, false);
    }

    @Test
    public void automaticUpdateDiscardedDuringPreviewStartStaysDiscarded() throws Exception {
        checkAutomaticUpdateDuringPreviewStart(false, true);
    }

    private void checkAutomaticUpdateDuringPreviewStart(boolean overlapping, boolean discarded) throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo live = retainedBundle(updater, "live000001", "2.1.0");
        BundleInfo older = retainedBundle(updater, "older00001", "2.2.0");
        BundleInfo update = retainedBundle(updater, "update0001", discarded ? "1.9.9" : "2.3.0");
        CapacitorUpdaterPlugin plugin = previewPlugin(updater, retainedBundle(updater, "preview001", "2.4.0"));
        org.mockito.Mockito.doReturn(mock(com.getcapacitor.PluginConfig.class)).when(plugin).getConfig();
        org.mockito.Mockito.doReturn(true).when(plugin)._reload();
        assertTrue(updater.set(live));
        assertTrue(updater.setNextBundle(older.getId()));
        updater.builtinMinimum = true;
        CapgoUpdater.BackgroundDownloadContext owner = new CapgoUpdater.BackgroundDownloadContext(0, false);
        org.robolectric.util.ReflectionHelpers.setField(plugin, "backgroundDownloadContext", owner);
        java.lang.reflect.Method queue = CapacitorUpdaterPlugin.class.getDeclaredMethod(
            "queueBackgroundUpdateResponse",
            String.class,
            boolean.class,
            CapgoUpdater.BackgroundDownloadContext.class
        );
        queue.setAccessible(true);
        PluginCall first = mock(PluginCall.class);
        PluginCall second = mock(PluginCall.class);
        PluginCall consume = mock(PluginCall.class);
        when(consume.getBoolean("toLastSuccessful", false)).thenReturn(false);
        when(consume.getBoolean("usePendingBundle", false)).thenReturn(true);
        when(first.getString("name")).thenAnswer((invocation) -> {
            assertFalse(plugin.previewSessionEnabled);
            assertEquals(Boolean.TRUE, queue.invoke(plugin, update.getId(), false, owner));
            assertEquals(update.getId(), updater.getNextBundle().getId());
            if (discarded) {
                plugin.reload(consume);
            } else {
                plugin.reset(consume);
            }
            verify(consume).resolve();
            assertNull(updater.getNextBundle());
            if (overlapping) {
                plugin.startPreviewSession(second);
                verify(second).resolve();
            }
            return "first";
        });
        plugin.startPreviewSession(first);
        verify(first).resolve();
        assertTrue(plugin.leavePreviewSessionFromShakeMenu());
        assertEquals(live.getId(), updater.getCurrentBundle().getId());
        BundleInfo restored = updater.getNextBundle();
        assertEquals(discarded ? null : update.getId(), restored == null ? null : restored.getId());
    }

    @Test
    public void previewQueueDoesNotLeakWhenExitCompletesDuringStart() throws Exception {
        checkExitCompletingDuringPreviewStart(false);
    }

    @Test
    public void restoredQueueInstalledAfterExitDuringStartIsRestored() throws Exception {
        checkExitCompletingDuringPreviewStart(true);
    }

    /** The preview exits while another start is past the queue capture; the exit's own queue is what counts then. */
    private void checkExitCompletingDuringPreviewStart(boolean liveQueue) throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo live = retainedBundle(updater, "live000001", "2.1.0");
        BundleInfo liveNext = retainedBundle(updater, "livenext01", "2.2.0");
        BundleInfo previewNext = retainedBundle(updater, "previewnxt", "2.4.0");
        CapacitorUpdaterPlugin plugin = previewPlugin(updater, retainedBundle(updater, "preview001", "2.3.0"));
        org.mockito.Mockito.doReturn(mock(com.getcapacitor.PluginConfig.class)).when(plugin).getConfig();
        assertTrue(updater.set(live));
        if (liveQueue) {
            assertTrue(updater.setNextBundle(liveNext.getId()));
        }
        PluginCall first = mock(PluginCall.class);
        plugin.startPreviewSession(first);
        verify(first).resolve();
        PluginCall next = mock(PluginCall.class);
        when(next.getString("id")).thenReturn(previewNext.getId());
        plugin.next(next);
        verify(next).resolve(any(com.getcapacitor.JSObject.class));

        PluginCall second = mock(PluginCall.class);
        when(second.getString("name")).thenAnswer((invocation) -> {
            assertTrue(plugin.leavePreviewSessionFromShakeMenu());
            assertFalse(plugin.previewSessionEnabled);
            if (liveQueue) {
                assertEquals(liveNext.getId(), updater.getNextBundle().getId());
                assertTrue(updater.set(liveNext));
                assertTrue(updater.clearNextBundleIfCurrent());
            }
            assertNull(updater.getNextBundle());
            return "second";
        });
        plugin.startPreviewSession(second);
        verify(second).resolve();
        assertTrue(plugin.previewSessionEnabled);
        assertTrue(plugin.leavePreviewSessionFromShakeMenu());
        if (liveQueue) {
            assertEquals(liveNext.getId(), updater.getNextBundle().getId());
        } else {
            assertNull(updater.getNextBundle());
        }
    }

    @Test
    public void failedResetPreservesReloadFloorDiscard() throws Exception {
        checkFailedResetPreservesReloadFloorDiscard(false);
    }

    @Test
    public void failedLastSuccessfulResetPreservesReloadFloorDiscard() throws Exception {
        checkFailedResetPreservesReloadFloorDiscard(true);
    }

    private void checkFailedResetPreservesReloadFloorDiscard(boolean toLastSuccessful) throws Exception {
        StatsCapturingUpdater updater = org.mockito.Mockito.spy(activationUpdater());
        BundleInfo live = retainedBundle(updater, "live000001", "2.1.0");
        BundleInfo fallback = retainedBundle(updater, "fallback01", "2.0.5");
        CapacitorUpdaterPlugin plugin = previewPlugin(updater, retainedBundle(updater, "preview001", "2.4.0"));
        org.mockito.Mockito.doNothing().when(plugin).restoreLiveBundleStateAfterFailedReload();
        assertTrue(updater.set(live));
        updater.prefs.edit().putString("pastVersion", fallback.getId()).commit();
        assertEquals(fallback.getId(), updater.getFallbackBundle().getId());
        assertTrue(updater.setNextBundle(retainedBundle(updater, "queued0001", "1.9.9").getId()));
        updater.builtinMinimum = true;
        PluginCall reload = mock(PluginCall.class);
        // The current bundle's reload succeeds; the overlapping reset's reload then fails.
        org.mockito.Mockito.doReturn(true).doReturn(false).when(plugin)._reload();
        org.mockito.Mockito.doAnswer((invocation) -> {
            Object captured = invocation.callRealMethod();
            plugin.reload(reload);
            assertNull(updater.getNextBundle());
            return captured;
        })
            .when(updater)
            .captureResetState();
        PluginCall reset = mock(PluginCall.class);
        when(reset.getBoolean("toLastSuccessful", false)).thenReturn(toLastSuccessful);
        when(reset.getBoolean("usePendingBundle", false)).thenReturn(false);
        plugin.reset(reset);
        verify(reload).resolve();
        verify(reset).reject("Reset failed");
        assertEquals(live.getId(), updater.getCurrentBundle().getId());
        assertEquals(fallback.getId(), updater.getFallbackBundle().getId());
        assertNull("Reset rollback restored a bundle discarded by reload", updater.getNextBundle());
    }

    @Test
    public void failedTransitionsKeepNewerQueueAndOtherwiseRestoreIt() throws Exception {
        List<String> mismatches = new ArrayList<>();
        for (String transition : List.of("reset", "fallback", "pending", "reload", "preview")) {
            for (String change : List.of("none", "next", "discard")) {
                String label = transition + "/" + change;
                StatsCapturingUpdater updater = activationUpdater();
                BundleInfo live = retainedBundle(updater, "live000001", "2.1.0");
                BundleInfo queued = retainedBundle(updater, "queued0001", "2.2.0");
                BundleInfo newer = retainedBundle(updater, "newer00001", "2.3.0");
                BundleInfo old = retainedBundle(updater, "old0000001", "1.9.9");
                CapacitorUpdaterPlugin plugin = previewPlugin(updater, retainedBundle(updater, "preview001", "2.4.0"));
                org.mockito.Mockito.doNothing().when(plugin).restoreLiveBundleStateAfterFailedReload();
                assertTrue(updater.set(live));
                updater.prefs
                    .edit()
                    .putString("pastVersion", retainedBundle(updater, "fallback01", "2.0.5").getId())
                    .commit();
                assertTrue(updater.setNextBundle(queued.getId()));
                updater.builtinMinimum = true;
                java.util.concurrent.atomic.AtomicBoolean changed = new java.util.concurrent.atomic.AtomicBoolean();
                org.mockito.stubbing.Answer<Boolean> reload = (invocation) -> {
                    if (!changed.compareAndSet(false, true)) {
                        return true;
                    }
                    if (change.equals("next")) {
                        PluginCall next = mock(PluginCall.class);
                        when(next.getString("id")).thenReturn(newer.getId());
                        plugin.next(next);
                        verify(next).resolve(any(com.getcapacitor.JSObject.class));
                    } else if (change.equals("discard")) {
                        assertTrue(updater.setNextBundle(old.getId()));
                        PluginCall discard = mock(PluginCall.class);
                        org.robolectric.util.ReflectionHelpers.setField(plugin, "previewSessionEnabled", false);
                        plugin.reload(discard);
                        verify(discard).resolve();
                        assertNull(label, updater.getNextBundle());
                    }
                    return false;
                };
                org.mockito.Mockito.doAnswer(reload).when(plugin)._reload();
                org.mockito.Mockito.doAnswer(reload).when(plugin).reloadWithoutWaitingForAppReady();
                PluginCall call = mock(PluginCall.class);
                when(call.getBoolean("toLastSuccessful", false)).thenReturn(transition.equals("fallback"));
                when(call.getBoolean("usePendingBundle", false)).thenReturn(transition.equals("pending"));
                if (transition.equals("preview")) {
                    assertTrue(updater.setPreviewFallbackBundle(live.getId()));
                    assertFalse(plugin.leavePreviewSessionFromShakeMenu());
                } else if (transition.equals("reload")) {
                    plugin.reload(call);
                    verify(call).reject("Reload failed after applying pending bundle: 2.2.0");
                } else {
                    plugin.reset(call);
                    verify(call).reject("Reset failed");
                }
                assertTrue(label, changed.get());
                assertEquals(label, live.getId(), updater.getCurrentBundle().getId());
                BundleInfo next = updater.getNextBundle();
                String expected = change.equals("none") ? queued.getId() : change.equals("next") ? newer.getId() : null;
                String actual = next == null ? null : next.getId();
                if (!java.util.Objects.equals(expected, actual)) {
                    mismatches.add(label + " expected " + expected + " but was " + actual);
                }
            }
        }
        assertEquals(List.of(), mismatches);
    }

    @Test
    public void embeddedSpacesCannotRaiseFloorVersion() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.versionBuild = "10.0.0";
        updater.builtinMinimum = true;
        for (String space : List.of("\u2003", "\u00a0", "\u202f")) {
            String version = "1" + space + "2.0.0";
            assertEquals(BigInteger.ONE, CapgoUpdater.parseCoreVersionComponents(version)[0]);
            assertEquals(-1, CapgoUpdater.compareCoreVersionStrings("10.1" + space + "2.0", "10.2.0"));
            assertThrows(CapgoUpdater.VersionBelowNativeException.class, () ->
                updater.download("https://example.com/a.zip", version, "", "abc")
            );
            BundleInfo old = retainedBundle(updater, "stored" + space.codePointAt(0), version);
            assertFalse(updater.set(old));
            assertTrue(updater.isUsingBuiltin());
        }
    }

    @Test
    public void floorRejectsWhitespaceAroundVersionDelimiters() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        int index = 0;
        for (String version : List.of(
            "1 .2.0",
            "1. 2.0",
            "1\u2003.2.0",
            "1.\u00a02.0",
            "1.2.0\u202f-rc",
            "1.2.0-\u2003rc",
            "\u00a01.2.0",
            "1.2.0\u202f",
            "1.2.0\u2003+build"
        )) {
            assertThrows(CapgoUpdater.VersionBelowNativeException.class, () ->
                updater.download("https://example.com/a.zip", version, "", "abc")
            );
            assertFalse(version, updater.set(retainedBundle(updater, "spaced000" + index++, version)));
            assertTrue(updater.isUsingBuiltin());
        }
    }

    /**
     * On Android {@code \\s} always matches every Unicode White_Space scalar (ICU), so v8's
     * {@code replaceAll("\\s", "")} already read "2.<NBSP>5.0" as 2.5.0 on devices. Only the JVM running this test
     * needs the flag to do the same.
     */
    @Test
    public void whitespaceAfterSeparatorKeepsAndroidRegexReading() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "2.1.0";
        java.util.regex.Pattern androidWhitespace = java.util.regex.Pattern.compile("\\s", java.util.regex.Pattern.UNICODE_CHARACTER_CLASS);
        int checked = 0;
        for (int c = 0; c <= Character.MAX_VALUE; c++) {
            String space = String.valueOf((char) c);
            if (!androidWhitespace.matcher(space).matches()) {
                continue;
            }
            checked++;
            for (String version : List.of("2." + space + "5.0", "2." + space + "0.9", "2.5." + space + "7")) {
                String base = androidWhitespace.matcher(version).replaceAll("");
                assertEquals(0, CapgoUpdater.compareCoreVersionStrings(version, base));
            }
            updater.requireVersionNotBelowBuiltin("2." + space + "5.0");
            assertThrows(CapgoUpdater.VersionBelowNativeException.class, () -> updater.requireVersionNotBelowBuiltin("2." + space + "0.9"));
        }
        assertEquals(25, checked);
    }

    /** v8 split the whole label on dots, so digits leading a dot-separated part after a hyphen still count. */
    @Test
    public void hyphenatedLabelsKeepV8Components() {
        String[][] labels = {
            { "2.0-1.5", "2.0.5" },
            { "2-1.5", "2.5.0" },
            { "2-1.5.7", "2.5.7" },
            { "2.0-rc.5", "2.0.5" },
            { "2.0-rc-1.5", "2.0.5" },
            { "2-rc.1.4", "2.1.4" },
            { "2.-1.5", "2.0.5" },
            { "2.0-1.5+7.9", "2.0.5" },
            { "2.0.1-beta.5", "2.0.1" },
            { "1.2.3-4", "1.2.3" },
            { "2.0-5", "2.0.0" },
            { "2-5", "2.0.0" }
        };
        for (String[] label : labels) {
            assertEquals(
                label[0],
                label[1],
                java.util.Arrays.stream(CapgoUpdater.parseCoreVersionComponents(label[0]))
                    .map(BigInteger::toString)
                    .collect(java.util.stream.Collectors.joining("."))
            );
        }
        assertNull(CapgoUpdater.parseCoreVersionComponents("-1.5"));
    }

    @Test
    public void hyphenatedNativeLabelKeepsV8Floor() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "2.0-1.5";
        assertThrows(CapgoUpdater.VersionBelowNativeException.class, () ->
            updater.runPreDownloadSecurityGates("https://example.com/a.zip", "2.0.3", null)
        );
        assertFalse(updater.set(retainedBundle(updater, "older00001", "2.0.3")));
        assertTrue(updater.isUsingBuiltin());
        updater.requireVersionNotBelowBuiltin("2.0.5");
        updater.versionBuild = "2-1.5";
        assertThrows(CapgoUpdater.VersionBelowNativeException.class, () -> updater.requireVersionNotBelowBuiltin("2.4.9"));
        updater.requireVersionNotBelowBuiltin("2.5.0");
    }

    @Test
    public void hyphenatedOfferKeepsV8Components() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "2.0.3";
        updater.requireVersionNotBelowBuiltin("2.0-rc.5");
        updater.requireVersionNotBelowBuiltin("2.0-1.5");
        assertThrows(CapgoUpdater.VersionBelowNativeException.class, () -> updater.requireVersionNotBelowBuiltin("2.0-rc.2"));
    }

    @Test
    public void leadingPlusCannotBypassFloor() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        for (String label : List.of("+1.2.0", "+1.2.0+build", "1.2.0+build")) {
            assertThrows(CapgoUpdater.VersionBelowNativeException.class, () -> updater.requireVersionNotBelowBuiltin(label));
        }
        updater.requireVersionNotBelowBuiltin("2.0.0+build");
        updater.requireVersionNotBelowBuiltin("+2.0.0");
    }

    @Test
    public void leadingPlusNativeVersionEnforcesFloor() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        for (String nativeVersion : List.of("+2.0.0", "+2.0.0+build", "2.0.0+build")) {
            updater.versionBuild = nativeVersion;
            assertThrows(CapgoUpdater.VersionBelowNativeException.class, () -> updater.requireVersionNotBelowBuiltin("1.9.9"));
            updater.requireVersionNotBelowBuiltin("2.0.0+build");
        }
    }

    @Test
    public void reloadDiscardsRejectedPendingBeforeRestart() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo live = retainedBundle(updater, "live000001", "2.1.0");
        assertTrue(updater.set(live));
        assertTrue(updater.setNextBundle(retainedBundle(updater, "queued0001", "1.9.9").getId()));
        updater.builtinMinimum = true;
        CapacitorUpdaterPlugin plugin = org.mockito.Mockito.spy(activationPlugin(updater));
        org.mockito.Mockito.doAnswer((invocation) -> {
            assertEquals(live.getId(), updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
            return true;
        })
            .when(plugin)
            ._reload();
        PluginCall call = mock(PluginCall.class);
        plugin.reload(call);
        verify(plugin)._reload();
        verify(call).resolve();
        verifyNoMoreInteractions(call);
        assertNull(updater.getNextBundle());
    }

    private CapacitorUpdaterPlugin previewPlugin(StatsCapturingUpdater updater, BundleInfo preview) throws Exception {
        updater.prefs
            .edit()
            .putString("CapacitorUpdater.previewSessions", new JSONObject().put(preview.getId(), new JSONObject()).toString())
            .commit();
        CapacitorUpdaterPlugin plugin = org.mockito.Mockito.spy(activationPlugin(updater));
        plugin.setBridge(mock(com.getcapacitor.Bridge.class));
        org.robolectric.util.ReflectionHelpers.setField(plugin, "prefs", updater.prefs);
        org.robolectric.util.ReflectionHelpers.setField(plugin, "editor", updater.editor);
        org.robolectric.util.ReflectionHelpers.setField(plugin, "allowPreview", true);
        org.mockito.Mockito.doReturn(true).when(plugin).reloadWithoutWaitingForAppReady();
        return plugin;
    }

    @Test
    public void rejectedSelectionPreservesStartingSavedPreviewFallback() throws Exception {
        checkOverlappingPreviewSelection(false);
    }

    @Test
    public void rejectedSelectionPreservesStartingShakePreviewFallback() throws Exception {
        checkOverlappingPreviewSelection(true);
    }

    private void checkOverlappingPreviewSelection(boolean menu) throws Exception {
        StatsCapturingUpdater updater = org.mockito.Mockito.spy(activationUpdater());
        updater.builtinMinimum = true;
        BundleInfo live = retainedBundle(updater, "live000001", "2.1.0");
        BundleInfo preview = retainedBundle(updater, "preview001", "2.3.0");
        BundleInfo old = retainedBundle(updater, "preview002", "1.9.9");
        assertTrue(updater.set(live));
        CapacitorUpdaterPlugin plugin = previewPlugin(updater, preview);
        updater.prefs
            .edit()
            .putString(
                "CapacitorUpdater.previewSessions",
                new JSONObject().put(preview.getId(), new JSONObject()).put(old.getId(), new JSONObject()).toString()
            )
            .commit();
        Object lock = org.robolectric.util.ReflectionHelpers.getField(plugin, "previewSelectionLock");
        java.util.concurrent.atomic.AtomicBoolean overlapped = new java.util.concurrent.atomic.AtomicBoolean();
        // The metadata lookup after the switch runs outside the lock, before activation.
        org.mockito.Mockito.doAnswer((invocation) -> {
            if (
                updater.getCurrentBundlePath().endsWith(preview.getId()) &&
                !Thread.holdsLock(lock) &&
                !plugin.previewSessionEnabled &&
                overlapped.compareAndSet(false, true)
            ) {
                assertEquals(preview.getId(), updater.getCurrentBundle().getId());
                assertEquals(live.getId(), updater.getPreviewFallbackBundle().getId());
                PluginCall rejected = mock(PluginCall.class);
                when(rejected.getString("id")).thenReturn(old.getId());
                plugin.setPreview(rejected);
                verify(rejected).reject("Preview " + old.getId() + " cannot be applied");
            }
            return invocation.callRealMethod();
        })
            .when(updater)
            .getBundleInfo(preview.getId());
        if (menu) {
            assertTrue(plugin.setPreviewFromShakeMenu(preview.getId()));
        } else {
            PluginCall call = mock(PluginCall.class);
            when(call.getString("id")).thenReturn(preview.getId());
            plugin.setPreview(call);
            verify(call).resolve();
        }
        assertTrue(overlapped.get());
        assertTrue(plugin.previewSessionEnabled);
        assertEquals(preview.getId(), updater.getCurrentBundle().getId());
        assertNotNull("Rejected selection cleared the starting preview fallback", updater.getPreviewFallbackBundle());
        assertEquals(live.getId(), updater.getPreviewFallbackBundle().getId());
    }

    @Test
    public void selectionAfterCompletedExitSavesRestoredLiveBundle() throws Exception {
        StatsCapturingUpdater updater = org.mockito.Mockito.spy(activationUpdater());
        BundleInfo live = retainedBundle(updater, "live000001", "2.1.0");
        BundleInfo first = retainedBundle(updater, "preview001", "2.2.0");
        BundleInfo second = retainedBundle(updater, "preview002", "2.3.0");
        CapacitorUpdaterPlugin plugin = previewPlugin(updater, first);
        org.mockito.Mockito.doReturn(mock(com.getcapacitor.PluginConfig.class)).when(plugin).getConfig();
        updater.prefs
            .edit()
            .putString(
                "CapacitorUpdater.previewSessions",
                new JSONObject().put(first.getId(), new JSONObject()).put(second.getId(), new JSONObject()).toString()
            )
            .commit();
        assertTrue(updater.set(live));
        PluginCall start = mock(PluginCall.class);
        plugin.startPreviewSession(start);
        verify(start).resolve();
        Object lock = org.robolectric.util.ReflectionHelpers.getField(plugin, "previewSelectionLock");
        java.util.concurrent.atomic.AtomicBoolean exited = new java.util.concurrent.atomic.AtomicBoolean();
        // Exit after the switch but before the first selection publishes its session.
        org.mockito.Mockito.doAnswer((invocation) -> {
            if (updater.getCurrentBundlePath().endsWith(first.getId()) && !Thread.holdsLock(lock) && exited.compareAndSet(false, true)) {
                assertTrue(plugin.leavePreviewSessionFromShakeMenu());
                assertFalse(plugin.previewSessionEnabled);
                assertNull(updater.getPreviewFallbackBundle());
                assertEquals(live.getId(), updater.getCurrentBundle().getId());
                assertTrue(plugin.setPreviewFromShakeMenu(second.getId()));
            }
            return invocation.callRealMethod();
        })
            .when(updater)
            .getBundleInfo(first.getId());
        PluginCall call = mock(PluginCall.class);
        when(call.getString("id")).thenReturn(first.getId());
        plugin.setPreview(call);
        verify(call).resolve();
        assertTrue(exited.get());
        assertEquals(second.getId(), updater.getCurrentBundle().getId());
        assertTrue(plugin.leavePreviewSessionFromShakeMenu());
        assertEquals(live.getId(), updater.getCurrentBundle().getId());
    }

    @Test
    public void completedPreviewSelectionReleasesFallbackForNextSession() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo preview = retainedBundle(updater, "preview001", "2.3.0");
        CapacitorUpdaterPlugin plugin = previewPlugin(updater, preview);
        org.mockito.Mockito.doReturn(mock(com.getcapacitor.PluginConfig.class)).when(plugin).getConfig();
        BundleInfo first = retainedBundle(updater, "live000001", "2.1.0");
        assertTrue(updater.set(first));
        PluginCall call = mock(PluginCall.class);
        when(call.getString("id")).thenReturn(preview.getId());
        plugin.setPreview(call);
        verify(call).resolve();
        assertTrue(plugin.leavePreviewSessionFromShakeMenu());
        assertFalse(plugin.previewSessionEnabled);
        assertEquals(first.getId(), updater.getCurrentBundle().getId());
        assertNull(updater.getPreviewFallbackBundle());

        BundleInfo second = retainedBundle(updater, "live000002", "2.2.0");
        assertTrue(updater.set(second));
        assertTrue(plugin.setPreviewFromShakeMenu(preview.getId()));
        assertTrue(plugin.leavePreviewSessionFromShakeMenu());
        assertEquals(second.getId(), updater.getCurrentBundle().getId());
    }

    @Test
    public void savedPreviewReplacesStaleFallbackAndLiveSettings() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo preview = retainedBundle(updater, "preview001", "2.3.0");
        CapacitorUpdaterPlugin plugin = previewPlugin(updater, preview);
        assertTrue(updater.setPreviewFallbackBundle(retainedBundle(updater, "stale00001", "2.0.0").getId()));
        assertTrue(updater.set(retainedBundle(updater, "live000001", "2.1.0")));
        assertTrue(updater.setNextBundle(retainedBundle(updater, "queued0001", "2.2.0").getId()));
        updater.appId = "live.app";
        updater.prefs
            .edit()
            .putString(CapacitorUpdaterPlugin.DEFAULT_CHANNEL_PREF_KEY, "live-channel")
            .putString("CapacitorUpdater.previewPreviousAppId", "old.app")
            .putString("CapacitorUpdater.previewPreviousDefaultChannel", "old-channel")
            .putString("CapacitorUpdater.previewPreviousNextBundle", "oldqueue01")
            .commit();
        PluginCall call = mock(PluginCall.class);
        when(call.getString("id")).thenReturn(preview.getId());
        plugin.setPreview(call);
        verify(call).resolve();
        assertTrue(plugin.previewSessionEnabled);
        assertEquals(preview.getId(), updater.getCurrentBundle().getId());
        assertEquals("live000001", updater.getPreviewFallbackBundle().getId());
        assertEquals("live.app", updater.prefs.getString("CapacitorUpdater.previewPreviousAppId", null));
        assertEquals("live-channel", updater.prefs.getString("CapacitorUpdater.previewPreviousDefaultChannel", null));
        assertEquals("queued0001", updater.prefs.getString("CapacitorUpdater.previewPreviousNextBundle", null));
    }

    @Test
    public void failedStartLocksFallbackSaveAndDoesNotOwnItAfterFailure() throws Exception {
        StatsCapturingUpdater updater = org.mockito.Mockito.spy(activationUpdater());
        updater.builtinMinimum = true;
        BundleInfo preview = retainedBundle(updater, "preview001", "1.9.9");
        CapacitorUpdaterPlugin plugin = previewPlugin(updater, preview);
        assertTrue(updater.set(retainedBundle(updater, "live000001", "2.1.0")));
        Object lock = org.robolectric.util.ReflectionHelpers.getField(plugin, "previewSelectionLock");
        org.mockito.Mockito.doAnswer((invocation) -> {
            assertTrue("Saving the fallback must exclude a concurrent selection", Thread.holdsLock(lock));
            return invocation.callRealMethod();
        })
            .when(updater)
            .setPreviewFallbackBundle("live000001");
        PluginCall start = mock(PluginCall.class);
        when(start.getString("name")).thenThrow(new IllegalStateException("interrupted start"));
        plugin.startPreviewSession(start);
        verify(updater).setPreviewFallbackBundle("live000001");
        assertFalse(plugin.previewSessionEnabled);
        assertFalse(plugin.setPreviewFromShakeMenu(preview.getId()));
        assertTrue(updater.stats.contains("version_below_native:1.9.9"));
        assertNull(updater.getPreviewFallbackBundle());
    }

    @Test
    public void rejectedSelectionPreservesFallbackDuringPreviewStart() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        BundleInfo live = retainedBundle(updater, "live000001", "2.1.0");
        BundleInfo old = retainedBundle(updater, "preview001", "1.9.9");
        assertTrue(updater.set(live));
        updater.prefs
            .edit()
            .putString("CapacitorUpdater.previewSessions", new JSONObject().put(old.getId(), new JSONObject()).toString())
            .commit();
        CapacitorUpdaterPlugin plugin = activationPlugin(updater);
        plugin.setBridge(mock(com.getcapacitor.Bridge.class));
        org.robolectric.util.ReflectionHelpers.setField(plugin, "prefs", updater.prefs);
        org.robolectric.util.ReflectionHelpers.setField(plugin, "editor", updater.editor);
        org.robolectric.util.ReflectionHelpers.setField(plugin, "allowPreview", true);
        PluginCall start = mock(PluginCall.class);
        // Metadata is read after the fallback is saved and before the session becomes active.
        when(start.getString("name")).thenAnswer((invocation) -> {
            assertFalse(plugin.previewSessionEnabled);
            assertEquals(live.getId(), updater.getPreviewFallbackBundle().getId());
            assertFalse(plugin.setPreviewFromShakeMenu(old.getId()));
            return "preview";
        });
        plugin.startPreviewSession(start);
        verify(start).getString("name");
        verify(start).resolve();
        assertTrue(plugin.previewSessionEnabled);
        assertNotNull("Failed selection released the starting session fallback", updater.getPreviewFallbackBundle());
        assertTrue(updater.stats.contains("version_below_native:1.9.9"));
        assertEquals(live.getId(), updater.getPreviewFallbackBundle().getId());
    }

    private void checkRejectedPreview(boolean menu, boolean active) throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        updater.builtinMinimum = true;
        BundleInfo live = retainedBundle(updater, "live000001", "2.1.0");
        BundleInfo old = retainedBundle(updater, "preview001", "1.9.9");
        assertTrue(updater.set(live));
        updater.prefs
            .edit()
            .putString("CapacitorUpdater.previewSessions", new JSONObject().put(old.getId(), new JSONObject()).toString())
            .commit();
        CapacitorUpdaterPlugin plugin = activationPlugin(updater);
        plugin.setBridge(mock(com.getcapacitor.Bridge.class));
        org.robolectric.util.ReflectionHelpers.setField(plugin, "prefs", updater.prefs);
        org.robolectric.util.ReflectionHelpers.setField(plugin, "editor", updater.editor);
        org.robolectric.util.ReflectionHelpers.setField(plugin, "allowPreview", true);
        if (active) {
            assertTrue(updater.setPreviewFallbackBundle(live.getId()));
            assertTrue(updater.set(retainedBundle(updater, "active0001", "2.2.0")));
            plugin.previewSessionEnabled = true;
            updater.previewSession = true;
        }
        String current = updater.getCurrentBundle().getId();
        if (menu) {
            assertFalse(plugin.setPreviewFromShakeMenu(old.getId()));
        } else {
            PluginCall call = mock(PluginCall.class);
            when(call.getString("id")).thenReturn(old.getId());
            plugin.setPreview(call);
            verify(call).reject("Preview " + old.getId() + " cannot be applied");
        }
        assertTrue(updater.stats.contains("version_below_native:1.9.9"));
        assertEquals(current, updater.getCurrentBundle().getId());
        assertEquals(active, plugin.previewSessionEnabled.booleanValue());
        assertEquals(active, updater.previewSession);
        if (active) {
            assertEquals(live.getId(), updater.getPreviewFallbackBundle().getId());
        } else {
            assertNull(updater.getPreviewFallbackBundle());
            assertTrue(updater.set(retainedBundle(updater, "newlive001", "2.3.0")));
            assertTrue(updater.delete(live.getId(), true, false));
        }
    }

    @Test
    public void rejectedSavedPreviewReleasesFallback() throws Exception {
        checkRejectedPreview(false, false);
    }

    @Test
    public void rejectedShakePreviewReleasesFallback() throws Exception {
        checkRejectedPreview(true, false);
    }

    @Test
    public void rejectedPreviewKeepsActiveSessionFallback() throws Exception {
        checkRejectedPreview(false, true);
        checkRejectedPreview(true, true);
    }

    @Test
    public void queuedBelowMinimumNeverActivates() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo old = retainedBundle(updater, "retained01", "1.9.9");
        updater.builtinMinimum = true;
        assertTrue(updater.setNextBundle(old.getId()));
        assertFalse(updater.setQueuedBundle(updater.getNextBundle()));
        assertTrue(updater.isUsingBuiltin());
        assertEquals(old.getId(), updater.getNextBundle().getId());
    }

    @Test
    public void manualActivationPreservesQueueOnFloorRejection() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo old = retainedBundle(updater, "retained01", "1.9.9");
        BundleInfo newer = retainedBundle(updater, "queued0001", "2.1.0");
        assertTrue(updater.setNextBundle(old.getId()));
        updater.builtinMinimum = true;
        assertFalse(updater.set(old));
        assertEquals(old.getId(), updater.getNextBundle().getId());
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
        assertEquals("retained01", updater.getNextBundle().getId());
        assertEquals(live.getId(), updater.getCurrentBundle().getId());
    }

    @Test
    public void reloadRestartsCurrentAndDiscardsBelowFloorPending() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo old = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.setNextBundle(old.getId()));
        updater.builtinMinimum = true;
        List<String> reloaded = new ArrayList<>();
        CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
            @Override
            protected boolean _reload() {
                reloaded.add(updater.getCurrentBundle().getId());
                return true;
            }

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
        verify(call).resolve();
        verifyNoMoreInteractions(call);
        assertEquals(List.of(BundleInfo.ID_BUILTIN), reloaded);
        assertNull(updater.getNextBundle());
        assertFalse(updater.setQueuedBundle(old));
        assertNull(updater.getNextBundle());
        assertTrue(updater.isUsingBuiltin());
    }

    @Test
    public void publicSetReportsBelowNativeAndPreservesQueue() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo old = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.setNextBundle(old.getId()));
        updater.builtinMinimum = true;
        CapacitorUpdaterPlugin plugin = activationPlugin(updater);
        PluginCall call = mock(PluginCall.class);
        when(call.getString("id")).thenReturn(old.getId());
        plugin.set(call);

        assertTrue(updater.isUsingBuiltin());
        assertEquals(old.getId(), updater.getNextBundle().getId());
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
