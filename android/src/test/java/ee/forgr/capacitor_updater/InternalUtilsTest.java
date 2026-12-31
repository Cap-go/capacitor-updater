package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.res.AssetManager;
import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class InternalUtilsTest {

    private static Context contextWithConfig(final String json) throws Exception {
        final Context context = mock(Context.class);
        final AssetManager assets = mock(AssetManager.class);
        when(context.getAssets()).thenReturn(assets);
        if (json == null) {
            when(assets.open("capacitor.config.json")).thenThrow(new FileNotFoundException("capacitor.config.json"));
        } else {
            when(assets.open("capacitor.config.json")).thenAnswer((inv) -> new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
        }
        return context;
    }

    @Test
    public void readsTheRootAppId() throws Exception {
        final Context context = contextWithConfig("{\n  \"appId\": \"com.example.app\",\n  \"appName\": \"Example\"\n}");
        assertEquals("com.example.app", InternalUtils.getRootConfigString(context, "appId", "fallback"));
    }

    @Test
    public void ignoresThePluginAppId() throws Exception {
        final Context context = contextWithConfig("{\"plugins\":{\"CapacitorUpdater\":{\"appId\":\"com.example.plugin\"}}}");
        assertEquals("fallback", InternalUtils.getRootConfigString(context, "appId", "fallback"));
    }

    @Test
    public void fallsBackWhenTheConfigIsMissingOrInvalid() throws Exception {
        assertEquals("fallback", InternalUtils.getRootConfigString(contextWithConfig(null), "appId", "fallback"));
        assertEquals("fallback", InternalUtils.getRootConfigString(contextWithConfig("not json"), "appId", "fallback"));
    }

    @Test
    public void cachesCapacitorConfigPerAssetManagerAcrossRootAndBackgroundRunnerReads() throws Exception {
        final String json =
            "{\"appId\":\"com.example.cached\",\"appName\":\"CachedApp\"," +
            "\"plugins\":{\"BackgroundRunner\":{\"label\":\"com.example.runner\",\"src\":\"bg.js\",\"autoStart\":true,\"interval\":15}}}";
        final Context context = contextWithConfig(json);

        assertEquals("com.example.cached", InternalUtils.getRootConfigString(context, "appId", "fallback"));
        assertEquals("CachedApp", InternalUtils.getRootConfigString(context, "appName", "fallback"));
        assertEquals("com.example.cached", InternalUtils.getRootConfigString(context, "appId", "fallback"));

        final CapgoUpdater.BackgroundRunnerWorkConfig first = CapgoUpdater.getCachedBackgroundRunnerWorkConfig(context);
        final CapgoUpdater.BackgroundRunnerWorkConfig second = CapgoUpdater.getCachedBackgroundRunnerWorkConfig(context);
        assertNotNull(first);
        assertEquals("com.example.runner", first.label);
        assertEquals("bg.js", first.src);
        assertEquals(first, second);

        verify(context.getAssets(), times(1)).open(InternalUtils.CAPACITOR_CONFIG_ASSET);
    }

    @Test
    public void isolatesCachedConfigAcrossDistinctAssetManagers() throws Exception {
        final Context first = contextWithConfig(
            "{\"appId\":\"com.example.first\",\"plugins\":{\"BackgroundRunner\":{\"label\":\"runner-a\"}}}"
        );
        final Context second = contextWithConfig(
            "{\"appId\":\"com.example.second\",\"plugins\":{\"BackgroundRunner\":{\"label\":\"runner-b\"}}}"
        );

        assertEquals("com.example.first", InternalUtils.getRootConfigString(first, "appId", "fallback"));
        assertEquals("com.example.second", InternalUtils.getRootConfigString(second, "appId", "fallback"));
        assertEquals("runner-a", CapgoUpdater.getCachedBackgroundRunnerWorkConfig(first).label);
        assertEquals("runner-b", CapgoUpdater.getCachedBackgroundRunnerWorkConfig(second).label);
    }

    @Test
    public void cachesAbsentAndInvalidConfigSentinelsWithoutReopeningAsset() throws Exception {
        final Context missing = contextWithConfig(null);
        assertEquals("fallback", InternalUtils.getRootConfigString(missing, "appId", "fallback"));
        assertEquals("fallback", InternalUtils.getRootConfigString(missing, "appId", "fallback"));
        assertNull(CapgoUpdater.getCachedBackgroundRunnerWorkConfig(missing));
        assertNull(CapgoUpdater.getCachedBackgroundRunnerWorkConfig(missing));
        assertThrows(FileNotFoundException.class, () -> InternalUtils.readAssetAsString(missing, InternalUtils.CAPACITOR_CONFIG_ASSET));
        verify(missing.getAssets(), times(1)).open(InternalUtils.CAPACITOR_CONFIG_ASSET);

        final Context invalid = contextWithConfig("not json");
        assertEquals("fallback", InternalUtils.getRootConfigString(invalid, "appId", "fallback"));
        assertEquals("fallback", InternalUtils.getRootConfigString(invalid, "appId", "fallback"));
        assertNull(CapgoUpdater.getCachedBackgroundRunnerWorkConfig(invalid));
        assertEquals("not json\n", InternalUtils.readAssetAsString(invalid, InternalUtils.CAPACITOR_CONFIG_ASSET));
        verify(invalid.getAssets(), times(1)).open(InternalUtils.CAPACITOR_CONFIG_ASSET);
    }
}
