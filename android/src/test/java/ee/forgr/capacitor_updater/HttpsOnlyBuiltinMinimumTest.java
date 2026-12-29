package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import androidx.appcompat.app.AppCompatActivity;
import com.getcapacitor.Bridge;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginConfig;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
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
import org.mockito.MockedStatic;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** httpsOnly download gates and builtinMinimum download and activation gates. */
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
        final List<String> startupEvents = new ArrayList<>();

        StatsCapturingUpdater() {
            super(mock(Logger.class));
            // Stats are captured by the overrides below; a configured URL lets the floor queue its stat.
            this.statsUrl = "https://stats.example.invalid";
        }

        @Override
        boolean enqueueStats(String action, String versionName, String oldVersionName, Map<String, String> metadata, Runnable onSent) {
            if (!canQueueStats()) return false;
            sendStats(action, versionName);
            return true;
        }

        @Override
        public void sendStats(final String action, final String versionName) {
            this.stats.add(action + ":" + versionName);
            this.startupEvents.add(action + ":" + versionName);
        }

        @Override
        public void sendStats(
            final String action,
            final String versionName,
            final String oldVersionName,
            final Map<String, String> metadata
        ) {
            if ("app_launch_start".equals(action)) {
                this.startupEvents.add(action + ":" + versionName);
            }
        }
    }

    // --- defaults ---

    @Test
    public void defaultsAreHttpsOnlyOnAndBuiltinMinimumOn() throws Exception {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        assertTrue(updater.httpsOnly);
        assertTrue(updater.builtinMinimum);
        assertTrue(DownloadService.httpsOnly);
        updater.versionBuild = "2.0.0";
        updater.runPreDownloadSecurityGates("https://example.com/a.zip", "2.0.0", null);
        assertThrows(IOException.class, () -> updater.runPreDownloadSecurityGates("https://example.com/a.zip", "1.0.0", null));
        assertThrows(IOException.class, () -> updater.runPreDownloadSecurityGates("http://example.com/a.zip", "3.0.0", null));
        assertEquals(List.of("version_below_native:1.0.0"), updater.stats);
    }

    // --- builtinMinimum ---

    /** PluginConfig mock that behaves like the real one: configured keys win, unset keys return the caller default. */
    private static PluginConfig pluginConfig(final Map<String, Boolean> values) {
        final PluginConfig config = mock(PluginConfig.class);
        when(config.getBoolean(anyString(), anyBoolean())).thenAnswer((invocation) -> {
            final String key = invocation.getArgument(0);
            final Boolean configured = values.get(key);
            return configured != null ? configured : invocation.getArgument(1);
        });
        return config;
    }

    /**
     * Preview container apps (allowPreview, like the Capgo app) load other apps' bundles, so the floor defaults off
     * for them: a container at native 28.0.0 must accept a customer's 1.3.290 preview. An explicit value wins.
     */
    @Test
    public void builtinMinimumDefaultsOffForPreviewContainerApps() throws Exception {
        final PluginConfig unset = pluginConfig(Map.of());
        assertTrue(CapacitorUpdaterPlugin.builtinMinimumFromConfig(unset, false));
        assertFalse(CapacitorUpdaterPlugin.builtinMinimumFromConfig(unset, true));
        assertTrue(CapacitorUpdaterPlugin.builtinMinimumFromConfig(pluginConfig(Map.of("builtinMinimum", true)), true));
        assertFalse(CapacitorUpdaterPlugin.builtinMinimumFromConfig(pluginConfig(Map.of("builtinMinimum", false)), false));

        final StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.versionBuild = "28.0.0";
        updater.builtinMinimum = CapacitorUpdaterPlugin.builtinMinimumFromConfig(unset, true);
        updater.runPreDownloadSecurityGates("https://example.com/preview.zip", "1.3.290", null);
        updater.runPreDownloadSecurityGates("https://example.com/preview.zip", "1.3.299", null);
        updater.requireVersionNotBelowBuiltin("1.3.290");
        assertTrue(updater.stats.isEmpty());

        // A regular app on the same native version still refuses the old bundle.
        updater.builtinMinimum = CapacitorUpdaterPlugin.builtinMinimumFromConfig(unset, false);
        final IOException error = assertThrows(IOException.class, () ->
            updater.runPreDownloadSecurityGates("https://example.com/preview.zip", "1.3.290", null)
        );
        assertEquals("Bundle version 1.3.290 is below native version 28.0.0 (builtinMinimum)", error.getMessage());
    }

    /** A native upgrade during preview must not let leaving preview reactivate a fallback below the new floor. */
    @Test
    public void previewFallbackBelowNativeFloorIsNotReactivated() {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.versionBuild = "2.0.0";
        CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
        plugin.implementation = updater;
        assertFalse(plugin.fallbackMeetsVersionFloor(new BundleInfo("fallback01", "1.9.9", BundleStatus.SUCCESS, new Date(), "c")));
        assertTrue(plugin.fallbackMeetsVersionFloor(new BundleInfo("fallback02", "2.0.0", BundleStatus.SUCCESS, new Date(), "c")));
        assertTrue(
            plugin.fallbackMeetsVersionFloor(
                new BundleInfo(BundleInfo.ID_BUILTIN, "builtin", BundleStatus.SUCCESS, BundleInfo.DOWNLOADED_BUILTIN, "builtin")
            )
        );
        updater.builtinMinimum = false;
        assertTrue(plugin.fallbackMeetsVersionFloor(new BundleInfo("fallback01", "1.9.9", BundleStatus.SUCCESS, new Date(), "c")));
    }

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
    public void builtinMinimumRejectsLower() {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "1.2.3";
        IOException error = assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.2.2"));
        assertEquals("Bundle version 1.2.2 is below native version 1.2.3 (builtinMinimum)", error.getMessage());
        assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("0.9.0"));
        assertEquals(List.of("version_below_native:1.2.2", "version_below_native:0.9.0"), updater.stats);
    }

    /** A rejection whose stat is dropped must not suppress the first report once stats can be queued. */
    @Test
    public void builtinMinimumReportsRejectionDroppedByPreviewOrMissingStatsUrl() {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.versionBuild = "2.0.0";
        updater.previewSession = true;
        assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.9.9"));
        assertTrue(updater.stats.isEmpty());
        updater.previewSession = false;
        assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.9.9"));
        assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.9.9"));
        assertEquals(List.of("version_below_native:1.9.9"), updater.stats);

        StatsCapturingUpdater withoutStatsUrl = new StatsCapturingUpdater();
        withoutStatsUrl.versionBuild = "2.0.0";
        withoutStatsUrl.statsUrl = "";
        assertThrows(IOException.class, () -> withoutStatsUrl.requireVersionNotBelowBuiltin("1.9.9"));
        assertTrue(withoutStatsUrl.stats.isEmpty());
        withoutStatsUrl.statsUrl = "https://stats.example.invalid";
        assertThrows(IOException.class, () -> withoutStatsUrl.requireVersionNotBelowBuiltin("1.9.9"));
        assertEquals(List.of("version_below_native:1.9.9"), withoutStatsUrl.stats);
    }

    @Test
    public void builtinMinimumRejectsBundleBelowNativeByMajor() throws Exception {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "2.0.0";
        IOException error = assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.9223372036854775808.0"));
        assertEquals("Bundle version 1.9223372036854775808.0 is below native version 2.0.0 (builtinMinimum)", error.getMessage());
    }

    /** Later version components use ASCII digits only, matching iOS compareNumericCore. */
    @Test
    public void builtinMinimumFloorIgnoresNonAsciiDigitsInLaterComponents() throws Exception {
        assertNull(CapgoUpdater.parseCoreVersionComponents("\uFF11.0.0"));
        BigInteger[] fullwidthMinor = CapgoUpdater.parseCoreVersionComponents("1.\uFF12.0");
        assertEquals(BigInteger.ONE, fullwidthMinor[0]);
        assertEquals(BigInteger.ZERO, fullwidthMinor[1]);
        assertEquals(BigInteger.ZERO, fullwidthMinor[2]);
        assertTrue(CapgoUpdater.compareCoreVersionStrings("1.\uFF12.0", "1.2.0") < 0);
        assertEquals(0, CapgoUpdater.compareCoreVersionStrings("1.2\uFF10.0", "1.2.0"));

        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "1.10.0";
        assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.\uFF11\uFF10.0"));
        assertEquals(List.of("version_below_native:1.\uFF11\uFF10.0"), updater.stats);

        StatsCapturingUpdater equal = new StatsCapturingUpdater();
        equal.builtinMinimum = true;
        equal.versionBuild = "1.10.0";
        equal.requireVersionNotBelowBuiltin("1.10.0");
        assertTrue(equal.stats.isEmpty());
    }

    /** Same numeric-core reading as iOS: the prerelease never supplies a patch, extra components are ignored. */
    @Test
    public void builtinMinimumReadsPrereleaseAndFourComponentVersionsLikeIos() throws Exception {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "1.2.5";
        assertThrows("1.2-rc.7 is core 1.2.0, below 1.2.5", IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.2-rc.7"));
        updater.requireVersionNotBelowBuiltin("1.2.5-rc.7");
        updater.versionBuild = "2.0.0.4";
        assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.9.9"));
        updater.requireVersionNotBelowBuiltin("2.0.0");
        // Whitespace is dropped before the digit check, like iOS: padded and plain versions decide the same way.
        for (final String nativeVersion : new String[] { "2.0.0", " 2.0.0" }) {
            updater.versionBuild = nativeVersion;
            assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.9.9"));
            assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin(" 1.9.9"));
            updater.requireVersionNotBelowBuiltin("2.0.0");
            updater.requireVersionNotBelowBuiltin(" 2.0.0");
        }
    }

    @Test
    public void whitespaceBetweenDigitsDoesNotJoinAndCannotBypassFloor() throws Exception {
        final String[] separators = {
            " ",
            "\t",
            "\n",
            "\r\n",
            "\u000B",
            "\f",
            "\u0085",
            "\u00A0",
            "\u1680",
            "\u2000",
            "\u2003",
            "\u200A",
            "\u2028",
            "\u2029",
            "\u202F",
            "\u205F",
            "\u3000",
            " \u2003 "
        };
        for (final String ws : separators) {
            final String majorSplit = "1" + ws + "2.0.0";
            final BigInteger[] majorParts = CapgoUpdater.parseCoreVersionComponents(majorSplit);
            assertEquals(majorSplit, BigInteger.ONE, majorParts[0]);
            assertEquals(majorSplit, BigInteger.ZERO, majorParts[1]);
            assertEquals(majorSplit, BigInteger.ZERO, majorParts[2]);
            assertTrue(majorSplit, CapgoUpdater.compareCoreVersionStrings(majorSplit, "2.0.0") < 0);
            assertTrue(majorSplit, CapgoUpdater.compareCoreVersionStrings(majorSplit, "10.0.0") < 0);
            assertEquals(majorSplit, 0, CapgoUpdater.compareCoreVersionStrings(majorSplit, "1.0.0"));

            final String minorSplit = "10.1" + ws + "2.0";
            final BigInteger[] minorParts = CapgoUpdater.parseCoreVersionComponents(minorSplit);
            assertEquals(minorSplit, BigInteger.TEN, minorParts[0]);
            assertEquals(minorSplit, BigInteger.ONE, minorParts[1]);
            assertEquals(minorSplit, BigInteger.ZERO, minorParts[2]);
            assertTrue(minorSplit, CapgoUpdater.compareCoreVersionStrings(minorSplit, "10.2.0") < 0);

            final String patchSplit = "1.2.3" + ws + "4";
            final BigInteger[] patchParts = CapgoUpdater.parseCoreVersionComponents(patchSplit);
            assertEquals(patchSplit, BigInteger.ONE, patchParts[0]);
            assertEquals(patchSplit, BigInteger.valueOf(2), patchParts[1]);
            assertEquals(patchSplit, BigInteger.valueOf(3), patchParts[2]);
            assertTrue(patchSplit, CapgoUpdater.compareCoreVersionStrings(patchSplit, "1.2.4") < 0);
        }

        final String[] enforcedVersions = { "1\u20032.0.0", "1\u00A02.0.0", "1\t2.0.0", "1 2.0.0" };
        for (final String nativeFloor : new String[] { "2.0.0", "10.0.0" }) {
            final StatsCapturingUpdater updater = activationUpdater();
            updater.versionBuild = nativeFloor;
            updater.builtinMinimum = true;
            for (int i = 0; i < enforcedVersions.length; i++) {
                final String version = enforcedVersions[i];
                assertThrows(version, IOException.class, () -> updater.requireVersionNotBelowBuiltin(version));
                assertThrows(version, IOException.class, () -> updater.download("https://example.com/a.zip", version, "", "abc"));
                final BundleInfo stored = retainedBundle(updater, "wsfloor" + i, version);
                assertFalse(version, updater.set(stored));
                assertTrue(version, updater.getCurrentBundle().isBuiltin());
            }
        }
    }

    @Test
    public void leadingTrailingDelimiterWhitespaceControlCharsAndNormalSemver() throws Exception {
        final BigInteger[] expected199 = { BigInteger.ONE, BigInteger.valueOf(9), BigInteger.valueOf(9) };
        final String[] belowTwo = {
            " 1.9.9",
            "\t1.9.9\n",
            "\u00A01.9.9",
            "\u20031.9.9\u202F",
            "1.9.9\u2003+build",
            "1.9.9\u202F-rc.1",
            "1.9.9-\u2003rc.1"
        };
        final StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.builtinMinimum = true;
        updater.versionBuild = "2.0.0";
        for (final String version : belowTwo) {
            final BigInteger[] parts = CapgoUpdater.parseCoreVersionComponents(version);
            assertEquals(version, expected199[0], parts[0]);
            assertEquals(version, expected199[1], parts[1]);
            assertEquals(version, expected199[2], parts[2]);
            assertThrows(version, IOException.class, () -> updater.requireVersionNotBelowBuiltin(version));
        }

        for (final String version : new String[] { "2.0.0 ", "2.0.0\u2003" }) {
            final BigInteger[] parts = CapgoUpdater.parseCoreVersionComponents(version);
            assertEquals(version, BigInteger.valueOf(2), parts[0]);
            assertEquals(version, BigInteger.ZERO, parts[1]);
            assertEquals(version, BigInteger.ZERO, parts[2]);
            updater.requireVersionNotBelowBuiltin(version);
        }

        for (final String version : new String[] { "1 .2.0", "1. 2.0", "1\u2003.2.0", "1.\u00A02.0" }) {
            final BigInteger[] parts = CapgoUpdater.parseCoreVersionComponents(version);
            assertEquals(version, BigInteger.ONE, parts[0]);
            assertEquals(version, BigInteger.valueOf(2), parts[1]);
            assertEquals(version, BigInteger.ZERO, parts[2]);
        }

        final BigInteger[] nextLineParts = CapgoUpdater.parseCoreVersionComponents("2.\u00851.0");
        assertEquals(BigInteger.valueOf(2), nextLineParts[0]);
        assertEquals(BigInteger.ONE, nextLineParts[1]);
        assertEquals(BigInteger.ZERO, nextLineParts[2]);

        final BigInteger[] controlParts = CapgoUpdater.parseCoreVersionComponents("2.\u001C1.0");
        assertEquals(BigInteger.valueOf(2), controlParts[0]);
        assertEquals(BigInteger.ZERO, controlParts[1]);
        assertEquals(BigInteger.ZERO, controlParts[2]);
        assertTrue(CapgoUpdater.compareCoreVersionStrings("2.\u001C1.0", "2.1.0") < 0);

        for (final String blank : new String[] { "   ", "\u2003\u00A0", "\t\n" }) {
            assertNull(blank, CapgoUpdater.parseCoreVersionComponents(blank));
        }

        assertEquals(0, CapgoUpdater.compareCoreVersionStrings("1.2.3", "1.2.3"));
        assertEquals(0, CapgoUpdater.compareCoreVersionStrings("2.0.0", "2.0.0-beta.1"));
        assertEquals(0, CapgoUpdater.compareCoreVersionStrings("1.2.3+build.42", "1.2.3"));
        assertTrue(CapgoUpdater.compareCoreVersionStrings("10.20.30", "2.0.0") > 0);
        assertTrue(CapgoUpdater.compareCoreVersionStrings("1.2.3", "10.20.30") < 0);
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

    /** Recreates the updater from persisted state, without carrying an earlier instance's policy decisions. */
    private StatsCapturingUpdater restoredUpdater(final StatsCapturingUpdater previous) {
        StatsCapturingUpdater restored = new StatsCapturingUpdater();
        restored.documentsDir = previous.documentsDir;
        restored.CAP_SERVER_PATH = previous.CAP_SERVER_PATH;
        restored.prefs = previous.prefs;
        restored.editor = restored.prefs.edit();
        restored.statsUrl = "https://stats.example.invalid";
        restored.versionBuild = "2.0.0";
        return restored;
    }

    /** Uses the same final startup transition as load(), including preview restoration and launch reporting. */
    private CapacitorUpdaterPlugin startupPlugin(final StatsCapturingUpdater updater) throws ReflectiveOperationException {
        CapacitorUpdaterPlugin plugin = spy(new CapacitorUpdaterPlugin());
        plugin.implementation = updater;
        plugin.setLoggerForTesting(mock(Logger.class));
        plugin.setCurrentBuildVersionForTesting("new-native-build");
        for (String name : List.of("prefs", "editor")) {
            Field field = CapacitorUpdaterPlugin.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(plugin, "prefs".equals(name) ? updater.prefs : updater.editor);
        }
        return plugin;
    }

    /** Startup floor recovery reports the reset but, unlike an explicit reset, leaves unrelated downloads running. */
    @Test
    public void startupFloorRecoveryKeepsDownloadsRunning() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        updater.appContext = RuntimeEnvironment.getApplication();
        BundleInfo retained = retainedBundle(updater, "retained02", "1.9.9");
        updater.editor
            .putString(updater.CAP_SERVER_PATH, CapgoUpdater.resolveBundleDirectory(updater.documentsDir, retained.getId()).getPath())
            .commit();

        try (MockedStatic<DownloadWorkerManager> workers = mockStatic(DownloadWorkerManager.class)) {
            updater.enforceStartupVersionFloor();
            workers.verify(() -> DownloadWorkerManager.cancelAllDownloads(any()), never());
        }
        assertTrue(updater.getCurrentBundle().isBuiltin());
        assertTrue(updater.stats.toString(), updater.stats.contains("version_below_native:1.9.9"));
    }

    /** An OTA retained by resetWhenUpdate:false cannot boot below an upgraded native version. */
    @Test
    public void startupRejectsOlderRestoredBundleAndRetainsItsFiles() throws Exception {
        StatsCapturingUpdater previous = activationUpdater();
        BundleInfo retained = retainedBundle(previous, "retained01", "1.9.9");
        previous.editor
            .putString(previous.CAP_SERVER_PATH, CapgoUpdater.resolveBundleDirectory(previous.documentsDir, retained.getId()).getPath())
            .commit();
        previous.editor.putString("pastVersion", retained.getId()).commit();
        BundleInfo queued = retainedBundle(previous, "queued0001", "2.2.0");
        assertTrue(previous.setNextBundle(queued.getId()));
        previous.editor.putString("LatestNativeBuildVersion", "old-native-build").commit();
        String metadata = previous.prefs.getString(retained.getId() + "_info", "");
        StatsCapturingUpdater restored = restoredUpdater(previous);

        startupPlugin(restored).resetStartupBundleAndReportAppLaunchStartForTesting(false, true);

        assertTrue(restored.getCurrentBundle().isBuiltin());
        assertTrue(restored.getFallbackBundle().isBuiltin());
        // A distinct compatible queued update survives the fallback; only the rejected bundle leaves the queue.
        assertEquals(queued.getId(), restored.getNextBundle().getId());
        assertTrue(restored.bundleExists(retained.getId()));
        assertEquals(metadata, restored.prefs.getString(retained.getId() + "_info", ""));
        assertEquals(List.of("version_below_native:1.9.9"), restored.stats);
        assertEquals(List.of("version_below_native:1.9.9", "app_launch_start:2.0.0"), restored.startupEvents);
        StatsCapturingUpdater reopened = restoredUpdater(restored);
        assertTrue(reopened.getCurrentBundle().isBuiltin());
        assertEquals(queued.getId(), reopened.getNextBundle().getId());
    }

    /** The rejected startup bundle never stays queued after the floor falls back to builtin. */
    @Test
    public void startupRejectsOlderRestoredBundleAndClearsItFromTheQueue() throws Exception {
        StatsCapturingUpdater previous = activationUpdater();
        BundleInfo retained = retainedBundle(previous, "retained01", "1.9.9");
        // Queue it before it becomes current: setNextBundle() stores nothing for the bundle that is already current.
        assertTrue(previous.setNextBundle(retained.getId()));
        assertEquals(retained.getId(), previous.getNextBundle().getId());
        previous.editor
            .putString(previous.CAP_SERVER_PATH, CapgoUpdater.resolveBundleDirectory(previous.documentsDir, retained.getId()).getPath())
            .commit();
        previous.editor.putString("LatestNativeBuildVersion", "old-native-build").commit();
        StatsCapturingUpdater restored = restoredUpdater(previous);

        startupPlugin(restored).resetStartupBundleAndReportAppLaunchStartForTesting(false, true);

        assertTrue(restored.getCurrentBundle().isBuiltin());
        assertNull(restored.getNextBundle());
        assertTrue(restored.bundleExists(retained.getId()));
    }

    /** Compatible and unversioned restored bundles retain their startup state when native resets are disabled. */
    @Test
    public void startupKeepsCompatibleOrUnparseableRestoredBundles() throws Exception {
        for (String version : List.of("2.0.0", "2.1.0", "development")) {
            StatsCapturingUpdater previous = activationUpdater();
            BundleInfo retained = retainedBundle(previous, "retained01", version);
            previous.editor
                .putString(previous.CAP_SERVER_PATH, CapgoUpdater.resolveBundleDirectory(previous.documentsDir, retained.getId()).getPath())
                .commit();
            previous.editor.putString("pastVersion", retained.getId()).commit();
            BundleInfo queued = retainedBundle(previous, "queued0001", "2.2.0");
            assertTrue(previous.setNextBundle(queued.getId()));
            previous.editor.putString("LatestNativeBuildVersion", "old-native-build").commit();
            StatsCapturingUpdater restored = restoredUpdater(previous);

            startupPlugin(restored).resetStartupBundleAndReportAppLaunchStartForTesting(false, true);

            assertEquals(retained.getId(), restored.getCurrentBundle().getId());
            assertEquals(retained.getId(), restored.getFallbackBundle().getId());
            assertEquals(queued.getId(), restored.getNextBundle().getId());
            assertTrue(restored.stats.isEmpty());
            assertEquals(List.of("app_launch_start:" + version), restored.startupEvents);
        }
    }

    /** Disabling the floor keeps an older stored bundle even across a native upgrade. */
    @Test
    public void startupHonorsBuiltinMinimumOptOut() throws Exception {
        StatsCapturingUpdater previous = activationUpdater();
        BundleInfo retained = retainedBundle(previous, "retained01", "1.9.9");
        previous.editor
            .putString(previous.CAP_SERVER_PATH, CapgoUpdater.resolveBundleDirectory(previous.documentsDir, retained.getId()).getPath())
            .commit();
        previous.editor.putString("pastVersion", retained.getId()).commit();
        BundleInfo queued = retainedBundle(previous, "queued0001", "2.2.0");
        assertTrue(previous.setNextBundle(queued.getId()));
        StatsCapturingUpdater restored = restoredUpdater(previous);
        restored.builtinMinimum = false;

        startupPlugin(restored).resetStartupBundleAndReportAppLaunchStartForTesting(false, true);

        assertEquals(retained.getId(), restored.getCurrentBundle().getId());
        assertEquals(retained.getId(), restored.getFallbackBundle().getId());
        assertEquals(queued.getId(), restored.getNextBundle().getId());
        assertTrue(restored.stats.isEmpty());
        assertEquals(List.of("app_launch_start:1.9.9"), restored.startupEvents);
    }

    /** A launch-intent preview restoration must pass the floor after selecting its final startup bundle. */
    @Test
    public void startupRejectsOlderPreviewFallbackRestoredByLaunchIntent() throws Exception {
        StatsCapturingUpdater previous = activationUpdater();
        BundleInfo current = retainedBundle(previous, "current001", "2.1.0");
        BundleInfo fallback = retainedBundle(previous, "retained01", "1.9.9");
        assertTrue(previous.set(current));
        previous.setPreviewFallbackBundle(fallback.getId());
        StatsCapturingUpdater restored = restoredUpdater(previous);
        CapacitorUpdaterPlugin plugin = startupPlugin(restored);
        Bridge bridge = mock(Bridge.class);
        AppCompatActivity activity = mock(AppCompatActivity.class);
        when(bridge.getActivity()).thenReturn(activity);
        when(activity.getIntent()).thenReturn(new Intent(Intent.ACTION_VIEW, Uri.parse("capgo://preview/bundle")));
        doReturn(bridge).when(plugin).getBridge();
        doReturn(null).when(plugin).getActivity();
        doReturn(mock(PluginConfig.class)).when(plugin).getConfig();
        plugin.previewSessionEnabled = true;

        plugin.resetStartupBundleAndReportAppLaunchStartForTesting(false, false);

        assertTrue(restored.getCurrentBundle().isBuiltin());
        assertTrue(restored.bundleExists(fallback.getId()));
        assertEquals(List.of("version_below_native:1.9.9"), restored.stats);
        assertEquals(List.of("version_below_native:1.9.9", "app_launch_start:2.0.0"), restored.startupEvents);
    }

    /** Repeated reloads explain the policy rejection without changing the queue or reporting duplicate stats. */
    @Test
    public void reloadReportsVersionFloorRejectionWithoutRepeatingStats() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.setNextBundle(retained.getId()));
        CapacitorUpdaterPlugin plugin = spy(new CapacitorUpdaterPlugin());
        plugin.implementation = updater;
        plugin.setLoggerForTesting(mock(Logger.class));
        doAnswer((invocation) -> {
            Runnable work = invocation.getArgument(0);
            work.run();
            return new Thread();
        })
            .when(plugin)
            .startNewThread(any(Runnable.class));
        PluginCall call = mock(PluginCall.class);

        plugin.reload(call);
        plugin.reload(call);

        verify(call, times(2)).reject(
            eq("Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum)"),
            eq("VERSION_BELOW_NATIVE"),
            any(IOException.class)
        );
        verify(plugin, never())._reload();
        assertTrue(updater.getCurrentBundle().isBuiltin());
        assertEquals(retained.getId(), updater.getNextBundle().getId());
        assertEquals(List.of("version_below_native:1.9.9"), updater.stats);
    }

    /** Manual set reports an incompatible existing bundle without reloading or mutating state. */
    @Test
    public void manualSetReportsVersionFloorRejectionWithoutRepeatingStats() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        CapacitorUpdaterPlugin plugin = spy(new CapacitorUpdaterPlugin());
        plugin.implementation = updater;
        plugin.setLoggerForTesting(mock(Logger.class));
        doAnswer((invocation) -> {
            Runnable work = invocation.getArgument(0);
            work.run();
            return new Thread();
        })
            .when(plugin)
            .startNewThread(any(Runnable.class));
        PluginCall call = mock(PluginCall.class);
        when(call.getString("id")).thenReturn(retained.getId());

        for (BundleStatus status : List.of(BundleStatus.SUCCESS, BundleStatus.ERROR)) {
            assertTrue(updater.saveBundleInfo(retained.getId(), retained.setStatus(status)));
            plugin.set(call);
            assertEquals(status, updater.getBundleInfo(retained.getId()).getStatus());
        }

        verify(call, times(2)).reject(
            eq("Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum)"),
            eq("VERSION_BELOW_NATIVE"),
            any(IOException.class)
        );
        verify(plugin, never())._reload();
        assertTrue(updater.getCurrentBundle().isBuiltin());
        assertEquals(List.of("version_below_native:1.9.9"), updater.stats);
    }

    /** Missing bundle files keep the missing-ID error even when old metadata contains a below-native version. */
    @Test
    public void manualSetReportsMissingBundleInsteadOfVersionFloor() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(new File(CapgoUpdater.resolveBundleDirectory(updater.documentsDir, retained.getId()), "index.html").delete());
        CapacitorUpdaterPlugin plugin = spy(new CapacitorUpdaterPlugin());
        plugin.implementation = updater;
        plugin.setLoggerForTesting(mock(Logger.class));
        doAnswer((invocation) -> {
            Runnable work = invocation.getArgument(0);
            work.run();
            return new Thread();
        })
            .when(plugin)
            .startNewThread(any(Runnable.class));
        PluginCall call = mock(PluginCall.class);
        when(call.getString("id")).thenReturn(retained.getId());

        plugin.set(call);

        verify(call).reject("Update failed, id " + retained.getId() + " does not exist.");
        verify(plugin, never())._reload();
        assertTrue(updater.getCurrentBundle().isBuiltin());
        assertEquals(List.of("set_fail:1.9.9"), updater.stats);
    }

    /** Suppressing consecutive telemetry never caches the policy decision or hides a changed native floor. */
    @Test
    public void versionFloorStatsFollowPolicyChanges() throws IOException {
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
        updater.versionBuild = "2.0.0";
        assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.9.9"));
        assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.9.9"));
        assertEquals(1, updater.stats.size());
        updater.versionBuild = "3.0.0";
        assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.9.9"));
        assertEquals(2, updater.stats.size());
        updater.builtinMinimum = false;
        updater.requireVersionNotBelowBuiltin("1.9.9");
        updater.builtinMinimum = true;
        assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.9.9"));
        assertEquals(3, updater.stats.size());
        updater.requireVersionNotBelowBuiltin("3.0.0");
        assertThrows(IOException.class, () -> updater.requireVersionNotBelowBuiltin("1.9.9"));
        assertEquals(4, updater.stats.size());
    }

    /** Rejecting manual activation leaves the running bundle, queued bundle, and queued metadata unchanged. */
    @Test
    public void manualSetRejectsRetainedOlderBundleWithoutChangingState() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo current = retainedBundle(updater, "current001", "3.0.0");
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.set(current));
        assertTrue(updater.setNextBundle(retained.getId()));
        String pendingInfo = updater.prefs.getString(retained.getId() + "_info", "");

        updater.autoReset("new-native-build", false);
        assertFalse(updater.set(retained.getId()));

        assertEquals(current.getId(), updater.getCurrentBundle().getId());
        assertEquals(retained.getId(), updater.getNextBundle().getId());
        assertEquals(pendingInfo, updater.prefs.getString(retained.getId() + "_info", ""));
        assertEquals(List.of("version_below_native:1.9.9"), updater.stats);
    }

    /** Both activation overloads still install compatible retained bundles. */
    @Test
    public void manualSetAcceptsEqualAndNewerStoredBundles() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo equal = retainedBundle(updater, "equal00001", "2.0.0");
        BundleInfo newer = retainedBundle(updater, "newer00001", "2.1.0");

        assertTrue(updater.set(equal));
        assertEquals(equal.getId(), updater.getCurrentBundle().getId());
        assertTrue(updater.set(newer.getId()));
        assertEquals(newer.getId(), updater.getCurrentBundle().getId());
    }

    /** Apps can deliberately allow native-version downgrades with builtinMinimum disabled. */
    @Test
    public void manualSetAllowsOlderBundleWhenBuiltinMinimumIsDisabled() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        updater.builtinMinimum = false;

        assertTrue(updater.set(retained));
        assertEquals(retained.getId(), updater.getCurrentBundle().getId());
        assertTrue(updater.stats.isEmpty());
    }

    /** A rejected pending bundle cannot prevent the user from clearing it by resetting to builtin. */
    @Test
    public void builtinResetRemainsAvailableAfterRejectingAnOlderBundle() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo current = retainedBundle(updater, "current001", "3.0.0");
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.set(current));
        assertTrue(updater.setNextBundle(retained.getId()));
        assertFalse(updater.set(retained));

        assertTrue(updater.set(BundleInfo.ID_BUILTIN));

        assertTrue(updater.getCurrentBundle().isBuiltin());
        assertNull(updater.getNextBundle());
    }

    /** Reload rejection preserves both the active bundle and the queued retained bundle. */
    @Test
    public void pendingReloadRejectsRetainedOlderBundleWithoutChangingState() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo current = retainedBundle(updater, "current001", "3.0.0");
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.set(current));
        assertTrue(updater.setNextBundle(retained.getId()));
        String pendingInfo = updater.prefs.getString(retained.getId() + "_info", "");

        updater.autoReset("new-native-build", false);
        assertFalse(updater.stagePendingReload(updater.getNextBundle()));

        assertEquals(current.getId(), updater.getCurrentBundle().getId());
        assertEquals(retained.getId(), updater.getNextBundle().getId());
        assertEquals(pendingInfo, updater.prefs.getString(retained.getId() + "_info", ""));
        assertEquals(List.of("version_below_native:1.9.9"), updater.stats);
    }

    /** Pending reload can stage bundles at or above the current native version. */
    @Test
    public void pendingReloadAcceptsEqualAndNewerStoredBundles() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo equal = retainedBundle(updater, "equal00001", "2.0.0");
        BundleInfo newer = retainedBundle(updater, "newer00001", "2.1.0");

        assertTrue(updater.stagePendingReload(equal));
        assertEquals(equal.getId(), updater.getCurrentBundle().getId());
        assertTrue(updater.stagePendingReload(newer));
        assertEquals(newer.getId(), updater.getCurrentBundle().getId());
    }

    /** The configured opt-out applies to pending reload as well as manual activation. */
    @Test
    public void pendingReloadAllowsOlderBundleWhenBuiltinMinimumIsDisabled() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        updater.builtinMinimum = false;

        assertTrue(updater.stagePendingReload(retained));
        assertEquals(retained.getId(), updater.getCurrentBundle().getId());
        assertTrue(updater.stats.isEmpty());
    }

    /** Recovery can restore a previously active preview fallback even when it predates the native version. */
    @Test
    public void previewFallbackRecoveryCanRestoreAnOlderStoredBundle() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");

        assertTrue(updater.stagePreviewFallbackReload(retained));
        assertEquals(retained.getId(), updater.getCurrentBundle().getId());
        assertTrue(updater.stats.isEmpty());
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
