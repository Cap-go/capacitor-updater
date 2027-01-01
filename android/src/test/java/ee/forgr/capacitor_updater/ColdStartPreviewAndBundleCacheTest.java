package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import androidx.appcompat.app.AppCompatActivity;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginConfig;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Date;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ColdStartPreviewAndBundleCacheTest {

    private static final String PREVIEW_SESSIONS_KEY = "CapacitorUpdater.previewSessions";
    private static final Pattern ISO_UTC_MILLIS = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z$");

    private File tempRoot;

    @After
    public void tearDown() {
        if (tempRoot != null) {
            deleteRecursively(tempRoot);
            tempRoot = null;
        }
    }

    private static void deleteRecursively(final File file) {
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

    private static SharedPreferences freshPrefs() {
        return RuntimeEnvironment.getApplication().getSharedPreferences("capgo-10wh-" + UUID.randomUUID(), Context.MODE_PRIVATE);
    }

    private static PluginConfig pluginConfigFromJson(final String json) throws Exception {
        final Constructor<PluginConfig> ctor = PluginConfig.class.getDeclaredConstructor(JSONObject.class);
        ctor.setAccessible(true);
        return ctor.newInstance(new JSONObject(json));
    }

    private static Context mockContextWithAsset(
        final String rootConfigJson,
        final String packageName,
        final PackageManager pm
    ) throws Exception {
        final Context context = mock(Context.class);
        final AssetManager assets = mock(AssetManager.class);
        when(context.getAssets()).thenReturn(assets);
        when(context.getPackageName()).thenReturn(packageName);
        when(context.getPackageManager()).thenReturn(pm);
        if (rootConfigJson == null) {
            when(assets.open("capacitor.config.json")).thenThrow(new FileNotFoundException("capacitor.config.json"));
        } else {
            final byte[] bytes = rootConfigJson.getBytes(StandardCharsets.UTF_8);
            when(assets.open("capacitor.config.json")).thenAnswer((inv) -> new ByteArrayInputStream(bytes));
        }
        return context;
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        Class<?> cls = target.getClass();
        while (cls != null) {
            try {
                final Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                cls = cls.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private void seedBundle(
        final File versionsDir,
        final SharedPreferences.Editor editor,
        final String id,
        final String version,
        final BundleStatus status,
        final boolean createDir,
        final boolean createIndex
    ) throws Exception {
        if (createDir) {
            final File dir = new File(versionsDir, id);
            assertTrue(dir.mkdirs());
            if (createIndex) {
                Files.writeString(new File(dir, "index.html").toPath(), "<html></html>", StandardCharsets.UTF_8);
            }
        }
        if (status != null) {
            editor.putString(id + "_info", new BundleInfo(id, version, status, new Date(), "sum-" + id).toString());
        }
    }

    // =========================================================================
    // Fix 1: Cold-start appId resolution
    // =========================================================================

    @Test
    public void resolveAppId_prefersPluginConfigAndSkipsAssetAndPackageManager() throws Exception {
        final PackageManager pm = mock(PackageManager.class);
        final Context context = mockContextWithAsset("{\"appId\":\"com.example.root\"}", "com.example.pkg", pm);
        final PackageInfo pInfo = new PackageInfo();
        pInfo.packageName = "com.example.pinfo";
        final PluginConfig config = pluginConfigFromJson("{\"appId\":\"  com.example.plugin  \"}");

        final String resolved = CapacitorUpdaterPlugin.resolveAppId(context, config, pInfo);

        assertEquals("com.example.plugin", resolved);
        verifyNoInteractions(context.getAssets());
        verifyNoInteractions(pm);
    }

    @Test
    public void resolveAppId_fallsBackFromEmptyOrAbsentPluginConfigToRootThenPackageInfo() throws Exception {
        final PackageManager pm = mock(PackageManager.class);
        final PackageInfo pInfo = new PackageInfo();
        pInfo.packageName = "  com.example.pinfo  ";

        final Context rootCtx = mockContextWithAsset("{\"appId\":\"  com.example.root  \"}", "com.example.ctx", pm);
        assertEquals("com.example.root", CapacitorUpdaterPlugin.resolveAppId(rootCtx, pluginConfigFromJson("{}"), pInfo));
        assertEquals("com.example.root", CapacitorUpdaterPlugin.resolveAppId(rootCtx, pluginConfigFromJson("{\"appId\":\"\"}"), pInfo));
        assertEquals("com.example.root", CapacitorUpdaterPlugin.resolveAppId(rootCtx, pluginConfigFromJson("{\"appId\":\"   \"}"), pInfo));

        final Context missingRootCtx = mockContextWithAsset(null, "com.example.ctx", pm);
        assertEquals("com.example.pinfo", CapacitorUpdaterPlugin.resolveAppId(missingRootCtx, pluginConfigFromJson("{}"), pInfo));

        final Context blankRootCtx = mockContextWithAsset("{\"appId\":\"   \"}", "com.example.ctx", pm);
        assertEquals("com.example.pinfo", CapacitorUpdaterPlugin.resolveAppId(blankRootCtx, pluginConfigFromJson("{}"), pInfo));
        assertEquals("com.example.ctx", CapacitorUpdaterPlugin.resolveAppId(blankRootCtx, pluginConfigFromJson("{}"), null));

        pInfo.packageName = "";
        assertEquals("", CapacitorUpdaterPlugin.resolveAppId(missingRootCtx, pluginConfigFromJson("{}"), pInfo));
        verifyNoInteractions(pm);
    }

    @Test
    public void initializeUpdaterAndDestinations_fetchesPackageInfoOnceAndSkipsConfigAssetWhenPluginAppIdSet() throws Exception {
        final PackageManager pm = mock(PackageManager.class);
        final PackageInfo pInfo = new PackageInfo();
        pInfo.packageName = "com.example.nativepkg";
        pInfo.versionName = "1.2.3";
        pInfo.setLongVersionCode(42L);
        when(pm.getPackageInfo(anyString(), anyInt())).thenReturn(pInfo);
        when(pm.getPackageInfo(anyString(), org.mockito.ArgumentMatchers.any(PackageManager.PackageInfoFlags.class))).thenReturn(pInfo);

        final Context appCtx = mock(Context.class);
        final SharedPreferences prefs = freshPrefs();
        final Context context = mockContextWithAsset("{\"appId\":\"com.example.root\"}", "com.example.nativepkg", pm);
        when(context.getApplicationContext()).thenReturn(appCtx);
        when(context.getSharedPreferences(anyString(), anyInt())).thenReturn(prefs);

        final PluginConfig config = pluginConfigFromJson("{\"appId\":\"com.example.plugin\"}");
        final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
            @Override
            public AppCompatActivity getActivity() {
                return null;
            }

            @Override
            public Context getContext() {
                return context;
            }

            @Override
            public PluginConfig getConfig() {
                return config;
            }
        };

        final Method init = CapacitorUpdaterPlugin.class.getDeclaredMethod("initializeUpdaterAndDestinations");
        init.setAccessible(true);
        assertEquals(Boolean.TRUE, init.invoke(plugin));
        assertEquals("com.example.plugin", plugin.implementation.appId);
        verify(context.getAssets(), never()).open(anyString());
        verify(pm, times(1)).getPackageInfo(
            org.mockito.ArgumentMatchers.eq("com.example.nativepkg"),
            org.mockito.ArgumentMatchers.any(PackageManager.PackageInfoFlags.class)
        );
    }

    // =========================================================================
    // Fix 2: O(1) preview lookups & lazy ISO timestamp formatting
    // =========================================================================

    @Test
    public void listPreviewInfos_emptySessionsSkipsListAndCurrentBundle() throws Exception {
        final SharedPreferences prefs = freshPrefs();
        final CapgoUpdater updater = mock(CapgoUpdater.class);
        final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
        plugin.implementation = updater;
        plugin.setLoggerForTesting(mock(Logger.class));
        setField(plugin, "prefs", prefs);
        setField(plugin, "editor", prefs.edit());

        final Method listPreviewInfos = CapacitorUpdaterPlugin.class.getDeclaredMethod("listPreviewInfos", boolean.class);
        listPreviewInfos.setAccessible(true);
        final JSArray result = (JSArray) listPreviewInfos.invoke(plugin, true);

        assertEquals(0, result.length());
        verify(updater, never()).list(anyBoolean());
        verify(updater, never()).getCurrentBundle();
        verify(updater, never()).hasListedBundleEntry(anyString());
        verify(updater, never()).bundleExists(anyString());
    }

    @Test
    public void previewLookups_matchAvailabilitySemanticsWithoutCallingList() throws Exception {
        tempRoot = Files.createTempDirectory("capgo-preview-parity").toFile();
        final File versionsDir = new File(tempRoot, "versions");
        assertTrue(versionsDir.mkdirs());

        final SharedPreferences prefs = freshPrefs();
        final SharedPreferences.Editor seedEditor = prefs.edit();
        seedEditor.putString("serverBasePath", "versions/current-ok");
        seedBundle(versionsDir, seedEditor, "current-ok", "2.0.0", BundleStatus.SUCCESS, true, true);
        seedBundle(versionsDir, seedEditor, "other-pend", "1.5.0", BundleStatus.PENDING, true, true);
        seedBundle(versionsDir, seedEditor, "deleting-b", "1.6.0", BundleStatus.DELETING, true, true);
        seedBundle(versionsDir, seedEditor, "err-bundle", "1.1.0", BundleStatus.ERROR, true, true);
        seedBundle(versionsDir, seedEditor, "del-bundle", "1.2.0", BundleStatus.DELETED, true, true);
        seedBundle(versionsDir, seedEditor, "missing-dir", "1.3.0", BundleStatus.SUCCESS, false, false);
        seedBundle(versionsDir, seedEditor, "no-index", "1.4.0", BundleStatus.SUCCESS, true, false);
        seedBundle(versionsDir, seedEditor, "mismatch", "1.7.0", BundleStatus.SUCCESS, true, true);
        seedEditor.putString(
            "mismatch_info",
            new BundleInfo("other-id", "1.7.0", BundleStatus.SUCCESS, new Date(), "sum-mismatch").toString()
        );
        seedBundle(versionsDir, seedEditor, "builtin-mismatch", "1.8.0", BundleStatus.SUCCESS, true, true);
        seedEditor.putString(
            "builtin-mismatch_info",
            new BundleInfo(BundleInfo.ID_BUILTIN, "1.8.0", BundleStatus.SUCCESS, new Date(), "sum-builtin-mismatch").toString()
        );

        final JSONObject sessions = new JSONObject()
            .put(BundleInfo.ID_BUILTIN, new JSONObject().put("name", "Builtin").put("lastUsedAt", "2026-01-01T00:00:00.000Z"))
            .put(
                "current-ok",
                new JSONObject()
                    .put("name", "Current")
                    .put("createdAt", "2026-01-01T00:00:00.000Z")
                    .put("updatedAt", "2026-01-02T00:00:00.000Z")
                    .put("lastUsedAt", "2026-01-03T00:00:00.000Z")
            )
            .put(
                "other-pend",
                new JSONObject()
                    .put("name", "Pending")
                    .put("createdAt", "2026-01-01T00:00:00.000Z")
                    .put("updatedAt", "2026-01-01T00:00:00.000Z")
                    .put("lastUsedAt", "2026-01-02T00:00:00.000Z")
            )
            .put("deleting-b", new JSONObject().put("name", "Deleting").put("lastUsedAt", "2026-01-01T12:00:00.000Z"))
            .put("err-bundle", new JSONObject().put("name", "Err"))
            .put("del-bundle", new JSONObject().put("name", "Del"))
            .put("missing-dir", new JSONObject().put("name", "Missing"))
            .put("no-index", new JSONObject().put("name", "NoIndex").put("lastUsedAt", "2026-01-01T06:00:00.000Z"))
            .put("mismatch", new JSONObject().put("name", "Mismatch"))
            .put("builtin-mismatch", new JSONObject().put("name", "BuiltinMismatch"))
            .put("../escape", new JSONObject().put("name", "Escape"));
        seedEditor.putString(PREVIEW_SESSIONS_KEY, sessions.toString());
        assertTrue(seedEditor.commit());

        final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
        updater.documentsDir = tempRoot;
        updater.prefs = prefs;
        updater.editor = prefs.edit();
        updater.CAP_SERVER_PATH = "serverBasePath";
        updater.versionBuild = "1.0.0";

        final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
        plugin.implementation = updater;
        plugin.previewSessionEnabled = true;
        plugin.setLoggerForTesting(mock(Logger.class));
        setField(plugin, "prefs", prefs);
        setField(plugin, "editor", prefs.edit());

        final Method listPreviewInfos = CapacitorUpdaterPlugin.class.getDeclaredMethod("listPreviewInfos", boolean.class);
        listPreviewInfos.setAccessible(true);
        final Method storedPreviewInfo = CapacitorUpdaterPlugin.class.getDeclaredMethod("storedPreviewInfo", String.class);
        storedPreviewInfo.setAccessible(true);

        final JSArray listed = (JSArray) listPreviewInfos.invoke(plugin, false);
        assertEquals(5, listed.length());
        final Set<String> listedIds = new HashSet<>();
        for (int i = 0; i < listed.length(); i++) {
            final JSONObject item = listed.getJSONObject(i);
            listedIds.add(item.getString("id"));
            if ("current-ok".equals(item.getString("id"))) {
                assertTrue(item.getBoolean("isActive"));
                assertEquals("2026-01-01T00:00:00.000Z", item.getString("createdAt"));
            }
            if (BundleInfo.ID_BUILTIN.equals(item.getString("id"))) {
                assertTrue(ISO_UTC_MILLIS.matcher(item.getString("createdAt")).matches());
                assertEquals(item.getString("createdAt"), item.getString("updatedAt"));
            }
        }
        assertEquals(Set.of(BundleInfo.ID_BUILTIN, "current-ok", "other-pend", "deleting-b", "no-index"), listedIds);

        assertNotNull(storedPreviewInfo.invoke(plugin, BundleInfo.ID_BUILTIN));
        assertNotNull(storedPreviewInfo.invoke(plugin, "current-ok"));
        assertNotNull(storedPreviewInfo.invoke(plugin, "other-pend"));
        assertNotNull(storedPreviewInfo.invoke(plugin, "deleting-b"));
        assertNotNull(storedPreviewInfo.invoke(plugin, "no-index"));
        assertNull(storedPreviewInfo.invoke(plugin, "err-bundle"));
        assertNull(storedPreviewInfo.invoke(plugin, "del-bundle"));
        assertNull(storedPreviewInfo.invoke(plugin, "missing-dir"));
        assertNull(storedPreviewInfo.invoke(plugin, "mismatch"));
        assertNull(storedPreviewInfo.invoke(plugin, "builtin-mismatch"));
        assertNull(storedPreviewInfo.invoke(plugin, "../escape"));

        verify(updater, never()).list(anyBoolean());
    }

    // =========================================================================
    // Fix 3: CapgoUpdater.getBundleInfo(id) raw-string-validated bounded cache
    // =========================================================================

    @Test
    public void getBundleInfo_cachesSteadyStateAndInvalidatesOnAllMutations() {
        final SharedPreferences prefs = freshPrefs();
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.prefs = prefs;
        updater.editor = prefs.edit();

        final BundleInfo initial = new BundleInfo(
            "bundle-1",
            "1.0.0",
            BundleStatus.SUCCESS,
            "2026-01-01T00:00:00.000Z",
            "sum1",
            "https://a",
            "c1"
        );
        assertTrue(updater.saveBundleInfo("bundle-1", initial));

        final BundleInfo first = updater.getBundleInfo("bundle-1");
        final BundleInfo second = updater.getBundleInfo("bundle-1");
        assertSame(first, second);
        assertEquals("1.0.0", first.getVersionName());
        assertEquals(BundleStatus.SUCCESS, first.getStatus());
        assertEquals("https://a", first.getLink());
        assertEquals("c1", first.getComment());
        assertEquals(1, updater.getBundleInfoCacheSizeForTesting());

        assertTrue(updater.saveBundleInfo("bundle-1", initial.setVersionName("1.1.0").setStatus(BundleStatus.PENDING)));
        final BundleInfo afterSave = updater.getBundleInfo("bundle-1");
        assertEquals("1.1.0", afterSave.getVersionName());
        assertEquals(BundleStatus.PENDING, afterSave.getStatus());

        final BundleInfo external = new BundleInfo("bundle-1", "2.0.0", BundleStatus.SUCCESS, "2026-02-01T00:00:00.000Z", "sum2");
        assertTrue(prefs.edit().putString("bundle-1_info", external.toString()).commit());
        final BundleInfo afterExternalEdit = updater.getBundleInfo("bundle-1");
        assertEquals("2.0.0", afterExternalEdit.getVersionName());
        assertEquals("sum2", afterExternalEdit.getChecksum());

        assertTrue(prefs.edit().remove("bundle-1_info").commit());
        final BundleInfo afterRemove = updater.getBundleInfo("bundle-1");
        assertEquals(BundleStatus.PENDING, afterRemove.getStatus());
        assertEquals(0, updater.getBundleInfoCacheSizeForTesting());

        assertTrue(prefs.edit().putString("bundle-1_info", external.toString()).commit());
        assertEquals("2.0.0", updater.getBundleInfo("bundle-1").getVersionName());
        assertTrue(prefs.edit().putString("bundle-1_info", "{broken-json").commit());
        assertEquals(BundleStatus.ERROR, updater.getBundleInfo("bundle-1").getStatus());
        assertEquals(0, updater.getBundleInfoCacheSizeForTesting());
    }

    @Test
    public void getBundleInfo_cacheStaysBoundedUnderHighCardinalityChurn() {
        final SharedPreferences prefs = freshPrefs();
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.prefs = prefs;
        updater.editor = prefs.edit();

        final int total = CapgoUpdater.BUNDLE_INFO_CACHE_MAX_ENTRIES * 3;
        final SharedPreferences.Editor editor = prefs.edit();
        for (int i = 0; i < total; i++) {
            final String id = "churn-" + i;
            editor.putString(id + "_info", new BundleInfo(id, "1.0." + i, BundleStatus.SUCCESS, new Date(), "sum").toString());
        }
        assertTrue(editor.commit());

        for (int i = 0; i < total; i++) {
            final BundleInfo loaded = updater.getBundleInfo("churn-" + i);
            assertEquals("1.0." + i, loaded.getVersionName());
            assertTrue(updater.getBundleInfoCacheSizeForTesting() <= CapgoUpdater.BUNDLE_INFO_CACHE_MAX_ENTRIES);
        }
    }
}
