package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Handler;
import android.os.Looper;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginConfig;
import com.google.android.play.core.appupdate.AppUpdateInfo;
import com.google.android.play.core.install.model.UpdateAvailability;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

// Robolectric-free: Looper/Handler are mocked like UpdateLifecycleTest.
public class NativeUpdatePromptTest {

    private MockedStatic<Looper> looperMock;
    private MockedConstruction<Handler> handlerMock;

    @Before
    public void setUp() {
        this.looperMock = mockStatic(Looper.class);
        this.looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
        this.handlerMock = mockConstruction(Handler.class);
    }

    @After
    public void tearDown() {
        if (this.handlerMock != null) {
            this.handlerMock.close();
        }
        if (this.looperMock != null) {
            this.looperMock.close();
        }
    }

    @Test
    public void detectsNativeStoreBlocksFromBackendErrors() {
        JSObject major = new JSObject();
        major.put("error", "disable_auto_update_to_major");
        assertTrue(NativeUpdatePrompt.isNativeStoreUpdateBlock(major));

        JSObject underNative = new JSObject();
        underNative.put("error", "disable_auto_update_under_native");
        assertTrue(NativeUpdatePrompt.isNativeStoreUpdateBlock(underNative));

        JSObject minor = new JSObject();
        minor.put("error", "disable_auto_update_to_minor");
        assertTrue(NativeUpdatePrompt.isNativeStoreUpdateBlock(minor));

        JSObject storeMessage = new JSObject();
        storeMessage.put("message", "store_update_required");
        assertTrue(NativeUpdatePrompt.isNativeStoreUpdateBlock(storeMessage));

        JSObject breaking = new JSObject();
        breaking.put("breaking", true);
        assertTrue(NativeUpdatePrompt.isNativeStoreUpdateBlock(breaking));

        JSObject unrelated = new JSObject();
        unrelated.put("error", "response_error");
        assertFalse(NativeUpdatePrompt.isNativeStoreUpdateBlock(unrelated));
    }

    @Test
    public void respectsSessionAndCooldownForNativeVersion() {
        NativeUpdatePrompt.resetSessionStateForTesting();
        PluginConfig config = Mockito.mock(PluginConfig.class);
        Mockito.when(config.getBoolean("nativeUpdatePrompt", false)).thenReturn(true);
        Mockito.when(config.getBoolean("nativeUpdatePromptOnStoreCheck", false)).thenReturn(false);
        Mockito.when(config.getInt("nativeUpdatePromptCooldownHours", 24)).thenReturn(24);

        SharedPreferences prefs = Mockito.mock(SharedPreferences.class);
        Mockito.when(prefs.getString(NativeUpdatePrompt.PREF_LAST_NATIVE_VERSION, "")).thenReturn("42");
        Mockito.when(prefs.getLong(NativeUpdatePrompt.PREF_LAST_SHOWN_MS, 0L)).thenReturn(System.currentTimeMillis());

        NativeUpdatePrompt prompt = new NativeUpdatePrompt(
            config,
            prefs,
            Mockito.mock(ee.forgr.capacitor_updater.Logger.class),
            Mockito.mock(NativeUpdatePrompt.NativeUpdatePromptHost.class)
        );

        assertFalse(prompt.shouldShowForNativeVersion("42"));
        assertTrue(prompt.shouldShowForNativeVersion("99"));
    }

    @Test
    public void scheduleShowIgnoresDuplicatePresentationWhileInFlight() {
        NativeUpdatePrompt.resetSessionStateForTesting();
        PluginConfig config = Mockito.mock(PluginConfig.class);
        Mockito.when(config.getBoolean("nativeUpdatePrompt", false)).thenReturn(true);
        Mockito.when(config.getBoolean("nativeUpdatePromptOnStoreCheck", false)).thenReturn(false);
        Mockito.when(config.getInt("nativeUpdatePromptCooldownHours", 24)).thenReturn(24);

        NativeUpdatePrompt.NativeUpdatePromptHost host = Mockito.mock(NativeUpdatePrompt.NativeUpdatePromptHost.class);
        Mockito.when(host.getNativeBuildVersion()).thenReturn("42");

        NativeUpdatePrompt prompt = new NativeUpdatePrompt(
            config,
            Mockito.mock(SharedPreferences.class),
            Mockito.mock(ee.forgr.capacitor_updater.Logger.class),
            host
        );
        prompt.resetPresentationStateForTesting();

        JSObject response = new JSObject();
        response.put("breaking", true);
        prompt.maybeShowForUpdateBlock(response);
        assertTrue(prompt.isPromptPresentationActiveForTesting());
        prompt.maybeShowForUpdateBlock(response);
        assertTrue(prompt.isPromptPresentationActiveForTesting());

        prompt.resetPresentationStateForTesting();
        assertFalse(prompt.isPromptPresentationActiveForTesting());
    }

    @Test
    public void showsInAllRegionsWhenCountryFilterUnset() {
        PluginConfig config = Mockito.mock(PluginConfig.class);
        Mockito.when(config.getBoolean("nativeUpdatePrompt", false)).thenReturn(true);
        Mockito.when(config.getBoolean("nativeUpdatePromptOnStoreCheck", false)).thenReturn(false);
        Mockito.when(config.getInt("nativeUpdatePromptCooldownHours", 24)).thenReturn(24);
        Mockito.when(config.getString("nativeUpdatePromptCountry", null)).thenReturn(null);

        NativeUpdatePrompt prompt = new NativeUpdatePrompt(
            config,
            Mockito.mock(SharedPreferences.class),
            Mockito.mock(ee.forgr.capacitor_updater.Logger.class),
            Mockito.mock(NativeUpdatePrompt.NativeUpdatePromptHost.class)
        );

        assertTrue(prompt.matchesCountryFilter());
    }

    @Test
    public void getAppUpdateInfoTriggersPromptOnlyWhenUpdateAvailable() {
        CapacitorUpdaterPlugin plugin = mock(CapacitorUpdaterPlugin.class, CALLS_REAL_METHODS);
        NativeUpdatePrompt prompt = mock(NativeUpdatePrompt.class);
        plugin.nativeUpdatePrompt = prompt;

        AppUpdateInfo notAvailable = mock(AppUpdateInfo.class);
        Mockito.when(notAvailable.updateAvailability()).thenReturn(UpdateAvailability.UPDATE_NOT_AVAILABLE);
        PluginCall call1 = mock(PluginCall.class);
        JSObject result1 = new JSObject();
        plugin.finishGetAppUpdateInfo(notAvailable, result1, call1);
        verify(call1, times(1)).resolve(result1);
        verify(prompt, never()).maybeShowForStoreUpdateAvailable();

        AppUpdateInfo available = mock(AppUpdateInfo.class);
        Mockito.when(available.updateAvailability()).thenReturn(UpdateAvailability.UPDATE_AVAILABLE);
        PluginCall call2 = mock(PluginCall.class);
        JSObject result2 = new JSObject();
        plugin.finishGetAppUpdateInfo(available, result2, call2);
        verify(call2, times(1)).resolve(result2);
        verify(prompt, times(1)).maybeShowForStoreUpdateAvailable();
    }

    @Test
    public void nativePromptBuildVersionUsesVersionCodeNotVersionName() {
        PackageInfo packageInfo = new PackageInfo();
        packageInfo.versionName = "9.9.9-marketing";
        packageInfo.versionCode = 4242;
        assertEquals("4242", CapacitorUpdaterPlugin.resolveNativeBuildVersion(packageInfo));
    }
}
