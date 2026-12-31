package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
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
import android.content.SharedPreferences;
import android.net.Uri;
import androidx.appcompat.app.AppCompatActivity;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginConfig;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import org.mockito.AdditionalAnswers;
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
        final List<String> setNextEventIds = new ArrayList<>();

        @Override
        void notifyListeners(final String id, final Map<String, Object> res) {
            if ("setNext".equals(id) && res != null) {
                final Object bundleObj = res.get("bundle");
                if (bundleObj instanceof Map) {
                    final Object bundleId = ((Map<?, ?>) bundleObj).get("id");
                    if (bundleId != null) {
                        this.setNextEventIds.add(bundleId.toString());
                    }
                }
            }
        }

        StatsCapturingUpdater() {
            super(mock(Logger.class));
            this.builtinMinimum = true;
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
    public void defaultsAreHttpsOnlyOnAndBuiltinMinimumOff() throws Exception {
        CapgoUpdater defaults = new CapgoUpdater(mock(Logger.class));
        assertTrue(defaults.httpsOnly);
        assertFalse(defaults.builtinMinimum);
        StatsCapturingUpdater updater = new StatsCapturingUpdater();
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
     * The floor is opt-in on this release line. Preview container apps (allowPreview, like the Capgo app) load other
     * apps' bundles, so they rely on it staying off: a container at native 28.0.0 must accept a customer's 1.3.290 preview. An explicit value wins.
     */
    @Test
    public void builtinMinimumIsOptIn() throws Exception {
        final PluginConfig unset = pluginConfig(Map.of());
        assertFalse(CapacitorUpdaterPlugin.builtinMinimumFromConfig(unset, false));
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

        // An app that opted in on the same native version refuses the old bundle.
        updater.builtinMinimum = CapacitorUpdaterPlugin.builtinMinimumFromConfig(pluginConfig(Map.of("builtinMinimum", true)), false);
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

    /** Explicit reload rejects a below-floor pending bundle, clears it from the queue, and lets the next reload succeed. */
    @Test
    public void reloadRejectsBelowFloorBundleClearsQueueAndAllowsSubsequentReload() throws IOException {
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
        doReturn(true).when(plugin)._reload();
        doNothing().when(plugin).notifyListeners(anyString(), any(JSObject.class), anyBoolean());
        PluginCall firstCall = mock(PluginCall.class);
        PluginCall secondCall = mock(PluginCall.class);

        plugin.reload(firstCall);

        verify(firstCall).reject(
            eq("Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum)"),
            eq("VERSION_BELOW_NATIVE"),
            any(IOException.class)
        );
        verify(firstCall, never()).resolve();
        verify(plugin, never())._reload();
        assertTrue(updater.getCurrentBundle().isBuiltin());
        assertNull(updater.getNextBundle());
        assertTrue(updater.bundleExists(retained.getId()));
        assertEquals(BundleStatus.PENDING, updater.getBundleInfo(retained.getId()).getStatus());
        assertEquals(List.of("version_below_native:1.9.9"), updater.stats);

        plugin.reload(secondCall);

        verify(secondCall).resolve();
        verify(secondCall, never()).reject(anyString(), anyString(), any(Exception.class));
        verify(plugin, times(1))._reload();
        assertTrue(updater.getCurrentBundle().isBuiltin());
        assertNull(updater.getNextBundle());
        assertEquals(List.of("version_below_native:1.9.9"), updater.stats);
    }

    /** Clearing a below-floor queued bundle keeps the active bundle and preserves valid pending and builtin reloads. */
    @Test
    public void reloadBelowFloorClearPreservesActiveBundleValidPendingAndBuiltinReload() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo current = retainedBundle(updater, "current001", "2.1.0");
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        BundleInfo validNext = retainedBundle(updater, "valid00001", "2.2.0");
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
        doReturn(true).when(plugin)._reload();
        doNothing().when(plugin).notifyListeners(anyString(), any(JSObject.class), anyBoolean());

        assertTrue(updater.set(current));
        assertTrue(updater.setNextBundle(retained.getId()));

        PluginCall rejectCall = mock(PluginCall.class);
        plugin.reload(rejectCall);

        verify(rejectCall).reject(
            eq("Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum)"),
            eq("VERSION_BELOW_NATIVE"),
            any(IOException.class)
        );
        verify(plugin, never())._reload();
        assertEquals(current.getId(), updater.getCurrentBundle().getId());
        assertNull(updater.getNextBundle());

        PluginCall activeReloadCall = mock(PluginCall.class);
        plugin.reload(activeReloadCall);

        verify(activeReloadCall).resolve();
        verify(plugin, times(1))._reload();
        assertEquals(current.getId(), updater.getCurrentBundle().getId());
        assertNull(updater.getNextBundle());

        assertTrue(updater.setNextBundle(validNext.getId()));
        PluginCall validReloadCall = mock(PluginCall.class);
        plugin.reload(validReloadCall);

        verify(validReloadCall).resolve();
        verify(plugin, times(2))._reload();
        assertEquals(validNext.getId(), updater.getCurrentBundle().getId());
        assertNull(updater.getNextBundle());

        assertTrue(updater.setNextBundle(BundleInfo.ID_BUILTIN));
        PluginCall builtinReloadCall = mock(PluginCall.class);
        plugin.reload(builtinReloadCall);

        verify(builtinReloadCall).resolve();
        verify(plugin, times(3))._reload();
        assertTrue(updater.getCurrentBundle().isBuiltin());
        assertNull(updater.getNextBundle());
    }

    /** Reload must not evict a valid bundle queued after it reads the rejected bundle and before cleanup runs. */
    @Test
    public void reloadPreservesReplacementBundleQueuedBeforeFloorRejectionClear() throws IOException {
        StatsCapturingUpdater updater = spy(activationUpdater());
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        BundleInfo validNext = retainedBundle(updater, "valid00001", "2.2.0");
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
        doReturn(true).when(plugin)._reload();
        doNothing().when(plugin).notifyListeners(anyString(), any(JSObject.class), anyBoolean());

        doAnswer((invocation) -> {
            assertTrue(updater.setNextBundle(validNext.getId()));
            return invocation.callRealMethod();
        })
            .when(updater)
            .requireVersionNotBelowBuiltin(retained.getVersionName());

        PluginCall firstCall = mock(PluginCall.class);
        plugin.reload(firstCall);

        verify(firstCall).reject(
            eq("Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum)"),
            eq("VERSION_BELOW_NATIVE"),
            any(IOException.class)
        );
        verify(plugin, never())._reload();
        assertEquals(validNext.getId(), updater.getNextBundle().getId());

        PluginCall secondCall = mock(PluginCall.class);
        plugin.reload(secondCall);

        verify(secondCall).resolve();
        verify(plugin, times(1))._reload();
        assertEquals(validNext.getId(), updater.getCurrentBundle().getId());
        assertNull(updater.getNextBundle());
    }

    /** Reload reports when clearing a rejected bundle fails to commit and preserves the restored queue entry. */
    @Test
    public void reloadReportsFailedQueueClearWhenPreferenceCommitFails() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        assertTrue(updater.setNextBundle(retained.getId()));
        SharedPreferences realPrefs = updater.prefs;
        SharedPreferences prefsSpy = mock(SharedPreferences.class, AdditionalAnswers.delegatesTo(realPrefs));
        SharedPreferences.Editor failingEditor = mock(SharedPreferences.Editor.class);
        when(failingEditor.remove(anyString())).thenReturn(failingEditor);
        when(failingEditor.commit()).thenReturn(false);
        doReturn(failingEditor)
            .doAnswer((invocation) -> realPrefs.edit())
            .when(prefsSpy)
            .edit();
        updater.prefs = prefsSpy;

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
        doReturn(true).when(plugin)._reload();

        PluginCall call = mock(PluginCall.class);
        plugin.reload(call);

        verify(call).reject(
            eq("Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum); failed to clear pending bundle from queue"),
            eq("VERSION_BELOW_NATIVE"),
            any(IOException.class)
        );
        verify(plugin, never())._reload();
        assertEquals(retained.getId(), updater.getNextBundle().getId());
    }

    /** Rollback must not restore a below-floor bundle to an empty queue while preserving a queued replacement. */
    @Test
    public void rollbackDoesNotRestoreBelowFloorBundleToEmptyQueueWhilePreservingReplacement() throws IOException {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        BundleInfo validNext = retainedBundle(updater, "valid00001", "2.2.0");
        CapgoUpdater.ResetState state = new CapgoUpdater.ResetState("public", BundleInfo.ID_BUILTIN, retained.getId());

        updater.restoreResetStatePreservingNextBundle(state, retained.getId());
        assertNull(updater.getNextBundle());

        assertFalse(updater.setNextBundleIfEmpty(retained.getId()));
        assertNull(updater.getNextBundle());

        assertTrue(updater.setNextBundle(validNext.getId()));
        updater.restoreResetStatePreservingNextBundle(state, retained.getId());
        assertEquals(validNext.getId(), updater.getNextBundle().getId());
    }

    /** Failed reload staging must preserve a queue cleared after snapshot capture even if the snapshot held a below-floor bundle. */
    @Test
    public void failedReloadStagingPreservesClearedQueueWhenSnapshotHadBelowFloorBundle() throws IOException {
        StatsCapturingUpdater updater = spy(activationUpdater());
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        BundleInfo validNext = retainedBundle(updater, "valid00001", "2.2.0");
        assertTrue(updater.setNextBundle(validNext.getId()));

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

        doAnswer((invocation) -> {
            assertTrue(updater.setNextBundle(retained.getId()));
            return invocation.callRealMethod();
        })
            .when(updater)
            .captureResetState();
        doAnswer((invocation) -> {
            BundleInfo staged = invocation.getArgument(0);
            assertEquals(validNext.getId(), staged.getId());
            assertTrue(updater.ensureNextBundleClearedIfMatches(retained.getId()));
            return false;
        })
            .when(updater)
            .stagePendingReload(any(BundleInfo.class));

        PluginCall call = mock(PluginCall.class);
        plugin.reload(call);

        verify(call).reject(contains("Reload failed"));
        assertNull(updater.getNextBundle());
    }

    private CapacitorUpdaterPlugin previewPluginSpy(StatsCapturingUpdater updater) throws Exception {
        CapacitorUpdaterPlugin plugin = spy(new CapacitorUpdaterPlugin());
        plugin.implementation = updater;
        Field prefsField = CapacitorUpdaterPlugin.class.getDeclaredField("prefs");
        prefsField.setAccessible(true);
        prefsField.set(plugin, updater.prefs);
        Field allowPreviewField = CapacitorUpdaterPlugin.class.getDeclaredField("allowPreview");
        allowPreviewField.setAccessible(true);
        allowPreviewField.set(plugin, Boolean.TRUE);
        plugin.setLoggerForTesting(mock(Logger.class));
        doReturn(null).when(plugin).getActivity();
        doReturn(mock(PluginConfig.class)).when(plugin).getConfig();
        doAnswer((invocation) -> {
            Runnable work = invocation.getArgument(0);
            work.run();
            return new Thread();
        })
            .when(plugin)
            .startNewThread(any(Runnable.class));
        doReturn(true).when(plugin)._reload();
        doReturn(true).when(plugin).reloadWithoutWaitingForAppReady();
        doNothing().when(plugin).notifyListeners(anyString(), any(JSObject.class), anyBoolean());
        return plugin;
    }

    /** Preview exit must not revive a below-floor bundle cleared by reload or overwrite a bundle queued during preview. */
    @Test
    public void previewExitDoesNotReviveBelowFloorBundleClearedByReloadOrOverwriteQueuedReplacement() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        BundleInfo validA = retainedBundle(updater, "valid00001", "2.2.0");
        BundleInfo validB = retainedBundle(updater, "valid00002", "2.3.0");
        BundleInfo validC = retainedBundle(updater, "valid00003", "2.4.0");

        CapacitorUpdaterPlugin plugin = previewPluginSpy(updater);

        Method beginPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("beginPreviewFallbackEntry", SharedPreferences.Editor.class);
        beginPreview.setAccessible(true);
        Method preparePreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("preparePreviewFallbackIfNeeded");
        preparePreview.setAccessible(true);
        Method activatePreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("activatePreviewSessionState");
        activatePreview.setAccessible(true);
        Method clearDisabled = CapacitorUpdaterPlugin.class.getDeclaredMethod("clearPreviewSessionBecauseDisabled");
        clearDisabled.setAccessible(true);
        Method endPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("endPreviewSession", boolean.class);
        endPreview.setAccessible(true);

        // (A) Startup race: preview snapshots below-floor bundle before previewSessionEnabled turns true,
        // reload() rejects with VERSION_BELOW_NATIVE and clears NEXT_VERSION, then preview activates and exits.
        assertTrue(updater.setNextBundle(retained.getId()));
        SharedPreferences.Editor editor = updater.prefs.edit();
        assertEquals(1, beginPreview.invoke(plugin, editor));
        editor.apply();

        PluginCall rejectedReload = mock(PluginCall.class);
        plugin.reload(rejectedReload);
        verify(rejectedReload).reject(
            eq("Bundle version 1.9.9 is below native version 2.0.0 (builtinMinimum)"),
            eq("VERSION_BELOW_NATIVE"),
            any(IOException.class)
        );
        assertNull(updater.getNextBundle());

        activatePreview.invoke(plugin);
        // Persisted rejection marker keeps the bundle cleared even if builtinMinimum is later disabled.
        updater.builtinMinimum = false;
        try {
            clearDisabled.invoke(plugin);
        } finally {
            updater.builtinMinimum = true;
        }
        assertNull("Preview exit must not revive a below-floor bundle cleared by reload()", updater.getNextBundle());

        // Narrow race: activation captured retained just before ensureNextBundleClearedIfMatches persisted the marker.
        assertTrue(updater.setNextBundle(retained.getId()));
        assertTrue(updater.ensureNextBundleClearedIfMatches(retained.getId()));
        updater.builtinMinimum = false;
        try {
            assertTrue(updater.restoreNextBundleSnapshot(retained.getId()));
        } finally {
            updater.builtinMinimum = true;
        }
        assertNull("Persisted rejection marker must block revival even with builtinMinimum disabled", updater.getNextBundle());

        PluginCall subsequentReload = mock(PluginCall.class);
        plugin.reload(subsequentReload);
        verify(subsequentReload).resolve();

        // (B) Pre-activation live next(validB) before activation is preserved across preview exit.
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        PluginCall nextBCall = mock(PluginCall.class);
        when(nextBCall.getString("id")).thenReturn(validB.getId());
        plugin.next(nextBCall);
        verify(nextBCall).resolve(any(JSObject.class));
        activatePreview.invoke(plugin);
        endPreview.invoke(plugin, false);
        assertEquals(validB.getId(), updater.getNextBundle().getId());

        // (C) Pre-activation live next(validB) from an empty pre-preview snapshot is preserved across preview exit.
        updater.setNextBundle(null);
        assertEquals(true, preparePreview.invoke(plugin));
        PluginCall nextBFromEmptyCall = mock(PluginCall.class);
        when(nextBFromEmptyCall.getString("id")).thenReturn(validB.getId());
        plugin.next(nextBFromEmptyCall);
        verify(nextBFromEmptyCall).resolve(any(JSObject.class));
        activatePreview.invoke(plugin);
        endPreview.invoke(plugin, false);
        assertEquals(validB.getId(), updater.getNextBundle().getId());

        // (D) Below-floor snapshot with no intervening reload() must not remain queued after preview exit.
        assertTrue(updater.setNextBundle(retained.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        endPreview.invoke(plugin, false);
        assertNull("Preview exit must not keep a below-floor snapshot queued", updater.getNextBundle());

        // (E) Unchanged compatible snapshot validA stays queued after preview exit.
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        endPreview.invoke(plugin, false);
        assertEquals(validA.getId(), updater.getNextBundle().getId());

        // (F) Pre-preview ERROR bundle is captured by raw ID and cleared on preview exit.
        assertTrue(updater.setNextBundle(validA.getId()));
        assertTrue(updater.saveBundleInfo(validA.getId(), validA.setStatus(BundleStatus.ERROR)));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        endPreview.invoke(plugin, false);
        assertNull("Preview exit must clear an unchanged pre-preview ERROR bundle", updater.getNextBundle());

        // (G) Absent snapshot clears a preview-queued bundle (matching main and legacy cleanup semantics).
        assertTrue(updater.saveBundleInfo(validA.getId(), validA.setStatus(BundleStatus.SUCCESS)));
        assertTrue(updater.setNextBundle(validB.getId()));
        assertTrue(updater.restoreNextBundleSnapshot(null));
        assertNull("Absent snapshot must clear a preview-queued bundle", updater.getNextBundle());

        // (H) Pre-activation cross-instance setNextBundle(validB) is preserved, while post-activation validC is discarded.
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        CapgoUpdater secondInstance = restoredUpdater(updater);
        assertEquals(validA.getId(), updater.getNextBundle().getId());
        assertTrue(secondInstance.setNextBundle(validB.getId()));
        activatePreview.invoke(plugin);
        PluginCall previewNextCCall = mock(PluginCall.class);
        when(previewNextCCall.getString("id")).thenReturn(validC.getId());
        plugin.next(previewNextCCall);
        verify(previewNextCCall).resolve(any(JSObject.class));
        endPreview.invoke(plugin, false);
        assertEquals(validB.getId(), updater.getNextBundle().getId());
    }

    /** Preview exit restores a valid pre-preview queued bundle emptied by reset() or shake-menu channel switch. */
    @Test
    public void previewExitRestoresValidPrePreviewBundleAfterResetOrShakeMenuChannelSwitch() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        BundleInfo validA = retainedBundle(updater, "valid00001", "2.2.0");
        BundleInfo validB = retainedBundle(updater, "valid00002", "2.3.0");

        CapacitorUpdaterPlugin plugin = previewPluginSpy(updater);
        Method preparePreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("preparePreviewFallbackIfNeeded");
        preparePreview.setAccessible(true);
        Method activatePreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("activatePreviewSessionState");
        activatePreview.setAccessible(true);
        Method endPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("endPreviewSession", boolean.class);
        endPreview.setAccessible(true);

        // (1) reset() during preview clears the queue; exit restores validA.
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        PluginCall resetCall = mock(PluginCall.class);
        when(resetCall.getBoolean("toLastSuccessful", false)).thenReturn(false);
        when(resetCall.getBoolean("usePendingBundle", false)).thenReturn(false);
        plugin.reset(resetCall);
        verify(resetCall).resolve();
        assertNull(updater.getNextBundle());
        endPreview.invoke(plugin, false);
        assertNotNull("Preview exit must restore validA after reset() cleared the queue", updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());

        // (2) Shake-menu channel switch queues validB over validA and clears it once applied; exit restores validA.
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        assertTrue(updater.setNextBundle(validB.getId()));
        assertTrue(plugin.applyBundleFromShakeMenu(validB));
        assertNull(updater.getNextBundle());
        endPreview.invoke(plugin, false);
        assertNotNull("Preview exit must restore validA after shake-menu channel switch", updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());

        // (3) Below-floor bundle emptied by reset() during preview must not be restored on exit.
        assertTrue(updater.setNextBundle(retained.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        PluginCall resetBelowFloorCall = mock(PluginCall.class);
        when(resetBelowFloorCall.getBoolean("toLastSuccessful", false)).thenReturn(false);
        when(resetBelowFloorCall.getBoolean("usePendingBundle", false)).thenReturn(false);
        plugin.reset(resetBelowFloorCall);
        verify(resetBelowFloorCall).resolve();
        assertNull(updater.getNextBundle());
        endPreview.invoke(plugin, false);
        assertNull("Preview exit must not restore a below-floor bundle after reset()", updater.getNextBundle());

        // (4) Builtin pre-preview snapshot emptied by reset() during preview is restored on exit.
        assertTrue(updater.set(validB));
        assertTrue(updater.setNextBundle(BundleInfo.ID_BUILTIN));
        assertEquals(BundleInfo.ID_BUILTIN, updater.getNextBundle().getId());
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        PluginCall resetBuiltinCall = mock(PluginCall.class);
        when(resetBuiltinCall.getBoolean("toLastSuccessful", false)).thenReturn(false);
        when(resetBuiltinCall.getBoolean("usePendingBundle", false)).thenReturn(false);
        plugin.reset(resetBuiltinCall);
        verify(resetBuiltinCall).resolve();
        assertNull(updater.getNextBundle());
        endPreview.invoke(plugin, false);
        assertNotNull("Preview exit must restore builtin after reset()", updater.getNextBundle());
        assertEquals(BundleInfo.ID_BUILTIN, updater.getNextBundle().getId());
    }

    /** Preview-queued bundles are discarded on exit while live changes before activation are preserved. */
    @Test
    public void previewExitDiscardsPreviewQueuedBundleAndPreservesPreActivationLiveChanges() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo validA = retainedBundle(updater, "valid00001", "2.2.0");
        BundleInfo validB = retainedBundle(updater, "valid00002", "2.3.0");
        BundleInfo validC = retainedBundle(updater, "valid00003", "2.4.0");

        CapacitorUpdaterPlugin plugin = previewPluginSpy(updater);
        Method preparePreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("preparePreviewFallbackIfNeeded");
        preparePreview.setAccessible(true);
        Method activatePreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("activatePreviewSessionState");
        activatePreview.setAccessible(true);
        Method endPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("endPreviewSession", boolean.class);
        endPreview.setAccessible(true);

        // Probe 1 (Finding 1, A saved): preview next(B) is discarded on exit and live reload activates A.
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        PluginCall previewNextB = mock(PluginCall.class);
        when(previewNextB.getString("id")).thenReturn(validB.getId());
        plugin.next(previewNextB);
        verify(previewNextB).resolve(any(JSObject.class));
        endPreview.invoke(plugin, false);
        assertNotNull("Preview exit must restore validA over preview-queued validB", updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());
        PluginCall liveReloadA = mock(PluginCall.class);
        plugin.reload(liveReloadA);
        verify(liveReloadA).resolve();
        assertEquals(validA.getId(), updater.getCurrentBundle().getId());

        // Probe 2 (Finding 1, empty saved): preview next(B) is cleared on exit and live reload stays builtin.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        updater.setNextBundle(null);
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        PluginCall previewNextBEmpty = mock(PluginCall.class);
        when(previewNextBEmpty.getString("id")).thenReturn(validB.getId());
        plugin.next(previewNextBEmpty);
        verify(previewNextBEmpty).resolve(any(JSObject.class));
        endPreview.invoke(plugin, false);
        assertNull("Preview exit must clear preview-queued validB when pre-preview queue was empty", updater.getNextBundle());
        PluginCall liveReloadBuiltin = mock(PluginCall.class);
        plugin.reload(liveReloadBuiltin);
        verify(liveReloadBuiltin).resolve();
        assertTrue(updater.getCurrentBundle().isBuiltin());

        // Probe 3 (live next() before activation): preserved even after preview queues validC.
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        assertTrue(updater.setNextBundle(validB.getId()));
        activatePreview.invoke(plugin);
        PluginCall previewNextC = mock(PluginCall.class);
        when(previewNextC.getString("id")).thenReturn(validC.getId());
        plugin.next(previewNextC);
        verify(previewNextC).resolve(any(JSObject.class));
        endPreview.invoke(plugin, false);
        assertNotNull(updater.getNextBundle());
        assertEquals(validB.getId(), updater.getNextBundle().getId());

        // Probe 4 (switching previews while already active): second activation must not adopt preview-queued validB.
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        PluginCall previewSwitchNextB = mock(PluginCall.class);
        when(previewSwitchNextB.getString("id")).thenReturn(validB.getId());
        plugin.next(previewSwitchNextB);
        verify(previewSwitchNextB).resolve(any(JSObject.class));
        activatePreview.invoke(plugin);
        endPreview.invoke(plugin, false);
        assertNotNull(updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());
    }

    /** setPreview and setPreviewFromShakeMenu capture the queue before reload; overlapping starts keep the newer snapshot. */
    @Test
    public void setPreviewAndShakeMenuIgnoreNextBundleQueuedDuringReloadAndOverlappingStartPreservesSnapshot() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo previewBundle = retainedBundle(updater, "preview001", "2.5.0");
        BundleInfo validA = retainedBundle(updater, "valid00001", "2.2.0");
        BundleInfo validB = retainedBundle(updater, "valid00002", "2.3.0");

        CapacitorUpdaterPlugin plugin = previewPluginSpy(updater);
        Method recordPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("recordPreviewBundle", BundleInfo.class);
        recordPreview.setAccessible(true);
        recordPreview.invoke(plugin, previewBundle);

        Method beginPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("beginPreviewFallbackEntry", SharedPreferences.Editor.class);
        beginPreview.setAccessible(true);
        Method activateWithEditor = CapacitorUpdaterPlugin.class.getDeclaredMethod(
            "activatePreviewSessionState",
            SharedPreferences.Editor.class,
            boolean.class
        );
        activateWithEditor.setAccessible(true);
        Method endPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("endPreviewSession", boolean.class);
        endPreview.setAccessible(true);

        boolean[] injectNextB = { false };
        doAnswer((invocation) -> {
            if (injectNextB[0]) {
                injectNextB[0] = false;
                PluginCall nextBCall = mock(PluginCall.class);
                when(nextBCall.getString("id")).thenReturn(validB.getId());
                plugin.next(nextBCall);
                verify(nextBCall).resolve(any(JSObject.class));
            }
            return true;
        })
            .when(plugin)
            .reloadWithoutWaitingForAppReady();

        // Case 1: setPreview with validA saved; next(validB) during reload must not overwrite snapshot validA.
        assertTrue(updater.setNextBundle(validA.getId()));
        injectNextB[0] = true;
        PluginCall setPreviewA = mock(PluginCall.class);
        when(setPreviewA.getString("id")).thenReturn(previewBundle.getId());
        plugin.setPreview(setPreviewA);
        verify(setPreviewA).resolve();
        endPreview.invoke(plugin, false);
        assertNotNull("setPreview exit must restore validA, not preview-queued validB", updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());

        // Case 2: setPreview with empty queue; next(validB) during reload must not survive preview exit.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        updater.setNextBundle(null);
        injectNextB[0] = true;
        PluginCall setPreviewEmpty = mock(PluginCall.class);
        when(setPreviewEmpty.getString("id")).thenReturn(previewBundle.getId());
        plugin.setPreview(setPreviewEmpty);
        verify(setPreviewEmpty).resolve();
        endPreview.invoke(plugin, false);
        assertNull("setPreview exit must leave queue empty, not restore preview-queued validB", updater.getNextBundle());

        // Case 3: setPreviewFromShakeMenu with validA saved, then with empty queue.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(validA.getId()));
        injectNextB[0] = true;
        assertTrue(plugin.setPreviewFromShakeMenu(previewBundle.getId()));
        endPreview.invoke(plugin, false);
        assertNotNull("shake-menu exit must restore validA, not preview-queued validB", updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());

        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        updater.setNextBundle(null);
        injectNextB[0] = true;
        assertTrue(plugin.setPreviewFromShakeMenu(previewBundle.getId()));
        endPreview.invoke(plugin, false);
        assertNull("shake-menu exit must leave queue empty, not restore preview-queued validB", updater.getNextBundle());

        // Case 4: Overlapping preview starts must not overwrite the active session's snapshot with an older pending one.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(validA.getId()));
        SharedPreferences.Editor editor1 = updater.prefs.edit();
        assertEquals(1, beginPreview.invoke(plugin, editor1));
        assertTrue(updater.setNextBundle(validB.getId()));
        SharedPreferences.Editor editor2 = updater.prefs.edit();
        assertEquals(1, beginPreview.invoke(plugin, editor2));
        activateWithEditor.invoke(plugin, editor2, true);
        activateWithEditor.invoke(plugin, editor1, true);
        endPreview.invoke(plugin, false);
        assertNotNull("Overlapping start must preserve validB captured at activation", updater.getNextBundle());
        assertEquals(validB.getId(), updater.getNextBundle().getId());
    }

    private SharedPreferences failNextVersionCommitOnce(
        final StatsCapturingUpdater updater,
        final CapacitorUpdaterPlugin plugin,
        final SharedPreferences realPrefs,
        final boolean updateMemoryOnFailure,
        final int[] failedCommits
    ) throws Exception {
        // Delegate instead of spy(): a spy copies the map, which goes stale while a disk write is in flight.
        SharedPreferences prefsSpy = mock(SharedPreferences.class, AdditionalAnswers.delegatesTo(realPrefs));
        Field prefsField = CapacitorUpdaterPlugin.class.getDeclaredField("prefs");
        prefsField.setAccessible(true);
        doAnswer((invocation) -> {
            SharedPreferences.Editor realEditor = realPrefs.edit();
            boolean[] touchesNextVersion = { false };
            return new SharedPreferences.Editor() {
                @Override
                public SharedPreferences.Editor putString(String key, String value) {
                    if ("nextVersion".equals(key)) {
                        touchesNextVersion[0] = true;
                    }
                    realEditor.putString(key, value);
                    return this;
                }

                @Override
                public SharedPreferences.Editor putStringSet(String key, Set<String> values) {
                    realEditor.putStringSet(key, values);
                    return this;
                }

                @Override
                public SharedPreferences.Editor putInt(String key, int value) {
                    realEditor.putInt(key, value);
                    return this;
                }

                @Override
                public SharedPreferences.Editor putLong(String key, long value) {
                    realEditor.putLong(key, value);
                    return this;
                }

                @Override
                public SharedPreferences.Editor putFloat(String key, float value) {
                    realEditor.putFloat(key, value);
                    return this;
                }

                @Override
                public SharedPreferences.Editor putBoolean(String key, boolean value) {
                    realEditor.putBoolean(key, value);
                    return this;
                }

                @Override
                public SharedPreferences.Editor remove(String key) {
                    if ("nextVersion".equals(key)) {
                        touchesNextVersion[0] = true;
                    }
                    realEditor.remove(key);
                    return this;
                }

                @Override
                public SharedPreferences.Editor clear() {
                    touchesNextVersion[0] = true;
                    realEditor.clear();
                    return this;
                }

                @Override
                public boolean commit() {
                    if (touchesNextVersion[0] && failedCommits[0] == 0) {
                        failedCommits[0]++;
                        if (updateMemoryOnFailure) {
                            realEditor.apply();
                        }
                        return false;
                    }
                    return realEditor.commit();
                }

                @Override
                public void apply() {
                    realEditor.apply();
                }
            };
        })
            .when(prefsSpy)
            .edit();
        updater.prefs = prefsSpy;
        prefsField.set(plugin, prefsSpy);
        return prefsSpy;
    }

    /** Failing to commit pre-preview queue restore must never roll back to or install a preview-queued bundle. */
    @Test
    public void previewExitCommitFailureDoesNotLetPreviewQueuedBundleGoLive() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo validA = retainedBundle(updater, "valid00001", "2.2.0");
        BundleInfo validB = retainedBundle(updater, "valid00002", "2.3.0");
        SharedPreferences realPrefs = updater.prefs;
        Field prefsField = CapacitorUpdaterPlugin.class.getDeclaredField("prefs");
        prefsField.setAccessible(true);

        CapacitorUpdaterPlugin plugin = previewPluginSpy(updater);
        Method preparePreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("preparePreviewFallbackIfNeeded");
        preparePreview.setAccessible(true);
        Method activatePreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("activatePreviewSessionState");
        activatePreview.setAccessible(true);
        Method endPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("endPreviewSession", boolean.class);
        endPreview.setAccessible(true);
        Method clearDisabled = CapacitorUpdaterPlugin.class.getDeclaredMethod("clearPreviewSessionBecauseDisabled");
        clearDisabled.setAccessible(true);

        // Case 1: validA saved, preview queues validB, restore commit updates memory and returns false.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        PluginCall previewNext1 = mock(PluginCall.class);
        when(previewNext1.getString("id")).thenReturn(validB.getId());
        plugin.next(previewNext1);
        verify(previewNext1).resolve(any(JSObject.class));
        updater.setNextEventIds.clear();
        int[] failedCommits1 = { 0 };
        failNextVersionCommitOnce(updater, plugin, realPrefs, true, failedCommits1);
        try {
            endPreview.invoke(plugin, false);
        } finally {
            updater.prefs = realPrefs;
            prefsField.set(plugin, realPrefs);
        }
        assertEquals(1, failedCommits1[0]);
        assertNotNull("Commit failure after memory update must keep validA, not roll back to validB", updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());
        assertEquals(
            "Commit failure after memory update must emit setNext for restored validA",
            List.of(validA.getId()),
            updater.setNextEventIds
        );
        assertTrue(
            "Commit failure must preserve pending recovery flag",
            realPrefs.getBoolean("CapacitorUpdater.previewNextBundleRestorePending", false)
        );
        assertEquals(
            "Commit failure must preserve saved pre-preview next bundle ID",
            validA.getId(),
            realPrefs.getString("CapacitorUpdater.previewPreviousNextBundle", null)
        );
        PluginCall liveReload1 = mock(PluginCall.class);
        plugin.reload(liveReload1);
        verify(liveReload1).resolve();
        assertEquals(validA.getId(), updater.getCurrentBundle().getId());
        assertFalse(realPrefs.getBoolean("CapacitorUpdater.previewNextBundleRestorePending", false));
        assertNull(realPrefs.getString("CapacitorUpdater.previewPreviousNextBundle", null));

        // Case 2: empty queue saved, preview queues validB, restore commit updates memory and returns false.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        updater.setNextBundle(null);
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        PluginCall previewNext2 = mock(PluginCall.class);
        when(previewNext2.getString("id")).thenReturn(validB.getId());
        plugin.next(previewNext2);
        verify(previewNext2).resolve(any(JSObject.class));
        updater.setNextEventIds.clear();
        int[] failedCommits2 = { 0 };
        failNextVersionCommitOnce(updater, plugin, realPrefs, true, failedCommits2);
        try {
            clearDisabled.invoke(plugin);
        } finally {
            updater.prefs = realPrefs;
            prefsField.set(plugin, realPrefs);
        }
        assertEquals(1, failedCommits2[0]);
        assertNull("Commit failure after memory update must keep queue empty, not roll back to validB", updater.getNextBundle());
        assertTrue("Clearing queue on failed commit must not emit setNext", updater.setNextEventIds.isEmpty());
        assertTrue(
            "Commit failure must preserve pending recovery flag when clearing queue",
            realPrefs.getBoolean("CapacitorUpdater.previewNextBundleRestorePending", false)
        );
        PluginCall liveReload2 = mock(PluginCall.class);
        plugin.reload(liveReload2);
        verify(liveReload2).resolve();
        assertTrue(updater.getCurrentBundle().isBuiltin());
        assertTrue(
            "Empty-queue reload does not touch NEXT_VERSION, so recovery flag stays pending until recovery commits",
            realPrefs.getBoolean("CapacitorUpdater.previewNextBundleRestorePending", false)
        );

        // Case 3: non-updating failing editor leaves validB in memory; fallback clear removes nextVersion.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        PluginCall previewNext3 = mock(PluginCall.class);
        when(previewNext3.getString("id")).thenReturn(validB.getId());
        plugin.next(previewNext3);
        verify(previewNext3).resolve(any(JSObject.class));
        updater.setNextEventIds.clear();
        int[] failedCommits3 = { 0 };
        failNextVersionCommitOnce(updater, plugin, realPrefs, false, failedCommits3);
        try {
            endPreview.invoke(plugin, false);
        } finally {
            updater.prefs = realPrefs;
            prefsField.set(plugin, realPrefs);
        }
        assertEquals(1, failedCommits3[0]);
        assertNull("Non-updating commit failure must clear preview-queued validB", updater.getNextBundle());
        assertTrue("Non-updating commit failure must not emit setNext for unapplied target", updater.setNextEventIds.isEmpty());
        assertTrue(
            "Non-updating commit failure must preserve pending recovery flag",
            realPrefs.getBoolean("CapacitorUpdater.previewNextBundleRestorePending", false)
        );
        assertEquals(
            "Non-updating commit failure must preserve saved pre-preview next bundle ID",
            validA.getId(),
            realPrefs.getString("CapacitorUpdater.previewPreviousNextBundle", null)
        );
        PluginCall liveReload3 = mock(PluginCall.class);
        plugin.reload(liveReload3);
        verify(liveReload3).resolve();
        assertTrue(updater.getCurrentBundle().isBuiltin());
    }

    /** Failed preview-exit commits preserve a durable recovery record until startup recovery or a live queue mutation succeeds. */
    @Test
    public void previewExitCommitFailurePreservesRecoveryRecordAndRecoversOnStartup() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo validA = retainedBundle(updater, "valid00001", "2.2.0");
        BundleInfo validB = retainedBundle(updater, "valid00002", "2.3.0");
        BundleInfo validC = retainedBundle(updater, "valid00003", "2.4.0");
        SharedPreferences realPrefs = updater.prefs;
        Field prefsField = CapacitorUpdaterPlugin.class.getDeclaredField("prefs");
        prefsField.setAccessible(true);

        CapacitorUpdaterPlugin plugin = previewPluginSpy(updater);
        Method preparePreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("preparePreviewFallbackIfNeeded");
        preparePreview.setAccessible(true);
        Method activatePreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("activatePreviewSessionState");
        activatePreview.setAccessible(true);
        Method endPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("endPreviewSession", boolean.class);
        endPreview.setAccessible(true);
        Method clearDisabled = CapacitorUpdaterPlugin.class.getDeclaredMethod("clearPreviewSessionBecauseDisabled");
        clearDisabled.setAccessible(true);
        Method recoverPending = CapacitorUpdaterPlugin.class.getDeclaredMethod("recoverPendingPreviewNextBundleRestore");
        recoverPending.setAccessible(true);

        // (a) Memory-updating commit failure on endPreview preserves recovery record; simulated crash before flush recovers validA.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        assertTrue(updater.setNextBundle(validB.getId()));
        int[] failedCommitsA = { 0 };
        failNextVersionCommitOnce(updater, plugin, realPrefs, true, failedCommitsA);
        try {
            endPreview.invoke(plugin, false);
        } finally {
            updater.prefs = realPrefs;
            prefsField.set(plugin, realPrefs);
        }
        assertEquals(1, failedCommitsA[0]);
        assertTrue(realPrefs.getBoolean("CapacitorUpdater.previewNextBundleRestorePending", false));
        assertEquals(validA.getId(), realPrefs.getString("CapacitorUpdater.previewPreviousNextBundle", null));
        // Simulate process death before NEXT_VERSION hit disk: stale preview bundle validB remains on disk.
        assertTrue(realPrefs.edit().putString("nextVersion", validB.getId()).commit());
        updater.setNextEventIds.clear();
        recoverPending.invoke(plugin);
        assertNotNull(updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());
        assertEquals(BundleStatus.PENDING, updater.getBundleInfo(validA.getId()).getStatus());
        assertEquals(List.of(validA.getId()), updater.setNextEventIds);
        assertFalse(realPrefs.getBoolean("CapacitorUpdater.previewNextBundleRestorePending", false));
        assertNull(realPrefs.getString("CapacitorUpdater.previewPreviousNextBundle", null));

        // (b) Non-updating commit failure on clearPreviewSessionBecauseDisabled recovers validA on next startup.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        assertTrue(updater.setNextBundle(validB.getId()));
        int[] failedCommitsB = { 0 };
        failNextVersionCommitOnce(updater, plugin, realPrefs, false, failedCommitsB);
        try {
            clearDisabled.invoke(plugin);
        } finally {
            updater.prefs = realPrefs;
            prefsField.set(plugin, realPrefs);
        }
        assertEquals(1, failedCommitsB[0]);
        assertNull(updater.getNextBundle());
        assertTrue(realPrefs.getBoolean("CapacitorUpdater.previewNextBundleRestorePending", false));
        assertEquals(validA.getId(), realPrefs.getString("CapacitorUpdater.previewPreviousNextBundle", null));
        updater.setNextEventIds.clear();
        recoverPending.invoke(plugin);
        assertNotNull(updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());
        assertEquals(BundleStatus.PENDING, updater.getBundleInfo(validA.getId()).getStatus());
        assertEquals(List.of(validA.getId()), updater.setNextEventIds);
        assertFalse(realPrefs.getBoolean("CapacitorUpdater.previewNextBundleRestorePending", false));
        assertNull(realPrefs.getString("CapacitorUpdater.previewPreviousNextBundle", null));

        // (c) A subsequent live next(validC) atomically clears recovery keys so later recovery never overwrites validC.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        assertTrue(updater.setNextBundle(validB.getId()));
        int[] failedCommitsC = { 0 };
        failNextVersionCommitOnce(updater, plugin, realPrefs, false, failedCommitsC);
        try {
            endPreview.invoke(plugin, false);
        } finally {
            updater.prefs = realPrefs;
            prefsField.set(plugin, realPrefs);
        }
        assertEquals(1, failedCommitsC[0]);
        assertTrue(realPrefs.getBoolean("CapacitorUpdater.previewNextBundleRestorePending", false));
        PluginCall liveNextC = mock(PluginCall.class);
        when(liveNextC.getString("id")).thenReturn(validC.getId());
        plugin.next(liveNextC);
        verify(liveNextC).resolve(any(JSObject.class));
        assertFalse(realPrefs.getBoolean("CapacitorUpdater.previewNextBundleRestorePending", false));
        assertNull(realPrefs.getString("CapacitorUpdater.previewPreviousNextBundle", null));
        recoverPending.invoke(plugin);
        assertNotNull(updater.getNextBundle());
        assertEquals(validC.getId(), updater.getNextBundle().getId());

        // (d) Starting a new preview while recovery is pending preserves the saved recovery bundle ID across prepare and activation.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        assertTrue(updater.setNextBundle(validB.getId()));
        int[] failedCommitsD = { 0 };
        failNextVersionCommitOnce(updater, plugin, realPrefs, false, failedCommitsD);
        try {
            endPreview.invoke(plugin, false);
        } finally {
            updater.prefs = realPrefs;
            prefsField.set(plugin, realPrefs);
        }
        assertEquals(1, failedCommitsD[0]);
        assertNull(updater.getNextBundle());
        assertTrue(realPrefs.getBoolean("CapacitorUpdater.previewNextBundleRestorePending", false));
        assertEquals(validA.getId(), realPrefs.getString("CapacitorUpdater.previewPreviousNextBundle", null));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        assertFalse(realPrefs.getBoolean("CapacitorUpdater.previewNextBundleRestorePending", false));
        assertEquals(validA.getId(), realPrefs.getString("CapacitorUpdater.previewPreviousNextBundle", null));
        assertTrue(updater.setNextBundle(validB.getId()));
        endPreview.invoke(plugin, false);
        assertNotNull("Second preview exit must restore pending recovery bundle validA", updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());
    }

    /** Overlapping shake-menu switch or startPreviewSession during setPreview reload must reuse the pre-preview queue. */
    @Test
    public void overlappingPreviewStartDuringSetPreviewReloadReusesPrePreviewQueue() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo preview1 = retainedBundle(updater, "preview001", "2.5.0");
        BundleInfo preview2 = retainedBundle(updater, "preview002", "2.6.0");
        BundleInfo validA = retainedBundle(updater, "valid00001", "2.2.0");
        BundleInfo validB = retainedBundle(updater, "valid00002", "2.3.0");

        CapacitorUpdaterPlugin plugin = previewPluginSpy(updater);
        Method recordPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("recordPreviewBundle", BundleInfo.class);
        recordPreview.setAccessible(true);
        recordPreview.invoke(plugin, preview1);
        recordPreview.invoke(plugin, preview2);
        Method endPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("endPreviewSession", boolean.class);
        endPreview.setAccessible(true);

        Runnable[] onFirstReload = { null };
        doAnswer((invocation) -> {
            Runnable action = onFirstReload[0];
            if (action != null) {
                onFirstReload[0] = null;
                PluginCall nextBCall = mock(PluginCall.class);
                when(nextBCall.getString("id")).thenReturn(validB.getId());
                plugin.next(nextBCall);
                verify(nextBCall).resolve(any(JSObject.class));
                action.run();
            }
            return true;
        })
            .when(plugin)
            .reloadWithoutWaitingForAppReady();

        // Case 1: validA queued -> setPreview(preview1) -> next(validB) -> setPreviewFromShakeMenu(preview2) -> exit restores validA.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(validA.getId()));
        onFirstReload[0] = () -> assertTrue(plugin.setPreviewFromShakeMenu(preview2.getId()));
        PluginCall setPreview1 = mock(PluginCall.class);
        when(setPreview1.getString("id")).thenReturn(preview1.getId());
        plugin.setPreview(setPreview1);
        verify(setPreview1).resolve();
        endPreview.invoke(plugin, false);
        assertNotNull("Overlapping shake-menu switch must restore validA, not validB", updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());
        PluginCall liveReload1 = mock(PluginCall.class);
        plugin.reload(liveReload1);
        verify(liveReload1).resolve();
        assertEquals(validA.getId(), updater.getCurrentBundle().getId());

        // Case 2: empty queue -> setPreview(preview1) -> next(validB) -> setPreviewFromShakeMenu(preview2) -> exit stays empty.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        updater.setNextBundle(null);
        onFirstReload[0] = () -> assertTrue(plugin.setPreviewFromShakeMenu(preview2.getId()));
        PluginCall setPreview2 = mock(PluginCall.class);
        when(setPreview2.getString("id")).thenReturn(preview1.getId());
        plugin.setPreview(setPreview2);
        verify(setPreview2).resolve();
        endPreview.invoke(plugin, false);
        assertNull("Overlapping shake-menu switch must keep queue empty, not restore validB", updater.getNextBundle());
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        PluginCall liveReload2 = mock(PluginCall.class);
        plugin.reload(liveReload2);
        verify(liveReload2).resolve();
        assertTrue(updater.getCurrentBundle().isBuiltin());

        // Case 3: validA queued -> setPreview(preview1) -> next(validB) -> startPreviewSession -> exit restores validA.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(validA.getId()));
        PluginCall startCall3 = mock(PluginCall.class);
        onFirstReload[0] = () -> plugin.startPreviewSession(startCall3);
        PluginCall setPreview3 = mock(PluginCall.class);
        when(setPreview3.getString("id")).thenReturn(preview1.getId());
        plugin.setPreview(setPreview3);
        verify(startCall3).resolve();
        verify(setPreview3).resolve();
        endPreview.invoke(plugin, false);
        assertNotNull("Overlapping startPreviewSession must restore validA, not validB", updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());
        PluginCall liveReload3 = mock(PluginCall.class);
        plugin.reload(liveReload3);
        verify(liveReload3).resolve();
        assertEquals(validA.getId(), updater.getCurrentBundle().getId());

        // Case 4: empty queue -> setPreview(preview1) -> next(validB) -> startPreviewSession -> exit stays empty.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        updater.setNextBundle(null);
        PluginCall startCall4 = mock(PluginCall.class);
        onFirstReload[0] = () -> plugin.startPreviewSession(startCall4);
        PluginCall setPreview4 = mock(PluginCall.class);
        when(setPreview4.getString("id")).thenReturn(preview1.getId());
        plugin.setPreview(setPreview4);
        verify(startCall4).resolve();
        verify(setPreview4).resolve();
        endPreview.invoke(plugin, false);
        assertNull("Overlapping startPreviewSession must keep queue empty, not restore validB", updater.getNextBundle());
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        PluginCall liveReload4 = mock(PluginCall.class);
        plugin.reload(liveReload4);
        verify(liveReload4).resolve();
        assertTrue(updater.getCurrentBundle().isBuiltin());

        // Case 5: validA queued -> setPreviewFromShakeMenu(preview1) -> next(validB) -> startPreviewSession -> exit restores validA.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(validA.getId()));
        PluginCall startCall5 = mock(PluginCall.class);
        onFirstReload[0] = () -> plugin.startPreviewSession(startCall5);
        assertTrue(plugin.setPreviewFromShakeMenu(preview1.getId()));
        verify(startCall5).resolve();
        endPreview.invoke(plugin, false);
        assertNotNull("Overlapping startPreviewSession during shake-menu switch must restore validA", updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());
        PluginCall liveReload5 = mock(PluginCall.class);
        plugin.reload(liveReload5);
        verify(liveReload5).resolve();
        assertEquals(validA.getId(), updater.getCurrentBundle().getId());
    }

    /** Preview exit normalizes restored non-current bundles to PENDING and emits setNext only when an eligible slot changes. */
    @Test
    public void previewExitRestoresPendingStatusAndEmitsSetNextOnlyOnEligibleQueueChange() throws Exception {
        StatsCapturingUpdater updater = activationUpdater();
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        BundleInfo validA = retainedBundle(updater, "valid00001", "2.2.0");
        BundleInfo validB = retainedBundle(updater, "valid00002", "2.3.0");

        CapacitorUpdaterPlugin plugin = previewPluginSpy(updater);
        Method preparePreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("preparePreviewFallbackIfNeeded");
        preparePreview.setAccessible(true);
        Method activatePreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("activatePreviewSessionState");
        activatePreview.setAccessible(true);
        Method endPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("endPreviewSession", boolean.class);
        endPreview.setAccessible(true);

        // (a) Restoring a SUCCESS bundle over preview-queued validB resets status to PENDING and emits setNext.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(validA.getId()));
        assertTrue(updater.saveBundleInfo(validA.getId(), validA.setStatus(BundleStatus.SUCCESS)));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        assertTrue(updater.setNextBundle(validB.getId()));
        updater.setNextEventIds.clear();
        endPreview.invoke(plugin, false);
        assertEquals(validA.getId(), updater.getNextBundle().getId());
        assertEquals(BundleStatus.PENDING, updater.getBundleInfo(validA.getId()).getStatus());
        assertEquals(List.of(validA.getId()), updater.setNextEventIds);

        // (b) Unchanged slot whose status became SUCCESS during preview still resets to PENDING without re-emitting setNext.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(validA.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        assertTrue(updater.saveBundleInfo(validA.getId(), validA.setStatus(BundleStatus.SUCCESS)));
        updater.setNextEventIds.clear();
        endPreview.invoke(plugin, false);
        assertEquals(validA.getId(), updater.getNextBundle().getId());
        assertEquals(BundleStatus.PENDING, updater.getBundleInfo(validA.getId()).getStatus());
        assertTrue("Unchanged queue slot must not emit setNext", updater.setNextEventIds.isEmpty());

        // (c) Unchanged current running SUCCESS bundle must never be demoted to PENDING or emit setNext.
        assertTrue(updater.set(validA));
        assertTrue(updater.saveBundleInfo(validA.getId(), validA.setStatus(BundleStatus.SUCCESS)));
        assertTrue(updater.prefs.edit().putString("nextVersion", validA.getId()).commit());
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        updater.setNextEventIds.clear();
        endPreview.invoke(plugin, false);
        assertEquals(validA.getId(), updater.getNextBundle().getId());
        assertEquals(BundleStatus.SUCCESS, updater.getBundleInfo(validA.getId()).getStatus());
        assertTrue("Unchanged current running SUCCESS bundle must not emit setNext", updater.setNextEventIds.isEmpty());

        // (d) Clearing an ineligible (below-floor) snapshot must not emit setNext.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setNextBundle(retained.getId()));
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        updater.setNextEventIds.clear();
        endPreview.invoke(plugin, false);
        assertNull(updater.getNextBundle());
        assertTrue("Clearing ineligible snapshot must not emit setNext", updater.setNextEventIds.isEmpty());

        // (e) Restoring builtin over preview-queued validB emits setNext even when builtin is current SUCCESS.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.prefs.edit().putString("nextVersion", BundleInfo.ID_BUILTIN).commit());
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        assertTrue(updater.setNextBundle(validB.getId()));
        updater.setNextEventIds.clear();
        endPreview.invoke(plugin, false);
        assertNotNull(updater.getNextBundle());
        assertTrue(updater.getNextBundle().isBuiltin());
        assertEquals(List.of(BundleInfo.ID_BUILTIN), updater.setNextEventIds);

        // (f) Restoring current running SUCCESS bundle over preview-queued validB keeps SUCCESS and emits setNext.
        assertTrue(updater.set(validA));
        assertTrue(updater.saveBundleInfo(validA.getId(), validA.setStatus(BundleStatus.SUCCESS)));
        assertTrue(updater.prefs.edit().putString("nextVersion", validA.getId()).commit());
        assertEquals(true, preparePreview.invoke(plugin));
        activatePreview.invoke(plugin);
        assertTrue(updater.setNextBundle(validB.getId()));
        updater.setNextEventIds.clear();
        endPreview.invoke(plugin, false);
        assertNotNull(updater.getNextBundle());
        assertEquals(validA.getId(), updater.getNextBundle().getId());
        assertEquals(BundleStatus.SUCCESS, updater.getBundleInfo(validA.getId()).getStatus());
        assertEquals(List.of(validA.getId()), updater.setNextEventIds);
    }

    /** Immediate reset rollback branches must not revive a rejected or below-floor bundle or clobber a newer queued bundle. */
    @Test
    public void immediateResetRollbackDoesNotReviveRejectedOrBelowFloorPendingBundle() throws Exception {
        StatsCapturingUpdater updater = spy(activationUpdater());
        BundleInfo retained = retainedBundle(updater, "retained01", "1.9.9");
        BundleInfo validA = retainedBundle(updater, "valid00001", "2.2.0");
        BundleInfo validB = retainedBundle(updater, "valid00002", "2.3.0");
        BundleInfo validC = retainedBundle(updater, "valid00003", "2.4.0");

        // (a) Persisted rejection marker blocks restoreResetStatePreservingNextBundle even if builtinMinimum is later disabled.
        assertTrue(updater.setNextBundle(retained.getId()));
        CapgoUpdater.ResetState rejectedState = new CapgoUpdater.ResetState("public", BundleInfo.ID_BUILTIN, retained.getId());
        assertTrue(updater.ensureNextBundleClearedIfMatches(retained.getId()));
        updater.builtinMinimum = false;
        try {
            updater.restoreResetStatePreservingNextBundle(rejectedState, retained.getId());
        } finally {
            updater.builtinMinimum = true;
        }
        assertNull("Rejected marker must block revival in restoreResetStatePreservingNextBundle", updater.getNextBundle());

        CapacitorUpdaterPlugin plugin = previewPluginSpy(updater);
        Method resetToFallback = CapacitorUpdaterPlugin.class.getDeclaredMethod("resetToPreviewFallbackBundle");
        resetToFallback.setAccessible(true);

        // (b) resetToPreviewFallbackBundle immediate rollback (stagedSequence == null) must not revive rejected retained bundle.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.setPreviewFallbackBundle(BundleInfo.ID_BUILTIN));
        assertTrue(updater.setNextBundle(retained.getId()));
        doAnswer((invocation) -> {
            assertTrue(updater.ensureNextBundleClearedIfMatches(retained.getId()));
            return null;
        })
            .when(updater)
            .stagePreviewFallbackReloadPath(any(BundleInfo.class));
        assertEquals(false, resetToFallback.invoke(plugin));
        assertNull("resetToPreviewFallbackBundle rollback must not revive rejected retained bundle", updater.getNextBundle());

        // (c) performResetBody toLastSuccessful=true immediate rollback (stagedFallbackSequence == null)
        // must neither revive a rejected below-floor bundle nor overwrite a newer queued bundle.
        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.prefs.edit().putString("pastVersion", validA.getId()).commit());
        assertTrue(updater.setNextBundle(retained.getId()));
        doAnswer((invocation) -> {
            assertTrue(updater.ensureNextBundleClearedIfMatches(retained.getId()));
            return false;
        })
            .when(updater)
            .set(eq(validA));
        PluginCall resetCallRejected = mock(PluginCall.class);
        when(resetCallRejected.getBoolean("toLastSuccessful", false)).thenReturn(true);
        when(resetCallRejected.getBoolean("usePendingBundle", false)).thenReturn(false);
        plugin.reset(resetCallRejected);
        verify(resetCallRejected).reject(contains("Reset failed"));
        assertNull("toLastSuccessful rollback must not revive rejected retained bundle", updater.getNextBundle());

        assertTrue(updater.set(updater.getBundleInfo(BundleInfo.ID_BUILTIN)));
        assertTrue(updater.prefs.edit().putString("pastVersion", validA.getId()).commit());
        assertTrue(updater.setNextBundle(validB.getId()));
        doAnswer((invocation) -> {
            assertTrue(updater.setNextBundle(validC.getId()));
            return false;
        })
            .when(updater)
            .set(eq(validA));
        PluginCall resetCallReplacement = mock(PluginCall.class);
        when(resetCallReplacement.getBoolean("toLastSuccessful", false)).thenReturn(true);
        when(resetCallReplacement.getBoolean("usePendingBundle", false)).thenReturn(false);
        plugin.reset(resetCallReplacement);
        verify(resetCallReplacement).reject(contains("Reset failed"));
        assertNotNull(updater.getNextBundle());
        assertEquals("toLastSuccessful rollback must preserve newer queued validC", validC.getId(), updater.getNextBundle().getId());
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
