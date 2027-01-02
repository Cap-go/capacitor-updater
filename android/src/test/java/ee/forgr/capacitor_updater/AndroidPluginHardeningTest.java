package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.ArrayMap;
import android.webkit.WebView;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.ProcessLifecycleInitializer;
import androidx.lifecycle.ProcessLifecycleOwner;
import androidx.startup.AppInitializer;
import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.CapConfig;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginConfig;
import com.getcapacitor.PluginHandle;
import com.getcapacitor.WebViewListener;
import com.google.android.play.core.appupdate.AppUpdateInfo;
import com.google.android.play.core.appupdate.AppUpdateManager;
import com.google.android.play.core.appupdate.AppUpdateOptions;
import com.google.android.play.core.install.InstallStateUpdatedListener;
import com.google.android.play.core.install.model.AppUpdateType;
import com.google.android.play.core.install.model.UpdateAvailability;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Timer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

public class AndroidPluginHardeningTest {

    private static final class HardeningTestPlugin extends CapacitorUpdaterPlugin {

        Activity testActivity;
        Context testContext;
        PluginConfig testConfig;
        boolean reloadResult = true;
        boolean reloadWithoutWaitResult = true;
        int restoreLiveBundleCalls = 0;
        final List<String> notifiedEvents = new ArrayList<>();
        boolean runThreadsSynchronously = true;
        Long testMonotonicNowMs = null;

        @Override
        long monotonicNowMs() {
            return testMonotonicNowMs != null ? testMonotonicNowMs : super.monotonicNowMs();
        }

        @Override
        public androidx.appcompat.app.AppCompatActivity getActivity() {
            return testActivity instanceof androidx.appcompat.app.AppCompatActivity
                ? (androidx.appcompat.app.AppCompatActivity) testActivity
                : null;
        }

        @Override
        public Context getContext() {
            if (testContext != null) {
                return testContext;
            }
            return super.getContext();
        }

        @Override
        public PluginConfig getConfig() {
            if (testConfig != null) {
                return testConfig;
            }
            return super.getConfig();
        }

        @Override
        public Thread startNewThread(final Runnable function, final Number waitTime) {
            if (runThreadsSynchronously) {
                function.run();
                return new Thread();
            }
            return super.startNewThread(function, waitTime);
        }

        @Override
        protected boolean _reload() {
            return reloadResult;
        }

        @Override
        protected boolean reloadWithoutWaitingForAppReady() {
            return reloadWithoutWaitResult;
        }

        @Override
        protected void restoreLiveBundleStateAfterFailedReload() {
            restoreLiveBundleCalls++;
        }

        @Override
        protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {
            notifiedEvents.add(eventName);
        }
    }

    public static final class FakeScriptHandler {

        final AtomicInteger removeCalls = new AtomicInteger();

        public void remove() {
            removeCalls.incrementAndGet();
        }
    }

    private static void setField(final Object target, final String fieldName, final Object value) throws Exception {
        Class<?> clazz = target.getClass();
        while (clazz != null) {
            try {
                final Field field = clazz.getDeclaredField(fieldName);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new NoSuchFieldException(fieldName);
    }

    private static Object getField(final Object target, final String fieldName) throws Exception {
        Class<?> clazz = target.getClass();
        while (clazz != null) {
            try {
                final Field field = clazz.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new NoSuchFieldException(fieldName);
    }

    private static Object invokePrivate(
        final Object target,
        final String methodName,
        final Class<?>[] types,
        final Object... args
    ) throws Exception {
        Class<?> clazz = target.getClass();
        while (clazz != null) {
            try {
                final Method method = clazz.getDeclaredMethod(methodName, types);
                method.setAccessible(true);
                return method.invoke(target, args);
            } catch (NoSuchMethodException ignored) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new NoSuchMethodException(methodName);
    }

    // =========================================================================
    // Fix 1: Download deduplication & timeout recovery
    // =========================================================================

    @Test
    public void downloadDeduplication_tracksActiveAsyncCheckEvenAfterThreadExits() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Bridge bridge = mock(Bridge.class);
            final CapConfig capConfig = mock(CapConfig.class);
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getServerUrl()).thenReturn(null);

            plugin.implementation = updater;
            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setAutoUpdateModeForTesting("atBackground");
            setField(plugin, "updateUrl", "https://plugin.capgo.app/updates");

            // Simulate async OkHttp enqueue: getLatest returns without invoking callback yet.
            final AtomicInteger getLatestCalls = new AtomicInteger();
            doAnswer((inv) -> {
                getLatestCalls.incrementAndGet();
                return null;
            })
                .when(updater)
                .getLatest(anyString(), isNull(), any(Callback.class));

            assertEquals("queued", plugin.triggerBackgroundUpdateCheck());
            assertEquals(1, getLatestCalls.get());

            // The worker thread is already dead (not alive), yet the async check is still in flight.
            final Thread firstTask = (Thread) getField(plugin, "backgroundDownloadTask");
            assertNotNull(firstTask);
            assertFalse(firstTask.isAlive());
            assertTrue((Boolean) invokePrivate(plugin, "isDownloadStuckOrTimedOut", new Class<?>[0]));

            // Second trigger must deduplicate as already_running rather than launching a duplicate request.
            assertEquals("already_running", plugin.triggerBackgroundUpdateCheck());
            assertEquals(1, getLatestCalls.get());

            // Once timeout elapses, stuck state is cleared and a new check can proceed.
            setField(plugin, "downloadStartTimeMs", System.currentTimeMillis() - 600_001L);
            assertFalse((Boolean) invokePrivate(plugin, "isDownloadStuckOrTimedOut", new Class<?>[0]));
            assertEquals("queued", plugin.triggerBackgroundUpdateCheck());
            assertEquals(2, getLatestCalls.get());
        }
    }

    // =========================================================================
    // Fix 2: Per-call fresh SharedPreferences.Editor & no leaked preview fallback edits
    // =========================================================================

    @Test
    public void sharedPreferencesUpdates_obtainFreshEditorPerCallInsteadOfSharedEditor() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final SharedPreferences.Editor staleSharedEditor = mock(SharedPreferences.Editor.class, RETURNS_SELF);
            final SharedPreferences.Editor freshEditor1 = mock(SharedPreferences.Editor.class, RETURNS_SELF);
            final SharedPreferences.Editor freshEditor2 = mock(SharedPreferences.Editor.class, RETURNS_SELF);
            when(prefs.edit()).thenReturn(freshEditor1, freshEditor2);

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setField(plugin, "prefs", prefs);
            setField(plugin, "editor", staleSharedEditor);
            setField(plugin, "persistCustomId", true);
            setField(plugin, "currentBuildVersion", "42");

            final PluginCall call = mock(PluginCall.class);
            when(call.getString("customId")).thenReturn("  user-123  ");
            plugin.setCustomId(call);
            plugin.persistCurrentNativeBuildVersion();

            verify(freshEditor1).putString(CapacitorUpdaterPlugin.CUSTOM_ID_PREF_KEY, "  user-123  ");
            verify(freshEditor1).apply();
            assertEquals("  user-123  ", updater.customId);
            verify(freshEditor2).putString("LatestNativeBuildVersion", "42");
            verify(freshEditor2).apply();
            verifyNoInteractions(staleSharedEditor);
        }
    }

    @Test
    public void setPreview_doesNotPersistOrLeakFallbackKeysWhenSetFails() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final SharedPreferences.Editor sharedEditor = mock(SharedPreferences.Editor.class, RETURNS_SELF);
            final SharedPreferences.Editor freshEditor = mock(SharedPreferences.Editor.class, RETURNS_SELF);
            when(prefs.edit()).thenReturn(freshEditor);

            final BundleInfo current = new BundleInfo(BundleInfo.ID_BUILTIN, "1.0.0", BundleStatus.SUCCESS, new Date(), "");
            final BundleInfo previewBundle = new BundleInfo("prev-1", "2.0.0", BundleStatus.SUCCESS, new Date(), "sum");
            final String sessionsJson = new JSONObject().put("prev-1", new JSONObject().put("name", "Preview 1")).toString();
            when(prefs.getString("CapacitorUpdater.previewSessions", null)).thenReturn(sessionsJson);
            when(updater.getCurrentBundle()).thenReturn(current);
            when(updater.setPreviewFallbackBundle(BundleInfo.ID_BUILTIN)).thenReturn(true);
            when(updater.getBundleInfo("prev-1")).thenReturn(previewBundle);
            when(updater.hasListedBundleEntry("prev-1")).thenReturn(true);
            when(updater.list(false)).thenReturn(List.of(previewBundle));
            when(updater.set("prev-1")).thenReturn(false);

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setField(plugin, "prefs", prefs);
            setField(plugin, "editor", sharedEditor);
            setField(plugin, "allowPreview", true);

            final PluginCall call = mock(PluginCall.class);
            when(call.getString("id")).thenReturn("prev-1");
            plugin.setPreview(call);

            verify(call).reject("Preview prev-1 cannot be applied");
            verify(updater).setPreviewFallbackBundle(null);
            verify(freshEditor, never()).apply();
            verify(freshEditor, never()).commit();
            verifyNoInteractions(sharedEditor);
            assertFalse(plugin.hasActivePreviewSession());
        }
    }

    @Test
    public void setPreview_andShakeMenu_rejectWithoutStagingWhenFallbackSaveFails() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final SharedPreferences.Editor freshEditor = mock(SharedPreferences.Editor.class, RETURNS_SELF);
            when(prefs.edit()).thenReturn(freshEditor);

            final BundleInfo current = new BundleInfo(BundleInfo.ID_BUILTIN, "1.0.0", BundleStatus.SUCCESS, new Date(), "");
            final BundleInfo previewBundle = new BundleInfo("prev-fb", "2.0.0", BundleStatus.SUCCESS, new Date(), "sum");
            final String sessionsJson = new JSONObject().put("prev-fb", new JSONObject().put("name", "Preview FB")).toString();
            when(prefs.getString("CapacitorUpdater.previewSessions", null)).thenReturn(sessionsJson);
            when(updater.getCurrentBundle()).thenReturn(current);
            when(updater.setPreviewFallbackBundle(BundleInfo.ID_BUILTIN)).thenReturn(false);
            when(updater.getBundleInfo("prev-fb")).thenReturn(previewBundle);
            when(updater.hasListedBundleEntry("prev-fb")).thenReturn(true);
            when(updater.list(false)).thenReturn(List.of(previewBundle));

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setField(plugin, "prefs", prefs);
            setField(plugin, "allowPreview", true);

            final PluginCall call = mock(PluginCall.class);
            when(call.getString("id")).thenReturn("prev-fb");
            plugin.setPreview(call);

            verify(call).reject("Could not save current bundle as preview fallback");
            assertFalse(plugin.setPreviewFromShakeMenu("prev-fb"));
            verify(updater, never()).set(anyString());
            verify(freshEditor, never()).apply();
            verify(freshEditor, never()).commit();
            assertFalse(plugin.hasActivePreviewSession());
        }
    }

    // =========================================================================
    // Fix 3: readyGenerationScript() setter trap & ScriptHandler cleanup
    // =========================================================================

    @Test
    public void readyGenerationScript_includesSetterTrapAndReturnsTrueWhenAlreadyArmed() {
        final String script = CapacitorUpdaterPlugin.readyGenerationScript(7);
        assertTrue(script.contains("window.__CAPGO_READY_GEN=7"));
        assertTrue(script.contains("if(cap.__capgoNativePromise){window.__capgoReadyBridge=true;stop();return true;}"));
        assertTrue(script.contains("Object.defineProperty(window,'Capacitor'"));
        assertTrue(script.contains("Object.defineProperty(cap,'nativePromise'"));
        assertTrue(script.contains("setInterval("));
    }

    @Test
    public void handleOnDestroyInternal_removesDocumentStartScriptHandlers() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final FakeScriptHandler readyHandler = new FakeScriptHandler();
            final FakeScriptHandler statsHandler = new FakeScriptHandler();
            plugin.setLoggerForTesting(mock(Logger.class));
            setField(plugin, "readyGenerationScriptHandler", readyHandler);
            setField(plugin, "webViewStatsScriptHandler", statsHandler);

            invokePrivate(plugin, "handleOnDestroyInternal", new Class<?>[0]);

            assertEquals(1, readyHandler.removeCalls.get());
            assertEquals(1, statsHandler.removeCalls.get());
            assertNull(getField(plugin, "readyGenerationScriptHandler"));
            assertNull(getField(plugin, "webViewStatsScriptHandler"));
        }
    }

    // =========================================================================
    // Fix 4: Play Core performImmediateUpdate / startFlexibleUpdate permanent wedge
    // =========================================================================

    @Test
    public void performImmediateUpdate_clearsPendingCallOnFalseStartOrException() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            plugin.testActivity = mock(androidx.appcompat.app.AppCompatActivity.class);
            plugin.setLoggerForTesting(mock(Logger.class));

            final AppUpdateManager manager = mock(AppUpdateManager.class);
            final AppUpdateInfo info = mock(AppUpdateInfo.class);
            when(info.updateAvailability()).thenReturn(UpdateAvailability.UPDATE_AVAILABLE);
            when(info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE)).thenReturn(true);
            setField(plugin, "appUpdateManager", manager);
            setField(plugin, "cachedAppUpdateInfo", info);

            // Case 1: startUpdateFlowForResult returns false
            when(manager.startUpdateFlowForResult(eq(info), any(Activity.class), any(AppUpdateOptions.class), anyInt())).thenReturn(false);
            final PluginCall call1 = mock(PluginCall.class);
            plugin.performImmediateUpdate(call1);

            verify(manager, times(1)).startUpdateFlowForResult(
                eq(info),
                eq(plugin.testActivity),
                argThat((opts) -> opts != null && opts.appUpdateType() == AppUpdateType.IMMEDIATE),
                eq(CapacitorUpdaterPlugin.APP_UPDATE_REQUEST_CODE)
            );
            verify(call1).setKeepAlive(true);
            verify(call1).setKeepAlive(false);
            ArgumentCaptor<JSObject> res1 = ArgumentCaptor.forClass(JSObject.class);
            verify(call1).resolve(res1.capture());
            assertEquals(2, res1.getValue().getInt("code"));
            assertNull(getField(plugin, "pendingAppUpdateCall"));

            // Case 2: startUpdateFlowForResult throws — must still clear pending call and resolve RESULT_FAILED
            clearInvocations(manager);
            when(manager.startUpdateFlowForResult(eq(info), any(Activity.class), any(AppUpdateOptions.class), anyInt())).thenThrow(
                new RuntimeException("boom")
            );
            final PluginCall call2 = mock(PluginCall.class);
            plugin.performImmediateUpdate(call2);

            verify(manager, times(1)).startUpdateFlowForResult(
                eq(info),
                eq(plugin.testActivity),
                argThat((opts) -> opts != null && opts.appUpdateType() == AppUpdateType.IMMEDIATE),
                eq(CapacitorUpdaterPlugin.APP_UPDATE_REQUEST_CODE)
            );
            verify(call2).setKeepAlive(false);
            ArgumentCaptor<JSObject> res2 = ArgumentCaptor.forClass(JSObject.class);
            verify(call2).resolve(res2.capture());
            assertEquals(2, res2.getValue().getInt("code"));
            assertNull(getField(plugin, "pendingAppUpdateCall"));
        }
    }

    @Test
    public void startFlexibleUpdate_preservesActiveListenerWhenAlreadyInProgressAndCleansUpOnFailure() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            plugin.testActivity = mock(androidx.appcompat.app.AppCompatActivity.class);
            plugin.setLoggerForTesting(mock(Logger.class));

            final AppUpdateManager manager = mock(AppUpdateManager.class);
            final AppUpdateInfo info = mock(AppUpdateInfo.class);
            when(info.updateAvailability()).thenReturn(UpdateAvailability.UPDATE_AVAILABLE);
            when(info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)).thenReturn(true);
            final InstallStateUpdatedListener activeListener = mock(InstallStateUpdatedListener.class);
            final PluginCall existingCall = mock(PluginCall.class);

            setField(plugin, "appUpdateManager", manager);
            setField(plugin, "cachedAppUpdateInfo", info);
            setField(plugin, "installStateUpdatedListener", activeListener);
            setField(plugin, "pendingAppUpdateCall", existingCall);

            // Concurrent call must reject WITHOUT unregistering/replacing activeListener
            final PluginCall concurrentCall = mock(PluginCall.class);
            plugin.startFlexibleUpdate(concurrentCall);

            verify(concurrentCall).reject("An app update flow is already in progress");
            verify(manager, never()).unregisterListener(any());
            verify(manager, never()).registerListener(any());
            assertSame(activeListener, getField(plugin, "installStateUpdatedListener"));

            // Clear pending call (simulating an accepted flexible download whose listener is still active),
            // then simulate a second startFlexibleUpdate whose startUpdateFlowForResult returns false.
            setField(plugin, "pendingAppUpdateCall", null);
            when(
                manager.startUpdateFlowForResult(
                    eq(info),
                    eq(plugin.testActivity),
                    any(AppUpdateOptions.class),
                    eq(CapacitorUpdaterPlugin.APP_UPDATE_REQUEST_CODE)
                )
            ).thenReturn(false);
            final PluginCall failingCall = mock(PluginCall.class);
            plugin.startFlexibleUpdate(failingCall);

            final ArgumentCaptor<AppUpdateOptions> optionsCaptor = ArgumentCaptor.forClass(AppUpdateOptions.class);
            verify(manager, times(1)).startUpdateFlowForResult(
                eq(info),
                eq(plugin.testActivity),
                optionsCaptor.capture(),
                eq(CapacitorUpdaterPlugin.APP_UPDATE_REQUEST_CODE)
            );
            assertEquals(AppUpdateType.FLEXIBLE, optionsCaptor.getValue().appUpdateType());
            verify(failingCall).setKeepAlive(false);
            // A refused second flexible start must NOT detach the listener for the accepted download.
            verify(manager, never()).unregisterListener(any());
            verify(manager, never()).registerListener(any());
            assertSame(activeListener, getField(plugin, "installStateUpdatedListener"));
            assertNull(getField(plugin, "pendingAppUpdateCall"));
            ArgumentCaptor<JSObject> res = ArgumentCaptor.forClass(JSObject.class);
            verify(failingCall).resolve(res.capture());
            assertEquals(2, res.getValue().getInt("code"));

            // Throwing from startUpdateFlowForResult must also preserve activeListener.
            when(
                manager.startUpdateFlowForResult(
                    eq(info),
                    eq(plugin.testActivity),
                    any(AppUpdateOptions.class),
                    eq(CapacitorUpdaterPlugin.APP_UPDATE_REQUEST_CODE)
                )
            ).thenThrow(new RuntimeException("Play Core error"));
            final PluginCall throwingCall = mock(PluginCall.class);
            plugin.startFlexibleUpdate(throwingCall);
            verify(manager, times(2)).startUpdateFlowForResult(
                eq(info),
                eq(plugin.testActivity),
                any(AppUpdateOptions.class),
                eq(CapacitorUpdaterPlugin.APP_UPDATE_REQUEST_CODE)
            );
            verify(throwingCall).setKeepAlive(false);
            ArgumentCaptor<JSObject> throwRes = ArgumentCaptor.forClass(JSObject.class);
            verify(throwingCall).resolve(throwRes.capture());
            assertEquals(2, throwRes.getValue().getInt("code"));
            verify(manager, never()).unregisterListener(any());
            verify(manager, never()).registerListener(any());
            assertSame(activeListener, getField(plugin, "installStateUpdatedListener"));
            assertNull(getField(plugin, "pendingAppUpdateCall"));

            // When Play accepts the new start, swap in the replacement listener and unregister the old one.
            when(
                manager.startUpdateFlowForResult(
                    eq(info),
                    eq(plugin.testActivity),
                    any(AppUpdateOptions.class),
                    eq(CapacitorUpdaterPlugin.APP_UPDATE_REQUEST_CODE)
                )
            ).thenReturn(true);
            final PluginCall acceptedCall = mock(PluginCall.class);
            plugin.startFlexibleUpdate(acceptedCall);
            final ArgumentCaptor<InstallStateUpdatedListener> registeredCaptor = ArgumentCaptor.forClass(InstallStateUpdatedListener.class);
            verify(manager, times(1)).registerListener(registeredCaptor.capture());
            final InstallStateUpdatedListener replacementListener = registeredCaptor.getValue();
            assertNotNull(replacementListener);
            assertNotSame(activeListener, replacementListener);
            verify(manager, times(1)).unregisterListener(activeListener);
            assertSame(replacementListener, getField(plugin, "installStateUpdatedListener"));
            assertSame(acceptedCall, getField(plugin, "pendingAppUpdateCall"));

            // If destroy runs mid-start (while startUpdateFlowForResult executes), no listener or pending call remains.
            setField(plugin, "pendingAppUpdateCall", null);
            final PluginCall midDestroyCall = mock(PluginCall.class);
            when(
                manager.startUpdateFlowForResult(
                    eq(info),
                    eq(plugin.testActivity),
                    any(AppUpdateOptions.class),
                    eq(CapacitorUpdaterPlugin.APP_UPDATE_REQUEST_CODE)
                )
            ).thenAnswer((inv) -> {
                plugin.handleOnDestroy();
                return true;
            });
            plugin.startFlexibleUpdate(midDestroyCall);
            verify(midDestroyCall, times(1)).reject("Activity destroyed while app update flow was in progress");
            verify(midDestroyCall, never()).resolve(any(JSObject.class));
            verify(manager, times(1)).registerListener(any());
            verify(manager, times(1)).unregisterListener(replacementListener);
            assertNull(getField(plugin, "pendingAppUpdateCall"));
            assertNull(getField(plugin, "installStateUpdatedListener"));
        }
    }

    // =========================================================================
    // Fix 5: set(), preview setters, and ShakeMenu reload rollback consistency
    // =========================================================================

    @Test
    public void set_restoresPreviousStateAndSkipsSetEventWhenReloadFails() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final CapgoUpdater.ResetState previousState = mock(CapgoUpdater.ResetState.class);
            final BundleInfo target = new BundleInfo("bundle-2", "2.0.0", BundleStatus.PENDING, new Date(), "sum");

            when(updater.captureResetState()).thenReturn(previousState);
            when(updater.set("bundle-2")).thenReturn(true);
            when(updater.getBundleInfo("bundle-2")).thenReturn(target);
            when(updater.getCurrentBundle()).thenReturn(target);

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.reloadResult = false;

            final PluginCall call = mock(PluginCall.class);
            when(call.getString("id")).thenReturn("  bundle-2  ");
            plugin.set(call);

            verify(updater).restoreResetStatePreservingNextBundle(previousState);
            assertEquals(1, plugin.restoreLiveBundleCalls);
            assertFalse(plugin.notifiedEvents.contains("set"));
            verify(call).reject("Reload failed after setting bundle bundle-2");
        }
    }

    @Test
    public void setPreview_restoresPreviousStateWhenReloadFails() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final CapgoUpdater.ResetState previousState = mock(CapgoUpdater.ResetState.class);
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final BundleInfo current = new BundleInfo(BundleInfo.ID_BUILTIN, "1.0.0", BundleStatus.SUCCESS, new Date(), "");
            final BundleInfo previewBundle = new BundleInfo("prev-2", "2.0.0", BundleStatus.SUCCESS, new Date(), "sum");
            final String sessionsJson = new JSONObject().put("prev-2", new JSONObject().put("name", "Preview 2")).toString();

            when(prefs.getString("CapacitorUpdater.previewSessions", null)).thenReturn(sessionsJson);
            when(updater.getCurrentBundle()).thenReturn(current);
            when(updater.setPreviewFallbackBundle(BundleInfo.ID_BUILTIN)).thenReturn(true);
            when(updater.captureResetState()).thenReturn(previousState);
            when(updater.getBundleInfo("prev-2")).thenReturn(previewBundle);
            when(updater.hasListedBundleEntry("prev-2")).thenReturn(true);
            when(updater.list(false)).thenReturn(List.of(previewBundle));
            when(updater.set("prev-2")).thenReturn(true);

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.reloadWithoutWaitResult = false;
            setField(plugin, "prefs", prefs);
            setField(plugin, "allowPreview", true);

            final PluginCall call = mock(PluginCall.class);
            when(call.getString("id")).thenReturn("prev-2");
            plugin.setPreview(call);

            verify(updater).setPreviewFallbackBundle(null);
            verify(updater).restoreResetStatePreservingNextBundle(previousState);
            assertEquals(1, plugin.restoreLiveBundleCalls);
            assertFalse(plugin.hasActivePreviewSession());
            assertFalse(plugin.notifiedEvents.contains("set"));
            verify(call).reject("Reload failed after setting preview prev-2");
        }
    }

    @Test
    public void applyBundleFromShakeMenu_rollsBackOnFailureAndClearsNextOnSuccess() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final CapgoUpdater.ResetState previousState = mock(CapgoUpdater.ResetState.class);
            final BundleInfo target = new BundleInfo("shake-1", "3.0.0", BundleStatus.PENDING, new Date(), "sum");

            when(updater.captureResetState()).thenReturn(previousState);
            when(updater.set(target)).thenReturn(true);
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            plugin.reloadWithoutWaitResult = false;
            assertFalse(plugin.applyBundleFromShakeMenu(target));
            verify(updater).restoreResetStatePreservingNextBundle(previousState);
            verify(updater, never()).clearNextBundleIfMatches(anyString());
            assertFalse(plugin.notifiedEvents.contains("set"));

            plugin.reloadWithoutWaitResult = true;
            assertTrue(plugin.applyBundleFromShakeMenu(target));
            verify(updater).clearNextBundleIfMatches("shake-1");
            assertTrue(plugin.notifiedEvents.contains("set"));
        }
    }

    // =========================================================================
    // Fix 6: DelayUpdateUtils vacuous background delay & .apply() writes
    // =========================================================================

    @Test
    public void delayUpdateUtils_keepsBackgroundDelayWhenNoTimestampRecordedAndUsesApply() throws Exception {
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor staleEditor = mock(SharedPreferences.Editor.class, RETURNS_SELF);
        final SharedPreferences.Editor freshEditor = mock(SharedPreferences.Editor.class, RETURNS_SELF);
        when(prefs.edit()).thenReturn(freshEditor);

        final JSONArray stored = new JSONArray().put(new JSONObject().put("kind", "background").put("value", "5000"));
        when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString())).thenReturn(stored.toString());
        when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_MODE_PREFERENCES), anyString())).thenReturn(
            DelayUpdateUtils.DELAY_CONDITION_MODE_AND
        );
        when(prefs.getLong(eq(DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY), anyLong())).thenReturn(0L);

        final DelayUpdateUtils utils = new DelayUpdateUtils(prefs, staleEditor, new Version("1.0.0"), mock(Logger.class));
        utils.checkCancelDelay(DelayUpdateUtils.CancelDelaySource.FOREGROUND);

        final ArgumentCaptor<String> saved = ArgumentCaptor.forClass(String.class);
        verify(freshEditor).putString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), saved.capture());
        verify(freshEditor).apply();
        verify(freshEditor, never()).commit();
        verifyNoInteractions(staleEditor);

        final JSONArray remaining = new JSONArray(saved.getValue());
        assertEquals(1, remaining.length());
        assertEquals("background", remaining.getJSONObject(0).getString("kind"));

        utils.setBackgroundTimestamp(123456L);
        utils.unsetBackgroundTimestamp();
        verify(freshEditor).putLong(DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY, 123456L);
        verify(freshEditor).remove(DelayUpdateUtils.BACKGROUND_TIMESTAMP_KEY);
        verify(freshEditor, times(2)).apply();
        verify(freshEditor, times(1)).commit();
    }

    // =========================================================================
    // Fix 7: autoSplashscreen background guard & side-effect-free background check
    // =========================================================================

    @Test
    public void autoSplashscreen_doesNotScheduleInBackgroundAndPreservesAtInstallFlag() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Bridge bridge = mock(Bridge.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final DelayUpdateUtils delayUtils = mock(DelayUpdateUtils.class);
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final BundleInfo builtin = new BundleInfo(BundleInfo.ID_BUILTIN, "1.0.0", BundleStatus.SUCCESS, new Date(), "");

            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getServerUrl()).thenReturn(null);
            when(updater.getCurrentBundle()).thenReturn(builtin);
            when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString())).thenReturn("[]");
            when(delayUtils.parseDelayConditions(anyString())).thenReturn(new ArrayList<>());

            plugin.implementation = updater;
            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setAutoUpdateModeForTesting("atInstall");
            setField(plugin, "prefs", prefs);
            setField(plugin, "delayUpdateUtils", delayUtils);
            setField(plugin, "updateUrl", "https://plugin.capgo.app/updates");
            setField(plugin, "autoSplashscreen", true);
            setField(plugin, "autoSplashscreenTimeout", 5000);
            setField(plugin, "wasRecentlyInstalledOrUpdated", true);

            // Moving to background must NOT consume wasRecentlyInstalledOrUpdated and must NOT arm timeout.
            plugin.appMovedToBackground();
            assertTrue((Boolean) getField(plugin, "wasRecentlyInstalledOrUpdated"));
            assertFalse(plugin.hasSplashscreenTimeoutScheduledForTesting());

            // Simulate stale timeout flag and return to foreground: must reset flag and arm timeout.
            setField(plugin, "autoSplashscreenTimedOut", true);
            setField(plugin, "appReadyTimeout", 1);
            doNothing().when(updater).getLatest(anyString(), isNull(), any(Callback.class));
            plugin.appMovedToForeground();

            assertFalse((Boolean) getField(plugin, "autoSplashscreenTimedOut"));
            assertTrue(plugin.hasSplashscreenTimeoutScheduledForTesting());
            // backgroundDownload() consumed atInstall on foreground, proving it was preserved across backgrounding.
            assertFalse((Boolean) getField(plugin, "wasRecentlyInstalledOrUpdated"));
        }
    }

    // =========================================================================
    // Fix 8: Bridge config, periodicCheckTimer, handleOnDestroyInternal, Logger
    // =========================================================================

    @Test
    public void autoUpdateChecks_useBridgeConfigWithoutActivityAndDoNotCallLoadDefault() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class);
            MockedStatic<CapConfig> capConfigStatic = mockStatic(CapConfig.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            capConfigStatic.when(() -> CapConfig.loadDefault(any())).thenThrow(new AssertionError("Should not call CapConfig.loadDefault"));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final Bridge bridge = mock(Bridge.class);
            final CapConfig capConfig = mock(CapConfig.class);
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getServerUrl()).thenReturn(null);

            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setAutoUpdateModeForTesting("atBackground");
            setField(plugin, "updateUrl", "https://plugin.capgo.app/updates");

            final PluginCall enabledCall = mock(PluginCall.class);
            plugin.isAutoUpdateEnabled(enabledCall);
            final ArgumentCaptor<JSObject> enabledRes = ArgumentCaptor.forClass(JSObject.class);
            verify(enabledCall).resolve(enabledRes.capture());
            assertTrue(enabledRes.getValue().getBoolean("enabled"));

            final PluginCall availCall = mock(PluginCall.class);
            plugin.isAutoUpdateAvailable(availCall);
            final ArgumentCaptor<JSObject> availRes = ArgumentCaptor.forClass(JSObject.class);
            verify(availCall).resolve(availRes.capture());
            assertTrue(availRes.getValue().getBoolean("available"));
        }
    }

    @Test
    public void handleOnDestroyInternal_isolatesFailuresCancelsTimerAndReleasesResources() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class);
            MockedConstruction<Timer> timers = mockConstruction(Timer.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Logger logger = mock(Logger.class);
            final Bridge bridge = mock(Bridge.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final DelayUpdateUtils delayUtils = mock(DelayUpdateUtils.class);
            final ShakeMenuController shakeMenu = mock(ShakeMenuController.class);
            final WebViewListener statsListener = mock(WebViewListener.class);
            final WebViewListener renderGoneListener = mock(WebViewListener.class);
            final PluginCall pendingUpdateCall = mock(PluginCall.class);

            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getServerUrl()).thenReturn(null);
            doThrow(new RuntimeException("delay boom")).when(delayUtils).checkCancelDelay(any());
            doThrow(new RuntimeException("shake boom")).when(shakeMenu).stop();

            updater.activity = mock(Activity.class);
            plugin.implementation = updater;
            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(logger);
            plugin.setAutoUpdateModeForTesting("atBackground");
            setField(plugin, "updateUrl", "https://plugin.capgo.app/updates");
            setField(plugin, "periodCheckDelay", 600_000);
            setField(plugin, "delayUpdateUtils", delayUtils);
            setField(plugin, "shakeMenu", shakeMenu);
            setField(plugin, "webViewStatsListener", statsListener);
            setField(plugin, "webViewRenderProcessGoneListener", renderGoneListener);
            setField(plugin, "pendingAppUpdateCall", pendingUpdateCall);

            plugin.checkForUpdateAfterDelay();
            final Timer firstTimer = (Timer) getField(plugin, "periodicCheckTimer");
            assertNotNull(firstTimer);

            plugin.checkForUpdateAfterDelay();
            final Timer secondTimer = (Timer) getField(plugin, "periodicCheckTimer");
            assertNotNull(secondTimer);
            assertNotSame(firstTimer, secondTimer);
            verify(firstTimer, times(1)).cancel();

            // Destroy with null getActivity() and throwing cleanup steps
            plugin.testActivity = null;
            plugin.testConfig = mock(PluginConfig.class);
            AppUpdateManager manager = mock(AppUpdateManager.class);
            InstallStateUpdatedListener listener = mock(InstallStateUpdatedListener.class);
            setField(plugin, "appUpdateManager", manager);
            setField(plugin, "installStateUpdatedListener", listener);
            org.mockito.Mockito.doAnswer((inv) -> {
                assertFalse(CapacitorUpdaterPlugin.isInstanceLoaded());
                assertNull(CapacitorUpdaterPlugin.currentPlugin());
                return null;
            })
                .when(manager)
                .unregisterListener(listener);
            CapacitorUpdaterPlugin.registerLoadedPlugin(plugin);
            invokePrivate(plugin, "handleOnDestroyInternal", new Class<?>[0]);

            verify(manager).unregisterListener(listener);
            verify(secondTimer, times(1)).cancel();
            assertNull(getField(plugin, "periodicCheckTimer"));
            assertNull(getField(plugin, "pendingAppUpdateCall"));
            assertNull(updater.activity);
            verify(pendingUpdateCall).setKeepAlive(false);
            verify(pendingUpdateCall).reject(anyString());
            verify(bridge).removeWebViewListener(statsListener);
            verify(bridge).removeWebViewListener(renderGoneListener);
            verify(logger).setBridge(null);
            verify(updater).releaseStatsOwnership();
            verify(updater).shutdown();
            final Handler mainHandler = (Handler) getField(plugin, "mainHandler");
            verify(mainHandler).removeCallbacksAndMessages(null);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void logger_handlesSilentLevelAndBridgeEvalFailureWithoutThrowing() {
        final Map<Object, Object> backing = new HashMap<>();
        try (
            MockedConstruction<ArrayMap> arrayMaps = mockConstruction(ArrayMap.class, (mock, ctx) -> {
                doAnswer((inv) -> {
                    backing.putAll(inv.getArgument(0));
                    return null;
                })
                    .when(mock)
                    .putAll(any(Map.class));
                when(mock.get(any())).thenAnswer((inv) -> backing.get(inv.getArgument(0)));
                when(mock.put(any(), any())).thenAnswer((inv) -> backing.put(inv.getArgument(0), inv.getArgument(1)));
            })
        ) {
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            doThrow(new RuntimeException("webview destroyed")).when(bridge).eval(anyString(), isNull());

            final Logger logger = new Logger("CapgoUpdater", new Logger.Options(Logger.LogLevel.debug, null, false));
            logger.setBridge(bridge);

            // Must not throw StringIndexOutOfBoundsException on empty silent label
            logger.logWithTagAtLevel(Logger.LogLevel.silent, "", "CapgoUpdater", "silent msg");
            // Must swallow bridge.eval exception cleanly
            logger.info("info msg");
            verify(bridge).eval(anyString(), isNull());
        }
    }

    // =========================================================================
    // Fix 10: Version, AppLifecycleObserver, NativeUpdatePrompt, DeviceIdHelper,
    //         readResponseBody, parsePreviewPayloadResponse, waitForCleanup,
    //         Coyote Time trimming (ShakeMenu & ShakeDetector tests live in
    //         src/testShakeMenu when shakeMenu feature is enabled)
    // =========================================================================

    @Test
    public void version_safeParseLongClampsOverflowing19DigitNumber() {
        final Version huge = new Version("9999999999999999999.2.3");
        assertEquals(Long.MAX_VALUE, huge.getMajor());
        assertEquals(2L, huge.getMinor());
        assertEquals(3L, huge.getPatch());
    }

    @Test
    public void appLifecycleObserver_setsRegisteredBeforeAddObserverAndRevertsOnFailure() {
        final Context context = mock(Context.class);
        when(context.getApplicationContext()).thenReturn(context);
        final AppInitializer initializer = mock(AppInitializer.class);
        final LifecycleOwner owner = mock(LifecycleOwner.class);
        final Lifecycle lifecycle = mock(Lifecycle.class);
        when(owner.getLifecycle()).thenReturn(lifecycle);

        try (
            MockedStatic<AppInitializer> appInit = mockStatic(AppInitializer.class);
            MockedStatic<ProcessLifecycleOwner> processOwner = mockStatic(ProcessLifecycleOwner.class)
        ) {
            appInit.when(() -> AppInitializer.getInstance(context)).thenReturn(initializer);
            processOwner.when(ProcessLifecycleOwner::get).thenReturn(owner);

            final AtomicBoolean registeredDuringSyncOnStart = new AtomicBoolean(false);
            final AppLifecycleObserver[] holder = new AppLifecycleObserver[1];
            holder[0] = new AppLifecycleObserver(
                new AppLifecycleObserver.AppLifecycleListener() {
                    @Override
                    public void onAppMovedToForeground() {
                        registeredDuringSyncOnStart.set(holder[0].isRegistered());
                    }

                    @Override
                    public void onAppMovedToBackground() {}
                },
                mock(Logger.class)
            );
            doAnswer((inv) -> {
                holder[0].onStart(owner);
                return null;
            })
                .when(lifecycle)
                .addObserver(holder[0]);

            holder[0].register(context);
            assertTrue(registeredDuringSyncOnStart.get());
            assertTrue(holder[0].isRegistered());

            // Failure during addObserver before attach reverts isRegistered back to false
            final AppLifecycleObserver failing = new AppLifecycleObserver(null, mock(Logger.class));
            doThrow(new IllegalStateException("main thread required")).when(lifecycle).addObserver(failing);
            failing.register(context);
            assertFalse(failing.isRegistered());

            // Failure inside synchronous onStart listener must NOT escape onStart (keeps LifecycleRegistry intact)
            final AtomicBoolean addObserverCompletedCleanly = new AtomicBoolean(false);
            final AppLifecycleObserver[] throwingHolder = new AppLifecycleObserver[1];
            throwingHolder[0] = new AppLifecycleObserver(
                new AppLifecycleObserver.AppLifecycleListener() {
                    @Override
                    public void onAppMovedToForeground() {
                        throw new RuntimeException("foreground boom");
                    }

                    @Override
                    public void onAppMovedToBackground() {}
                },
                mock(Logger.class)
            );
            doAnswer((inv) -> {
                throwingHolder[0].onStart(owner);
                addObserverCompletedCleanly.set(true);
                return null;
            })
                .when(lifecycle)
                .addObserver(throwingHolder[0]);
            throwingHolder[0].register(context);
            assertTrue(addObserverCompletedCleanly.get());
            assertTrue(throwingHolder[0].isRegistered());
            throwingHolder[0].unregister();
            verify(lifecycle).removeObserver(throwingHolder[0]);
            assertFalse(throwingHolder[0].isRegistered());
        }
    }

    @Test
    public void nativeUpdatePrompt_handlesBackwardClockJumpAndBlankFallbackStrings() {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            NativeUpdatePrompt.resetSessionStateForTesting();

            final PluginConfig config = mock(PluginConfig.class);
            when(config.getBoolean("nativeUpdatePrompt", false)).thenReturn(true);
            when(config.getInt("nativeUpdatePromptCooldownHours", 24)).thenReturn(24);

            final SharedPreferences prefs = mock(SharedPreferences.class);
            when(prefs.getString(NativeUpdatePrompt.PREF_LAST_NATIVE_VERSION, "")).thenReturn("10");
            // Simulate a future timestamp (device clock jumped backward)
            when(prefs.getLong(NativeUpdatePrompt.PREF_LAST_SHOWN_MS, 0L)).thenReturn(System.currentTimeMillis() + 60_000L);

            final NativeUpdatePrompt prompt = new NativeUpdatePrompt(
                config,
                prefs,
                mock(Logger.class),
                mock(NativeUpdatePrompt.NativeUpdatePromptHost.class)
            );
            assertTrue(prompt.shouldShowForNativeVersion("10"));

            assertEquals("Update", NativeUpdatePrompt.nonBlankOrDefault("   ", "Update"));
            assertEquals("Custom Title", NativeUpdatePrompt.nonBlankOrDefault("  Custom Title  ", "Update"));
        }
    }

    @Test
    public void deviceIdHelper_persistsNewIdSynchronouslyWhenKeystoreUnavailableAndSkipsUnchangedWrite() {
        DeviceIdHelper.resetPersistenceStateForTesting();
        final Context context = mock(Context.class);
        when(context.getSharedPreferences(anyString(), anyInt())).thenThrow(new RuntimeException("no keystore in JVM test"));

        final SharedPreferences legacyPrefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class, RETURNS_SELF);
        when(legacyPrefs.edit()).thenReturn(editor);
        when(editor.commit()).thenReturn(true);

        // First call: no existing ID and Keystore unavailable -> persists synchronously with checked commit()
        when(legacyPrefs.getString("appUUID", null)).thenReturn(null);
        final String generated = DeviceIdHelper.getOrCreateDeviceId(context, legacyPrefs);
        assertNotNull(generated);
        assertFalse(generated.isEmpty());
        verify(editor).putString("appUUID", generated);
        verify(editor).commit();
        verify(editor, never()).apply();

        // Second call: same lowercase durable ID already stored -> skips redundant edit/write completely
        reset(editor);
        when(legacyPrefs.getString("appUUID", null)).thenReturn(generated);
        assertEquals(generated, DeviceIdHelper.getOrCreateDeviceId(context, legacyPrefs));
        verifyNoInteractions(editor);

        // If synchronous commit fails when neither store holds a durable copy -> does NOT throw (load continues),
        // and a same-process retry does not treat the unpersisted value as durable
        reset(editor);
        when(legacyPrefs.getString("appUUID", null)).thenReturn(null);
        when(editor.commit()).thenReturn(false);
        final String failedId = DeviceIdHelper.getOrCreateDeviceId(context, legacyPrefs);
        assertNotNull(failedId);
        assertFalse(failedId.isEmpty());
        verify(editor).commit();

        reset(editor);
        when(legacyPrefs.getString("appUUID", null)).thenReturn(failedId);
        when(editor.commit()).thenReturn(true);
        final String retriedId = DeviceIdHelper.getOrCreateDeviceId(context, legacyPrefs);
        assertNotNull(retriedId);
        assertFalse(retriedId.isEmpty());
        verify(editor).commit();

        // Existing uppercase legacy UUID with failed normalization commit -> retains normalized identity and retries commit
        DeviceIdHelper.resetPersistenceStateForTesting();
        reset(editor);
        when(legacyPrefs.getString("appUUID", null)).thenReturn("ABCDEF01-2345-6789-ABCD-EF0123456789");
        when(editor.commit()).thenReturn(false);
        assertEquals("abcdef01-2345-6789-abcd-ef0123456789", DeviceIdHelper.getOrCreateDeviceId(context, legacyPrefs));
        verify(editor).putString("appUUID", "abcdef01-2345-6789-abcd-ef0123456789");
        verify(editor).commit();

        // Same-process retry reading lowercased in-memory value keeps the same identity and retries commit()
        reset(editor);
        when(legacyPrefs.getString("appUUID", null)).thenReturn("abcdef01-2345-6789-abcd-ef0123456789");
        when(editor.commit()).thenReturn(true);
        assertEquals("abcdef01-2345-6789-abcd-ef0123456789", DeviceIdHelper.getOrCreateDeviceId(context, legacyPrefs));
        verify(editor).putString("appUUID", "abcdef01-2345-6789-abcd-ef0123456789");
        verify(editor).commit();

        // Now durable -> skips redundant write
        reset(editor);
        assertEquals("abcdef01-2345-6789-abcd-ef0123456789", DeviceIdHelper.getOrCreateDeviceId(context, legacyPrefs));
        verifyNoInteractions(editor);

        DeviceIdHelper.resetPersistenceStateForTesting();
    }

    @Test
    public void previewPayload_capsResponseBodyAt2MBAndChecksHttpStatusBeforeJsonParse() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final HardeningTestPlugin plugin = new HardeningTestPlugin();

            final byte[] oversized = new byte[2 * 1024 * 1024 + 1];
            final IOException sizeError = assertThrows(IOException.class, () ->
                plugin.readResponseBody(new ByteArrayInputStream(oversized))
            );
            assertTrue(sizeError.getMessage().contains("exceeds maximum allowed size"));

            final IOException httpError = assertThrows(IOException.class, () ->
                CapacitorUpdaterPlugin.parsePreviewPayloadResponse(502, "<html><body>Bad Gateway</body></html>")
            );
            assertEquals("Preview payload request failed with HTTP 502", httpError.getMessage());

            final JSONObject ok = CapacitorUpdaterPlugin.parsePreviewPayloadResponse(200, "{\"version\":\"1.2.3\"}");
            assertEquals("1.2.3", ok.getString("version"));
        }
    }

    @Test
    public void waitForCleanupIfNeeded_returnsFalseOnBoundedTimeout() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            plugin.setLoggerForTesting(mock(Logger.class));
            setField(plugin, "cleanupComplete", false);
            setField(plugin, "cleanupLatch", new CountDownLatch(1));

            assertFalse(plugin.waitForCleanupIfNeeded(50L, TimeUnit.MILLISECONDS));
            try {
                plugin.waitForCleanupOrThrow(50L, TimeUnit.MILLISECONDS);
                fail("Expected IllegalStateException when cleanup is still running");
            } catch (final IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("Cleanup still running"));
            }
        }
    }

    @Test
    public void coyoteTime_trimsUserInputsAndEncodesPackageNameInOpenAppStore() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class);
            MockedStatic<Uri> uriMock = mockStatic(Uri.class);
            MockedConstruction<Intent> intentMock = mockConstruction(Intent.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            uriMock.when(() -> Uri.encode(anyString())).thenAnswer((inv) -> "ENCODED_" + inv.getArgument(0));
            uriMock.when(() -> Uri.parse(anyString())).thenReturn(mock(Uri.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final PluginConfig config = mock(PluginConfig.class);
            final Context context = mock(Context.class);

            when(config.getBoolean("allowModifyUrl", false)).thenReturn(true);
            when(config.getBoolean("allowModifyAppId", false)).thenReturn(true);
            when(updater.setNextBundle("b1")).thenReturn(true);
            when(updater.getBundleInfo("b1")).thenReturn(new BundleInfo("b1", "1.0.0", BundleStatus.SUCCESS, new Date(), "sum"));

            plugin.implementation = updater;
            plugin.testConfig = config;
            plugin.testContext = context;
            plugin.setLoggerForTesting(mock(Logger.class));

            final PluginCall urlCall = mock(PluginCall.class);
            when(urlCall.getString("url")).thenReturn("  https://example.com/updates  ");
            plugin.setUpdateUrl(urlCall);
            assertEquals("https://example.com/updates", plugin.getUpdateUrl());
            verify(urlCall).resolve();

            final PluginCall appIdCall = mock(PluginCall.class);
            when(appIdCall.getString("appId")).thenReturn("  com.example.app  ");
            plugin.setAppId(appIdCall);
            assertEquals("com.example.app", updater.appId);
            verify(appIdCall).resolve();

            final PluginCall nextCall = mock(PluginCall.class);
            when(nextCall.getString("id")).thenReturn("  b1  ");
            plugin.next(nextCall);
            verify(updater).setNextBundle("b1");
            verify(nextCall).resolve(any(JSObject.class));

            final PluginCall storeCall = mock(PluginCall.class);
            when(storeCall.getString("packageName")).thenReturn("  com.example.app&x=1  ");
            plugin.openAppStore(storeCall);
            uriMock.verify(() -> Uri.encode("com.example.app&x=1"));
            uriMock.verify(() -> Uri.parse("market://details?id=ENCODED_com.example.app&x=1"));
            verify(storeCall).resolve();
        }
    }

    @Test
    public void set_preservesNextBundleOnReloadFailure() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final CapgoUpdater.ResetState previousState = new CapgoUpdater.ResetState("public", BundleInfo.ID_BUILTIN, null);
            final BundleInfo target = new BundleInfo("bundle-a", "2.0.0", BundleStatus.PENDING, new Date(), "sum");

            when(updater.captureResetState()).thenReturn(previousState);
            when(updater.set("bundle-a")).thenReturn(true);
            when(updater.getBundleInfo("bundle-a")).thenReturn(target);
            when(updater.getCurrentBundle()).thenReturn(target);

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.reloadResult = false;

            final PluginCall call = mock(PluginCall.class);
            when(call.getString("id")).thenReturn("bundle-a");
            plugin.set(call);

            verify(updater).restoreResetStatePreservingNextBundle(previousState);
            verify(updater, never()).restoreResetState(any());
            verify(call).reject(contains("Reload failed"));
        }
    }

    @Test
    public void overlappingPreviewEntries_doNotClearFallbackAfterSecondEntryActivates() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final SharedPreferences.Editor editor1 = mock(SharedPreferences.Editor.class, RETURNS_SELF);
            final SharedPreferences.Editor editor2 = mock(SharedPreferences.Editor.class, RETURNS_SELF);
            final BundleInfo liveBundle = new BundleInfo(BundleInfo.ID_BUILTIN, "1.0.0", BundleStatus.SUCCESS, new Date(), "");

            when(prefs.edit()).thenReturn(editor1, editor2);
            when(updater.getCurrentBundle()).thenReturn(liveBundle);
            when(updater.setPreviewFallbackBundle(BundleInfo.ID_BUILTIN)).thenReturn(true);

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setField(plugin, "prefs", prefs);
            setField(plugin, "allowPreview", true);

            final Method beginEntry = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "beginPreviewFallbackEntry",
                SharedPreferences.Editor.class
            );
            beginEntry.setAccessible(true);
            final Method activateState = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "activatePreviewSessionState",
                SharedPreferences.Editor.class,
                boolean.class
            );
            activateState.setAccessible(true);
            final Method releaseOnFailure = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "releasePreviewFallbackOnFailure",
                boolean.class
            );
            releaseOnFailure.setAccessible(true);

            // Both overlapping entries claim pending fallback before activation
            assertEquals(1, beginEntry.invoke(plugin, editor1));
            assertEquals(1, beginEntry.invoke(plugin, editor2));
            verify(updater, times(1)).setPreviewFallbackBundle(BundleInfo.ID_BUILTIN);

            // Second entry activates the preview session, then first entry fails
            activateState.invoke(plugin, editor2, true);
            releaseOnFailure.invoke(plugin, true);

            // Active preview must keep its fallback intact
            verify(updater, never()).setPreviewFallbackBundle(isNull());
        }
    }

    @Test
    public void onLaunchSplashDeadline_survivesBriefBackgroundAndExpiresWhenElapsed() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Bridge bridge = mock(Bridge.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final DelayUpdateUtils delayUtils = mock(DelayUpdateUtils.class);
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final BundleInfo builtin = new BundleInfo(BundleInfo.ID_BUILTIN, "1.0.0", BundleStatus.SUCCESS, new Date(), "");

            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getServerUrl()).thenReturn(null);
            when(updater.getCurrentBundle()).thenReturn(builtin);
            when(prefs.getString(eq(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES), anyString())).thenReturn("[]");
            when(delayUtils.parseDelayConditions(anyString())).thenReturn(new ArrayList<>());
            doNothing().when(updater).getLatest(anyString(), isNull(), any(Callback.class));

            plugin.implementation = updater;
            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setAutoUpdateModeForTesting("onLaunch");
            setField(plugin, "prefs", prefs);
            setField(plugin, "delayUpdateUtils", delayUtils);
            setField(plugin, "updateUrl", "https://plugin.capgo.app/updates");
            setField(plugin, "autoSplashscreen", true);
            setField(plugin, "autoSplashscreenTimeout", 10_000);
            setField(plugin, "appReadyTimeout", 1);
            plugin.testMonotonicNowMs = 1_000L;

            final Handler mainHandlerMock = handlers.constructed().get(0);

            // Launch foreground starts 10s splash deadline (expires at 11_000L) and download is in flight
            plugin.appMovedToForeground();
            assertTrue(plugin.hasSplashscreenTimeoutScheduledForTesting());
            verify(mainHandlerMock).postDelayed(any(Runnable.class), eq(10_000L));
            setField(plugin, "onLaunchDirectUpdateUsed", true);

            // Brief background at t=3s pauses timer while preserving active deadline
            plugin.testMonotonicNowMs = 3_000L;
            plugin.appMovedToBackground();
            assertFalse(plugin.hasSplashscreenTimeoutScheduledForTesting());

            // Return at t=5s (6s remaining) rearms timer with remaining 6000ms even though onLaunchDirectUpdateUsed is already true
            plugin.testMonotonicNowMs = 5_000L;
            plugin.appMovedToForeground();
            assertTrue(plugin.hasSplashscreenTimeoutScheduledForTesting());
            assertFalse((Boolean) getField(plugin, "autoSplashscreenTimedOut"));
            verify(mainHandlerMock).postDelayed(any(Runnable.class), eq(6_000L));

            // Background again at t=6s and return at t=12s (past 11s deadline) -> expires immediately
            plugin.testMonotonicNowMs = 6_000L;
            plugin.appMovedToBackground();
            plugin.testMonotonicNowMs = 12_000L;
            plugin.appMovedToForeground();
            assertTrue((Boolean) getField(plugin, "autoSplashscreenTimedOut"));
            assertFalse(plugin.hasSplashscreenTimeoutScheduledForTesting());
            verify(updater, org.mockito.Mockito.times(3)).resetStatsBackoff();
        }
    }

    @Test
    public void setStatsUrl_resetsTheStatsBackoffForTheNewUrl() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.testConfig = mock(PluginConfig.class);
            when(plugin.testConfig.getBoolean("allowModifyUrl", false)).thenReturn(true);
            setField(plugin, "persistModifyUrl", false);
            final PluginCall call = mock(PluginCall.class);
            when(call.getString("url")).thenReturn("https://stats.example.com/stats");

            plugin.setStatsUrl(call);

            verify(call).resolve();
            assertEquals("https://stats.example.com/stats", updater.statsUrl);
            verify(updater).resetStatsBackoff();
        }
    }

    @Test
    public void setStatsUrl_keepsTheStatsBackoffForTheSameUrl() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            updater.statsUrl = "https://stats.example.com/stats";
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.testConfig = mock(PluginConfig.class);
            when(plugin.testConfig.getBoolean("allowModifyUrl", false)).thenReturn(true);
            setField(plugin, "persistModifyUrl", false);
            final PluginCall call = mock(PluginCall.class);
            when(call.getString("url")).thenReturn("https://stats.example.com/stats");

            plugin.setStatsUrl(call);

            verify(call).resolve();
            assertEquals("https://stats.example.com/stats", updater.statsUrl);
            verify(updater, never()).resetStatsBackoff();
        }
    }

    @Test
    public void periodicUpdateCallback_doesNotStartDownloadAfterDestroy() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final BundleInfo current = new BundleInfo(BundleInfo.ID_BUILTIN, "1.0.0", BundleStatus.SUCCESS, new Date(), "");
            when(updater.getCurrentBundle()).thenReturn(current);

            final Callback[] capturedCallback = new Callback[1];
            doAnswer((inv) -> {
                capturedCallback[0] = inv.getArgument(2);
                return null;
            })
                .when(updater)
                .getLatest(anyString(), isNull(), any(Callback.class));

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setField(plugin, "updateUrl", "https://plugin.capgo.app/updates");

            plugin.runPeriodicUpdateCheck();
            assertNotNull(capturedCallback[0]);

            // Destroy plugin before the periodic getLatest response arrives
            final Method destroy = CapacitorUpdaterPlugin.class.getDeclaredMethod("handleOnDestroyInternal");
            destroy.setAccessible(true);
            destroy.invoke(plugin);

            // Late response arrives -> must not trigger backgroundDownload()
            final Map<String, Object> response = new HashMap<>();
            response.put("version", "2.0.0");
            capturedCallback[0].callback(response);

            verify(updater, times(1)).getLatest(anyString(), isNull(), any(Callback.class));
            assertEquals(0L, ((Long) getField(plugin, "downloadStartTimeMs")).longValue());
        }
    }

    @Test
    public void publicKeyConfig_rejectsWhitespaceOnlyInsteadOfDisablingEncryption() {
        assertEquals("", CapacitorUpdaterPlugin.normalizeConfiguredPublicKey(null));
        assertEquals("", CapacitorUpdaterPlugin.normalizeConfiguredPublicKey(""));
        assertEquals("   ", CapacitorUpdaterPlugin.normalizeConfiguredPublicKey("   "));
        assertEquals("PEM", CapacitorUpdaterPlugin.normalizeConfiguredPublicKey("  PEM  "));

        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        assertThrows(RuntimeException.class, () -> updater.setPublicKey(CapacitorUpdaterPlugin.normalizeConfiguredPublicKey("   ")));
    }

    @Test
    public void failedPreviewSwitch_unwindsOverlappingFailuresToLiveBundleAndPreservesNewerOwner() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final CapgoUpdater.ResetState liveState = new CapgoUpdater.ResetState("public", BundleInfo.ID_BUILTIN, "queued-1");
            final CapgoUpdater.ResetState previewAState = new CapgoUpdater.ResetState(
                "versions/preview-a",
                BundleInfo.ID_BUILTIN,
                "queued-1"
            );

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);
            final Class<?> transitionClass = stageTracked.getReturnType();
            final Method failTransition = CapacitorUpdaterPlugin.class.getDeclaredMethod("failStagedTransition", transitionClass);
            failTransition.setAccessible(true);
            final Method commitTransition = CapacitorUpdaterPlugin.class.getDeclaredMethod("commitStagedTransition", transitionClass);
            commitTransition.setAccessible(true);

            // Case 1: Preview A (prev=live) then Preview B (prev=A); B fails first -> restores A, then A fails -> restores live
            when(updater.captureResetState()).thenReturn(liveState, previewAState);
            final Object transitionA = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            final Object transitionB = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(true, failTransition.invoke(plugin, transitionB));
            verify(updater).restoreResetStatePreservingNextBundle(previewAState);
            assertEquals(true, failTransition.invoke(plugin, transitionA));
            verify(updater).restoreResetStatePreservingNextBundle(liveState);

            // Case 2: Preview A fails first (skipped while B is pending), then B succeeds -> B remains active
            reset(updater);
            when(updater.captureResetState()).thenReturn(liveState, previewAState);
            final Object transitionA2 = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            final Object transitionB2 = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(false, failTransition.invoke(plugin, transitionA2));
            verify(updater, never()).restoreResetStatePreservingNextBundle(any());
            commitTransition.invoke(plugin, transitionB2);

            // Case 3: Preview A fails first, then Preview B fails -> unwinds straight to liveState (not failed A)
            reset(updater);
            when(updater.captureResetState()).thenReturn(liveState, previewAState);
            final Object transitionA3 = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            final Object transitionB3 = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(false, failTransition.invoke(plugin, transitionA3));
            assertEquals(true, failTransition.invoke(plugin, transitionB3));
            verify(updater).restoreResetStatePreservingNextBundle(liveState);

            // Case 4: Failed builtin switch restores pre-staging queued next bundle via atomic helper
            reset(updater);
            when(updater.captureResetState()).thenReturn(liveState);
            final Object builtinTransition = stageTracked.invoke(plugin, true, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(true, failTransition.invoke(plugin, builtinTransition));
            verify(updater).restoreResetStatePreservingNextBundle(liveState, "queued-1");

            // Case 5 (Thread 4): set(A) while Q0 queued -> next(Q1) -> set("builtin") clears Q1.
            // If A fails first and builtin fails second, restore liveState with Q1 (not Q0).
            reset(updater);
            final CapgoUpdater.ResetState liveWithQ0 = new CapgoUpdater.ResetState("versions/live", BundleInfo.ID_BUILTIN, "Q0");
            final CapgoUpdater.ResetState aWithQ1 = new CapgoUpdater.ResetState("versions/bundle-a", "live", "Q1");
            when(updater.captureResetState()).thenReturn(liveWithQ0, aWithQ1);
            final Object stageA = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            final Object stageBuiltin = stageTracked.invoke(plugin, true, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(false, failTransition.invoke(plugin, stageA));
            assertEquals(true, failTransition.invoke(plugin, stageBuiltin));
            verify(updater).restoreResetStatePreservingNextBundle(liveWithQ0, "Q1");

            // Case 6 (Thread 4 without independent next): set(A) while Q0 queued -> set("builtin") clears Q0.
            reset(updater);
            final CapgoUpdater.ResetState aWithQ0 = new CapgoUpdater.ResetState("versions/bundle-a", "live", "Q0");
            when(updater.captureResetState()).thenReturn(liveWithQ0, aWithQ0);
            final Object stageA2 = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            final Object stageBuiltin2 = stageTracked.invoke(plugin, true, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(false, failTransition.invoke(plugin, stageA2));
            assertEquals(true, failTransition.invoke(plugin, stageBuiltin2));
            verify(updater).restoreResetStatePreservingNextBundle(liveWithQ0, "Q0");

            // Case 7 (Thread 1): Superseded unacknowledged set(A) must not commit over L; when B fails, unwind through A to L.
            reset(updater);
            final Method handleSuperseded = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "handleSupersededStagedTransition",
                transitionClass,
                boolean.class
            );
            handleSuperseded.setAccessible(true);
            final Method commitActiveOnReady = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "commitActiveStagedTransitionOnReady",
                boolean.class,
                boolean.class,
                int.class
            );
            commitActiveOnReady.setAccessible(true);
            final Field dispatchedField = transitionClass.getDeclaredField("dispatched");
            dispatchedField.setAccessible(true);
            final Field dispatchedGenField = transitionClass.getDeclaredField("dispatchedGeneration");
            dispatchedGenField.setAccessible(true);
            when(updater.captureResetState()).thenReturn(liveState, previewAState);
            final Object supersededA = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            final Object supersededB = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(false, handleSuperseded.invoke(plugin, supersededA, true));
            verify(updater, never()).restoreResetStatePreservingNextBundle(any());
            assertEquals(true, failTransition.invoke(plugin, supersededB));
            verify(updater).restoreResetStatePreservingNextBundle(liveState);

            // Case 8 (Thread 1): Acknowledged set(A) remains a valid rollback target if B later fails.
            reset(updater);
            when(updater.captureResetState()).thenReturn(liveState, previewAState);
            final Object ackA = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            commitTransition.invoke(plugin, ackA);
            final Object laterB = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(true, failTransition.invoke(plugin, laterB));
            verify(updater).restoreResetStatePreservingNextBundle(previewAState);

            // Case 9 (Thread 2): Same-stage reload() retires set(A)'s wait without staging a new bundle;
            // replacement document acknowledges via notifyAppReady() (both before and after handleSuperseded) -> A remains rollback target.
            reset(updater);
            when(updater.captureResetState()).thenReturn(liveState, previewAState);
            final Object reloadAckFirstA = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            dispatchedField.set(reloadAckFirstA, true);
            dispatchedGenField.set(reloadAckFirstA, 10);
            commitActiveOnReady.invoke(plugin, true, true, 10);
            assertEquals(false, handleSuperseded.invoke(plugin, reloadAckFirstA, false));
            final Object laterC1 = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(true, failTransition.invoke(plugin, laterC1));
            verify(updater).restoreResetStatePreservingNextBundle(previewAState);

            reset(updater);
            when(updater.captureResetState()).thenReturn(liveState, previewAState);
            final Object reloadAckAfterA = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            dispatchedField.set(reloadAckAfterA, true);
            dispatchedGenField.set(reloadAckAfterA, 11);
            assertEquals(false, handleSuperseded.invoke(plugin, reloadAckAfterA, false));
            verify(updater, never()).restoreResetStatePreservingNextBundle(any());
            commitActiveOnReady.invoke(plugin, true, true, 11);
            final Object laterC2 = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(true, failTransition.invoke(plugin, laterC2));
            verify(updater).restoreResetStatePreservingNextBundle(previewAState);

            // Case 10 (Thread 3): set("builtin") retired by set(B); B fails first (restoring builtin as head);
            // then builtin handles different-stage retirement and unwinds back to liveState.
            reset(updater);
            final CapgoUpdater.ResetState liveNonBuiltin = new CapgoUpdater.ResetState("versions/live-l", BundleInfo.ID_BUILTIN, "Q0");
            final CapgoUpdater.ResetState builtinState = new CapgoUpdater.ResetState("public", BundleInfo.ID_BUILTIN, null);
            when(updater.captureResetState()).thenReturn(liveNonBuiltin, builtinState);
            final Object stageBuiltin3 = stageTracked.invoke(plugin, true, (java.util.function.BooleanSupplier) () -> true);
            final Object stageB3 = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(true, failTransition.invoke(plugin, stageB3));
            verify(updater).restoreResetStatePreservingNextBundle(builtinState);
            assertEquals(true, handleSuperseded.invoke(plugin, stageBuiltin3, true));
            verify(updater).restoreResetStatePreservingNextBundle(liveNonBuiltin, "Q0");
        }
    }

    private static SharedPreferences createInMemoryPrefs(final java.util.concurrent.ConcurrentHashMap<String, String> store) {
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final java.util.concurrent.ConcurrentHashMap<String, Boolean> boolStore = new java.util.concurrent.ConcurrentHashMap<>();
        when(prefs.getString(anyString(), any())).thenAnswer((inv) -> {
            final String key = inv.getArgument(0);
            final String def = inv.getArgument(1);
            return store.containsKey(key) ? store.get(key) : def;
        });
        when(prefs.getBoolean(anyString(), anyBoolean())).thenAnswer((inv) -> {
            final String key = inv.getArgument(0);
            final boolean def = inv.getArgument(1);
            return boolStore.containsKey(key) ? boolStore.get(key) : def;
        });
        when(prefs.contains(anyString())).thenAnswer((inv) -> {
            final String key = inv.getArgument(0);
            return store.containsKey(key) || boolStore.containsKey(key);
        });
        when(prefs.edit()).thenAnswer((editInv) -> {
            final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
            final java.util.Map<String, String> pendingPuts = new java.util.HashMap<>();
            final java.util.Map<String, Boolean> pendingBoolPuts = new java.util.HashMap<>();
            final java.util.Set<String> pendingRemoves = new java.util.HashSet<>();
            final Runnable flush = () -> {
                synchronized (pendingPuts) {
                    for (final String removedKey : pendingRemoves) {
                        store.remove(removedKey);
                        boolStore.remove(removedKey);
                    }
                    store.putAll(pendingPuts);
                    boolStore.putAll(pendingBoolPuts);
                    pendingRemoves.clear();
                    pendingPuts.clear();
                    pendingBoolPuts.clear();
                }
            };
            when(editor.putString(anyString(), any())).thenAnswer((inv) -> {
                final String key = inv.getArgument(0);
                final String val = inv.getArgument(1);
                synchronized (pendingPuts) {
                    if (val == null) {
                        pendingPuts.remove(key);
                        pendingRemoves.add(key);
                    } else {
                        pendingRemoves.remove(key);
                        pendingPuts.put(key, val);
                    }
                }
                return editor;
            });
            when(editor.putBoolean(anyString(), anyBoolean())).thenAnswer((inv) -> {
                final String key = inv.getArgument(0);
                final boolean val = inv.getArgument(1);
                synchronized (pendingPuts) {
                    pendingRemoves.remove(key);
                    pendingBoolPuts.put(key, val);
                }
                return editor;
            });
            when(editor.remove(anyString())).thenAnswer((inv) -> {
                final String key = inv.getArgument(0);
                synchronized (pendingPuts) {
                    pendingPuts.remove(key);
                    pendingBoolPuts.remove(key);
                    pendingRemoves.add(key);
                }
                return editor;
            });
            when(editor.commit()).thenAnswer((inv) -> {
                flush.run();
                return true;
            });
            doAnswer((inv) -> {
                flush.run();
                return null;
            })
                .when(editor)
                .apply();
            return editor;
        });
        return prefs;
    }

    @Test
    public void restoreResetStatePreservingNextBundle_checksDeletedLiveAndPreservesConcurrentNextAtomically() throws Exception {
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(editor.putString(anyString(), anyString())).thenReturn(editor);
        when(editor.remove(anyString())).thenReturn(editor);
        when(editor.commit()).thenReturn(true);

        final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
        updater.prefs = prefs;
        updater.editor = editor;

        final CapgoUpdater.ResetState deletedLiveState = new CapgoUpdater.ResetState("versions/deleted-live", "fallback-1", "Q0");

        // Deleted live bundle on failed builtin switch falls back to builtin while restoring Q0 when queue is empty and Q0 exists.
        final String validQ0Info = new BundleInfo("Q0", "1.0.0", BundleStatus.PENDING, "", "").toString();
        when(prefs.contains("Q0_info")).thenReturn(true);
        when(prefs.getString("Q0_info", "")).thenReturn(validQ0Info);
        doReturn(false).when(updater).bundleExists("deleted-live");
        doReturn(true).when(updater).bundleExists("Q0");
        doReturn(null).when(updater).getNextBundle();
        updater.restoreResetStatePreservingNextBundle(deletedLiveState, "Q0");
        verify(editor).putString(updater.CAP_SERVER_PATH, "public");
        verify(editor).putString("pastVersion", BundleInfo.ID_BUILTIN);
        verify(editor).putString("nextVersion", "Q0");

        // When a concurrent next(Q1) already populated the queue, preserve Q1 instead of overwriting with Q0.
        reset(editor);
        when(editor.putString(anyString(), anyString())).thenReturn(editor);
        when(editor.remove(anyString())).thenReturn(editor);
        when(editor.commit()).thenReturn(true);
        final CapgoUpdater.ResetState existingLiveState = new CapgoUpdater.ResetState("versions/live-1", "fallback-1", "Q0");
        doReturn(true).when(updater).bundleExists("live-1");
        final BundleInfo queuedQ1 = new BundleInfo("Q1", "1.0.1", BundleStatus.PENDING, "", "");
        doReturn(queuedQ1).when(updater).getNextBundle();
        updater.restoreResetStatePreservingNextBundle(existingLiveState, "Q0");
        verify(editor).putString(updater.CAP_SERVER_PATH, "versions/live-1");
        verify(editor).putString("pastVersion", "fallback-1");
        verify(editor).putString("nextVersion", "Q1");

        // Concurrency test (Thread 5): pause rollback inside nextBundleLock after reading an empty queue,
        // start a real setNextBundle("Q1") writer, verify it blocks until rollback releases the lock, and Q1 wins at the end.
        final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
        store.put("Q0_info", validQ0Info);
        final SharedPreferences livePrefs = createInMemoryPrefs(store);
        final CapgoUpdater concurrentUpdater = spy(new CapgoUpdater(mock(Logger.class)));
        concurrentUpdater.prefs = livePrefs;
        concurrentUpdater.editor = livePrefs.edit();
        doReturn(true).when(concurrentUpdater).bundleExists("live-1");
        doReturn(true).when(concurrentUpdater).bundleExists("Q0");
        doReturn(true).when(concurrentUpdater).bundleExists("Q1");
        doReturn(queuedQ1).when(concurrentUpdater).getBundleInfo("Q1");
        doReturn(new BundleInfo("live-1", "1.0.0", BundleStatus.SUCCESS, "", ""))
            .when(concurrentUpdater)
            .getCurrentBundle();
        doNothing().when(concurrentUpdater).sendStats(anyString(), any(), any());
        doNothing().when(concurrentUpdater).notifyListeners(anyString(), any());

        final CountDownLatch rollbackReadEmptyQueue = new CountDownLatch(1);
        final CountDownLatch allowRollbackToFinish = new CountDownLatch(1);
        final CountDownLatch rollbackCompleted = new CountDownLatch(1);
        final CountDownLatch writerEntered = new CountDownLatch(1);
        final CountDownLatch writerCompleted = new CountDownLatch(1);
        final AtomicBoolean firstNextRead = new AtomicBoolean(true);
        final AtomicBoolean writerResult = new AtomicBoolean(false);
        final AtomicReference<String> restoredPathBeforeQ1 = new AtomicReference<>();
        final AtomicReference<String> restoredNextBeforeQ1 = new AtomicReference<>();
        final AtomicReference<Throwable> rollbackError = new AtomicReference<>();
        final AtomicReference<Throwable> writerError = new AtomicReference<>();
        doAnswer((invocation) -> {
            restoredPathBeforeQ1.set(store.get(concurrentUpdater.CAP_SERVER_PATH));
            restoredNextBeforeQ1.set(store.get("nextVersion"));
            return queuedQ1;
        })
            .when(concurrentUpdater)
            .getBundleInfo("Q1");
        doAnswer((invocation) -> {
            final Object result = invocation.callRealMethod();
            if (firstNextRead.compareAndSet(true, false)) {
                rollbackReadEmptyQueue.countDown();
                assertTrue(allowRollbackToFinish.await(5, TimeUnit.SECONDS));
            }
            return result;
        })
            .when(concurrentUpdater)
            .getNextBundle();

        final Thread rollbackThread = new Thread(() -> {
            try {
                concurrentUpdater.restoreResetStatePreservingNextBundle(existingLiveState, "Q0");
                rollbackCompleted.countDown();
            } catch (Throwable t) {
                rollbackError.set(t);
            }
        });
        final Thread writerThread = new Thread(() -> {
            try {
                writerEntered.countDown();
                writerResult.set(concurrentUpdater.setNextBundle("Q1"));
                writerCompleted.countDown();
            } catch (Throwable t) {
                writerError.set(t);
            }
        });
        final Object nextBundleLock = getField(concurrentUpdater, "nextBundleLock");
        rollbackThread.start();
        assertTrue(rollbackReadEmptyQueue.await(5, TimeUnit.SECONDS));
        writerThread.start();
        assertTrue("writerThread must enter setNextBundle", writerEntered.await(5, TimeUnit.SECONDS));
        assertBlockedOnMonitor(writerThread, nextBundleLock, rollbackThread);
        assertEquals("writer must not complete while rollback holds nextBundleLock", 1, writerCompleted.getCount());
        assertNull("Q1 must not be written before rollback releases nextBundleLock", store.get("nextVersion"));
        allowRollbackToFinish.countDown();
        rollbackThread.join(5000);
        writerThread.join(5000);
        assertNull("rollback worker threw unexpectedly: " + rollbackError.get(), rollbackError.get());
        assertNull("writer worker threw unexpectedly: " + writerError.get(), writerError.get());
        assertEquals("rollback worker must complete", 0, rollbackCompleted.getCount());
        assertEquals("writer worker must complete", 0, writerCompleted.getCount());
        assertEquals("rollback must commit restored path before writer commits Q1", "versions/live-1", restoredPathBeforeQ1.get());
        assertEquals("rollback must commit Q0 before writer commits Q1", "Q0", restoredNextBeforeQ1.get());
        assertTrue("setNextBundle(Q1) must succeed", writerResult.get());
        assertEquals("Q1", store.get("nextVersion"));
    }

    private static void assertBlockedOnMonitor(final Thread contender, final Object monitor, final Thread owner) throws Exception {
        final Object threads = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null);
        final Method getThreadInfo = Class.forName("java.lang.management.ThreadMXBean").getMethod("getThreadInfo", long.class);
        final Class<?> threadInfo = Class.forName("java.lang.management.ThreadInfo");
        final Method getState = threadInfo.getMethod("getThreadState");
        final Method getOwner = threadInfo.getMethod("getLockOwnerId");
        final Method getLock = threadInfo.getMethod("getLockName");
        final String expectedLock = monitor.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(monitor));
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            final Object info = getThreadInfo.invoke(threads, contender.threadId());
            if (info == null) {
                fail("Competing operation finished without blocking on the expected monitor");
            }
            if (
                getState.invoke(info) == Thread.State.BLOCKED &&
                (long) getOwner.invoke(info) == owner.threadId() &&
                expectedLock.equals(getLock.invoke(info))
            ) {
                return;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        fail("Competing operation did not block on the expected monitor " + expectedLock);
    }

    @Test
    public void builtinStaging_capturesQueueValueAtomicallyClearedUnderNextBundleLock() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/live-l");
            store.put("pastVersion", BundleInfo.ID_BUILTIN);
            store.put("nextVersion", "Q0");
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            final BundleInfo q1Bundle = new BundleInfo("Q1", "1.0.1", BundleStatus.PENDING, "", "");
            final BundleInfo liveBundle = new BundleInfo("live-l", "1.0.0", BundleStatus.SUCCESS, "", "");
            doReturn(true).when(updater).bundleExists("live-l");
            doReturn(true).when(updater).bundleExists("Q0");
            doReturn(true).when(updater).bundleExists("Q1");
            doReturn(q1Bundle).when(updater).getBundleInfo("Q1");
            doReturn(liveBundle).when(updater).getBundleInfo("live-l");
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);
            final Class<?> transitionClass = stageTracked.getReturnType();
            final Method failTransition = CapacitorUpdaterPlugin.class.getDeclaredMethod("failStagedTransition", transitionClass);
            failTransition.setAccessible(true);

            // stageTrackedTransition captures Q0 before builtin staging runs; simulate next(Q1) replacing Q0 right before set("builtin") clears the queue.
            final Object builtinTransition = stageTracked.invoke(
                plugin,
                true,
                (java.util.function.BooleanSupplier) () -> {
                    assertTrue(updater.setNextBundle("Q1"));
                    return Boolean.TRUE.equals(updater.set(BundleInfo.ID_BUILTIN));
                }
            );
            assertNotNull(builtinTransition);
            assertNull(store.get("nextVersion"));

            // Rollback must restore Q1 (the value actually cleared by staging), not stale Q0.
            assertEquals(true, failTransition.invoke(plugin, builtinTransition));
            assertEquals("Q1", store.get("nextVersion"));
        }
    }

    @Test
    public void staleRecoveryDispatch_doesNotLoadCapturedPathAfterNewerRollback() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            // Run as non-main thread so applyCurrentBundleToBridge posts onto the WebView queue.
            loopers.when(Looper::myLooper).thenReturn(null);

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(updater.getCurrentBundlePath()).thenReturn("versions/failed-a");
            when(updater.isUsingBuiltin()).thenReturn(false);

            plugin.implementation = updater;
            setField(plugin, "bridge", bridge);
            plugin.setLoggerForTesting(mock(Logger.class));
            setField(plugin, "bundleStagingSequence", 3L);

            // Case 1: Newer rollback advances bundleStagingSequence after runnable starts (right before hostFiles lock).
            when(bridge.getAppUrl()).thenAnswer((inv) -> {
                setField(plugin, "bundleStagingSequence", 4L);
                return "https://localhost";
            });
            when(webView.post(any(Runnable.class))).thenAnswer((invocation) -> {
                final Runnable runnable = invocation.getArgument(0);
                runnable.run();
                return true;
            });

            final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge", Long.class);
            applyMethod.setAccessible(true);
            assertEquals(false, applyMethod.invoke(plugin, Long.valueOf(3L)));
            verify(localServer, never()).hostFiles(anyString());
            verify(localServer, never()).hostAssets(anyString());
            verify(webView, never()).loadUrl(anyString());

            // Case 2: While recovery holds bundleDispatchLock across both hostFiles AND loadUrl,
            // a concurrent stage/rollback must block on bundleDispatchLock until loadUrl finishes.
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            when(updater.getCurrentBundlePath()).thenReturn("versions/live-l");
            final CountDownLatch stagingEntered = new CountDownLatch(1);
            final CountDownLatch stageFinished = new CountDownLatch(1);
            final AtomicBoolean loadUrlVerifiedExclusion = new AtomicBoolean(false);
            final AtomicReference<Throwable> stagingError = new AtomicReference<>();
            final Method stageInternal = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageBundleForReloadInternal",
                java.util.function.BooleanSupplier.class
            );
            stageInternal.setAccessible(true);
            final Thread stagingThread = new Thread(() -> {
                try {
                    stagingEntered.countDown();
                    stageInternal.invoke(plugin, (java.util.function.BooleanSupplier) () -> true);
                    stageFinished.countDown();
                } catch (Throwable e) {
                    stagingError.set(e);
                }
            });
            final Object bundleDispatchLock = getField(plugin, "bundleDispatchLock");
            doAnswer((inv) -> {
                assertTrue("hostFiles must run while holding bundleDispatchLock", Thread.holdsLock(bundleDispatchLock));
                stagingThread.start();
                assertTrue("stagingThread must enter stageBundleForReloadInternal", stagingEntered.await(5, TimeUnit.SECONDS));
                assertBlockedOnMonitor(stagingThread, bundleDispatchLock, Thread.currentThread());
                assertEquals(4L, ((Long) getField(plugin, "bundleStagingSequence")).longValue());
                return null;
            })
                .when(localServer)
                .hostFiles("versions/live-l");
            doAnswer((inv) -> {
                assertTrue("loadUrl must run while holding bundleDispatchLock", Thread.holdsLock(bundleDispatchLock));
                assertBlockedOnMonitor(stagingThread, bundleDispatchLock, Thread.currentThread());
                assertEquals(
                    "bundleStagingSequence must not advance during loadUrl",
                    4L,
                    ((Long) getField(plugin, "bundleStagingSequence")).longValue()
                );
                assertEquals(1, stageFinished.getCount());
                loadUrlVerifiedExclusion.set(true);
                return null;
            })
                .when(webView)
                .loadUrl("https://localhost");

            assertEquals(true, applyMethod.invoke(plugin, Long.valueOf(4L)));
            stagingThread.join(5000);
            assertNull("staging worker threw unexpectedly: " + stagingError.get(), stagingError.get());
            assertTrue("loadUrl must verify staging exclusion", loadUrlVerifiedExclusion.get());
            assertEquals(0, stageFinished.getCount());
            assertEquals(5L, ((Long) getField(plugin, "bundleStagingSequence")).longValue());
            verify(localServer).hostFiles("versions/live-l");
            verify(webView).loadUrl("https://localhost");
        }
    }

    @Test
    public void queuedRecoveryDispatch_skipsWhenPlainReloadArmsNewerGeneration_bothDispatchOrders() throws Exception {
        final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge", Long.class);
        applyMethod.setAccessible(true);

        // Order A: recovery captures g1, plain reload() arms g2 and runs FIRST -> recovery runs AFTER g2 and must skip.
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(updater.getCurrentBundlePath()).thenReturn("versions/live-l");
            when(updater.isUsingBuiltin()).thenReturn(false);
            when(updater.getCurrentBundle()).thenReturn(new BundleInfo("live-l", "1.0.0", BundleStatus.PENDING, "", ""));

            plugin.implementation = updater;
            setField(plugin, "bridge", bridge);
            plugin.setLoggerForTesting(mock(Logger.class));
            setField(plugin, "bundleStagingSequence", 5L);

            final java.util.concurrent.BlockingQueue<Runnable> uiQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> uiQueue.offer(inv.getArgument(0)));

            final AtomicReference<Boolean> recoveryResult = new AtomicReference<>();
            final AtomicReference<Boolean> reloadResult = new AtomicReference<>();
            final AtomicReference<Throwable> workerError = new AtomicReference<>();

            final Thread recoveryThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    recoveryResult.set((Boolean) applyMethod.invoke(plugin, Long.valueOf(5L)));
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            recoveryThread.start();
            final Runnable recoveryTask = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(recoveryTask);

            final Thread reloadThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    reloadResult.set((Boolean) applyMethod.invoke(plugin, new Object[] { null }));
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            reloadThread.start();
            final Runnable reloadTask = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(reloadTask);

            // Run g2 (plain reload) first, then stale g1 (recovery).
            reloadTask.run();
            recoveryTask.run();
            reloadThread.join(5000);
            recoveryThread.join(5000);
            assertNull(workerError.get());
            assertEquals(Boolean.TRUE, reloadResult.get());
            assertEquals(Boolean.FALSE, recoveryResult.get());
            verify(localServer, times(1)).hostFiles("versions/live-l");
            verify(webView, times(1)).loadUrl("https://localhost");

            // Order B: g2 is armed, stale g1 (recovery) runs FIRST and skips, then g2 runs and loads.
            reset(localServer, webView);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> uiQueue.offer(inv.getArgument(0)));
            recoveryResult.set(null);
            reloadResult.set(null);

            final Thread recoveryThread2 = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    recoveryResult.set((Boolean) applyMethod.invoke(plugin, Long.valueOf(5L)));
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            recoveryThread2.start();
            final Runnable recoveryTask2 = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(recoveryTask2);

            final Thread reloadThread2 = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    reloadResult.set((Boolean) applyMethod.invoke(plugin, new Object[] { null }));
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            reloadThread2.start();
            final Runnable reloadTask2 = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(reloadTask2);

            // Run stale g1 BEFORE g2 (both armed; g2 is the latest generation).
            recoveryTask2.run();
            verify(localServer, never()).hostFiles(anyString());
            verify(webView, never()).loadUrl(anyString());
            reloadTask2.run();
            reloadThread2.join(5000);
            recoveryThread2.join(5000);
            assertNull(workerError.get());
            assertEquals(Boolean.FALSE, recoveryResult.get());
            assertEquals(Boolean.TRUE, reloadResult.get());
            verify(localServer, times(1)).hostFiles("versions/live-l");
            verify(webView, times(1)).loadUrl("https://localhost");
        }
    }

    @Test
    public void failedReloadWithoutGenerationScript_doesNotDisarmGuardOrCommitStagedBundle() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(mainLooper);

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            final BundleInfo stagedBundle = new BundleInfo("bundle-a", "2.0.0", BundleStatus.PENDING, "", "");
            final CapgoUpdater.ResetState liveState = new CapgoUpdater.ResetState("versions/live-l", BundleInfo.ID_BUILTIN, null);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(updater.captureResetState()).thenReturn(liveState);
            when(updater.getCurrentBundlePath()).thenReturn("versions/live-l", "versions/bundle-a");
            when(updater.isUsingBuiltin()).thenReturn(false);
            when(updater.getCurrentBundle()).thenReturn(stagedBundle);

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);
            final Class<?> transitionClass = stageTracked.getReturnType();
            final Method failTransition = CapacitorUpdaterPlugin.class.getDeclaredMethod("failStagedTransition", transitionClass);
            failTransition.setAccessible(true);
            final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge");
            applyMethod.setAccessible(true);

            final Object transitionA = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertNotNull(transitionA);

            // Simulate hostFiles/loadUrl throwing when DOCUMENT_START_SCRIPT is unavailable:
            // a notifyAppReady() from the still-displayed previous document must NOT be accepted or commit transitionA.
            doAnswer((inv) -> {
                final PluginCall staleReady = mock(PluginCall.class);
                when(staleReady.getData()).thenReturn(new JSObject());
                plugin.notifyAppReady(staleReady);
                throw new RuntimeException("loadUrl failed");
            })
                .when(webView)
                .loadUrl("https://localhost");

            assertEquals(false, applyMethod.invoke(plugin));
            verify(updater, never()).setSuccess(any(), anyBoolean());
            assertTrue("Guard must remain armed when reload dispatch throws", (Boolean) getField(plugin, "readyGuardArmed"));
            assertEquals(
                "Failed transition must still roll back because it was never committed",
                true,
                failTransition.invoke(plugin, transitionA)
            );
            verify(updater).restoreResetStatePreservingNextBundle(liveState);

            // Positive + Finding 1 case: even after loadUrl() returns without DOCUMENT_START_SCRIPT,
            // an untagged notifyAppReady() queued on CapacitorPlugins BEFORE onPageStarted must NOT commit transitionA2.
            reset(updater, webView);
            final java.util.List<Runnable> pluginQueue = new java.util.ArrayList<>();
            doAnswer((inv) -> {
                pluginQueue.add(inv.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(updater.captureResetState()).thenReturn(liveState);
            when(updater.getCurrentBundlePath()).thenReturn("versions/bundle-a");
            when(updater.isUsingBuiltin()).thenReturn(false);
            when(updater.getCurrentBundle()).thenReturn(stagedBundle);

            final Object transitionA2 = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertNotNull(transitionA2);
            assertEquals(true, applyMethod.invoke(plugin));
            assertTrue("Guard must stay armed until replacement navigation commits", (Boolean) getField(plugin, "readyGuardArmed"));

            // Simulate an outgoing untagged notifyAppReady() already queued on CapacitorPlugins BEFORE onPageStarted fires.
            final PluginCall outgoingUntaggedReady = mock(PluginCall.class);
            when(outgoingUntaggedReady.getData()).thenReturn(new JSObject());
            pluginQueue.add(() -> plugin.notifyAppReady(outgoingUntaggedReady));

            // onPageStarted posts the guard disarm onto the same FIFO CapacitorPlugins queue after the outgoing call.
            final Method onPageStarted = CapacitorUpdaterPlugin.class.getDeclaredMethod("handleWebViewPageStarted", WebView.class);
            onPageStarted.setAccessible(true);
            onPageStarted.invoke(plugin, webView);
            assertEquals("Expected outgoing notifyAppReady + disarm barrier on CapacitorPlugins queue", 2, pluginQueue.size());

            // Drain outgoing call first -> still rejected while guard is armed!
            pluginQueue.get(0).run();
            verify(updater, never()).setSuccess(any(), anyBoolean());
            assertTrue("Guard must stay armed until barrier runs on CapacitorPlugins", (Boolean) getField(plugin, "readyGuardArmed"));

            // Now drain disarm barrier -> replacement page's subsequent notifyAppReady() commits transitionA2.
            pluginQueue.get(1).run();
            assertFalse("Guard must disarm after barrier runs on CapacitorPlugins", (Boolean) getField(plugin, "readyGuardArmed"));
            final PluginCall loadedReady = mock(PluginCall.class);
            when(loadedReady.getData()).thenReturn(new JSObject());
            plugin.notifyAppReady(loadedReady);
            verify(updater).setSuccess(eq(stagedBundle), anyBoolean());
            assertEquals("Committed transition must not roll back", false, failTransition.invoke(plugin, transitionA2));
        }
    }

    @Test
    public void supersededReadinessWait_tracksRetiringOperationAcrossFailedPreviewRollback() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final CapgoUpdater.ResetState liveState = new CapgoUpdater.ResetState("versions/live-l", BundleInfo.ID_BUILTIN, null);
            final CapgoUpdater.ResetState bundleAState = new CapgoUpdater.ResetState("versions/bundle-a", "live-l", null);
            when(updater.captureResetState()).thenReturn(liveState, bundleAState);

            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);
            final Class<?> transitionClass = stageTracked.getReturnType();
            final Method failTransition = CapacitorUpdaterPlugin.class.getDeclaredMethod("failStagedTransition", transitionClass);
            failTransition.setAccessible(true);
            final Method handleSuperseded = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "handleSupersededStagedTransition",
                transitionClass,
                boolean.class
            );
            handleSuperseded.setAccessible(true);
            final Method armReloadWait = CapacitorUpdaterPlugin.class.getDeclaredMethod("armReloadReadyWait", transitionClass);
            armReloadWait.setAccessible(true);
            final Method commitActiveOnReady = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "commitActiveStagedTransitionOnReady",
                boolean.class,
                boolean.class,
                int.class
            );
            commitActiveOnReady.setAccessible(true);
            final Field dispatchedField = transitionClass.getDeclaredField("dispatched");
            dispatchedField.setAccessible(true);
            final Field dispatchedGenField = transitionClass.getDeclaredField("dispatchedGeneration");
            dispatchedGenField.setAccessible(true);

            // Scenario 1 (Finding 5): set(A) arms readyWait_A -> setPreview(B) fails and rolls back to A (advancing sequence)
            // -> plain reload() retires readyWait_A while activeStagedTransition == A -> must NOT roll A back to L.
            final Object stageA = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            final Object readyWaitA = armReloadWait.invoke(plugin, stageA);
            final Field retiredByDifferentStageField = readyWaitA.getClass().getDeclaredField("retiredByDifferentStage");
            retiredByDifferentStageField.setAccessible(true);

            final Object previewB = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(true, failTransition.invoke(plugin, previewB));
            verify(updater).restoreResetStatePreservingNextBundle(bundleAState);

            // Plain reload() arms a new ready wait without staging a new bundle -> retires readyWaitA on the SAME stage A.
            armReloadWait.invoke(plugin, new Object[] { null });
            final boolean retiredByDifferentStageSame = (Boolean) retiredByDifferentStageField.get(readyWaitA);
            assertFalse("Plain reload() on restored stage A must record same-stage retirement", retiredByDifferentStageSame);

            reset(updater);
            assertEquals(false, handleSuperseded.invoke(plugin, stageA, retiredByDifferentStageSame));
            verify(updater, never()).restoreResetStatePreservingNextBundle(any());

            // Replacement document acknowledges A -> A commits and remains rollback target for a future stage C.
            dispatchedField.set(stageA, true);
            dispatchedGenField.set(stageA, 42);
            commitActiveOnReady.invoke(plugin, true, true, 42);
            when(updater.captureResetState()).thenReturn(bundleAState);
            final Object stageC = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(true, failTransition.invoke(plugin, stageC));
            verify(updater).restoreResetStatePreservingNextBundle(bundleAState);

            // Scenario 2: set(A2) arms wait -> set(B2) retires wait on DIFFERENT stage B2 -> B2 fails and rolls back to A2
            // -> A2 handles different-stage retirement and rolls back to liveState.
            reset(updater);
            when(updater.captureResetState()).thenReturn(liveState, bundleAState);
            final Object stageA2 = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            final Object readyWaitA2 = armReloadWait.invoke(plugin, stageA2);
            final Object stageB2 = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            armReloadWait.invoke(plugin, stageB2);
            final boolean retiredByDifferentStageOther = (Boolean) retiredByDifferentStageField.get(readyWaitA2);
            assertTrue("set(B2) retiring set(A2)'s wait must record different-stage retirement", retiredByDifferentStageOther);

            assertEquals(true, failTransition.invoke(plugin, stageB2));
            verify(updater).restoreResetStatePreservingNextBundle(bundleAState);
            assertEquals(true, handleSuperseded.invoke(plugin, stageA2, retiredByDifferentStageOther));
            verify(updater).restoreResetStatePreservingNextBundle(liveState);
        }
    }

    @Test
    public void staleCallerTransition_rejectedBeforeRetiringNewerReadinessWait() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final CapgoUpdater.ResetState liveState = new CapgoUpdater.ResetState("versions/live-l", BundleInfo.ID_BUILTIN, null);
            final CapgoUpdater.ResetState bundleAState = new CapgoUpdater.ResetState("versions/bundle-a", "live-l", null);
            when(updater.captureResetState()).thenReturn(liveState, bundleAState);

            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);
            final Class<?> transitionClass = stageTracked.getReturnType();
            final Method armReloadWait = CapacitorUpdaterPlugin.class.getDeclaredMethod("armReloadReadyWait", transitionClass);
            armReloadWait.setAccessible(true);

            final Object stageA = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            final Object stageB = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            final Object readyWaitB = armReloadWait.invoke(plugin, stageB);
            assertNotNull(readyWaitB);
            final Field retiredField = readyWaitB.getClass().getDeclaredField("retired");
            retiredField.setAccessible(true);

            // Stale caller A resumes after B owns staging -> must be rejected without retiring B's wait.
            assertNull("Stale caller must not arm or retire B's readiness wait", armReloadWait.invoke(plugin, stageA));
            assertFalse("B's readiness wait must remain unretired", (Boolean) retiredField.get(readyWaitB));

            // Plain reload (null caller) can still replace the document for current stage B.
            final Object plainWait = armReloadWait.invoke(plugin, new Object[] { null });
            assertNotNull(plainWait);
            assertTrue("Plain reload should retire current stage's wait", (Boolean) retiredField.get(readyWaitB));
        }
    }

    @Test
    public void failedStageAttempt_doesNotCancelAlreadyQueuedValidReload() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(updater.captureResetState()).thenReturn(new CapgoUpdater.ResetState("versions/live-l", BundleInfo.ID_BUILTIN, null));
            when(updater.getCurrentBundlePath()).thenReturn("versions/bundle-a");
            when(updater.isUsingBuiltin()).thenReturn(false);

            plugin.implementation = updater;
            setField(plugin, "bridge", bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);
            final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge");
            applyMethod.setAccessible(true);

            final Object stageA = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertNotNull(stageA);

            final java.util.concurrent.BlockingQueue<Runnable> uiQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> uiQueue.offer(inv.getArgument(0)));

            final AtomicReference<Boolean> reloadAResult = new AtomicReference<>();
            final AtomicReference<Throwable> workerError = new AtomicReference<>();
            final Thread reloadAThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    reloadAResult.set((Boolean) applyMethod.invoke(plugin));
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            reloadAThread.start();
            final Runnable queuedA = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedA);

            // Pause B's supplier while B owns bundleDispatchLock and the temporary readyGeneration guard,
            // run A's queued dispatch concurrently, and prove A passes its pre-lock check and blocks on bundleDispatchLock.
            final CountDownLatch bHoldingLock = new CountDownLatch(1);
            final CountDownLatch allowBToFail = new CountDownLatch(1);
            final AtomicReference<Object> stageBResult = new AtomicReference<>("unset");
            final AtomicReference<Throwable> stageBError = new AtomicReference<>();
            final Object bundleDispatchLock = getField(plugin, "bundleDispatchLock");
            final int generationBeforeB = (Integer) getField(plugin, "readyGeneration");
            final Thread stagingBThread = new Thread(() -> {
                try {
                    stageBResult.set(
                        stageTracked.invoke(
                            plugin,
                            false,
                            (java.util.function.BooleanSupplier) () -> {
                                bHoldingLock.countDown();
                                try {
                                    assertTrue(allowBToFail.await(5, TimeUnit.SECONDS));
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new RuntimeException(e);
                                }
                                return false;
                            }
                        )
                    );
                } catch (Throwable t) {
                    stageBError.set(t);
                }
            });
            stagingBThread.start();
            assertTrue("B must enter supplier under bundleDispatchLock", bHoldingLock.await(5, TimeUnit.SECONDS));
            assertNotEquals(
                "B must have armed temporary readyGeneration while holding bundleDispatchLock",
                generationBeforeB,
                getField(plugin, "readyGeneration")
            );

            final AtomicReference<Throwable> dispatchError = new AtomicReference<>();
            final Thread dispatchAThread = new Thread(() -> {
                try {
                    queuedA.run();
                } catch (Throwable t) {
                    dispatchError.set(t);
                }
            });
            dispatchAThread.start();
            assertBlockedOnMonitor(dispatchAThread, bundleDispatchLock, stagingBThread);

            allowBToFail.countDown();
            stagingBThread.join(5000);
            dispatchAThread.join(5000);
            reloadAThread.join(5000);
            assertNull(stageBError.get());
            assertNull(dispatchError.get());
            assertNull(workerError.get());
            assertNull("Failed stage B must return null", stageBResult.get());
            assertEquals("Queued valid reload A must succeed after failed stage B", Boolean.TRUE, reloadAResult.get());
            verify(localServer).hostFiles("versions/bundle-a");
            verify(webView).loadUrl("https://localhost");
        }
    }

    @Test
    public void plainReloadPreNavigationFailure_restoresLivePageGuardWithoutDisarmingStagedBundle() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(mainLooper);

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            final BundleInfo liveBundle = new BundleInfo("bundle-live", "1.0.0", BundleStatus.PENDING, "", "");
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(updater.getCurrentBundlePath()).thenReturn("versions/bundle-live");
            when(updater.isUsingBuiltin()).thenReturn(false);
            when(updater.getCurrentBundle()).thenReturn(liveBundle);

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge");
            applyMethod.setAccessible(true);

            // First load succeeds on WebView without document-start scripts -> liveReadyPage recorded with guardArmed=false.
            assertEquals(true, applyMethod.invoke(plugin));
            assertFalse((Boolean) getField(plugin, "readyGuardArmed"));

            // Plain reload throws during hostFiles before navigation -> must restore live page's disarmed guard.
            doThrow(new RuntimeException("hostFiles failed")).when(localServer).hostFiles("versions/bundle-live");
            assertEquals(false, applyMethod.invoke(plugin));
            assertFalse("Plain reload pre-navigation failure must restore disarmed guard", (Boolean) getField(plugin, "readyGuardArmed"));

            final PluginCall readyCall = mock(PluginCall.class);
            when(readyCall.getData()).thenReturn(new JSObject());
            plugin.notifyAppReady(readyCall);
            verify(updater).setSuccess(eq(liveBundle), anyBoolean());
        }
    }

    @Test
    public void plainReloadCapturingOldPath_doesNotRecordDispatchOnNewerStagedTransition() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(updater.captureResetState()).thenReturn(new CapgoUpdater.ResetState("versions/live-l", BundleInfo.ID_BUILTIN, null));
            when(updater.getCurrentBundlePath()).thenReturn("versions/live-l");
            when(updater.isUsingBuiltin()).thenReturn(false);

            plugin.implementation = updater;
            setField(plugin, "bridge", bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            final java.util.concurrent.BlockingQueue<Runnable> uiQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> uiQueue.offer(inv.getArgument(0)));

            final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge");
            applyMethod.setAccessible(true);
            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);
            final Class<?> transitionClass = stageTracked.getReturnType();
            final Field dispatchedField = transitionClass.getDeclaredField("dispatched");
            dispatchedField.setAccessible(true);

            final AtomicReference<Boolean> plainResult = new AtomicReference<>();
            final AtomicReference<Throwable> workerError = new AtomicReference<>();
            final Thread plainThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    plainResult.set((Boolean) applyMethod.invoke(plugin));
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            plainThread.start();
            final Runnable queuedPlain = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedPlain);

            // Stage B after plain reload captured L's path -> plain reload must skip and never mark B dispatched.
            when(updater.getCurrentBundlePath()).thenReturn("versions/bundle-b");
            final Object stageB = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertNotNull(stageB);

            queuedPlain.run();
            plainThread.join(5000);
            assertNull(workerError.get());
            assertEquals(Boolean.FALSE, plainResult.get());
            assertFalse("Superseded plain reload must not mark newer stage B dispatched", (Boolean) dispatchedField.get(stageB));
            verify(localServer, never()).hostFiles(anyString());
            verify(webView, never()).loadUrl(anyString());
        }
    }

    @Test
    public void untrackedStagingFailureRestore_skipsWhenNewerStageOwnsBundle_andBackgroundClearsOwnPhaseOnly() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final HardeningTestPlugin plugin = new HardeningTestPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method stageCapturing = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageBundleForReloadCapturingSequence",
                java.util.function.BooleanSupplier.class
            );
            stageCapturing.setAccessible(true);
            final Method restoreUntracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "restoreUntrackedStagingFailure",
                long.class,
                Runnable.class
            );
            restoreUntracked.setAccessible(true);
            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);

            when(updater.captureResetState()).thenReturn(new CapgoUpdater.ResetState("versions/bundle-a", "live-l", null));
            final Long seqA = (Long) stageCapturing.invoke(plugin, (java.util.function.BooleanSupplier) () -> true);
            assertNotNull(seqA);
            assertNotNull(stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true));

            // Newer stage B advanced bundleStagingSequence -> A's untracked failure restore must NOT run.
            final AtomicBoolean restored = new AtomicBoolean(false);
            assertEquals(false, restoreUntracked.invoke(plugin, seqA, (Runnable) () -> restored.set(true)));
            assertFalse("Superseded untracked stage must skip snapshot restore", restored.get());

            // Background phase cleanup must only clear its own phase, never a newer background reload's phase.
            final Method armPending = CapacitorUpdaterPlugin.class.getDeclaredMethod("armPendingNotifyAppReadyWait");
            armPending.setAccessible(true);
            final Method clearIfMatches = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "clearPendingNotifyAppReadyWaitIfPhaseMatches",
                int.class
            );
            clearIfMatches.setAccessible(true);

            final int phaseA = (Integer) armPending.invoke(plugin);
            final int phaseB = (Integer) armPending.invoke(plugin);
            assertNotEquals(phaseA, phaseB);
            clearIfMatches.invoke(plugin, phaseA);
            assertEquals("Newer background phase B must remain pending", phaseB, getField(plugin, "pendingNotifyAppReadyPhase"));
            assertTrue((Boolean) getField(plugin, "pendingNotifyAppReadyWait"));

            clearIfMatches.invoke(plugin, phaseB);
            assertEquals(-1, getField(plugin, "pendingNotifyAppReadyPhase"));
            assertFalse((Boolean) getField(plugin, "pendingNotifyAppReadyWait"));
        }
    }

    @Test
    public void overlappingPlainReloads_olderPageReadinessCannotSatisfyReplacementReloadWait() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    return new Thread(() -> {});
                }

                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {}
            };
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            final BundleInfo liveBundle = new BundleInfo("live-l", "1.0.0", BundleStatus.SUCCESS, "", "");
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            when(updater.getCurrentBundlePath()).thenReturn("versions/live-l");
            when(updater.isUsingBuiltin()).thenReturn(false);
            when(updater.getCurrentBundle()).thenReturn(liveBundle);

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "appReadyTimeout", 5000);
            plugin.setLoggerForTesting(mock(Logger.class));

            final java.util.concurrent.BlockingQueue<Runnable> uiQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> uiQueue.offer(inv.getArgument(0)));

            final CountDownLatch bPausedBeforeGeneration = new CountDownLatch(1);
            final CountDownLatch allowBToCaptureGeneration = new CountDownLatch(1);
            final AtomicInteger webViewCalls = new AtomicInteger(0);
            when(bridge.getWebView()).thenAnswer((inv) -> {
                if (webViewCalls.incrementAndGet() == 2) {
                    // Reload B already armed its ReloadReadyWait (retiring A's wait), now pause before B captures its generation.
                    bPausedBeforeGeneration.countDown();
                    assertTrue(allowBToCaptureGeneration.await(5, TimeUnit.SECONDS));
                }
                return webView;
            });

            final AtomicReference<Boolean> resultA = new AtomicReference<>();
            final AtomicReference<Boolean> resultB = new AtomicReference<>();
            final AtomicReference<Throwable> workerError = new AtomicReference<>();

            final Thread reloadAThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultA.set(plugin._reload());
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            reloadAThread.start();
            final Runnable dispatchA = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(dispatchA);
            final int genA = (Integer) getField(plugin, "readyGeneration");

            final Thread reloadBThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultB.set(plugin._reload());
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            reloadBThread.start();
            assertTrue(
                "Reload B must register its wait and pause before capturing generation",
                bPausedBeforeGeneration.await(5, TimeUnit.SECONDS)
            );

            // A's queued dispatch still runs while B is paused before advancing generation; A's _reload() finishes false because B retired A's wait.
            dispatchA.run();
            reloadAThread.join(5000);
            assertEquals(Boolean.FALSE, resultA.get());
            verify(webView, times(1)).loadUrl("https://localhost");

            // A's document acknowledges readiness with genA -> reaches setSuccess(), yet must NOT satisfy B's undispatched wait!
            final PluginCall readyFromA = mock(PluginCall.class);
            when(readyFromA.getData()).thenReturn(new JSObject().put("loadGeneration", genA));
            plugin.notifyAppReady(readyFromA);
            verify(updater, times(1)).setSuccess(eq(liveBundle), anyBoolean());
            final java.util.concurrent.Phaser phaser = (java.util.concurrent.Phaser) getField(plugin, "semaphoreReady");
            assertEquals("B's readiness wait must remain registered after A's notifyAppReady", 1, phaser.getRegisteredParties());

            // Let B capture its generation and dispatch its own document.
            allowBToCaptureGeneration.countDown();
            final Runnable dispatchB = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(dispatchB);
            final int genB = (Integer) getField(plugin, "readyGeneration");
            assertNotEquals(genA, genB);
            dispatchB.run();
            verify(webView, times(2)).loadUrl("https://localhost");

            // Wait briefly for B to enter semaphoreWait, then verify B is still waiting until B's own genB arrives.
            assertEquals("B must still wait for its own page's notifyAppReady", 1, phaser.getRegisteredParties());
            assertTrue("Reload B must still be waiting for its own readiness", reloadBThread.isAlive());

            final PluginCall readyFromB = mock(PluginCall.class);
            when(readyFromB.getData()).thenReturn(new JSObject().put("loadGeneration", genB));
            plugin.notifyAppReady(readyFromB);
            reloadBThread.join(5000);
            assertNull("Reload worker threw unexpectedly: " + workerError.get(), workerError.get());
            assertEquals("Reload B must succeed after its own page acknowledges readiness", Boolean.TRUE, resultB.get());
        }
    }

    @Test
    public void overlappingForegroundReloads_retiredReloadDoesNotSupersedeReplacementDispatch() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    return new Thread(() -> {});
                }

                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {}
            };
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            final BundleInfo liveBundle = new BundleInfo("live-l", "1.0.0", BundleStatus.SUCCESS, "", "");
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            when(updater.getCurrentBundlePath()).thenReturn("versions/live-l");
            when(updater.isUsingBuiltin()).thenReturn(false);
            when(updater.getCurrentBundle()).thenReturn(liveBundle);

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "appReadyTimeout", 5000);
            plugin.setLoggerForTesting(mock(Logger.class));

            final java.util.concurrent.BlockingQueue<Runnable> uiQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> uiQueue.offer(inv.getArgument(0)));

            final CountDownLatch aPausedAfterArmingWait = new CountDownLatch(1);
            final CountDownLatch allowAToResume = new CountDownLatch(1);
            final AtomicInteger webViewCalls = new AtomicInteger(0);
            when(bridge.getWebView()).thenAnswer((inv) -> {
                if (webViewCalls.incrementAndGet() == 1) {
                    // Reload A armed its wait; pause before it enters synchronized (this) to arm dispatchGeneration.
                    aPausedAfterArmingWait.countDown();
                    assertTrue(allowAToResume.await(5, TimeUnit.SECONDS));
                }
                return webView;
            });

            final AtomicReference<Boolean> resultA = new AtomicReference<>();
            final AtomicReference<Boolean> resultB = new AtomicReference<>();
            final AtomicReference<Throwable> workerError = new AtomicReference<>();

            final Thread reloadAThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultA.set(plugin._reload());
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            reloadAThread.start();
            assertTrue("Reload A must arm its wait and pause before dispatch", aPausedAfterArmingWait.await(5, TimeUnit.SECONDS));

            // Reload B retires A's wait and queues its own dispatch before A resumes.
            final Thread reloadBThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultB.set(plugin._reload());
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            reloadBThread.start();
            final Runnable dispatchB = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull("Reload B must queue its WebView dispatch", dispatchB);
            final int genB = (Integer) getField(plugin, "readyGeneration");

            // Resume A: its retired wait must abort before advancing dispatchGeneration or queueing a dispatch.
            allowAToResume.countDown();
            reloadAThread.join(5000);
            assertEquals("Retired reload A must return false", Boolean.FALSE, resultA.get());
            assertEquals(
                "Retired reload A must not advance readyGeneration",
                genB,
                ((Integer) getField(plugin, "readyGeneration")).intValue()
            );
            assertTrue("Retired reload A must not queue a competing WebView dispatch", uiQueue.isEmpty());

            // Reload B's queued dispatch must still run and succeed when its page reports ready.
            dispatchB.run();
            verify(webView, times(1)).loadUrl("https://localhost");
            final PluginCall readyFromB = mock(PluginCall.class);
            when(readyFromB.getData()).thenReturn(new JSObject().put("loadGeneration", genB));
            plugin.notifyAppReady(readyFromB);
            reloadBThread.join(5000);

            assertNull("Reload worker threw unexpectedly: " + workerError.get(), workerError.get());
            assertEquals("Reload B must succeed after retired reload A aborts cleanly", Boolean.TRUE, resultB.get());
        }
    }

    @Test
    public void unstampedReloadOverlappedByFailedReplacement_preservesPageStartReadiness() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            final BundleInfo liveBundle = new BundleInfo("live-l", "1.0.0", BundleStatus.PENDING, "", "");
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(updater.getCurrentBundlePath()).thenReturn("versions/live-l");
            when(updater.isUsingBuiltin()).thenReturn(false);
            when(updater.getCurrentBundle()).thenReturn(liveBundle);

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "webViewStatsListener", mock(WebViewListener.class));
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge");
            applyMethod.setAccessible(true);
            final Method onPageStarted = CapacitorUpdaterPlugin.class.getDeclaredMethod("handleWebViewPageStarted", WebView.class);
            onPageStarted.setAccessible(true);

            // Order 1: Reload A enters hostFiles, Reload B arms g2 before A finishes loadUrl,
            // B fails before navigating, then A's onPageStarted fires -> untagged notifyAppReady() must succeed.
            final CountDownLatch aHosting = new CountDownLatch(1);
            final CountDownLatch allowAToFinishLoad = new CountDownLatch(1);
            final AtomicBoolean failNextPost = new AtomicBoolean(false);
            final java.util.concurrent.BlockingQueue<Runnable> uiQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                if (failNextPost.get()) {
                    return false;
                }
                return uiQueue.offer(inv.getArgument(0));
            });
            doAnswer((inv) -> {
                aHosting.countDown();
                assertTrue(allowAToFinishLoad.await(5, TimeUnit.SECONDS));
                return null;
            })
                .when(localServer)
                .hostFiles("versions/live-l");

            final AtomicReference<Boolean> resultA = new AtomicReference<>();
            final AtomicReference<Throwable> workerError = new AtomicReference<>();
            final Thread reloadAThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultA.set((Boolean) applyMethod.invoke(plugin));
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            reloadAThread.start();
            final Runnable taskA = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(taskA);

            final Thread uiThreadA = new Thread(taskA);
            uiThreadA.start();
            assertTrue(aHosting.await(5, TimeUnit.SECONDS));

            // Reload B arms g2 while A is inside hostFiles and fails when webView.post returns false;
            // let B's post fail WHILE A still holds bundleDispatchLock so B must contest bundleDispatchLock!
            final CountDownLatch bArmedGuard = new CountDownLatch(1);
            final CountDownLatch allowBPostToFail = new CountDownLatch(1);
            failNextPost.set(true);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                bArmedGuard.countDown();
                assertTrue(allowBPostToFail.await(5, TimeUnit.SECONDS));
                return false;
            });
            final AtomicReference<Boolean> resultB = new AtomicReference<>();
            final Thread reloadBThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultB.set((Boolean) applyMethod.invoke(plugin));
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            reloadBThread.start();
            assertTrue(bArmedGuard.await(5, TimeUnit.SECONDS));

            // Fail B's post while A is still paused in hostFiles() holding bundleDispatchLock; prove B blocks on bundleDispatchLock.
            final Object bundleDispatchLock = getField(plugin, "bundleDispatchLock");
            allowBPostToFail.countDown();
            assertBlockedOnMonitor(reloadBThread, bundleDispatchLock, uiThreadA);

            // Now release A to publish liveReadyPage, then let B finish restoring A's generation.
            allowAToFinishLoad.countDown();
            uiThreadA.join(5000);
            reloadAThread.join(5000);
            reloadBThread.join(5000);
            assertNull(workerError.get());
            assertEquals(Boolean.TRUE, resultA.get());
            assertEquals(Boolean.FALSE, resultB.get());

            // A's onPageStarted fires after B restored A's generation -> must disarm guard so untagged notifyAppReady() succeeds.
            onPageStarted.invoke(plugin, webView);
            assertFalse("A's page-start callback must disarm A's restored guard", (Boolean) getField(plugin, "readyGuardArmed"));
            final PluginCall untaggedReady = mock(PluginCall.class);
            when(untaggedReady.getData()).thenReturn(new JSObject());
            plugin.notifyAppReady(untaggedReady);
            verify(updater).setSuccess(eq(liveBundle), anyBoolean());
        }
    }

    @Test
    public void supersededReset_retainsRollbackUntilSameStageReplacementNavigates_andRestoresWhenReplacementFails() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(updater.getCurrentBundlePath()).thenReturn("public");
            when(updater.isUsingBuiltin()).thenReturn(true);

            plugin.implementation = updater;
            setField(plugin, "bridge", bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method stageCapturing = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageBundleForReloadCapturingSequence",
                java.util.function.BooleanSupplier.class,
                Runnable.class
            );
            stageCapturing.setAccessible(true);
            final Method finishSuperseded = CapacitorUpdaterPlugin.class.getDeclaredMethod("finishSupersededUntrackedStage", long.class);
            finishSuperseded.setAccessible(true);
            final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge");
            applyMethod.setAccessible(true);

            final AtomicBoolean restoredL = new AtomicBoolean(false);
            final Long resetSeq = (Long) stageCapturing.invoke(
                plugin,
                (java.util.function.BooleanSupplier) () -> true,
                (Runnable) () -> {
                    restoredL.set(true);
                    when(updater.getCurrentBundlePath()).thenReturn("versions/live-l");
                    when(updater.isUsingBuiltin()).thenReturn(false);
                }
            );
            assertNotNull(resetSeq);

            final java.util.concurrent.BlockingQueue<Runnable> uiQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final AtomicInteger postCount = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final int call = postCount.incrementAndGet();
                if (call <= 2) {
                    return uiQueue.offer(inv.getArgument(0));
                }
                // Run recovery dispatch immediately once L is restored.
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });

            // 1. reset() queues its builtin dispatch.
            final AtomicReference<Boolean> resetDispatchResult = new AtomicReference<>();
            final AtomicReference<Throwable> workerError = new AtomicReference<>();
            final Thread resetThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resetDispatchResult.set((Boolean) applyMethod.invoke(plugin));
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            resetThread.start();
            final Runnable queuedReset = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedReset);

            // 2. Plain reload() arms a newer dispatch for the same builtin stage.
            final AtomicReference<Boolean> plainDispatchResult = new AtomicReference<>();
            final Thread plainThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    plainDispatchResult.set((Boolean) applyMethod.invoke(plugin));
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            plainThread.start();
            final Runnable queuedPlain = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedPlain);

            // 3. reset()'s queued dispatch skips as superseded; reset() marks superseded while plain reload is still in flight.
            queuedReset.run();
            resetThread.join(5000);
            assertEquals(Boolean.FALSE, resetDispatchResult.get());
            assertEquals(false, finishSuperseded.invoke(plugin, resetSeq));
            assertFalse("Rollback must wait while same-stage plain reload is still in flight", restoredL.get());

            // 4. Plain reload fails inside hostAssets() before navigating -> retained rollback MUST restore L!
            doThrow(new RuntimeException("hostAssets failed")).when(localServer).hostAssets("public");
            queuedPlain.run();
            plainThread.join(5000);
            assertNull(workerError.get());
            assertEquals(Boolean.FALSE, plainDispatchResult.get());
            assertTrue("Rollback must restore L when same-stage replacement fails before navigating", restoredL.get());
            verify(localServer).hostFiles("versions/live-l");

            // 5. Rejected same-stage webView.post() case: plain reload post returns false BEFORE reset finishes -> reset must restore L.
            reset(localServer, webView);
            when(updater.getCurrentBundlePath()).thenReturn("public");
            when(updater.isUsingBuiltin()).thenReturn(true);
            restoredL.set(false);
            final Long resetSeq2 = (Long) stageCapturing.invoke(
                plugin,
                (java.util.function.BooleanSupplier) () -> true,
                (Runnable) () -> {
                    restoredL.set(true);
                    when(updater.getCurrentBundlePath()).thenReturn("versions/live-l");
                    when(updater.isUsingBuiltin()).thenReturn(false);
                }
            );
            assertNotNull(resetSeq2);
            postCount.set(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final int call = postCount.incrementAndGet();
                if (call == 1) {
                    return uiQueue.offer(inv.getArgument(0));
                }
                if (call == 2) {
                    return false; // Rejected same-stage post!
                }
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });

            resetDispatchResult.set(null);
            final Thread resetThread2 = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resetDispatchResult.set((Boolean) applyMethod.invoke(plugin));
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            resetThread2.start();
            final Runnable queuedReset2 = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedReset2);

            // Plain reload's webView.post() returns false after bumping dispatchGeneration.
            assertEquals(false, applyMethod.invoke(plugin));
            queuedReset2.run();
            resetThread2.join(5000);
            assertNull(workerError.get());
            assertEquals(Boolean.FALSE, resetDispatchResult.get());
            assertEquals(true, finishSuperseded.invoke(plugin, resetSeq2));
            assertTrue("Rollback must restore L when rejected same-stage post leaves no navigated dispatch", restoredL.get());
            verify(localServer).hostFiles("versions/live-l");
        }
    }

    @Test
    public void shouldAcceptReadyCall_rejectsStaleTaggedGenerationEvenAfterUnstampedFallbackOpens() {
        assertFalse(
            "Stale tagged call from an earlier generation must be rejected even when guardArmed is false",
            CapacitorUpdaterPlugin.shouldAcceptReadyCall(false, 2, true, 1)
        );
        assertTrue(
            "Matching tagged call must be accepted when guardArmed is false",
            CapacitorUpdaterPlugin.shouldAcceptReadyCall(false, 2, true, 2)
        );
        assertTrue(
            "Untagged readiness must still be accepted once unstamped page start disarms guard",
            CapacitorUpdaterPlugin.shouldAcceptReadyCall(false, 2, false, -1)
        );
    }

    @Test
    public void resetRollback_capturesClearedQueueAndUnwindsThroughFailedNewerSet() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/live-l");
            store.put("pastVersion", BundleInfo.ID_BUILTIN);
            store.put("nextVersion", "Q0");
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            final BundleInfo liveBundle = new BundleInfo("live-l", "1.0.0", BundleStatus.SUCCESS, "", "");
            final BundleInfo q1Bundle = new BundleInfo("Q1", "1.0.1", BundleStatus.PENDING, "", "");
            final BundleInfo bBundle = new BundleInfo("bundle-b", "2.0.0", BundleStatus.PENDING, "", "");
            doReturn(true).when(updater).bundleExists("live-l");
            doReturn(true).when(updater).bundleExists("Q0");
            doReturn(true).when(updater).bundleExists("Q1");
            doReturn(true).when(updater).bundleExists("bundle-b");
            doReturn(q1Bundle).when(updater).getBundleInfo("Q1");
            doReturn(bBundle).when(updater).getBundleInfo("bundle-b");
            doReturn(liveBundle).when(updater).getCurrentBundle();
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            // Both B's dispatch and B's recovery post fail (return false).
            when(webView.post(any(Runnable.class))).thenReturn(false);

            plugin.implementation = updater;
            setField(plugin, "bridge", bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method stageReset = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageBundleForReloadCapturingSequence",
                java.util.function.BooleanSupplier.class,
                CapgoUpdater.ResetState.class,
                boolean.class,
                boolean.class
            );
            stageReset.setAccessible(true);
            final Method finishSuperseded = CapacitorUpdaterPlugin.class.getDeclaredMethod("finishSupersededUntrackedStage", long.class);
            finishSuperseded.setAccessible(true);
            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);
            final Class<?> transitionClass = stageTracked.getReturnType();
            final Method failTransition = CapacitorUpdaterPlugin.class.getDeclaredMethod("failStagedTransition", transitionClass);
            failTransition.setAccessible(true);

            // 1. reset() captures Q0, then next(Q1) succeeds before reset clears the queue under nextBundleLock.
            final CapgoUpdater.ResetState capturedBeforeQ1 = updater.captureResetState();
            assertEquals("Q0", capturedBeforeQ1.nextBundleId);
            final Long resetSeq = (Long) stageReset.invoke(
                plugin,
                (java.util.function.BooleanSupplier) () -> {
                    assertTrue(updater.setNextBundle("Q1"));
                    updater.prepareResetStateForTransition();
                    return true;
                },
                capturedBeforeQ1,
                true,
                true
            );
            assertNotNull(resetSeq);
            assertEquals("public", store.get("serverBasePath"));
            assertNull(store.get("nextVersion"));

            // 2. set(B) stages on top of reset(); reset() finishes as superseded before B fails.
            final Object bTransition = stageTracked.invoke(
                plugin,
                false,
                (java.util.function.BooleanSupplier) () -> {
                    store.put("serverBasePath", "versions/bundle-b");
                    return true;
                }
            );
            assertNotNull(bTransition);
            assertEquals(false, finishSuperseded.invoke(plugin, resetSeq));

            // 3. B fails before navigation (and recovery post fails): unwind MUST restore live-l AND Q1 (not builtin or stale Q0)!
            assertEquals(true, failTransition.invoke(plugin, bTransition));
            assertEquals("versions/live-l", store.get("serverBasePath"));
            assertEquals("Q1", store.get("nextVersion"));
        }
    }

    @Test
    public void foregroundBuiltinReset_supersededByPlainReloadThatTimesOut_restoresPreviousLiveBundle() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/live-l");
            store.put("pastVersion", BundleInfo.ID_BUILTIN);
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            doReturn(true).when(updater).bundleExists("live-l");
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final CountDownLatch plainReloadDispatched = new CountDownLatch(1);
            final CountDownLatch allowPlainReloadToWaitForTimeout = new CountDownLatch(1);
            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    return new Thread(() -> {});
                }

                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {
                    if ("appReloaded".equals(eventName)) {
                        plainReloadDispatched.countDown();
                        try {
                            assertTrue(allowPlainReloadToWaitForTimeout.await(5, TimeUnit.SECONDS));
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "appReadyTimeout", 250);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method stageReset = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageBundleForReloadCapturingSequence",
                java.util.function.BooleanSupplier.class,
                CapgoUpdater.ResetState.class,
                boolean.class,
                boolean.class
            );
            stageReset.setAccessible(true);
            final Method finishSuperseded = CapacitorUpdaterPlugin.class.getDeclaredMethod("finishSupersededUntrackedStage", long.class);
            finishSuperseded.setAccessible(true);

            final CapgoUpdater.ResetState previousState = updater.captureResetState();
            final Long resetSeq = (Long) stageReset.invoke(
                plugin,
                (java.util.function.BooleanSupplier) () -> {
                    updater.prepareResetStateForTransition();
                    return true;
                },
                previousState,
                true,
                true
            );
            assertNotNull(resetSeq);
            assertEquals("public", store.get("serverBasePath"));

            // Start same-stage plain reload on another thread so it dispatches builtin and waits for notifyAppReady().
            final AtomicReference<Boolean> plainReloadResult = new AtomicReference<>();
            final AtomicReference<Throwable> workerError = new AtomicReference<>();
            final Thread plainReloadThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    plainReloadResult.set(plugin._reload());
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            plainReloadThread.start();
            try {
                assertTrue("Plain reload must dispatch builtin before supersession runs", plainReloadDispatched.await(5, TimeUnit.SECONDS));

                // Original reset handles supersession WHILE plain reload is held before entering its timeout wait:
                // must retain rollback (not restore or discard).
                assertEquals(false, finishSuperseded.invoke(plugin, resetSeq));
                assertEquals("Rollback must remain pending while replacement awaits readiness", "public", store.get("serverBasePath"));
            } finally {
                allowPlainReloadToWaitForTimeout.countDown();
            }

            // Now let plain reload time out without notifyAppReady(): must restore and host versions/live-l!
            plainReloadThread.join(5000);
            assertNull("Plain reload worker threw unexpectedly: " + workerError.get(), workerError.get());
            assertEquals("Plain reload must reject when builtin page never reports ready", Boolean.FALSE, plainReloadResult.get());
            assertEquals(
                "Timed-out replacement reload for foreground builtin reset must restore live-l",
                "versions/live-l",
                store.get("serverBasePath")
            );
            verify(localServer).hostFiles("versions/live-l");
        }
    }

    @Test
    public void restoreUntrackedStagingFailure_skipsRollbackAfterSameStageReloadAcknowledgesAndPreservesQueuedNext() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/live-l");
            store.put("pastVersion", BundleInfo.ID_BUILTIN);
            store.put("nextVersion", "Q0");
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            final BundleInfo q1Bundle = new BundleInfo("Q1", "1.0.1", BundleStatus.PENDING, "", "");
            final BundleInfo liveBundle = new BundleInfo("live-l", "1.0.0", BundleStatus.SUCCESS, "", "");
            doReturn(true).when(updater).bundleExists("live-l");
            doReturn(true).when(updater).bundleExists("Q0");
            doReturn(true).when(updater).bundleExists("Q1");
            doReturn(q1Bundle).when(updater).getBundleInfo("Q1");
            doReturn(liveBundle).when(updater).getBundleInfo("live-l");
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method stageReset = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageBundleForReloadCapturingSequence",
                java.util.function.BooleanSupplier.class,
                CapgoUpdater.ResetState.class,
                boolean.class,
                boolean.class
            );
            stageReset.setAccessible(true);
            final Method restoreUntracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "restoreUntrackedStagingFailure",
                long.class,
                Runnable.class
            );
            restoreUntracked.setAccessible(true);
            final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge");
            applyMethod.setAccessible(true);

            // Case 1: Reset stages builtin (clearing Q0), then next(Q1) succeeds before reset fails -> rollback preserves Q1!
            final CapgoUpdater.ResetState state1 = updater.captureResetState();
            final Long seq1 = (Long) stageReset.invoke(
                plugin,
                (java.util.function.BooleanSupplier) () -> {
                    updater.prepareResetStateForTransition();
                    return true;
                },
                state1,
                true,
                true
            );
            assertNotNull(seq1);
            assertTrue(updater.setNextBundle("Q1"));
            assertEquals(true, restoreUntracked.invoke(plugin, seq1, (Runnable) () -> updater.restoreResetState(state1)));
            assertEquals("versions/live-l", store.get("serverBasePath"));
            assertEquals("Q1 queued during failed reset must be preserved", "Q1", store.get("nextVersion"));

            // Case 2: Reset stages builtin, a same-stage replacement dispatches and acknowledges its generation via notifyAppReady()
            // (committing transition without bumping sequence) -> late restoreUntrackedStagingFailure must NOT overwrite builtin!
            final CapgoUpdater.ResetState state2 = updater.captureResetState();
            final Long seq2 = (Long) stageReset.invoke(
                plugin,
                (java.util.function.BooleanSupplier) () -> {
                    updater.prepareResetStateForTransition();
                    return true;
                },
                state2,
                true,
                true
            );
            assertNotNull(seq2);
            assertEquals(true, applyMethod.invoke(plugin));
            final int dispatchedGen = (Integer) getField(plugin, "readyGeneration");
            final PluginCall readyCall = mock(PluginCall.class);
            when(readyCall.getData()).thenReturn(new JSObject().put("loadGeneration", dispatchedGen));
            plugin.notifyAppReady(readyCall);
            verify(updater).setSuccess(argThat((b) -> b != null && BundleInfo.ID_BUILTIN.equals(b.getId())), anyBoolean());
            assertNull(
                "notifyAppReady() must commit and clear activeStagedTransition for the acknowledged builtin stage",
                getField(plugin, "activeStagedTransition")
            );

            assertEquals(false, restoreUntracked.invoke(plugin, seq2, (Runnable) () -> updater.restoreResetState(state2)));
            assertEquals(
                "Acknowledged builtin bundle must not be overwritten by late reset rollback",
                "public",
                store.get("serverBasePath")
            );
        }
    }

    @Test
    public void timedOutBuiltinResetReplacement_defersWhileNewerSameStageReloadIsRegisteredAndRecoversWhenItFails() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/live-l");
            store.put("pastVersion", BundleInfo.ID_BUILTIN);
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            doReturn(true).when(updater).bundleExists("live-l");
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    return new Thread(() -> {});
                }

                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {}
            };
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "appReadyTimeout", 5000);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method stageReset = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageBundleForReloadCapturingSequence",
                java.util.function.BooleanSupplier.class,
                CapgoUpdater.ResetState.class,
                boolean.class,
                boolean.class
            );
            stageReset.setAccessible(true);
            final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge");
            applyMethod.setAccessible(true);
            final Class<?> transitionClass = Class.forName("ee.forgr.capacitor_updater.CapacitorUpdaterPlugin$StagedTransition");
            final Method failTimedOut = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "failTimedOutActiveStagedTransition",
                transitionClass,
                int.class
            );
            failTimedOut.setAccessible(true);

            final CapgoUpdater.ResetState previousState = updater.captureResetState();
            final Long resetSeq = (Long) stageReset.invoke(
                plugin,
                (java.util.function.BooleanSupplier) () -> {
                    updater.prepareResetStateForTransition();
                    return true;
                },
                previousState,
                true,
                true
            );
            assertNotNull(resetSeq);
            final Object resetTransition = getField(plugin, "activeStagedTransition");
            assertNotNull(resetTransition);

            // An unowned timeout (null transition from live bundle L) must not touch or fail the newly staged builtin transition!
            assertEquals(false, failTimedOut.invoke(plugin, null, 0));
            assertEquals(false, getField(resetTransition, "failed"));

            // Reload A dispatches builtin.
            when(bridge.getWebView()).thenReturn(webView);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            assertEquals(true, applyMethod.invoke(plugin));
            final int genA = (Integer) getField(plugin, "readyGeneration");

            // Reload B registers its readiness wait for the same stage and pauses inside getWebView() BEFORE advancing generation;
            // then B's WebView post fails before navigating.
            final CountDownLatch bPausedInGetWebView = new CountDownLatch(1);
            final CountDownLatch allowBToFailPost = new CountDownLatch(1);
            when(bridge.getWebView()).thenAnswer((inv) -> {
                bPausedInGetWebView.countDown();
                assertTrue(allowBToFailPost.await(5, TimeUnit.SECONDS));
                return webView;
            });
            when(webView.post(any(Runnable.class))).thenReturn(false);

            final AtomicReference<Boolean> resultB = new AtomicReference<>();
            final AtomicReference<Throwable> workerError = new AtomicReference<>();
            final Thread reloadBThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultB.set(plugin._reload());
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            reloadBThread.start();
            assertTrue("Reload B must register wait and pause in getWebView()", bPausedInGetWebView.await(5, TimeUnit.SECONDS));

            // While B is paused in getWebView(), A handles its timeout: must DEFER rollback (keep builtin staged) because B owns the stage!
            assertEquals(false, failTimedOut.invoke(plugin, resetTransition, genA));
            assertEquals(
                "Timeout must not roll back while registered same-stage reload B owns the stage",
                "public",
                store.get("serverBasePath")
            );

            // Now let B resume and fail its WebView post (and let recovery post run): deferred rollback MUST restore versions/live-l!
            final AtomicBoolean firstPostRejected = new AtomicBoolean(false);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                if (firstPostRejected.compareAndSet(false, true)) {
                    return false;
                }
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            allowBToFailPost.countDown();
            reloadBThread.join(5000);
            assertNull("Reload B threw unexpectedly: " + workerError.get(), workerError.get());
            assertEquals(Boolean.FALSE, resultB.get());
            assertEquals(
                "Deferred rollback must restore versions/live-l when newer same-stage reload B fails before navigating",
                "versions/live-l",
                store.get("serverBasePath")
            );
            verify(localServer).hostFiles("versions/live-l");
        }
    }

    @Test
    public void backgroundReloadOwnership_andRecoveryBuiltinTimeout_preserveCorrectRollbackBehavior() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/live-l");
            store.put("pastVersion", BundleInfo.ID_BUILTIN);
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            doReturn(true).when(updater).bundleExists("live-l");
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    return new Thread(() -> {});
                }

                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {}
            };
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "appReadyTimeout", 5000);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);
            final Class<?> transitionClass = stageTracked.getReturnType();
            final Method failTransition = CapacitorUpdaterPlugin.class.getDeclaredMethod("failStagedTransition", transitionClass);
            failTransition.setAccessible(true);
            final Method failUnowned = CapacitorUpdaterPlugin.class.getDeclaredMethod("failUnownedStagedTransition", transitionClass);
            failUnowned.setAccessible(true);
            final Method failTimedOut = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "failTimedOutActiveStagedTransition",
                transitionClass,
                int.class
            );
            failTimedOut.setAccessible(true);
            final Method retryPending = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "retryPendingStagedTransitionRollbackIfUnowned",
                transitionClass
            );
            retryPending.setAccessible(true);
            final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge");
            applyMethod.setAccessible(true);

            // Case 1 (Finding 4): set("builtin") loads builtin, preview switch stages and fails so recovery reloads builtin
            // on a separate UI thread without a readiness wait -> when original set("builtin") times out, failUnownedStagedTransition MUST restore live-l!
            final java.util.concurrent.ExecutorService fakeUiExecutor = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                    final Runnable r = inv.getArgument(0);
                    fakeUiExecutor.execute(r);
                    return true;
                });
                final Object builtinTransition = stageTracked.invoke(
                    plugin,
                    true,
                    (java.util.function.BooleanSupplier) () -> {
                        updater.prepareResetStateForTransition();
                        return true;
                    }
                );
                assertNotNull(builtinTransition);
                assertEquals(true, applyMethod.invoke(plugin));
                final int genOriginal = (Integer) getField(plugin, "readyGeneration");

                final Object previewTransition = stageTracked.invoke(
                    plugin,
                    false,
                    (java.util.function.BooleanSupplier) () -> {
                        store.put("serverBasePath", "versions/preview-p");
                        return true;
                    }
                );
                assertNotNull(previewTransition);
                assertEquals(true, failTransition.invoke(plugin, previewTransition));
                assertEquals("Recovery after preview failure must leave builtin staged", "public", store.get("serverBasePath"));

                // Original set("builtin") times out with its older generation; recovery had no wait so rollback must restore live-l!
                @SuppressWarnings("unchecked")
                final ThreadLocal<Boolean> timedOutFlag = (ThreadLocal<Boolean>) getField(plugin, "reloadFailedDueToAppReadyTimeout");
                @SuppressWarnings("unchecked")
                final ThreadLocal<Integer> lastReloadGen = (ThreadLocal<Integer>) getField(plugin, "lastReloadReadyGeneration");
                timedOutFlag.set(true);
                lastReloadGen.set(genOriginal);
                try {
                    assertEquals(true, failUnowned.invoke(plugin, builtinTransition));
                } finally {
                    timedOutFlag.set(false);
                    lastReloadGen.remove();
                }
                assertEquals(
                    "Timed-out builtin transition after cross-thread recovery reload must restore versions/live-l",
                    "versions/live-l",
                    store.get("serverBasePath")
                );
                // Case 1b: Timeout fires WHILE cross-thread recovery R is in flight -> recovery finishes and settles deferred rollback.
                final Object builtinTransition1b = stageTracked.invoke(
                    plugin,
                    true,
                    (java.util.function.BooleanSupplier) () -> {
                        updater.prepareResetStateForTransition();
                        return true;
                    }
                );
                assertNotNull(builtinTransition1b);
                assertEquals(true, applyMethod.invoke(plugin));
                final int gen1b = (Integer) getField(plugin, "readyGeneration");

                final Object previewTransition1b = stageTracked.invoke(
                    plugin,
                    false,
                    (java.util.function.BooleanSupplier) () -> {
                        store.put("serverBasePath", "versions/preview-p1b");
                        return true;
                    }
                );
                assertNotNull(previewTransition1b);

                final CountDownLatch recoveryEnteredUi = new CountDownLatch(1);
                final CountDownLatch allowRecoveryToFinish = new CountDownLatch(1);
                final AtomicInteger recoveryPosts = new AtomicInteger(0);
                when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                    final Runnable r = inv.getArgument(0);
                    final int callIdx = recoveryPosts.incrementAndGet();
                    fakeUiExecutor.execute(() -> {
                        if (callIdx == 1) {
                            recoveryEnteredUi.countDown();
                            try {
                                assertTrue(allowRecoveryToFinish.await(5, TimeUnit.SECONDS));
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        r.run();
                    });
                    return true;
                });

                final AtomicReference<Throwable> recoveryErr = new AtomicReference<>();
                final Thread failPreviewThread = new Thread(() -> {
                    try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                        tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                        tl.when(Looper::myLooper).thenReturn(null);
                        assertEquals(true, failTransition.invoke(plugin, previewTransition1b));
                    } catch (Throwable t) {
                        recoveryErr.set(t);
                    }
                });
                failPreviewThread.start();
                assertTrue("Recovery dispatch must enter fake UI thread", recoveryEnteredUi.await(5, TimeUnit.SECONDS));

                // Original set("builtin") times out while recovery is in flight -> defers rollback.
                timedOutFlag.set(true);
                lastReloadGen.set(gen1b);
                try {
                    assertEquals(false, failUnowned.invoke(plugin, builtinTransition1b));
                } finally {
                    timedOutFlag.set(false);
                    lastReloadGen.remove();
                }

                // Release recovery dispatch -> it navigates, sees deferred rollback, and immediately restores versions/live-l.
                allowRecoveryToFinish.countDown();
                failPreviewThread.join(5000);
                assertNull("Recovery thread threw unexpectedly: " + recoveryErr.get(), recoveryErr.get());
                assertEquals(
                    "Recovery dispatch must have recorded dispatchedByRecovery == true before rollback",
                    Boolean.TRUE,
                    getField(builtinTransition1b, "dispatchedByRecovery")
                );
                assertTrue(
                    "Recovery dispatch must have navigated with a newer dispatchedGeneration before rollback",
                    (Integer) getField(builtinTransition1b, "dispatchedGeneration") > gen1b
                );
                assertEquals(
                    "Recovery dispatch must preserve lastUserDispatchedGeneration for the timed-out user reload",
                    gen1b,
                    getField(builtinTransition1b, "lastUserDispatchedGeneration")
                );
                assertEquals(
                    "Deferred builtin timeout during cross-thread recovery must settle to versions/live-l when recovery completes",
                    "versions/live-l",
                    store.get("serverBasePath")
                );

                // Case 1c: Older timeout must NOT overwrite a newer pendingRollbackDispatchedGeneration deadline,
                // and a recovery dispatch must NOT invalidate an outstanding deferred user timeout.
                when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                    final Runnable r = inv.getArgument(0);
                    fakeUiExecutor.execute(r);
                    return true;
                });
                final Object builtinTransition1c = stageTracked.invoke(
                    plugin,
                    true,
                    (java.util.function.BooleanSupplier) () -> {
                        updater.prepareResetStateForTransition();
                        return true;
                    }
                );
                assertNotNull(builtinTransition1c);
                assertEquals(true, applyMethod.invoke(plugin));
                final int genOld = (Integer) getField(plugin, "readyGeneration");
                assertEquals(true, applyMethod.invoke(plugin));
                final int genNew = (Integer) getField(plugin, "readyGeneration");
                assertTrue("Second user dispatch must advance generation", genNew > genOld);

                // Hold an in-flight dispatch count so both timeouts defer, newer first then older second.
                setField(plugin, "inFlightDispatchesForSequence", 1);
                assertEquals(false, failTimedOut.invoke(plugin, builtinTransition1c, genNew));
                assertEquals(false, failTimedOut.invoke(plugin, builtinTransition1c, genOld));
                setField(plugin, "inFlightDispatchesForSequence", 0);

                // Verify retry still restores versions/live-l (older genOld did not downgrade genNew deadline).
                assertEquals(true, retryPending.invoke(plugin, builtinTransition1c));
                assertEquals(
                    "Monotonic deadline must preserve newer timed-out generation and restore versions/live-l",
                    "versions/live-l",
                    store.get("serverBasePath")
                );

                // Case 1d (Finding 6): Recovery dispatch navigating while a deferred user timeout is pending
                // must NOT overwrite lastUserDispatchedGeneration, so once remaining reloads exit, rollback still runs.
                final Object builtinTransition1d = stageTracked.invoke(
                    plugin,
                    true,
                    (java.util.function.BooleanSupplier) () -> {
                        updater.prepareResetStateForTransition();
                        return true;
                    }
                );
                assertNotNull(builtinTransition1d);
                assertEquals(true, applyMethod.invoke(plugin));
                final int genUser1d = (Integer) getField(plugin, "readyGeneration");

                // Hold an in-flight dispatch so timeout defers and recovery does not immediately unwind.
                setField(plugin, "inFlightDispatchesForSequence", 1);
                assertEquals(false, failTimedOut.invoke(plugin, builtinTransition1d, genUser1d));

                final Method runRecoveryMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("runRecoveryReloadForSequence", long.class);
                runRecoveryMethod.setAccessible(true);
                final long currentSeq1d = (Long) getField(plugin, "bundleStagingSequence");
                runRecoveryMethod.invoke(plugin, currentSeq1d);
                final int genAfterRecovery1d = (Integer) getField(plugin, "readyGeneration");
                assertTrue("Recovery dispatch must advance readyGeneration", genAfterRecovery1d > genUser1d);
                assertEquals("Rollback remains deferred while in-flight dispatch is held", "public", store.get("serverBasePath"));

                // Release held dispatch and retry -> lastUserDispatchedGeneration is still genUser1d, so rollback runs!
                setField(plugin, "inFlightDispatchesForSequence", 0);
                assertEquals(true, retryPending.invoke(plugin, builtinTransition1d));
                assertEquals(
                    "Recovery dispatch must not invalidate deferred user timeout rollback",
                    "versions/live-l",
                    store.get("serverBasePath")
                );

                // Case 1e (Thread 4): A navigates (genA1e), newer user reload B navigates (genB1e), then a failed preview
                // runs recovery (dispatchedByRecovery == true) -> stale A timeout must STILL be rejected over B!
                final Object builtinTransition1e = stageTracked.invoke(
                    plugin,
                    true,
                    (java.util.function.BooleanSupplier) () -> {
                        updater.prepareResetStateForTransition();
                        return true;
                    }
                );
                assertNotNull(builtinTransition1e);
                assertEquals(true, applyMethod.invoke(plugin));
                final int genA1e = (Integer) getField(plugin, "readyGeneration");
                assertEquals(true, applyMethod.invoke(plugin));
                final int genB1e = (Integer) getField(plugin, "readyGeneration");
                assertTrue("Newer user reload B must advance generation", genB1e > genA1e);

                final Object previewTransition1e = stageTracked.invoke(
                    plugin,
                    false,
                    (java.util.function.BooleanSupplier) () -> {
                        store.put("serverBasePath", "versions/preview-p1e");
                        return true;
                    }
                );
                assertNotNull(previewTransition1e);
                assertEquals(true, failTransition.invoke(plugin, previewTransition1e));
                assertEquals(Boolean.TRUE, getField(builtinTransition1e, "dispatchedByRecovery"));
                assertEquals(genB1e, getField(builtinTransition1e, "lastUserDispatchedGeneration"));

                // Stale A timeout must be rejected WITHOUT setting failed = true even though recovery dispatched last!
                assertEquals(false, failTimedOut.invoke(plugin, builtinTransition1e, genA1e));
                assertEquals(
                    "Obsolete timeout must NOT mark builtinTransition1e failed",
                    Boolean.FALSE,
                    getField(builtinTransition1e, "failed")
                );
                timedOutFlag.set(true);
                lastReloadGen.set(genA1e);
                try {
                    assertEquals(false, failUnowned.invoke(plugin, builtinTransition1e));
                } finally {
                    timedOutFlag.set(false);
                    lastReloadGen.remove();
                }
                assertEquals(
                    "Obsolete failUnowned timeout must NOT mark builtinTransition1e failed",
                    Boolean.FALSE,
                    getField(builtinTransition1e, "failed")
                );
                assertEquals(
                    "Stale A timeout must NOT roll back over newer user reload B after recovery",
                    "public",
                    store.get("serverBasePath")
                );

                // Even if a later set(C) stages on top of builtinTransition1e, another obsolete A timeout still must not
                // mark builtinTransition1e failed, and failing C must restore "public" (preserving B!), NOT versions/live-l!
                final Object laterSetC = stageTracked.invoke(
                    plugin,
                    false,
                    (java.util.function.BooleanSupplier) () -> {
                        store.put("serverBasePath", "versions/later-c");
                        return true;
                    }
                );
                assertNotNull(laterSetC);
                timedOutFlag.set(true);
                lastReloadGen.set(genA1e);
                try {
                    assertEquals(false, failUnowned.invoke(plugin, builtinTransition1e));
                } finally {
                    timedOutFlag.set(false);
                    lastReloadGen.remove();
                }
                assertEquals(
                    "Obsolete timeout after later set(C) staged must NOT mark builtinTransition1e failed",
                    Boolean.FALSE,
                    getField(builtinTransition1e, "failed")
                );
                assertEquals(true, failTransition.invoke(plugin, laterSetC));
                assertEquals(
                    "Failing later set(C) must restore healthy builtin reload B instead of unwinding past it to live-l",
                    "public",
                    store.get("serverBasePath")
                );

                // Case 1f (Thread 2): set("builtin") dispatches gen1f without readiness, then set(B) stages on top and
                // retires set("builtin")'s wait -> handleSupersededStagedTransition MUST mark builtin failed (not count
                // the retired wait's own dispatch as healthy), so when set(B) fails, rollback unwinds all the way to live-l!
                setField(plugin, "activeStagedTransition", null);
                store.put("serverBasePath", "versions/live-l");
                final Object builtinTransition1f = stageTracked.invoke(
                    plugin,
                    true,
                    (java.util.function.BooleanSupplier) () -> {
                        updater.prepareResetStateForTransition();
                        return true;
                    }
                );
                assertNotNull(builtinTransition1f);
                assertEquals(true, applyMethod.invoke(plugin));
                final int gen1f = (Integer) getField(plugin, "readyGeneration");

                final Object laterSetB1f = stageTracked.invoke(
                    plugin,
                    false,
                    (java.util.function.BooleanSupplier) () -> {
                        store.put("serverBasePath", "versions/set-b1f");
                        return true;
                    }
                );
                assertNotNull(laterSetB1f);
                final Method handleSupersededMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                    "handleSupersededStagedTransition",
                    transitionClass,
                    boolean.class
                );
                handleSupersededMethod.setAccessible(true);
                lastReloadGen.set(gen1f);
                try {
                    assertEquals(false, handleSupersededMethod.invoke(plugin, builtinTransition1f, true));
                } finally {
                    lastReloadGen.remove();
                }
                assertEquals(
                    "Retired builtin wait's own unacknowledged dispatch must mark builtinTransition1f failed",
                    Boolean.TRUE,
                    getField(builtinTransition1f, "failed")
                );
                assertEquals(true, failTransition.invoke(plugin, laterSetB1f));
                assertEquals(
                    "Failing set(B) after retired unacknowledged builtin must unwind all the way to versions/live-l",
                    "versions/live-l",
                    store.get("serverBasePath")
                );

                // Case 1g (Thread 3): Foreground builtin wait expires while background reload B is registered (setting
                // failed = true), then B actually navigates (clearing failed) -> a later failing set(C) must restore
                // "public" (preserving B!), NOT unwind past builtin to versions/live-l!
                final Object builtinTransition1g = stageTracked.invoke(
                    plugin,
                    true,
                    (java.util.function.BooleanSupplier) () -> {
                        updater.prepareResetStateForTransition();
                        return true;
                    }
                );
                assertNotNull(builtinTransition1g);
                assertEquals(true, applyMethod.invoke(plugin));
                final int genA1g = (Integer) getField(plugin, "readyGeneration");

                // Hold an in-flight dispatch count so A's timeout defers and marks failed = true.
                setField(plugin, "inFlightDispatchesForSequence", 1);
                assertEquals(false, failTimedOut.invoke(plugin, builtinTransition1g, genA1g));
                assertEquals(Boolean.TRUE, getField(builtinTransition1g, "failed"));
                setField(plugin, "inFlightDispatchesForSequence", 0);

                // Now newer user reload B navigates on builtinTransition1g -> must clear stale failed flag!
                assertEquals(true, applyMethod.invoke(plugin));
                assertEquals(
                    "Newer user dispatch on same stage must clear stale failed flag",
                    Boolean.FALSE,
                    getField(builtinTransition1g, "failed")
                );
                assertEquals(
                    "Newer user dispatch on same stage must clear stale rollbackPendingOnNextFailure",
                    Boolean.FALSE,
                    getField(builtinTransition1g, "rollbackPendingOnNextFailure")
                );

                // A later set(C) failing must restore "public" (B's live navigation), NOT versions/live-l!
                final Object laterSetC1g = stageTracked.invoke(
                    plugin,
                    false,
                    (java.util.function.BooleanSupplier) () -> {
                        store.put("serverBasePath", "versions/later-c1g");
                        return true;
                    }
                );
                assertNotNull(laterSetC1g);
                assertEquals(true, failTransition.invoke(plugin, laterSetC1g));
                assertEquals(
                    "Failing set(C) after superseded deferred timeout must restore builtin reload B, not versions/live-l",
                    "public",
                    store.get("serverBasePath")
                );

                // Reset back to versions/live-l for Case 2.
                setField(plugin, "activeStagedTransition", null);
                store.put("serverBasePath", "versions/live-l");
            } finally {
                fakeUiExecutor.shutdownNow();
            }

            // Case 2a (Findings 1, 2 & 8): Background reload B queues on UI thread, then background reload C
            // pauses in getWebView() (deferring rollback), then C navigates -> drained B skips without rolling back C!
            final java.util.concurrent.BlockingQueue<Runnable> uiQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            final Object builtinTransition2 = stageTracked.invoke(
                plugin,
                true,
                (java.util.function.BooleanSupplier) () -> {
                    updater.prepareResetStateForTransition();
                    return true;
                }
            );
            assertNotNull(builtinTransition2);
            assertEquals(true, applyMethod.invoke(plugin));
            final int genA = (Integer) getField(plugin, "readyGeneration");

            setField(plugin, "appInBackground", true);
            final CountDownLatch bQueuedOnUi = new CountDownLatch(1);
            final AtomicInteger postCount2a = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final Runnable r = inv.getArgument(0);
                if (postCount2a.incrementAndGet() == 1) {
                    uiQueue.add(r);
                    bQueuedOnUi.countDown();
                    return true;
                }
                r.run();
                return true;
            });

            final AtomicReference<Boolean> resultB2a = new AtomicReference<>();
            final AtomicReference<Throwable> workerErrorB2a = new AtomicReference<>();
            final Thread bgReloadB2a = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultB2a.set(plugin._reload());
                } catch (Throwable t) {
                    workerErrorB2a.set(t);
                }
            });
            bgReloadB2a.start();
            assertTrue("Background reload B must queue its UI dispatch", bQueuedOnUi.await(5, TimeUnit.SECONDS));

            final CountDownLatch cPausedInGetWebView = new CountDownLatch(1);
            final CountDownLatch allowCToNavigate = new CountDownLatch(1);
            final AtomicInteger bgGetWebViewCalls = new AtomicInteger(0);
            when(bridge.getWebView()).thenAnswer((inv) -> {
                if (bgGetWebViewCalls.incrementAndGet() == 1) {
                    cPausedInGetWebView.countDown();
                    assertTrue(allowCToNavigate.await(5, TimeUnit.SECONDS));
                }
                return webView;
            });

            final AtomicReference<Boolean> resultC = new AtomicReference<>();
            final AtomicReference<Throwable> workerError = new AtomicReference<>();
            final Thread bgReloadC = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultC.set(plugin._reload());
                } catch (Throwable t) {
                    workerError.set(t);
                }
            });
            bgReloadC.start();
            assertTrue("Background reload C must pause in getWebView()", cPausedInGetWebView.await(5, TimeUnit.SECONDS));

            // While B is queued and C is registered in getWebView(), foreground A times out and retry is attempted:
            // BOTH must defer because B and C own the stage!
            assertEquals(false, failTimedOut.invoke(plugin, builtinTransition2, genA));
            assertEquals(false, retryPending.invoke(plugin, builtinTransition2));
            assertEquals("Registered background reload C must prevent premature rollback", "public", store.get("serverBasePath"));

            // Let C navigate cleanly, then drain B so B actually skips as superseded -> B must NOT roll back over C.
            allowCToNavigate.countDown();
            bgReloadC.join(5000);
            assertNull("Background reload C threw unexpectedly: " + workerError.get(), workerError.get());
            assertEquals(Boolean.TRUE, resultC.get());

            final Runnable queuedB2a = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull("Expected B's queued runnable on uiQueue", queuedB2a);
            queuedB2a.run();
            bgReloadB2a.join(5000);
            assertNull("Background reload B threw unexpectedly: " + workerErrorB2a.get(), workerErrorB2a.get());
            assertEquals(Boolean.FALSE, resultB2a.get());
            assertEquals(false, retryPending.invoke(plugin, builtinTransition2));
            assertEquals("Skipped background reload B must NOT roll back over C's navigation", "public", store.get("serverBasePath"));

            // Case 2b (Finding 3): Background reload B queues on UI thread, then background reload C supersedes B's
            // dispatchGeneration but C's webView.post() FAILS -> when queued B drains and skips, B is the last
            // queued reload and MUST trigger the deferred rollback to versions/live-l!
            when(bridge.getWebView()).thenReturn(webView);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            // Commit builtinTransition2 via a clean reset back to versions/live-l first.
            setField(plugin, "activeStagedTransition", null);
            store.put("serverBasePath", "versions/live-l");

            final Object builtinTransition3 = stageTracked.invoke(
                plugin,
                true,
                (java.util.function.BooleanSupplier) () -> {
                    updater.prepareResetStateForTransition();
                    return true;
                }
            );
            assertNotNull(builtinTransition3);
            assertEquals(true, applyMethod.invoke(plugin));
            final int genA3 = (Integer) getField(plugin, "readyGeneration");

            final CountDownLatch b3QueuedOnUi = new CountDownLatch(1);
            final AtomicInteger postCount2b = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final Runnable r = inv.getArgument(0);
                final int callIdx = postCount2b.incrementAndGet();
                if (callIdx == 1) {
                    uiQueue.add(r);
                    b3QueuedOnUi.countDown();
                    return true;
                }
                if (callIdx == 2) {
                    // C's post fails before navigating.
                    return false;
                }
                // Recovery reload after rollback runs immediately.
                r.run();
                return true;
            });

            final AtomicReference<Boolean> resultB2b = new AtomicReference<>();
            final AtomicReference<Throwable> workerErrorB2b = new AtomicReference<>();
            final Thread bgReloadB2b = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultB2b.set(plugin._reload());
                } catch (Throwable t) {
                    workerErrorB2b.set(t);
                }
            });
            bgReloadB2b.start();
            assertTrue("Background reload B (Case 2b) must queue its UI dispatch", b3QueuedOnUi.await(5, TimeUnit.SECONDS));

            // Original set("builtin") times out while B is queued -> defers rollback.
            assertEquals(false, failTimedOut.invoke(plugin, builtinTransition3, genA3));

            // C supersedes B's dispatchGeneration, fails to post, and cannot roll back yet because B is still queued.
            assertEquals(false, plugin._reload());
            assertEquals("Deferred rollback must wait while queued reload B is still in flight", "public", store.get("serverBasePath"));

            // Now drain B -> B skips as superseded and, as the last queued reload, triggers rollback to versions/live-l!
            final Runnable queuedB2b = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull("Expected B's queued runnable on uiQueue (Case 2b)", queuedB2b);
            queuedB2b.run();
            bgReloadB2b.join(5000);
            assertNull("Background reload B (Case 2b) threw unexpectedly: " + workerErrorB2b.get(), workerErrorB2b.get());
            assertEquals(Boolean.FALSE, resultB2b.get());
            assertEquals(
                "Last queued background reload B skipping after C's failed post must restore versions/live-l",
                "versions/live-l",
                store.get("serverBasePath")
            );

            // Case 2c (Thread 6): C is the ONLY replacement (zero in-flight dispatches), paused in getWebView().
            // A's timeout must defer solely because C is registered; when C's post is rejected, rollback runs!
            when(bridge.getWebView()).thenReturn(webView);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            final Object builtinTransition2c = stageTracked.invoke(
                plugin,
                true,
                (java.util.function.BooleanSupplier) () -> {
                    updater.prepareResetStateForTransition();
                    return true;
                }
            );
            assertNotNull(builtinTransition2c);
            assertEquals(true, applyMethod.invoke(plugin));
            final int genA2c = (Integer) getField(plugin, "readyGeneration");
            assertEquals("No dispatches may be in flight before C registers", 0, getField(plugin, "inFlightDispatchesForSequence"));

            final CountDownLatch cOnlyPaused = new CountDownLatch(1);
            final CountDownLatch allowCOnly = new CountDownLatch(1);
            final AtomicInteger getWv2c = new AtomicInteger(0);
            when(bridge.getWebView()).thenAnswer((inv) -> {
                if (getWv2c.incrementAndGet() == 1) {
                    cOnlyPaused.countDown();
                    assertTrue(allowCOnly.await(5, TimeUnit.SECONDS));
                }
                return webView;
            });
            final AtomicInteger post2c = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                if (post2c.incrementAndGet() == 1) {
                    return false;
                }
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });

            final AtomicReference<Boolean> resultCOnly = new AtomicReference<>();
            final AtomicReference<Throwable> errCOnly = new AtomicReference<>();
            final Thread bgReloadCOnly = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultCOnly.set(plugin._reload());
                } catch (Throwable t) {
                    errCOnly.set(t);
                }
            });
            bgReloadCOnly.start();
            assertTrue("Sole replacement C must pause in getWebView()", cOnlyPaused.await(5, TimeUnit.SECONDS));
            assertEquals(
                "Zero dispatches must be in flight while C is paused in getWebView()",
                0,
                getField(plugin, "inFlightDispatchesForSequence")
            );

            // A's timeout defers solely because C's BackgroundReloadOwner is registered.
            assertEquals(false, failTimedOut.invoke(plugin, builtinTransition2c, genA2c));
            assertEquals("Registered sole replacement C must defer rollback", "public", store.get("serverBasePath"));

            allowCOnly.countDown();
            bgReloadCOnly.join(5000);
            assertNull("Sole replacement C threw unexpectedly: " + errCOnly.get(), errCOnly.get());
            assertEquals(Boolean.FALSE, resultCOnly.get());
            assertEquals(
                "Rejected sole replacement C must immediately settle deferred rollback to versions/live-l",
                "versions/live-l",
                store.get("serverBasePath")
            );

            // Case 2d (Thread 1): Background reload with an explicit callerTransition releases last after its post fails
            // -> must still settle the deferred rollback!
            when(bridge.getWebView()).thenReturn(webView);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            final Object builtinTransition2d = stageTracked.invoke(
                plugin,
                true,
                (java.util.function.BooleanSupplier) () -> {
                    updater.prepareResetStateForTransition();
                    return true;
                }
            );
            assertNotNull(builtinTransition2d);
            assertEquals(true, applyMethod.invoke(plugin));
            final int genA2d = (Integer) getField(plugin, "readyGeneration");

            final CountDownLatch ownerPaused = new CountDownLatch(1);
            final CountDownLatch allowOwner = new CountDownLatch(1);
            final AtomicInteger getWv2d = new AtomicInteger(0);
            when(bridge.getWebView()).thenAnswer((inv) -> {
                if (getWv2d.incrementAndGet() == 1) {
                    ownerPaused.countDown();
                    assertTrue(allowOwner.await(5, TimeUnit.SECONDS));
                }
                return webView;
            });
            final AtomicInteger post2d = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                if (post2d.incrementAndGet() == 1) {
                    return false;
                }
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            @SuppressWarnings("unchecked")
            final ThreadLocal<Object> pendingTransitionTl = (ThreadLocal<Object>) getField(plugin, "pendingReloadStagedTransition");
            final AtomicReference<Boolean> resultOwner2d = new AtomicReference<>();
            final AtomicReference<Throwable> errOwner2d = new AtomicReference<>();
            final Thread bgStagedOwner = new Thread(() -> {
                pendingTransitionTl.set(builtinTransition2d);
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultOwner2d.set(plugin._reload());
                } catch (Throwable t) {
                    errOwner2d.set(t);
                } finally {
                    pendingTransitionTl.remove();
                }
            });
            bgStagedOwner.start();
            assertTrue("Background staged owner must pause in getWebView()", ownerPaused.await(5, TimeUnit.SECONDS));
            assertEquals(false, failTimedOut.invoke(plugin, builtinTransition2d, genA2d));
            assertEquals("Background staged owner must defer rollback while active", "public", store.get("serverBasePath"));

            allowOwner.countDown();
            bgStagedOwner.join(5000);
            assertNull("Background staged owner threw unexpectedly: " + errOwner2d.get(), errOwner2d.get());
            assertEquals(Boolean.FALSE, resultOwner2d.get());
            assertEquals(
                "Background staged owner releasing last after rejected post must restore versions/live-l",
                "versions/live-l",
                store.get("serverBasePath")
            );

            // Case 2e (Thread 3): Foreground explicit reset (expectedStagingSequence) pauses in getWebView() while
            // plain reload A's timeout defers rollback; when reset's post fails, rollback restores versions/live-l!
            setField(plugin, "appInBackground", false);
            when(bridge.getWebView()).thenReturn(webView);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            final Object builtinTransition2e = stageTracked.invoke(
                plugin,
                true,
                (java.util.function.BooleanSupplier) () -> {
                    updater.prepareResetStateForTransition();
                    return true;
                }
            );
            assertNotNull(builtinTransition2e);
            final long stagedSeq2e = (Long) getField(plugin, "bundleStagingSequence");
            assertEquals(true, applyMethod.invoke(plugin));
            final int genA2e = (Integer) getField(plugin, "readyGeneration");

            final CountDownLatch resetPaused = new CountDownLatch(1);
            final CountDownLatch allowReset = new CountDownLatch(1);
            final AtomicInteger getWv2e = new AtomicInteger(0);
            when(bridge.getWebView()).thenAnswer((inv) -> {
                if (getWv2e.incrementAndGet() == 1) {
                    resetPaused.countDown();
                    assertTrue(allowReset.await(5, TimeUnit.SECONDS));
                }
                return webView;
            });
            final AtomicInteger post2e = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                if (post2e.incrementAndGet() == 1) {
                    return false;
                }
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            final Method reloadUntracked = CapacitorUpdaterPlugin.class.getDeclaredMethod("reloadForUntrackedStage", long.class);
            reloadUntracked.setAccessible(true);
            final AtomicReference<Boolean> resultReset2e = new AtomicReference<>();
            final AtomicReference<Throwable> errReset2e = new AtomicReference<>();
            final Thread fgResetThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultReset2e.set((Boolean) reloadUntracked.invoke(plugin, stagedSeq2e));
                } catch (Throwable t) {
                    errReset2e.set(t);
                }
            });
            fgResetThread.start();
            assertTrue("Foreground reset must pause in getWebView()", resetPaused.await(5, TimeUnit.SECONDS));
            assertEquals(false, failTimedOut.invoke(plugin, builtinTransition2e, genA2e));
            assertEquals("Foreground reset registration must defer rollback while active", "public", store.get("serverBasePath"));

            allowReset.countDown();
            fgResetThread.join(5000);
            assertNull("Foreground reset threw unexpectedly: " + errReset2e.get(), errReset2e.get());
            assertEquals(Boolean.FALSE, resultReset2e.get());
            assertEquals(
                "Foreground reset failing to post must settle deferred rollback to versions/live-l",
                "versions/live-l",
                store.get("serverBasePath")
            );
        }
    }

    @Test
    public void recoveryReadinessValidation_isPreservedWhenSupersedingReloadFails() throws Exception {
        final Looper mainLooper = mock(Looper.class);
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/v2");
            final SharedPreferences prefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = prefs;
            updater.editor = prefs.edit();
            doReturn(true).when(updater).bundleExists("v2");
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final AtomicInteger checkAppReadyCalls = new AtomicInteger(0);
            final AtomicInteger lastWatchdogGeneration = new AtomicInteger(-1);
            final AtomicReference<String> lastWatchdogBundleId = new AtomicReference<>();
            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    if (function != null && function.getClass().getSimpleName().contains("DeferredNotifyAppReadyCheck")) {
                        checkAppReadyCalls.incrementAndGet();
                        try {
                            lastWatchdogGeneration.set((Integer) getField(function, "generation"));
                            lastWatchdogBundleId.set((String) getField(function, "bundleId"));
                        } catch (Exception e) {
                            throw new AssertionError("Could not read DeferredNotifyAppReadyCheck fields", e);
                        }
                    }
                    return new Thread(() -> {});
                }

                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {}
            };
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost/");
            when(webView.getUrl()).thenReturn("https://localhost/");

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "appReadyTimeout", 5000);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method runRecoveryMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("runRecoveryReloadForSequence", long.class);
            runRecoveryMethod.setAccessible(true);
            final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge");
            applyMethod.setAccessible(true);

            // Establish a live displayed page (versions/v2) so liveReadyPage has a known generation.
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            assertEquals(true, applyMethod.invoke(plugin));
            final int livePageGeneration = (Integer) getField(plugin, "readyGeneration");

            // Ordering A: Recovery R queues on UI thread; plain reload B bumps dispatchGeneration then fails to post;
            // queued R then drains and skips as superseded -> restoreLiveBundleStateAfterFailedReload MUST bind
            // the fallback watchdog to livePageGeneration!
            final java.util.concurrent.BlockingQueue<Runnable> uiQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final CountDownLatch rQueued = new CountDownLatch(1);
            final AtomicInteger postCallA = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final int idx = postCallA.incrementAndGet();
                if (idx == 1) {
                    uiQueue.add(inv.getArgument(0));
                    rQueued.countDown();
                    return true;
                }
                return false;
            });

            final long seqA = (Long) getField(plugin, "bundleStagingSequence");
            final AtomicReference<Throwable> errA = new AtomicReference<>();
            final Thread recoveryThreadA = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    runRecoveryMethod.invoke(plugin, seqA);
                } catch (Throwable t) {
                    errA.set(t);
                }
            });
            recoveryThreadA.start();
            assertTrue("Recovery R (Ordering A) must queue on UI thread", rQueued.await(5, TimeUnit.SECONDS));

            // Plain reload B advances dispatchGeneration, then webView.post() returns false (no checkAppReady from B).
            assertEquals(false, applyMethod.invoke(plugin));
            assertEquals("Failed plain reload B must not have called checkAppReady", 0, checkAppReadyCalls.get());

            // Drain R -> R skips as superseded, sees B failed without navigating, and MUST bind watchdog to livePageGeneration.
            final Runnable queuedRA = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedRA);
            queuedRA.run();
            recoveryThreadA.join(5000);
            assertNull("Recovery thread A threw unexpectedly: " + errA.get(), errA.get());
            assertEquals(
                "Ordering A: checkAppReady() must run when superseding reload B failed before navigating",
                1,
                checkAppReadyCalls.get()
            );
            assertEquals(
                "Ordering A: fallback watchdog must be bound to the displayed page's generation",
                livePageGeneration,
                lastWatchdogGeneration.get()
            );
            assertEquals(
                "Ordering A: readyGeneration must match the displayed page's generation",
                livePageGeneration,
                getField(plugin, "readyGeneration")
            );

            // Ordering B: Recovery R queues, plain reload B queues behind R, R runs FIRST and skips while B is still
            // in flight, THEN B fails in loadUrl() -> B's finally MUST bind the fallback watchdog to livePageGeneration!
            checkAppReadyCalls.set(0);
            lastWatchdogGeneration.set(-1);
            final CountDownLatch rQueuedB = new CountDownLatch(1);
            final CountDownLatch bQueuedB = new CountDownLatch(1);
            final AtomicInteger postCallB = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final int idx = postCallB.incrementAndGet();
                uiQueue.add(inv.getArgument(0));
                if (idx == 1) {
                    rQueuedB.countDown();
                } else if (idx == 2) {
                    bQueuedB.countDown();
                }
                return true;
            });
            doThrow(new RuntimeException("loadUrl failed")).when(webView).loadUrl(anyString());

            final long seqB = (Long) getField(plugin, "bundleStagingSequence");
            final AtomicReference<Throwable> errRB = new AtomicReference<>();
            final Thread recoveryThreadB = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    runRecoveryMethod.invoke(plugin, seqB);
                } catch (Throwable t) {
                    errRB.set(t);
                }
            });
            recoveryThreadB.start();
            assertTrue("Recovery R (Ordering B) must queue", rQueuedB.await(5, TimeUnit.SECONDS));

            final AtomicReference<Boolean> resultBB = new AtomicReference<>();
            final AtomicReference<Throwable> errBB = new AtomicReference<>();
            final Thread reloadThreadB = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultBB.set((Boolean) applyMethod.invoke(plugin));
                } catch (Throwable t) {
                    errBB.set(t);
                }
            });
            reloadThreadB.start();
            assertTrue("Reload B (Ordering B) must queue behind R", bQueuedB.await(5, TimeUnit.SECONDS));

            // Drain R first: R skips while B is still in flight -> defers readiness check to B.
            final Runnable queuedRB = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedRB);
            queuedRB.run();
            recoveryThreadB.join(5000);
            assertNull("Recovery thread B threw unexpectedly: " + errRB.get(), errRB.get());
            assertEquals("R should defer checkAppReady while B is still in flight", 0, checkAppReadyCalls.get());

            // Drain B next: B fails in loadUrl() -> B's finally must bind watchdog to livePageGeneration.
            final Runnable queuedBB = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedBB);
            queuedBB.run();
            reloadThreadB.join(5000);
            assertNull("Reload thread B threw unexpectedly: " + errBB.get(), errBB.get());
            assertEquals(Boolean.FALSE, resultBB.get());
            assertEquals("Ordering B: checkAppReady() must run when in-flight superseding reload B fails", 1, checkAppReadyCalls.get());
            assertEquals(
                "Ordering B: fallback watchdog must be bound to the displayed page's generation",
                livePageGeneration,
                lastWatchdogGeneration.get()
            );

            // Ordering C (Thread 4): Recovery R queues, plain reload B navigates via reloadWithoutWaitingForAppReady()
            // and starts its own watchdog once; draining R must keep the watchdog count at 1 (no duplicate watchdog)!
            checkAppReadyCalls.set(0);
            lastWatchdogGeneration.set(-1);
            doNothing().when(webView).loadUrl(anyString());
            final CountDownLatch rQueuedC = new CountDownLatch(1);
            final AtomicInteger postCallC = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final Runnable r = inv.getArgument(0);
                if (postCallC.incrementAndGet() == 1) {
                    uiQueue.add(r);
                    rQueuedC.countDown();
                    return true;
                }
                r.run();
                return true;
            });

            final long seqC = (Long) getField(plugin, "bundleStagingSequence");
            final AtomicReference<Throwable> errRC = new AtomicReference<>();
            final Thread recoveryThreadC = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    runRecoveryMethod.invoke(plugin, seqC);
                } catch (Throwable t) {
                    errRC.set(t);
                }
            });
            recoveryThreadC.start();
            assertTrue("Recovery R (Ordering C) must queue", rQueuedC.await(5, TimeUnit.SECONDS));

            // B navigates through reloadWithoutWaitingForAppReady() and starts the watchdog once.
            assertEquals(true, plugin.reloadWithoutWaitingForAppReady());
            final int genAfterB = (Integer) getField(plugin, "readyGeneration");
            assertEquals("Ordering C: successful replacement B must start its watchdog once", 1, checkAppReadyCalls.get());
            assertEquals("Ordering C: B's watchdog must target B's generation", genAfterB, lastWatchdogGeneration.get());

            // Drain R -> R skips and sees B navigated, so watchdog count stays at 1 (no duplicate watchdog).
            final Runnable queuedRC = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedRC);
            queuedRC.run();
            recoveryThreadC.join(5000);
            assertNull("Recovery thread C threw unexpectedly: " + errRC.get(), errRC.get());
            assertEquals("Ordering C: draining superseded R must NOT start a duplicate watchdog", 1, checkAppReadyCalls.get());

            // Ordering D (Threads 1 & 5): Displayed page is builtin ("public") while recovery restores downloaded
            // bundle "versions/v2" and recovery's webView.post() is rejected -> liveReadyPage.bundlePath != selected
            // path, so restoreUndispatchedReadyGuard leaves readyGeneration at the recovery generation and the
            // watchdog MUST bind to that recovery generation + restored bundle ID (NOT builtin's liveReadyPage gen)!
            checkAppReadyCalls.set(0);
            lastWatchdogGeneration.set(-1);
            lastWatchdogBundleId.set(null);
            store.put("serverBasePath", "public");
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            assertEquals(true, applyMethod.invoke(plugin));
            final int builtinDisplayedGeneration = (Integer) getField(plugin, "readyGeneration");

            // Restore downloaded bundle versions/v2 while builtin remains displayed, and reject recovery's post.
            store.put("serverBasePath", "versions/v2");
            final String expectedRestoredBundleId = updater.getCurrentBundle().getId();
            when(webView.post(any(Runnable.class))).thenReturn(false);
            final long seqD = (Long) getField(plugin, "bundleStagingSequence");
            runRecoveryMethod.invoke(plugin, seqD);
            final int recoveryOwnedGeneration = (Integer) getField(plugin, "readyGeneration");
            assertTrue(
                "Rejected recovery with different displayed path must keep its own higher readyGeneration",
                recoveryOwnedGeneration > builtinDisplayedGeneration
            );
            assertEquals("Ordering D: rejected different-path recovery must install watchdog once", 1, checkAppReadyCalls.get());
            assertEquals(
                "Ordering D: watchdog must bind to recovery's readyGeneration rather than builtin's displayed generation",
                recoveryOwnedGeneration,
                lastWatchdogGeneration.get()
            );
            assertEquals(
                "Ordering D: watchdog bundleId must match the restored bundle",
                expectedRestoredBundleId,
                lastWatchdogBundleId.get()
            );
            assertEquals("Ordering D: selected bundle path must remain versions/v2", "versions/v2", updater.getCurrentBundlePath());

            // Ordering E (Thread 4): Stale checkAppReadyForPage registrations (wrong generation or wrong bundleId)
            // must be rejected BEFORE interrupting the current watchdog thread!
            final Thread existingWatchdog = mock(Thread.class);
            setField(plugin, "appReadyCheck", existingWatchdog);
            checkAppReadyCalls.set(0);
            final Method checkAppReadyForPageMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "checkAppReadyForPage",
                long.class,
                String.class,
                int.class
            );
            checkAppReadyForPageMethod.setAccessible(true);
            checkAppReadyForPageMethod.invoke(plugin, 5000L, expectedRestoredBundleId, builtinDisplayedGeneration);
            checkAppReadyForPageMethod.invoke(plugin, 5000L, "other-bundle-id", recoveryOwnedGeneration);
            assertEquals("Stale watchdog registrations must not start new watchdogs", 0, checkAppReadyCalls.get());
            verify(existingWatchdog, never()).interrupt();
            assertEquals(
                "Stale registrations must leave current appReadyCheck intact",
                existingWatchdog,
                getField(plugin, "appReadyCheck")
            );
        }
    }

    @Test
    public void handleFailedImmediateReloadTransition_preservesSameStageReloadOwnershipForPreviewDispatches() throws Exception {
        final Looper mainLooper = mock(Looper.class);
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/live-l");
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            doReturn(true).when(updater).bundleExists("live-l");
            doReturn(true).when(updater).bundleExists("preview-p");
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    return new Thread(() -> {});
                }

                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {}
            };
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "appReadyTimeout", 5000);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);
            final Class<?> transitionClass = stageTracked.getReturnType();
            final Method reloadForTransition = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "reloadWithoutWaitingForAppReady",
                transitionClass
            );
            reloadForTransition.setAccessible(true);
            final Method handleFailedImmediate = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "handleFailedImmediateReloadTransition",
                transitionClass
            );
            handleFailedImmediate.setAccessible(true);

            // Case 1: Preview stages preview-p and queues its dispatch; plain reload arms a newer generation on the
            // same stage and navigates first -> preview dispatch skips and handleFailedImmediateReloadTransition MUST NOT roll back!
            final java.util.concurrent.BlockingQueue<Runnable> uiQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final CountDownLatch previewQueued = new CountDownLatch(1);
            final AtomicInteger postCount = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final Runnable r = inv.getArgument(0);
                if (postCount.incrementAndGet() == 1) {
                    uiQueue.add(r);
                    previewQueued.countDown();
                    return true;
                }
                r.run();
                return true;
            });

            final Object previewTransition1 = stageTracked.invoke(
                plugin,
                false,
                (java.util.function.BooleanSupplier) () -> {
                    store.put("serverBasePath", "versions/preview-p");
                    return true;
                }
            );
            assertNotNull(previewTransition1);

            final AtomicReference<Boolean> previewReloadResult = new AtomicReference<>();
            final AtomicReference<Boolean> previewRollbackResult = new AtomicReference<>();
            final AtomicReference<Throwable> workerErr = new AtomicReference<>();
            final Thread previewThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    final boolean reloaded = (Boolean) reloadForTransition.invoke(plugin, previewTransition1);
                    previewReloadResult.set(reloaded);
                    if (!reloaded) {
                        previewRollbackResult.set((Boolean) handleFailedImmediate.invoke(plugin, previewTransition1));
                    }
                } catch (Throwable t) {
                    workerErr.set(t);
                }
            });
            previewThread.start();
            assertTrue("Preview dispatch must queue on UI thread", previewQueued.await(5, TimeUnit.SECONDS));

            // Plain reload supersedes preview dispatch and navigates cleanly on the same stage.
            assertEquals(true, plugin.reloadWithoutWaitingForAppReady());

            // Drain preview dispatch -> skips as superseded; handleFailedImmediateReloadTransition must preserve plain reload's stage!
            final Runnable queuedPreview = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedPreview);
            queuedPreview.run();
            previewThread.join(5000);
            assertNull("Preview thread threw unexpectedly: " + workerErr.get(), workerErr.get());
            assertEquals(Boolean.FALSE, previewReloadResult.get());
            assertEquals(Boolean.FALSE, previewRollbackResult.get());
            assertEquals(Boolean.FALSE, getField(previewTransition1, "failed"));
            assertEquals(
                "Superseded preview reload failure must NOT roll back over navigated plain reload",
                "versions/preview-p",
                store.get("serverBasePath")
            );

            // Case 2: Same-stage plain reload is still in flight when superseded preview calls handleFailedImmediateReloadTransition,
            // then plain reload FAILS in loadUrl() -> plain reload's exit unwinds preview-p back to live-l!
            setField(plugin, "activeStagedTransition", null);
            store.put("serverBasePath", "versions/live-l");
            final CountDownLatch previewQueued2 = new CountDownLatch(1);
            final CountDownLatch plainQueued2 = new CountDownLatch(1);
            final AtomicInteger postCount2 = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final Runnable r = inv.getArgument(0);
                final int idx = postCount2.incrementAndGet();
                if (idx <= 2) {
                    uiQueue.add(r);
                    if (idx == 1) {
                        previewQueued2.countDown();
                    } else {
                        plainQueued2.countDown();
                    }
                    return true;
                }
                r.run();
                return true;
            });

            final Object previewTransition2 = stageTracked.invoke(
                plugin,
                false,
                (java.util.function.BooleanSupplier) () -> {
                    store.put("serverBasePath", "versions/preview-p");
                    return true;
                }
            );
            assertNotNull(previewTransition2);

            final AtomicReference<Boolean> previewReloadResult2 = new AtomicReference<>();
            final AtomicReference<Boolean> previewRollbackResult2 = new AtomicReference<>();
            final AtomicReference<Throwable> workerErr2 = new AtomicReference<>();
            final Thread previewThread2 = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    final boolean reloaded = (Boolean) reloadForTransition.invoke(plugin, previewTransition2);
                    previewReloadResult2.set(reloaded);
                    if (!reloaded) {
                        previewRollbackResult2.set((Boolean) handleFailedImmediate.invoke(plugin, previewTransition2));
                    }
                } catch (Throwable t) {
                    workerErr2.set(t);
                }
            });
            previewThread2.start();
            assertTrue("Preview dispatch (Case 2) must queue", previewQueued2.await(5, TimeUnit.SECONDS));

            final AtomicReference<Boolean> plainReloadResult2 = new AtomicReference<>();
            final AtomicReference<Throwable> plainErr2 = new AtomicReference<>();
            final Thread plainThread2 = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    plainReloadResult2.set(plugin.reloadWithoutWaitingForAppReady());
                } catch (Throwable t) {
                    plainErr2.set(t);
                }
            });
            plainThread2.start();
            assertTrue("Plain reload (Case 2) must queue behind preview", plainQueued2.await(5, TimeUnit.SECONDS));

            // Drain preview first: skips while plain reload is still in flight -> handleFailedImmediateReloadTransition defers!
            final Runnable queuedPreview2 = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedPreview2);
            queuedPreview2.run();
            previewThread2.join(5000);
            assertNull("Preview thread 2 threw unexpectedly: " + workerErr2.get(), workerErr2.get());
            assertEquals(Boolean.FALSE, previewReloadResult2.get());
            assertEquals(Boolean.FALSE, previewRollbackResult2.get());
            assertEquals(
                "Deferred preview rollback must wait while plain reload is in flight",
                "versions/preview-p",
                store.get("serverBasePath")
            );

            // Now fail plain reload's loadUrl -> plain reload's exit must unwind preview-p back to live-l!
            doThrow(new RuntimeException("plain reload loadUrl failed")).doNothing().when(webView).loadUrl(anyString());
            final Runnable queuedPlain2 = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedPlain2);
            queuedPlain2.run();
            plainThread2.join(5000);
            assertNull("Plain thread 2 threw unexpectedly: " + plainErr2.get(), plainErr2.get());
            assertEquals(Boolean.FALSE, plainReloadResult2.get());
            assertEquals(
                "Failed in-flight plain reload must unwind superseded preview-p back to versions/live-l",
                "versions/live-l",
                store.get("serverBasePath")
            );
        }
    }

    @Test
    public void setPreview_supersededByPlainReload_preservesSessionFallbackAndMetadata() throws Exception {
        final Looper mainLooper = mock(Looper.class);
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/live-l");
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            final BundleInfo liveBundle = new BundleInfo("live-l", "1.0.0", BundleStatus.SUCCESS, "", "");
            final BundleInfo previewA = new BundleInfo("preview-a", "2.0.0", BundleStatus.SUCCESS, "", "");
            final BundleInfo previewB = new BundleInfo("preview-b", "3.0.0", BundleStatus.SUCCESS, "", "");
            doReturn(true).when(updater).bundleExists("live-l");
            doReturn(true).when(updater).bundleExists("preview-a");
            doReturn(true).when(updater).bundleExists("preview-b");
            doReturn(java.util.Arrays.asList(liveBundle, previewA, previewB))
                .when(updater)
                .list(false);
            doReturn(liveBundle).when(updater).getBundleInfo("live-l");
            doReturn(previewA).when(updater).getBundleInfo("preview-a");
            doReturn(previewB).when(updater).getBundleInfo("preview-b");
            doReturn(true).when(updater).canSet(any(BundleInfo.class));
            doReturn(true).when(updater).set("preview-b");
            doAnswer((inv) -> {
                updater.editor.putString(updater.CAP_SERVER_PATH, "versions/preview-b");
                updater.editor.commit();
                return true;
            })
                .when(updater)
                .set("preview-b");
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final java.util.concurrent.atomic.AtomicReference<CountDownLatch> appReloadedReachedRef =
                new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicReference<CountDownLatch> releaseAppReloadedRef =
                new java.util.concurrent.atomic.AtomicReference<>();
            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    final Thread t = new Thread(() -> {
                        try (
                            MockedStatic<Looper> tl = mockStatic(Looper.class);
                            MockedConstruction<Handler> th = mockConstruction(Handler.class)
                        ) {
                            tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                            tl.when(Looper::myLooper).thenReturn(null);
                            function.run();
                        }
                    });
                    t.start();
                    return t;
                }

                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {
                    if ("appReloaded".equals(eventName)) {
                        final CountDownLatch reached = appReloadedReachedRef.get();
                        final CountDownLatch release = releaseAppReloadedRef.get();
                        if (reached != null) {
                            reached.countDown();
                        }
                        if (release != null) {
                            try {
                                release.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    }
                }
            };
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "prefs", livePrefs);
            setField(plugin, "editor", livePrefs.edit());
            setField(plugin, "allowPreview", true);
            setField(plugin, "appReadyTimeout", 5000);
            plugin.setLoggerForTesting(mock(Logger.class));

            // Seed saved previews A and B with distinct app IDs and payload URLs (map keyed by bundle id).
            final String savedPreviewsJson =
                "{\"preview-a\":{\"appId\":\"app-A\",\"payloadUrl\":\"https://a.example/payload\",\"name\":\"A\"}," +
                "\"preview-b\":{\"appId\":\"app-B\",\"payloadUrl\":\"https://b.example/payload\",\"name\":\"B\"}}";
            store.put("CapacitorUpdater.previewSessions", savedPreviewsJson);

            // Case 1 (Thread 14): First preview entry via setPreview("preview-b") is superseded by a plain reload()
            // that navigates to preview-b -> committed preview MUST keep BOTH previewSessionEnabled=true AND exit fallback
            // AND preview-b's metadata!
            final java.util.concurrent.BlockingQueue<Runnable> uiQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final CountDownLatch setPreviewQueued = new CountDownLatch(1);
            final CountDownLatch setPreviewDone = new CountDownLatch(1);
            final AtomicInteger postCount1 = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final Runnable r = inv.getArgument(0);
                if (postCount1.incrementAndGet() == 1) {
                    uiQueue.add(r);
                    setPreviewQueued.countDown();
                    return true;
                }
                r.run();
                return true;
            });

            final PluginCall call1 = mock(PluginCall.class);
            when(call1.getString("id")).thenReturn("preview-b");
            doAnswer((inv) -> {
                setPreviewDone.countDown();
                return null;
            })
                .when(call1)
                .reject(anyString());
            doAnswer((inv) -> {
                setPreviewDone.countDown();
                return null;
            })
                .when(call1)
                .resolve();

            plugin.setPreview(call1);
            assertTrue("First setPreview dispatch must queue on UI thread", setPreviewQueued.await(5, TimeUnit.SECONDS));

            // Concurrent plain reload supersedes setPreview's dispatch and navigates to preview-b!
            assertEquals(true, plugin.reloadWithoutWaitingForAppReady());

            // Drain superseded setPreview dispatch and wait for setPreview to finish.
            final Runnable queued1 = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queued1);
            queued1.run();
            assertTrue("setPreview must finish", setPreviewDone.await(5, TimeUnit.SECONDS));

            // Preview session, exit fallback, and preview-b metadata MUST all be present!
            assertEquals("First superseded preview must activate previewSessionEnabled", Boolean.TRUE, plugin.previewSessionEnabled);
            assertNotNull("First superseded preview must preserve exit fallback bundle", updater.getPreviewFallbackBundle());
            assertEquals("live-l", updater.getPreviewFallbackBundle().getId());
            assertEquals("app-B", store.get("CapacitorUpdater.previewAppId"));
            assertEquals("https://b.example/payload", store.get("CapacitorUpdater.previewPayloadUrl"));

            // notifyAppReady commits the stage while preserving both preview session and exit fallback.
            final int gen1 = (Integer) getField(plugin, "readyGeneration");
            final PluginCall readyCall = mock(PluginCall.class);
            when(readyCall.getData()).thenReturn(new JSObject().put("loadGeneration", gen1));
            plugin.notifyAppReady(readyCall);
            assertNull("notifyAppReady must commit activeStagedTransition", getField(plugin, "activeStagedTransition"));
            assertEquals(Boolean.TRUE, plugin.previewSessionEnabled);
            assertEquals("live-l", updater.getPreviewFallbackBundle().getId());

            // Case 2 (Thread 1): With preview A active (app-A / https://a.example/payload), select saved preview B
            // superseded by plain reload -> Shake Menu payload URL and runtime + stored appId MUST switch to B!
            updater.appId = "app-A";
            store.put("serverBasePath", "versions/preview-a");
            store.put("CapacitorUpdater.previewAppId", "app-A");
            store.put("CapacitorUpdater.previewPayloadUrl", "https://a.example/payload");
            final CountDownLatch setPreview2Queued = new CountDownLatch(1);
            final CountDownLatch setPreview2Done = new CountDownLatch(1);
            final AtomicInteger postCount2 = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final Runnable r = inv.getArgument(0);
                if (postCount2.incrementAndGet() == 1) {
                    uiQueue.add(r);
                    setPreview2Queued.countDown();
                    return true;
                }
                r.run();
                return true;
            });
            final PluginCall call2 = mock(PluginCall.class);
            when(call2.getString("id")).thenReturn("preview-b");
            doAnswer((inv) -> {
                setPreview2Done.countDown();
                return null;
            })
                .when(call2)
                .reject(anyString());
            doAnswer((inv) -> {
                setPreview2Done.countDown();
                return null;
            })
                .when(call2)
                .resolve();

            plugin.setPreview(call2);
            assertTrue("Second setPreview dispatch must queue", setPreview2Queued.await(5, TimeUnit.SECONDS));
            assertEquals(true, plugin.reloadWithoutWaitingForAppReady());
            final Runnable queued2 = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queued2);
            queued2.run();
            assertTrue("Second setPreview must finish", setPreview2Done.await(5, TimeUnit.SECONDS));
            assertEquals("Preview A -> B handoff must update runtime updater.appId to app-B", "app-B", updater.appId);
            assertEquals("Preview A -> B handoff must update previewAppId to app-B", "app-B", store.get("CapacitorUpdater.previewAppId"));
            assertEquals(
                "Preview A -> B handoff must update previewPayloadUrl to B",
                "https://b.example/payload",
                store.get("CapacitorUpdater.previewPayloadUrl")
            );

            // Case 3: First preview entry superseded by a plain reload that FAILS before navigating ->
            // preview-b metadata must NOT be applied, previewSessionEnabled stays false, and fallback is released!
            plugin.previewSessionEnabled = false;
            updater.previewSession = false;
            updater.setPreviewFallbackBundle(null);
            setField(plugin, "activeStagedTransition", null);
            store.put("serverBasePath", "versions/live-l");
            store.remove("CapacitorUpdater.previewAppId");
            store.remove("CapacitorUpdater.previewPayloadUrl");

            final CountDownLatch setPreview3Queued = new CountDownLatch(1);
            final CountDownLatch plain3Queued = new CountDownLatch(1);
            final CountDownLatch setPreview3Done = new CountDownLatch(1);
            final AtomicInteger postCount3 = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final Runnable r = inv.getArgument(0);
                final int idx = postCount3.incrementAndGet();
                if (idx <= 2) {
                    uiQueue.add(r);
                    if (idx == 1) {
                        setPreview3Queued.countDown();
                    } else {
                        plain3Queued.countDown();
                    }
                    return true;
                }
                r.run();
                return true;
            });
            final PluginCall call3 = mock(PluginCall.class);
            when(call3.getString("id")).thenReturn("preview-b");
            doAnswer((inv) -> {
                setPreview3Done.countDown();
                return null;
            })
                .when(call3)
                .reject(anyString());
            plugin.setPreview(call3);
            assertTrue("Third setPreview dispatch must queue", setPreview3Queued.await(5, TimeUnit.SECONDS));

            final AtomicReference<Boolean> plain3Result = new AtomicReference<>();
            final Thread plain3Thread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    plain3Result.set(plugin.reloadWithoutWaitingForAppReady());
                }
            });
            plain3Thread.start();
            assertTrue("Plain reload 3 must queue", plain3Queued.await(5, TimeUnit.SECONDS));

            // Drain setPreview first (skips, defers rollback), then fail plain reload in loadUrl().
            final Runnable queued3Preview = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queued3Preview);
            queued3Preview.run();
            assertTrue("Third setPreview must finish", setPreview3Done.await(5, TimeUnit.SECONDS));

            doThrow(new RuntimeException("plain loadUrl boom")).doNothing().when(webView).loadUrl(anyString());
            final Runnable queued3Plain = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queued3Plain);
            queued3Plain.run();
            plain3Thread.join(5000);
            assertEquals(Boolean.FALSE, plain3Result.get());
            assertEquals("Failed replacement must restore versions/live-l", "versions/live-l", store.get("serverBasePath"));
            assertEquals("Failed replacement must NOT activate preview session", Boolean.FALSE, plugin.previewSessionEnabled);
            assertNull("Failed replacement must release pending exit fallback", updater.getPreviewFallbackBundle());
            assertNull("Failed replacement must NOT apply preview B appId", store.get("CapacitorUpdater.previewAppId"));
            assertNull("Failed replacement must NOT apply preview B payloadUrl", store.get("CapacitorUpdater.previewPayloadUrl"));
        }
    }

    @Test
    public void supersededReset_preservesNewerDispatch_settlesRejectedReplacement_andRetainsFailureUnderNewerStage() throws Exception {
        final Looper mainLooper = mock(Looper.class);
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/live-l");
            store.put("pastVersion", BundleInfo.ID_BUILTIN);
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            doReturn(true).when(updater).bundleExists("live-l");
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    return new Thread(() -> {});
                }

                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {}
            };
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "appReadyTimeout", 5000);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);
            final Class<?> transitionClass = stageTracked.getReturnType();
            final Method failTransition = CapacitorUpdaterPlugin.class.getDeclaredMethod("failStagedTransition", transitionClass);
            failTransition.setAccessible(true);
            final Method handleSuperseded = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "handleSupersededStagedTransition",
                transitionClass,
                boolean.class
            );
            handleSuperseded.setAccessible(true);
            final Method retryPending = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "retryPendingStagedTransitionRollbackIfUnowned",
                transitionClass
            );
            retryPending.setAccessible(true);
            final Method restoreUntracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "restoreUntrackedStagingFailure",
                long.class,
                Runnable.class
            );
            restoreUntracked.setAccessible(true);
            final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge");
            applyMethod.setAccessible(true);
            @SuppressWarnings("unchecked")
            final ThreadLocal<Integer> lastReloadGen = (ThreadLocal<Integer>) getField(plugin, "lastReloadReadyGeneration");

            // Case 1 (Thread 2): set("builtin") loses wait to set(B) (retiredByDifferentStage=true); B fails and
            // restores builtin; a newer background reload() dispatches builtin; then original set("builtin") handles
            // retirement -> MUST NOT unwind past the healthy newer reload!
            final Object builtin1 = stageTracked.invoke(
                plugin,
                true,
                (java.util.function.BooleanSupplier) () -> {
                    updater.prepareResetStateForTransition();
                    return true;
                }
            );
            assertEquals(true, applyMethod.invoke(plugin));
            final int genOrig1 = (Integer) getField(plugin, "readyGeneration");

            final Object setB1 = stageTracked.invoke(
                plugin,
                false,
                (java.util.function.BooleanSupplier) () -> {
                    store.put("serverBasePath", "versions/set-b1");
                    return true;
                }
            );
            assertEquals(true, failTransition.invoke(plugin, setB1));
            assertEquals("public", store.get("serverBasePath"));

            // Newer background reload dispatches builtin successfully.
            assertEquals(true, applyMethod.invoke(plugin));
            final int genBg1 = (Integer) getField(plugin, "readyGeneration");
            assertTrue(genBg1 > genOrig1);

            lastReloadGen.set(genOrig1);
            try {
                assertEquals(false, handleSuperseded.invoke(plugin, builtin1, true));
            } finally {
                lastReloadGen.remove();
            }
            assertEquals(
                "Thread 2: retiredByDifferentStage must NOT unwind restored stage after newer same-stage reload succeeded",
                "public",
                store.get("serverBasePath")
            );

            // Case 2 (Thread 3): Foreground builtin reset dispatches gen2 without readiness; a same-stage reload()
            // retires its wait, then its WebView post is rejected -> BOTH orderings MUST restore versions/live-l!
            setField(plugin, "activeStagedTransition", null);
            store.put("serverBasePath", "versions/live-l");
            final Object builtin2 = stageTracked.invoke(
                plugin,
                true,
                (java.util.function.BooleanSupplier) () -> {
                    updater.prepareResetStateForTransition();
                    return true;
                }
            );
            assertEquals(true, applyMethod.invoke(plugin));
            final int genOrig2 = (Integer) getField(plugin, "readyGeneration");

            // Ordering 2a: retired reset handles supersession while replacement reload is still in flight -> records
            // deadline; when replacement reload's post fails, retry unwinds builtin back to live-l.
            setField(plugin, "inFlightDispatchesForSequence", 1);
            lastReloadGen.set(genOrig2);
            try {
                assertEquals(false, handleSuperseded.invoke(plugin, builtin2, false));
            } finally {
                lastReloadGen.remove();
            }
            setField(plugin, "inFlightDispatchesForSequence", 0);
            assertEquals(true, retryPending.invoke(plugin, builtin2));
            assertEquals(
                "Thread 3 (Ordering A): rejected same-stage replacement must unwind retired builtin reset to live-l",
                "versions/live-l",
                store.get("serverBasePath")
            );

            // Ordering 2b: replacement reload's post already failed before retired reset calls handleSuperseded ->
            // handleSuperseded immediately unwinds builtin back to live-l!
            final Object builtin2b = stageTracked.invoke(
                plugin,
                true,
                (java.util.function.BooleanSupplier) () -> {
                    updater.prepareResetStateForTransition();
                    return true;
                }
            );
            assertEquals(true, applyMethod.invoke(plugin));
            final int genOrig2b = (Integer) getField(plugin, "readyGeneration");
            lastReloadGen.set(genOrig2b);
            try {
                assertEquals(true, handleSuperseded.invoke(plugin, builtin2b, false));
            } finally {
                lastReloadGen.remove();
            }
            assertEquals(
                "Thread 3 (Ordering B): retired builtin reset must unwind immediately when replacement already failed",
                "versions/live-l",
                store.get("serverBasePath")
            );

            // Case 3 (Thread 4): Reset stages builtin (seq S1) and its post fails; set(B) stages on top (S2) BEFORE
            // reset calls restoreUntrackedStagingFailure(S1) -> must mark S1 failed without clobbering B, so when B
            // fails, B unwinds all the way to versions/live-l (not stopping at builtin)!
            final Object resetStage3 = stageTracked.invoke(
                plugin,
                true,
                (java.util.function.BooleanSupplier) () -> {
                    updater.prepareResetStateForTransition();
                    return true;
                }
            );
            final long resetSeq3 = (Long) getField(plugin, "bundleStagingSequence");
            final Object setB3 = stageTracked.invoke(
                plugin,
                false,
                (java.util.function.BooleanSupplier) () -> {
                    store.put("serverBasePath", "versions/set-b3");
                    return true;
                }
            );
            assertEquals(false, restoreUntracked.invoke(plugin, resetSeq3, (Runnable) () -> {}));
            assertEquals("set(B) must remain staged while reset failure is recorded", "versions/set-b3", store.get("serverBasePath"));
            assertEquals("Older reset transition must be marked failed", Boolean.TRUE, getField(resetStage3, "failed"));
            assertEquals(true, failTransition.invoke(plugin, setB3));
            assertEquals(
                "Thread 4: failing set(B) must unwind past failed reset all the way to versions/live-l",
                "versions/live-l",
                store.get("serverBasePath")
            );
        }
    }

    @Test
    public void legacyPageStartStamp_preservesOutgoingStaleZero_andDispatchedReloadRetainsWatchdogAcrossFailedContender() throws Exception {
        // Thread 5: readyGenerationScriptIfUnstamped must guard with window.__CAPGO_READY_GEN!==0 so a pre-commit
        // onPageStarted callback cannot overwrite an outgoing document's stale 0 marker.
        final String guardedScript = CapacitorUpdaterPlugin.readyGenerationScriptIfUnstamped(7);
        assertTrue("Guarded script must check window.__CAPGO_READY_GEN!==0", guardedScript.startsWith("if(window.__CAPGO_READY_GEN!==0){"));
        assertTrue("Guarded script must embed generation 7", guardedScript.contains("window.__CAPGO_READY_GEN=7;"));

        // Thread 6: Reload A dispatches versions/v2 (genA) and pauses before checkAppReadyForDispatchedReload;
        // Reload B queues on the same stage (bumping readyGeneration to genB), A registers while B is in flight
        // (deferring instead of binding to genB), then B fails in loadUrl -> B's finally binds watchdog to genA!
        final Looper mainLooper = mock(Looper.class);
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/v2");
            final SharedPreferences prefs = createInMemoryPrefs(store);
            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = prefs;
            updater.editor = prefs.edit();
            doReturn(true).when(updater).bundleExists("v2");
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final AtomicInteger checkAppReadyCalls = new AtomicInteger(0);
            final AtomicInteger lastWatchdogGen = new AtomicInteger(-1);
            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    if (function != null && function.getClass().getSimpleName().contains("DeferredNotifyAppReadyCheck")) {
                        checkAppReadyCalls.incrementAndGet();
                        try {
                            lastWatchdogGen.set((Integer) getField(function, "generation"));
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        }
                    }
                    return new Thread(() -> {});
                }

                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {}
            };
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost/");
            when(webView.getUrl()).thenReturn("https://localhost/");

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "appReadyTimeout", 5000);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Method applyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge");
            applyMethod.setAccessible(true);
            final Method checkForDispatched = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "checkAppReadyForDispatchedReload",
                long.class,
                long.class,
                long.class,
                int.class
            );
            checkForDispatched.setAccessible(true);

            // Reload A dispatches versions/v2 cleanly and captures its dispatched coordinates before pausing.
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            assertEquals(true, applyMethod.invoke(plugin));
            @SuppressWarnings("unchecked")
            final long seqA = ((ThreadLocal<Long>) getField(plugin, "lastNavigatedSequenceByThread")).get();
            @SuppressWarnings("unchecked")
            final long dispatchGenA = ((ThreadLocal<Long>) getField(plugin, "lastAttemptedDispatchGeneration")).get();
            @SuppressWarnings("unchecked")
            final int readyGenA = ((ThreadLocal<Integer>) getField(plugin, "lastNavigatedGenerationByThread")).get();

            // Reload B queues on the same stage, bumping readyGeneration to genB != readyGenA.
            final java.util.concurrent.BlockingQueue<Runnable> uiQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final CountDownLatch bQueued = new CountDownLatch(1);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                uiQueue.add(inv.getArgument(0));
                bQueued.countDown();
                return true;
            });
            doThrow(new RuntimeException("B loadUrl failed")).when(webView).loadUrl(anyString());
            final AtomicReference<Boolean> resultB = new AtomicReference<>();
            final Thread threadB = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    resultB.set((Boolean) applyMethod.invoke(plugin));
                } catch (Throwable ignored) {}
            });
            threadB.start();
            assertTrue("Reload B must queue on UI thread", bQueued.await(5, TimeUnit.SECONDS));
            assertTrue("Reload B must have bumped readyGeneration past genA", (Integer) getField(plugin, "readyGeneration") > readyGenA);

            // Reload A now registers its watchdog while B is in flight -> must NOT bind to genB, must defer!
            checkForDispatched.invoke(plugin, 5000L, seqA, dispatchGenA, readyGenA);
            assertEquals("A must defer watchdog registration while B is in flight", 0, checkAppReadyCalls.get());

            // Drain B -> B fails in loadUrl, restores readyGeneration = readyGenA, and binds watchdog to readyGenA!
            final Runnable queuedB = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedB);
            queuedB.run();
            threadB.join(5000);
            assertEquals(Boolean.FALSE, resultB.get());
            assertEquals("Failed B must settle A's deferred watchdog once", 1, checkAppReadyCalls.get());
            assertEquals("Settled watchdog must bind to A's dispatched readyGeneration", readyGenA, lastWatchdogGen.get());
            assertEquals("readyGeneration must be restored to A's generation", readyGenA, getField(plugin, "readyGeneration"));
        }
    }

    @Test
    public void openPlayStore_allowsFinishingActivity_andOverflowingNativeVersionDelayIsRemoved() throws Exception {
        // Thread 7: openPlayStore() must still launch Store when activity.isFinishing() == true (not destroyed),
        // and skip only when activity is null, destroyed, or package name is blank.
        final NativeUpdatePrompt.NativeUpdatePromptHost host = mock(NativeUpdatePrompt.NativeUpdatePromptHost.class);
        final Activity activity = mock(Activity.class);
        when(host.getActivity()).thenReturn(activity);
        when(host.getPackageNameForStore()).thenReturn("com.example.app");
        when(activity.isFinishing()).thenReturn(true);
        when(activity.isDestroyed()).thenReturn(false);

        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedStatic<android.net.Uri> uris = mockStatic(android.net.Uri.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class);
            MockedConstruction<android.content.Intent> intents = mockConstruction(android.content.Intent.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            uris.when(() -> android.net.Uri.encode(anyString())).thenAnswer((inv) -> inv.getArgument(0));
            uris.when(() -> android.net.Uri.parse(anyString())).thenReturn(mock(android.net.Uri.class));
            final NativeUpdatePrompt prompt = new NativeUpdatePrompt(
                mock(com.getcapacitor.PluginConfig.class),
                createInMemoryPrefs(new java.util.concurrent.ConcurrentHashMap<>()),
                mock(Logger.class),
                host
            );
            final Method openPlayStore = NativeUpdatePrompt.class.getDeclaredMethod("openPlayStore");
            openPlayStore.setAccessible(true);
            openPlayStore.invoke(prompt);
            verify(activity, times(1)).startActivity(any(android.content.Intent.class));

            clearInvocations(activity);
            when(activity.isDestroyed()).thenReturn(true);
            openPlayStore.invoke(prompt);
            verify(activity, never()).startActivity(any(android.content.Intent.class));
        }

        // Thread 8: Overflowing nativeVersion delay values must be removed via parse-error path instead of staying
        // pending indefinitely, while Version constructor keeps saturating safely.
        assertEquals(Long.MAX_VALUE, new Version("9999999999999999999").getMajor());
        assertEquals(1234567890123456789L, new Version("12345678901234567890").getMajor());

        final SharedPreferences prefs = createInMemoryPrefs(new java.util.concurrent.ConcurrentHashMap<>());
        final DelayUpdateUtils delayUtils = new DelayUpdateUtils(prefs, prefs.edit(), new Version("1.0.0"), mock(Logger.class));
        final Method evaluateCondition = DelayUpdateUtils.class.getDeclaredMethod(
            "evaluateCondition",
            DelayCondition.class,
            DelayUpdateUtils.CancelDelaySource.class,
            int.class
        );
        evaluateCondition.setAccessible(true);

        final Object res19 = evaluateCondition.invoke(
            delayUtils,
            new DelayCondition(DelayUntilNext.nativeVersion, "9999999999999999999"),
            DelayUpdateUtils.CancelDelaySource.FOREGROUND,
            0
        );
        assertEquals("Overflowing 19-digit nativeVersion delay must not be kept", Boolean.FALSE, getField(res19, "keep"));
        assertEquals("Overflowing 19-digit nativeVersion delay must report parse error", Boolean.TRUE, getField(res19, "error"));

        final Object res20 = evaluateCondition.invoke(
            delayUtils,
            new DelayCondition(DelayUntilNext.nativeVersion, "12345678901234567890"),
            DelayUpdateUtils.CancelDelaySource.FOREGROUND,
            0
        );
        assertEquals("Overflowing 20-digit nativeVersion delay must not be kept", Boolean.FALSE, getField(res20, "keep"));
        assertEquals("Overflowing 20-digit nativeVersion delay must report parse error", Boolean.TRUE, getField(res20, "error"));
    }

    @Test
    public void previewTransitionLifecycle_defersForegroundActivation_andReleasesDiscardedPredecessorFallback() throws Exception {
        final Looper mainLooper = mock(Looper.class);
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/live-l");
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            final BundleInfo liveBundle = new BundleInfo("live-l", "1.0.0", BundleStatus.SUCCESS, "", "");
            final BundleInfo builtinBundle = new BundleInfo(BundleInfo.ID_BUILTIN, "1.0.0", BundleStatus.SUCCESS, "", "");
            final BundleInfo previewA = new BundleInfo("preview-a", "2.0.0", BundleStatus.SUCCESS, "", "");
            final BundleInfo previewB = new BundleInfo("preview-b", "3.0.0", BundleStatus.SUCCESS, "", "");
            doReturn(true).when(updater).bundleExists("live-l");
            doReturn(true).when(updater).bundleExists(BundleInfo.ID_BUILTIN);
            doReturn(true).when(updater).bundleExists("preview-a");
            doReturn(true).when(updater).bundleExists("preview-b");
            doReturn(java.util.Arrays.asList(liveBundle, builtinBundle, previewA, previewB))
                .when(updater)
                .list(false);
            doReturn(liveBundle).when(updater).getBundleInfo("live-l");
            doReturn(builtinBundle).when(updater).getBundleInfo(BundleInfo.ID_BUILTIN);
            doReturn(previewA).when(updater).getBundleInfo("preview-a");
            doReturn(previewB).when(updater).getBundleInfo("preview-b");
            doReturn(true).when(updater).canSet(any(BundleInfo.class));
            doAnswer((inv) -> {
                final String targetId = inv.getArgument(0);
                updater.editor.putString(
                    updater.CAP_SERVER_PATH,
                    BundleInfo.ID_BUILTIN.equals(targetId) ? "public" : "versions/" + targetId
                );
                updater.editor.commit();
                return true;
            })
                .when(updater)
                .set(anyString());
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final java.util.concurrent.atomic.AtomicReference<CountDownLatch> appReloadedReachedRef =
                new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicReference<CountDownLatch> releaseAppReloadedRef =
                new java.util.concurrent.atomic.AtomicReference<>();
            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    final Thread t = new Thread(() -> {
                        try (
                            MockedStatic<Looper> tl = mockStatic(Looper.class);
                            MockedConstruction<Handler> th = mockConstruction(Handler.class)
                        ) {
                            tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                            tl.when(Looper::myLooper).thenReturn(null);
                            function.run();
                        }
                    });
                    t.start();
                    return t;
                }

                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {
                    if ("appReloaded".equals(eventName)) {
                        final CountDownLatch reached = appReloadedReachedRef.get();
                        final CountDownLatch release = releaseAppReloadedRef.get();
                        if (reached != null) {
                            reached.countDown();
                        }
                        if (release != null) {
                            try {
                                release.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    }
                }
            };
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "prefs", livePrefs);
            setField(plugin, "editor", livePrefs.edit());
            setField(plugin, "allowPreview", true);
            setField(plugin, "appReadyTimeout", 60);
            plugin.setLoggerForTesting(mock(Logger.class));

            store.put(
                "CapacitorUpdater.previewSessions",
                "{\"builtin\":{\"appId\":\"app-builtin\",\"payloadUrl\":\"https://builtin.example/payload\",\"name\":\"Builtin\"}," +
                    "\"preview-a\":{\"appId\":\"app-A\",\"payloadUrl\":\"https://a.example/payload\",\"name\":\"A\"}," +
                    "\"preview-b\":{\"appId\":\"app-B\",\"payloadUrl\":\"https://b.example/payload\",\"name\":\"B\"}}"
            );

            // Part A (Finding 1): Foreground reload() replacing setPreview("builtin") waits for notifyAppReady()
            // without activating previewSessionEnabled prematurely; timeout rollback restores L out of preview mode.
            final java.util.concurrent.BlockingQueue<Runnable> uiQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final CountDownLatch builtinQueued = new CountDownLatch(1);
            final CountDownLatch setPreviewDone = new CountDownLatch(1);
            final AtomicInteger postCount = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final Runnable r = inv.getArgument(0);
                if (postCount.incrementAndGet() == 1) {
                    uiQueue.add(r);
                    builtinQueued.countDown();
                    return true;
                }
                r.run();
                return true;
            });

            final PluginCall builtinCall = mock(PluginCall.class);
            when(builtinCall.getString("id")).thenReturn(BundleInfo.ID_BUILTIN);
            doAnswer((inv) -> {
                setPreviewDone.countDown();
                return null;
            })
                .when(builtinCall)
                .reject(anyString());
            doAnswer((inv) -> {
                setPreviewDone.countDown();
                return null;
            })
                .when(builtinCall)
                .resolve();

            plugin.setPreview(builtinCall);
            assertTrue("setPreview(builtin) must queue UI dispatch", builtinQueued.await(5, TimeUnit.SECONDS));

            // Concurrent foreground _reload() supersedes setPreview(builtin)'s dispatch, navigates to builtin,
            // pauses at appReloaded (proving it reached the readiness wait with preview mode still inactive),
            // and then times out waiting for notifyAppReady() and rolls back to live-l.
            final CountDownLatch appReloadedReached = new CountDownLatch(1);
            final CountDownLatch releaseAppReloaded = new CountDownLatch(1);
            appReloadedReachedRef.set(appReloadedReached);
            releaseAppReloadedRef.set(releaseAppReloaded);
            final Method reloadMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("_reload");
            reloadMethod.setAccessible(true);
            final AtomicReference<Boolean> fgReloadResult = new AtomicReference<>();
            final AtomicReference<Throwable> fgReloadErr = new AtomicReference<>();
            final Thread fgReloadThread = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class); MockedConstruction<Handler> th = mockConstruction(Handler.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    fgReloadResult.set((Boolean) reloadMethod.invoke(plugin));
                } catch (Throwable t) {
                    fgReloadErr.set(t);
                }
            });
            fgReloadThread.start();
            assertTrue("Foreground replacement must navigate and emit appReloaded", appReloadedReached.await(5, TimeUnit.SECONDS));
            verify(localServer, times(1)).hostAssets("public");
            verify(webView, times(1)).loadUrl(anyString());
            assertEquals("Builtin path must be loaded while waiting for readiness", "public", store.get("serverBasePath"));
            assertEquals(
                "Preview mode must remain inactive while foreground replacement waits for readiness",
                Boolean.FALSE,
                plugin.previewSessionEnabled
            );
            releaseAppReloaded.countDown();
            fgReloadThread.join(5000);
            appReloadedReachedRef.set(null);
            releaseAppReloadedRef.set(null);
            assertNull("Foreground reload threw unexpectedly: " + fgReloadErr.get(), fgReloadErr.get());
            assertEquals("Foreground reload without notifyAppReady must time out", Boolean.FALSE, fgReloadResult.get());

            final Runnable staleBuiltinDispatch = uiQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(staleBuiltinDispatch);
            staleBuiltinDispatch.run();
            assertTrue("setPreview(builtin) must finish", setPreviewDone.await(5, TimeUnit.SECONDS));

            assertEquals("Timeout rollback must restore live bundle L", "versions/live-l", store.get("serverBasePath"));
            assertEquals(
                "Rolled-back builtin preview must NOT leave previewSessionEnabled=true",
                Boolean.FALSE,
                plugin.previewSessionEnabled
            );
            assertNull("Rolled-back builtin preview must release fallback bundle", updater.getPreviewFallbackBundle());
            assertEquals(
                "Rolled-back builtin preview must release fallback entry count",
                0,
                getField(plugin, "activePreviewFallbackEntries")
            );

            // Part A2 (Finding 1 - downloaded preview B replacing active preview A under foreground reload timeout):
            assertTrue("Activate preview A first", plugin.setPreviewFromShakeMenu("preview-a"));
            assertEquals("versions/preview-a", store.get("serverBasePath"));
            assertEquals("app-A", updater.appId);
            assertEquals("https://a.example/payload", store.get("CapacitorUpdater.previewPayloadUrl"));

            final java.util.concurrent.BlockingQueue<Runnable> uiQueueA2 = new java.util.concurrent.LinkedBlockingQueue<>();
            final CountDownLatch bQueuedA2 = new CountDownLatch(1);
            final CountDownLatch setPreviewBDone = new CountDownLatch(1);
            final AtomicInteger postCountA2 = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final Runnable r = inv.getArgument(0);
                if (postCountA2.incrementAndGet() == 1) {
                    uiQueueA2.add(r);
                    bQueuedA2.countDown();
                    return true;
                }
                r.run();
                return true;
            });
            final PluginCall downloadedB = mock(PluginCall.class);
            when(downloadedB.getString("id")).thenReturn("preview-b");
            doAnswer((inv) -> {
                setPreviewBDone.countDown();
                return null;
            })
                .when(downloadedB)
                .reject(anyString());
            doAnswer((inv) -> {
                setPreviewBDone.countDown();
                return null;
            })
                .when(downloadedB)
                .resolve();

            plugin.setPreview(downloadedB);
            assertTrue("setPreview(preview-b) must queue", bQueuedA2.await(5, TimeUnit.SECONDS));

            final CountDownLatch appReloadedA2 = new CountDownLatch(1);
            final CountDownLatch releaseA2 = new CountDownLatch(1);
            appReloadedReachedRef.set(appReloadedA2);
            releaseAppReloadedRef.set(releaseA2);
            final AtomicReference<Boolean> fgResultA2 = new AtomicReference<>();
            final AtomicReference<Throwable> fgErrA2 = new AtomicReference<>();
            final Thread fgThreadA2 = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class); MockedConstruction<Handler> th = mockConstruction(Handler.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    fgResultA2.set((Boolean) reloadMethod.invoke(plugin));
                } catch (Throwable t) {
                    fgErrA2.set(t);
                }
            });
            fgThreadA2.start();
            assertTrue("Foreground replacement for preview-b must emit appReloaded", appReloadedA2.await(5, TimeUnit.SECONDS));
            assertEquals("preview-b must be loaded while waiting for readiness", "versions/preview-b", store.get("serverBasePath"));
            assertEquals("Preview A appId must remain intact before preview-b reports ready", "app-A", updater.appId);
            assertEquals(
                "Preview A payloadUrl must remain intact before preview-b reports ready",
                "https://a.example/payload",
                store.get("CapacitorUpdater.previewPayloadUrl")
            );
            releaseA2.countDown();
            fgThreadA2.join(5000);
            appReloadedReachedRef.set(null);
            releaseAppReloadedRef.set(null);
            assertNull("Foreground reload A2 threw unexpectedly: " + fgErrA2.get(), fgErrA2.get());
            assertEquals(Boolean.FALSE, fgResultA2.get());
            final Runnable staleBDispatch = uiQueueA2.poll(5, TimeUnit.SECONDS);
            assertNotNull(staleBDispatch);
            staleBDispatch.run();
            assertTrue("setPreview(preview-b) must finish", setPreviewBDone.await(5, TimeUnit.SECONDS));

            assertEquals("Timed-out downloaded preview B must roll back to preview A", "versions/preview-a", store.get("serverBasePath"));
            assertEquals("Preview A appId must remain after B timeout rollback", "app-A", updater.appId);
            assertEquals(
                "Preview A payloadUrl must remain after B timeout rollback",
                "https://a.example/payload",
                store.get("CapacitorUpdater.previewPayloadUrl")
            );

            // Reset back to live-l out of preview mode for Part B.
            plugin.previewSessionEnabled = false;
            updater.previewSession = false;
            updater.setPreviewFallbackBundle(null);
            setField(plugin, "activeStagedTransition", null);
            store.put("serverBasePath", "versions/live-l");
            store.remove("CapacitorUpdater.previewAppId");
            store.remove("CapacitorUpdater.previewPayloadUrl");

            // Part B (Finding 4): Preview A rejects while a same-stage reload is queued (entry count = 1),
            // then Preview B stages (entry count = 2) and commits -> A's fallback entry MUST be released (count = 0),
            // while B stays active and retains fallback live-l.
            final java.util.concurrent.BlockingQueue<Runnable> uiQueueB = new java.util.concurrent.LinkedBlockingQueue<>();
            final CountDownLatch aQueued = new CountDownLatch(1);
            final CountDownLatch sameStageReloadQueued = new CountDownLatch(1);
            final CountDownLatch aDone = new CountDownLatch(1);
            final AtomicInteger postCountB = new AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final Runnable r = inv.getArgument(0);
                final int n = postCountB.incrementAndGet();
                if (n == 1) {
                    uiQueueB.add(r);
                    aQueued.countDown();
                    return true;
                }
                if (n == 2) {
                    uiQueueB.add(r);
                    sameStageReloadQueued.countDown();
                    return true;
                }
                r.run();
                return true;
            });

            final PluginCall callA = mock(PluginCall.class);
            when(callA.getString("id")).thenReturn("preview-a");
            doAnswer((inv) -> {
                aDone.countDown();
                return null;
            })
                .when(callA)
                .reject(anyString());
            plugin.setPreview(callA);
            assertTrue("Preview A must queue", aQueued.await(5, TimeUnit.SECONDS));

            final Thread plainReloadA = new Thread(() -> {
                try (MockedStatic<Looper> tl = mockStatic(Looper.class); MockedConstruction<Handler> th = mockConstruction(Handler.class)) {
                    tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                    tl.when(Looper::myLooper).thenReturn(null);
                    plugin.reloadWithoutWaitingForAppReady();
                }
            });
            plainReloadA.start();
            assertTrue("Same-stage reload for A must queue", sameStageReloadQueued.await(5, TimeUnit.SECONDS));

            // Drain Preview A's own dispatch first -> skips as superseded while plainReloadA stays queued,
            // so Preview A rejects while keeping its fallback entry pending (activePreviewFallbackEntries == 1).
            final Runnable dispatchA = uiQueueB.poll(5, TimeUnit.SECONDS);
            assertNotNull(dispatchA);
            dispatchA.run();
            assertTrue("Preview A must reject", aDone.await(5, TimeUnit.SECONDS));
            assertEquals(
                "Preview A must retain pending fallback while same-stage reload is queued",
                1,
                getField(plugin, "activePreviewFallbackEntries")
            );

            // Now Preview B stages and commits cleanly before plainReloadA drains.
            assertTrue("Preview B must succeed", plugin.setPreviewFromShakeMenu("preview-b"));

            // Drain skipped same-stage reload for A.
            final Runnable queuedReloadA = uiQueueB.poll(5, TimeUnit.SECONDS);
            assertNotNull(queuedReloadA);
            queuedReloadA.run();
            plainReloadA.join(5000);

            assertEquals(
                "Committing B must release discarded A's pending fallback entry",
                0,
                getField(plugin, "activePreviewFallbackEntries")
            );
            assertEquals("Preview B must be active", Boolean.TRUE, plugin.previewSessionEnabled);
            assertEquals("Preview B bundle must remain selected", "versions/preview-b", store.get("serverBasePath"));
            assertNotNull("Preview B must keep live-l exit fallback", updater.getPreviewFallbackBundle());
            assertEquals("live-l", updater.getPreviewFallbackBundle().getId());
            assertEquals("app-B", updater.appId);
            assertEquals("https://b.example/payload", store.get("CapacitorUpdater.previewPayloadUrl"));
        }
    }

    @Test
    public void previewTransitionLifecycle_ignoresStaleStageCommit_andUpdatePreviewReturnsRecordedNextBundle() throws Exception {
        final Looper mainLooper = mock(Looper.class);
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/live-l");
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            final BundleInfo liveBundle = new BundleInfo("live-l", "1.0.0", BundleStatus.SUCCESS, "", "");
            final BundleInfo previewA = new BundleInfo("preview-a", "2.0.0", BundleStatus.SUCCESS, "", "");
            final BundleInfo previewB = new BundleInfo("preview-b", "3.0.0", BundleStatus.SUCCESS, "", "");
            final BundleInfo previewN = new BundleInfo("preview-n", "4.0.0", BundleStatus.SUCCESS, "", "");
            doReturn(true).when(updater).bundleExists("live-l");
            doReturn(true).when(updater).bundleExists("preview-a");
            doReturn(true).when(updater).bundleExists("preview-b");
            doReturn(true).when(updater).bundleExists("preview-n");
            doReturn(java.util.Arrays.asList(liveBundle, previewA, previewB, previewN))
                .when(updater)
                .list(false);
            doReturn(liveBundle).when(updater).getBundleInfo("live-l");
            doReturn(previewA).when(updater).getBundleInfo("preview-a");
            doReturn(previewB).when(updater).getBundleInfo("preview-b");
            doReturn(previewN).when(updater).getBundleInfo("preview-n");
            doReturn(true).when(updater).canSet(any(BundleInfo.class));
            doAnswer((inv) -> {
                final String targetId = inv.getArgument(0);
                updater.editor.putString(updater.CAP_SERVER_PATH, "versions/" + targetId);
                updater.editor.commit();
                return true;
            })
                .when(updater)
                .set(anyString());
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final java.util.concurrent.atomic.AtomicReference<CountDownLatch> appReloadedReachedRef =
                new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicReference<CountDownLatch> releaseAppReloadedRef =
                new java.util.concurrent.atomic.AtomicReference<>();
            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    final Thread t = new Thread(() -> {
                        try (
                            MockedStatic<Looper> tl = mockStatic(Looper.class);
                            MockedConstruction<Handler> th = mockConstruction(Handler.class)
                        ) {
                            tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                            tl.when(Looper::myLooper).thenReturn(null);
                            function.run();
                        }
                    });
                    t.start();
                    return t;
                }

                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {
                    if ("appReloaded".equals(eventName)) {
                        final CountDownLatch reached = appReloadedReachedRef.get();
                        final CountDownLatch release = releaseAppReloadedRef.get();
                        if (reached != null) {
                            reached.countDown();
                        }
                        if (release != null) {
                            try {
                                release.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    }
                }
            };
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "prefs", livePrefs);
            setField(plugin, "editor", livePrefs.edit());
            setField(plugin, "allowPreview", true);
            setField(plugin, "appReadyTimeout", 5000);
            plugin.setLoggerForTesting(mock(Logger.class));

            store.put(
                "CapacitorUpdater.previewSessions",
                "{\"preview-a\":{\"appId\":\"app-A\",\"payloadUrl\":\"https://a.example/payload\",\"name\":\"A\"}," +
                    "\"preview-b\":{\"appId\":\"app-B\",\"payloadUrl\":\"https://b.example/payload\",\"name\":\"B\"}}"
            );

            // Part A (Finding 2): Stale commit on superseded Preview A must NEVER overwrite Preview B's metadata
            // and must release A's pending fallback claim cleanly.
            final Method beginFallback = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "beginPreviewFallbackEntry",
                SharedPreferences.Editor.class
            );
            beginFallback.setAccessible(true);
            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);
            final Class<?> stagedClass = Class.forName("ee.forgr.capacitor_updater.CapacitorUpdaterPlugin$StagedTransition");
            final Method attachCallbacks = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "attachTransitionLifecycleCallbacks",
                stagedClass,
                Runnable.class,
                Runnable.class,
                Runnable.class
            );
            attachCallbacks.setAccessible(true);
            final Method commitStaged = CapacitorUpdaterPlugin.class.getDeclaredMethod("commitStagedTransition", stagedClass);
            commitStaged.setAccessible(true);
            final Method releaseFallback = CapacitorUpdaterPlugin.class.getDeclaredMethod("releasePreviewFallbackOnFailure", boolean.class);
            releaseFallback.setAccessible(true);

            final SharedPreferences.Editor editorA = livePrefs.edit();
            assertEquals(1, beginFallback.invoke(plugin, editorA));
            final Object transitionA = stageTracked.invoke(
                plugin,
                false,
                (java.util.function.BooleanSupplier) () -> updater.set("preview-a")
            );
            final AtomicBoolean staleStateApplied = new AtomicBoolean(false);
            attachCallbacks.invoke(
                plugin,
                transitionA,
                (Runnable) () -> {
                    staleStateApplied.set(true);
                    updater.appId = "app-A";
                },
                null,
                (Runnable) () -> {
                    try {
                        releaseFallback.invoke(plugin, true);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            );

            // Preview B takes over and commits cleanly before stale commitStagedTransition(A) runs.
            assertTrue("Preview B must commit cleanly", plugin.setPreviewFromShakeMenu("preview-b"));
            commitStaged.invoke(plugin, transitionA);

            assertFalse("Superseded A's commit state callback must NOT run after B took over", staleStateApplied.get());
            assertEquals("B's runtime appId must not be overwritten by A", "app-B", updater.appId);
            assertEquals("B's stored previewAppId must remain app-B", "app-B", store.get("CapacitorUpdater.previewAppId"));
            assertEquals(
                "B's stored previewPayloadUrl must remain B",
                "https://b.example/payload",
                store.get("CapacitorUpdater.previewPayloadUrl")
            );
            assertEquals("A's pending fallback entry must be released", 0, getField(plugin, "activePreviewFallbackEntries"));

            // Part A2 (Finding 3): Navigated Preview A whose late commit runs while newer stage B is still
            // uncommitted must retain its activation callback & fallback; if B fails, rollback restores A and
            // activates A's preview state cleanly.
            plugin.previewSessionEnabled = false;
            updater.previewSession = false;
            updater.setPreviewFallbackBundle(null);
            setField(plugin, "activeStagedTransition", null);
            store.put("serverBasePath", "versions/live-l");
            store.remove("CapacitorUpdater.previewAppId");
            store.remove("CapacitorUpdater.previewPayloadUrl");
            updater.appId = "live-app";

            final SharedPreferences.Editor editorA2 = livePrefs.edit();
            assertEquals(1, beginFallback.invoke(plugin, editorA2));
            final Object transitionA2 = stageTracked.invoke(
                plugin,
                false,
                (java.util.function.BooleanSupplier) () -> updater.set("preview-a")
            );
            final AtomicBoolean a2Activated = new AtomicBoolean(false);
            attachCallbacks.invoke(
                plugin,
                transitionA2,
                (Runnable) () -> {
                    a2Activated.set(true);
                    updater.appId = "app-A";
                    plugin.previewSessionEnabled = true;
                    updater.previewSession = true;
                },
                null,
                (Runnable) () -> {
                    try {
                        releaseFallback.invoke(plugin, true);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            );
            // Dispatch Preview A2 via reloadWithoutWaitingForAppReady(A2): host and load preview-a, then
            // stage B2 right after loadUrl finishes (before A2 can commit). A2's subsequent commitStagedTransition
            // must defer until B2 fails and restores A2.
            clearInvocations(localServer, webView);
            final Method reloadNoWait = CapacitorUpdaterPlugin.class.getDeclaredMethod("reloadWithoutWaitingForAppReady", stagedClass);
            reloadNoWait.setAccessible(true);
            final AtomicReference<Object> transitionB2Ref = new AtomicReference<>();
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                if (transitionB2Ref.get() == null) {
                    try {
                        transitionB2Ref.set(
                            stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> updater.set("preview-b"))
                        );
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
                return true;
            });
            assertEquals(Boolean.TRUE, reloadNoWait.invoke(plugin, transitionA2));
            verify(localServer).hostFiles("versions/preview-a");
            verify(webView).loadUrl("https://localhost");
            final Object transitionB2 = transitionB2Ref.get();
            assertNotNull("B2 must have staged before A2 committed", transitionB2);
            commitStaged.invoke(plugin, transitionA2);
            assertFalse("A2 must not activate while uncommitted B2 still owns the stage", a2Activated.get());
            assertEquals(
                "A2 fallback entry must stay retained while B2 is uncommitted",
                1,
                getField(plugin, "activePreviewFallbackEntries")
            );
            // Restore normal synchronous webView.post before failing B2.
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            // Now B2 fails -> rollback restores A2 and A2 regains ownership and activates preview mode + fallback!
            final Method failUnowned = CapacitorUpdaterPlugin.class.getDeclaredMethod("failUnownedStagedTransition", stagedClass);
            failUnowned.setAccessible(true);
            assertEquals(Boolean.TRUE, failUnowned.invoke(plugin, transitionB2));
            assertTrue("A2 must activate when B2 fails and restores A2", a2Activated.get());
            assertEquals("versions/preview-a", store.get("serverBasePath"));
            assertEquals("app-A", updater.appId);
            assertEquals(Boolean.TRUE, plugin.previewSessionEnabled);
            assertNotNull("A2 exit fallback live-l must survive B2 failure", updater.getPreviewFallbackBundle());
            assertEquals("live-l", updater.getPreviewFallbackBundle().getId());

            // Part A3 (PRRT_kwDOGRP_2c7ANJSX): If A3 navigated and deferred commit, but A3 is deleted while B3
            // is staged so rollback substitutes builtin ("public"), A3 must NOT activate preview metadata/mode
            // and must release its fallback claim cleanly.
            updater.appId = "live-app";
            plugin.previewSessionEnabled = false;
            updater.previewSession = false;
            updater.setPreviewFallbackBundle(null);
            setField(plugin, "activeStagedTransition", null);
            setField(plugin, "activePreviewFallbackEntries", 0);
            store.put("serverBasePath", "versions/live-l");

            final SharedPreferences.Editor editorA3 = livePrefs.edit();
            assertEquals(1, beginFallback.invoke(plugin, editorA3));
            final Object transitionA3 = stageTracked.invoke(
                plugin,
                false,
                (java.util.function.BooleanSupplier) () -> updater.set("preview-a")
            );
            final AtomicBoolean a3Activated = new AtomicBoolean(false);
            attachCallbacks.invoke(
                plugin,
                transitionA3,
                (Runnable) () -> {
                    a3Activated.set(true);
                    updater.appId = "app-A";
                    plugin.previewSessionEnabled = true;
                    updater.previewSession = true;
                },
                null,
                (Runnable) () -> {
                    try {
                        releaseFallback.invoke(plugin, true);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            );
            final AtomicReference<Object> transitionB3Ref = new AtomicReference<>();
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                if (transitionB3Ref.get() == null) {
                    try {
                        transitionB3Ref.set(
                            stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> updater.set("preview-b"))
                        );
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
                return true;
            });
            assertEquals(Boolean.TRUE, reloadNoWait.invoke(plugin, transitionA3));
            final Object transitionB3 = transitionB3Ref.get();
            assertNotNull("B3 must have staged before A3 committed", transitionB3);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            commitStaged.invoke(plugin, transitionA3);
            assertFalse("A3 must stay deferred while B3 is uncommitted", a3Activated.get());
            // Delete preview-a before B3 fails so restoreResetStatePreservingNextBundle substitutes builtin.
            doReturn(false).when(updater).bundleExists("preview-a");
            assertEquals(Boolean.TRUE, failUnowned.invoke(plugin, transitionB3));
            assertEquals("Rollback must substitute builtin when preview-a is gone", "public", store.get("serverBasePath"));
            assertFalse("A3 must NOT activate when rollback could not restore preview-a", a3Activated.get());
            assertEquals("live-app", updater.appId);
            assertEquals(Boolean.FALSE, plugin.previewSessionEnabled);
            assertEquals(0, getField(plugin, "activePreviewFallbackEntries"));
            assertNull("A3 fallback claim must be released", updater.getPreviewFallbackBundle());
            doReturn(true).when(updater).bundleExists("preview-a");

            // Part B (Finding 3 + PRRT_kwDOGRP_2c7AMwXD): Drive public updatePreview() with a controlled download
            // and let a same-stage reload consume the recording callback before updatePreview() finishes; verify
            // the resolved PluginCall payload returns both preview.id == "preview-n" and bundle.id == "preview-n".
            final boolean savedDownloadHttpsOnly = DownloadService.httpsOnly;
            DownloadService.httpsOnly = false;
            try (final java.net.ServerSocket payloadServer = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
                final int payloadPort = payloadServer.getLocalPort();
                final String payloadUrl = "http://127.0.0.1:" + payloadPort + "/payload.json";
                final byte[] payloadBody = (
                    "{\"version\":\"4.0.0\",\"url\":\"http://127.0.0.1:" +
                    payloadPort +
                    "/bundle.zip\",\"checksum\":\"abc123\"}"
                ).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                final Thread serverThread = new Thread(() -> {
                    try (final java.net.Socket client = payloadServer.accept()) {
                        final java.io.BufferedReader in = new java.io.BufferedReader(
                            new java.io.InputStreamReader(client.getInputStream(), java.nio.charset.StandardCharsets.UTF_8)
                        );
                        String line;
                        while ((line = in.readLine()) != null && !line.isEmpty()) {
                            // consume HTTP request headers
                        }
                        final java.io.OutputStream out = client.getOutputStream();
                        final String header =
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " +
                            payloadBody.length +
                            "\r\nConnection: close\r\n\r\n";
                        out.write(header.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        out.write(payloadBody);
                        out.flush();
                    } catch (Exception ignored) {}
                });
                serverThread.setDaemon(true);
                serverThread.start();
                updater.httpsOnly = false;
                updater.publicKey = "";
                plugin.previewSessionEnabled = true;
                updater.previewSession = true;
                setField(plugin, "activeStagedTransition", null);
                store.put("serverBasePath", "versions/preview-a");
                store.put(
                    "CapacitorUpdater.previewSessions",
                    "{\"preview-a\":{\"appId\":\"app-A\",\"payloadUrl\":\"" + payloadUrl + "\",\"name\":\"A\"}}"
                );
                doReturn(previewN).when(updater).download(anyString(), eq("4.0.0"), eq(""), eq("abc123"));

                // When updatePreview's reloadWithoutWaitingForAppReady(transition) posts to WebView, run it,
                // capture its original readyGeneration, fire a same-stage plain reload, and pause the original
                // updatePreview caller so the replacement page loads a distinct generation and acknowledges via
                // notifyAppReady() to commit the stage BEFORE the original caller resumes.
                org.mockito.Mockito.clearInvocations(webView);
                final AtomicBoolean injectedSameStageReload = new AtomicBoolean(false);
                final java.util.concurrent.atomic.AtomicInteger originalReadyGeneration = new java.util.concurrent.atomic.AtomicInteger(-1);
                final CountDownLatch replacementNavigated = new CountDownLatch(1);
                final CountDownLatch allowOriginalCallerToResume = new CountDownLatch(1);
                when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                    final Runnable r = inv.getArgument(0);
                    r.run();
                    if (injectedSameStageReload.compareAndSet(false, true)) {
                        try {
                            originalReadyGeneration.set(((Integer) getField(plugin, "readyGeneration")).intValue());
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                        assertTrue(plugin.reloadWithoutWaitingForAppReady());
                        replacementNavigated.countDown();
                        assertTrue(allowOriginalCallerToResume.await(5, TimeUnit.SECONDS));
                    }
                    return true;
                });

                final CountDownLatch updateDone = new CountDownLatch(1);
                final AtomicReference<JSObject> resolvedPayload = new AtomicReference<>();
                final AtomicReference<String> rejectedError = new AtomicReference<>();
                final PluginCall updateCall = mock(PluginCall.class);
                when(updateCall.getString("id")).thenReturn("preview-a");
                doAnswer((inv) -> {
                    resolvedPayload.set(inv.getArgument(0));
                    updateDone.countDown();
                    return null;
                })
                    .when(updateCall)
                    .resolve(any(JSObject.class));
                doAnswer((inv) -> {
                    rejectedError.set(inv.getArgument(0));
                    updateDone.countDown();
                    return null;
                })
                    .when(updateCall)
                    .reject(anyString());
                doAnswer((inv) -> {
                    rejectedError.set(inv.getArgument(0));
                    updateDone.countDown();
                    return null;
                })
                    .when(updateCall)
                    .reject(anyString(), any(Exception.class));

                plugin.updatePreview(updateCall);
                assertTrue("Same-stage replacement reload must navigate", replacementNavigated.await(5, TimeUnit.SECONDS));
                verify(webView, org.mockito.Mockito.times(2)).loadUrl(anyString());
                final int replacementGeneration = (Integer) getField(plugin, "readyGeneration");
                final Object liveReadyPage = getField(plugin, "liveReadyPage");
                assertNotNull("Replacement reload must publish liveReadyPage", liveReadyPage);
                final int livePageGeneration = ((Integer) getField(liveReadyPage, "generation")).intValue();
                assertTrue("Original dispatch must have assigned a readyGeneration", originalReadyGeneration.get() > 0);
                assertNotEquals(
                    "Replacement reload must advance readyGeneration past the original document",
                    originalReadyGeneration.get(),
                    replacementGeneration
                );
                assertEquals(
                    "liveReadyPage must carry the replacement document's readyGeneration",
                    replacementGeneration,
                    livePageGeneration
                );
                assertNotNull(
                    "Stage must still be uncommitted before replacement notifyAppReady()",
                    getField(plugin, "activeStagedTransition")
                );
                final PluginCall replacementReadyCall = mock(PluginCall.class);
                final JSObject readyData = new JSObject();
                readyData.put("loadGeneration", replacementGeneration);
                when(replacementReadyCall.getData()).thenReturn(readyData);
                plugin.notifyAppReady(replacementReadyCall);
                assertNull(
                    "Replacement notifyAppReady() must commit the active staged transition before original caller resumes",
                    getField(plugin, "activeStagedTransition")
                );
                assertTrue(
                    "Replacement notifyAppReady() must record preview-n before original caller resumes",
                    store.getOrDefault("CapacitorUpdater.previewSessions", "").contains("preview-n")
                );
                allowOriginalCallerToResume.countDown();
                assertTrue("updatePreview() must complete", updateDone.await(5, TimeUnit.SECONDS));
                assertNull("updatePreview() must resolve, not reject: " + rejectedError.get(), rejectedError.get());
                assertTrue("Same-stage reload must have run during updatePreview", injectedSameStageReload.get());
                assertNotNull("updatePreview() must return a resolved JSObject", resolvedPayload.get());
                assertEquals(Boolean.TRUE, resolvedPayload.get().getBoolean("updated"));
                assertEquals(
                    "updatePreview() must return saved preview for updated bundle preview-n",
                    "preview-n",
                    resolvedPayload.get().getJSObject("preview").getString("id")
                );
                assertEquals(
                    "updatePreview() must return updated bundle preview-n",
                    "preview-n",
                    resolvedPayload.get().getJSObject("bundle").getString("id")
                );
            } finally {
                DownloadService.httpsOnly = savedDownloadHttpsOnly;
            }
        }
    }

    @Test
    public void setAndRefreshPreview_acquirePreviewSelectionLockBeforePluginMonitor_preventingDeadlock() throws Exception {
        final Looper mainLooper = mock(Looper.class);
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/preview-a");
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            updater.httpsOnly = false;
            updater.publicKey = "";

            final BundleInfo previewA = new BundleInfo("preview-a", "1.0.0", BundleStatus.SUCCESS, "", "");
            final BundleInfo previewB = new BundleInfo("preview-b", "2.0.0", BundleStatus.SUCCESS, "", "");
            final BundleInfo previewC = new BundleInfo("preview-c", "3.0.0", BundleStatus.SUCCESS, "", "");
            doReturn(true).when(updater).bundleExists("preview-a");
            doReturn(true).when(updater).bundleExists("preview-b");
            doReturn(true).when(updater).bundleExists("preview-c");
            doReturn(java.util.Arrays.asList(previewA, previewB, previewC))
                .when(updater)
                .list(false);
            doReturn(previewA).when(updater).getBundleInfo("preview-a");
            doReturn(previewB).when(updater).getBundleInfo("preview-b");
            doReturn(previewC).when(updater).getBundleInfo("preview-c");
            doReturn(true).when(updater).canSet(any(BundleInfo.class));
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final AtomicReference<Thread> spawnedThreadRef = new AtomicReference<>();
            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    final Thread t = new Thread(() -> {
                        try (
                            MockedStatic<Looper> tl = mockStatic(Looper.class);
                            MockedConstruction<Handler> th = mockConstruction(Handler.class)
                        ) {
                            tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                            tl.when(Looper::myLooper).thenReturn(null);
                            function.run();
                        }
                    });
                    spawnedThreadRef.set(t);
                    t.start();
                    return t;
                }

                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {}
            };

            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "prefs", livePrefs);
            setField(plugin, "editor", livePrefs.edit());
            setField(plugin, "allowPreview", true);
            setField(plugin, "appReadyTimeout", 5000);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.previewSessionEnabled = true;
            updater.previewSession = true;

            final Object previewSelectionLock = getField(plugin, "previewSelectionLock");
            assertNotNull(previewSelectionLock);

            final AtomicBoolean setHeldBothLocks = new AtomicBoolean(false);
            doAnswer((inv) -> {
                final String targetId = inv.getArgument(0);
                setHeldBothLocks.set(Thread.holdsLock(previewSelectionLock) && Thread.holdsLock(plugin));
                updater.editor.putString(updater.CAP_SERVER_PATH, "versions/" + targetId);
                updater.editor.commit();
                return true;
            })
                .when(updater)
                .set(anyString());

            // Case 1: set() must block on previewSelectionLock BEFORE acquiring the plugin monitor (`this`).
            // Hold previewSelectionLock on the test thread, launch set("preview-b") on its worker thread, wait
            // for that thread to become BLOCKED on previewSelectionLock, and then enter synchronized (plugin).
            // Under the inverted lock order (`this` -> previewSelectionLock), this deterministically deadlocks.
            final CountDownLatch setDone = new CountDownLatch(1);
            final AtomicReference<String> setError = new AtomicReference<>();
            final PluginCall setCall = mock(PluginCall.class);
            when(setCall.getString("id")).thenReturn("preview-b");
            doAnswer((inv) -> {
                setDone.countDown();
                return null;
            })
                .when(setCall)
                .resolve();
            doAnswer((inv) -> {
                setError.set(inv.getArgument(0));
                setDone.countDown();
                return null;
            })
                .when(setCall)
                .reject(anyString());
            doAnswer((inv) -> {
                setError.set(inv.getArgument(0));
                setDone.countDown();
                return null;
            })
                .when(setCall)
                .reject(anyString(), any(Exception.class));

            final int expectedPreviewLockHash = System.identityHashCode(previewSelectionLock);

            final AtomicBoolean probeEnteredPlugin = new AtomicBoolean(false);
            final boolean setBlockedOnPreviewLock;
            final boolean probeCompleted;
            synchronized (previewSelectionLock) {
                plugin.set(setCall);
                final Thread setThread = spawnedThreadRef.get();
                assertNotNull("set() must spawn a worker thread", setThread);
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                boolean matchedLock = false;
                while (System.nanoTime() < deadline) {
                    if (setThread.getState() == Thread.State.BLOCKED && getBlockedLockIdentityHash(setThread) == expectedPreviewLockHash) {
                        matchedLock = true;
                        break;
                    }
                    Thread.yield();
                }
                setBlockedOnPreviewLock = matchedLock;
                // Use a separate probe thread with a bounded wait so a lock-order regression fails cleanly
                // instead of deadlocking the test thread while holding previewSelectionLock.
                final CountDownLatch probeDone = new CountDownLatch(1);
                final Thread probe = new Thread(() -> {
                    synchronized (plugin) {
                        probeEnteredPlugin.set(true);
                    }
                    probeDone.countDown();
                });
                probe.setDaemon(true);
                probe.start();
                probeCompleted = probeDone.await(2, TimeUnit.SECONDS);
            }
            assertTrue("set() worker must block specifically on previewSelectionLock", setBlockedOnPreviewLock);
            assertTrue(
                "Probe thread must enter synchronized(plugin) while previewSelectionLock is held without deadlock",
                probeCompleted && probeEnteredPlugin.get()
            );
            assertTrue("set() must complete after previewSelectionLock is released", setDone.await(5, TimeUnit.SECONDS));
            assertNull("set() must resolve cleanly: " + setError.get(), setError.get());
            assertTrue("set() must hold previewSelectionLock and plugin monitor when staging", setHeldBothLocks.get());

            // Case 2: refreshPreviewSessionFromPayloadUrl() must also acquire previewSelectionLock before `this`.
            setHeldBothLocks.set(false);
            final boolean savedDownloadHttpsOnly = DownloadService.httpsOnly;
            DownloadService.httpsOnly = false;
            try (final java.net.ServerSocket payloadServer = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
                final int payloadPort = payloadServer.getLocalPort();
                final String payloadUrl = "http://127.0.0.1:" + payloadPort + "/payload.json";
                final byte[] payloadBody = (
                    "{\"version\":\"3.0.0\",\"url\":\"http://127.0.0.1:" +
                    payloadPort +
                    "/bundle.zip\",\"checksum\":\"abc123\"}"
                ).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                final Thread serverThread = new Thread(() -> {
                    try (final java.net.Socket client = payloadServer.accept()) {
                        final java.io.BufferedReader in = new java.io.BufferedReader(
                            new java.io.InputStreamReader(client.getInputStream(), java.nio.charset.StandardCharsets.UTF_8)
                        );
                        String line;
                        while ((line = in.readLine()) != null && !line.isEmpty()) {
                            // consume HTTP request headers
                        }
                        final java.io.OutputStream out = client.getOutputStream();
                        final String header =
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " +
                            payloadBody.length +
                            "\r\nConnection: close\r\n\r\n";
                        out.write(header.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        out.write(payloadBody);
                        out.flush();
                    } catch (Exception ignored) {}
                });
                serverThread.setDaemon(true);
                serverThread.start();

                final CountDownLatch downloadReturned = new CountDownLatch(1);
                doAnswer((inv) -> {
                    downloadReturned.countDown();
                    return previewC;
                })
                    .when(updater)
                    .download(anyString(), eq("3.0.0"), eq(""), eq("abc123"));

                final Method refreshMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                    "refreshPreviewSessionFromPayloadUrl",
                    String.class
                );
                refreshMethod.setAccessible(true);
                final AtomicBoolean refreshResult = new AtomicBoolean(false);
                final CountDownLatch refreshDone = new CountDownLatch(1);
                final Thread refreshThread = new Thread(() -> {
                    try (
                        MockedStatic<Looper> tl = mockStatic(Looper.class);
                        MockedConstruction<Handler> th = mockConstruction(Handler.class)
                    ) {
                        tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                        tl.when(Looper::myLooper).thenReturn(null);
                        refreshResult.set(Boolean.TRUE.equals(refreshMethod.invoke(plugin, payloadUrl)));
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    } finally {
                        refreshDone.countDown();
                    }
                });

                final AtomicBoolean probeEnteredDuringRefresh = new AtomicBoolean(false);
                final boolean refreshBlockedOnPreviewLock;
                final boolean refreshProbeCompleted;
                synchronized (previewSelectionLock) {
                    refreshThread.start();
                    assertTrue("refreshPreviewSessionFromPayloadUrl must reach download", downloadReturned.await(5, TimeUnit.SECONDS));
                    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    boolean matchedLock = false;
                    while (System.nanoTime() < deadline) {
                        if (
                            refreshThread.getState() == Thread.State.BLOCKED &&
                            getBlockedLockIdentityHash(refreshThread) == expectedPreviewLockHash
                        ) {
                            matchedLock = true;
                            break;
                        }
                        Thread.yield();
                    }
                    refreshBlockedOnPreviewLock = matchedLock;
                    final CountDownLatch refreshProbeDone = new CountDownLatch(1);
                    final Thread probe = new Thread(() -> {
                        synchronized (plugin) {
                            probeEnteredDuringRefresh.set(true);
                        }
                        refreshProbeDone.countDown();
                    });
                    probe.setDaemon(true);
                    probe.start();
                    refreshProbeCompleted = refreshProbeDone.await(2, TimeUnit.SECONDS);
                }
                assertTrue("refresh thread must block specifically on previewSelectionLock", refreshBlockedOnPreviewLock);
                assertTrue(
                    "Probe thread must enter synchronized(plugin) during refresh while previewSelectionLock is held",
                    refreshProbeCompleted && probeEnteredDuringRefresh.get()
                );
                assertTrue("refreshPreviewSessionFromPayloadUrl must complete", refreshDone.await(5, TimeUnit.SECONDS));
                assertTrue("refreshPreviewSessionFromPayloadUrl must succeed", refreshResult.get());
                assertTrue("refreshPreviewSessionFromPayloadUrl must hold both locks when staging", setHeldBothLocks.get());
            } finally {
                DownloadService.httpsOnly = savedDownloadHttpsOnly;
            }
        }
    }

    @Test
    public void postBridgePageTransitionListener_disarmsLegacyReadinessGuard_andErroredQueueNotRestored() throws Exception {
        final Looper mainLooper = mock(Looper.class);
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/live-l");
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            final BundleInfo liveBundle = new BundleInfo("live-l", "1.0.0", BundleStatus.SUCCESS, "", "");
            final BundleInfo erroredBundle = new BundleInfo("errored-q", "2.0.0", BundleStatus.ERROR, "", "");
            // Store the ERROR record in prefs so hasStoredBundleInfo("errored-q") is true and real getBundleInfo()
            // rejects it specifically because of BundleStatus.ERROR while files remain available.
            store.put("live-l_info", liveBundle.toString());
            store.put("errored-q_info", erroredBundle.toString());
            doReturn(true).when(updater).bundleExists("live-l");
            doReturn(true).when(updater).bundleExists("errored-q");

            // Part 1 (PRRT_kwDOGRP_2c7ANJSn): restoreResetStatePreservingNextBundle must leave the queue empty
            // when the saved cleared next bundle transitioned to ERROR while the reload was pending.
            final CapgoUpdater.ResetState savedState = new CapgoUpdater.ResetState("versions/live-l", BundleInfo.ID_BUILTIN, "errored-q");
            updater.restoreResetStatePreservingNextBundle(savedState, "errored-q");
            assertTrue("Stored ERROR metadata row must remain present", store.containsKey("errored-q_info"));
            assertEquals(BundleStatus.ERROR, updater.getBundleInfo("errored-q").getStatus());
            assertNull("Errored bundle must not be restored into an empty queue", updater.getNextBundle());
            assertFalse("nextVersion must remain absent for ERROR bundle", store.containsKey("nextVersion"));

            // Part 1b: When both previous current bundle and cleared next bundle are Q and Q's stored metadata
            // is malformed JSON (while index.html still exists on disk), the earlier availability check must
            // preserve the parse failure so Q is not requeued as synthetic PENDING.
            final java.io.File tempDocsDir = java.nio.file.Files.createTempDirectory("capgo-malformed-rollback").toFile();
            try {
                final java.io.File malformedBundleDir = new java.io.File(new java.io.File(tempDocsDir, "versions"), "malformed-q");
                assertTrue(malformedBundleDir.mkdirs());
                java.nio.file.Files.write(
                    new java.io.File(malformedBundleDir, "index.html").toPath(),
                    "<html></html>".getBytes(java.nio.charset.StandardCharsets.UTF_8)
                );
                final java.util.concurrent.ConcurrentHashMap<String, String> malformedStore =
                    new java.util.concurrent.ConcurrentHashMap<>();
                malformedStore.put("serverBasePath", "public");
                malformedStore.put("malformed-q_info", "{not-valid-json");
                final SharedPreferences malformedPrefs = createInMemoryPrefs(malformedStore);

                final CapgoUpdater realUpdater = new CapgoUpdater(mock(Logger.class));
                realUpdater.CAP_SERVER_PATH = "serverBasePath";
                realUpdater.documentsDir = tempDocsDir;
                realUpdater.prefs = malformedPrefs;
                realUpdater.editor = malformedPrefs.edit();

                final CapgoUpdater.ResetState sameBundleState = new CapgoUpdater.ResetState(
                    "versions/malformed-q",
                    BundleInfo.ID_BUILTIN,
                    "malformed-q"
                );
                realUpdater.restoreResetStatePreservingNextBundle(sameBundleState, "malformed-q");
                assertNull(
                    "Bundle with malformed metadata matching previous current bundle must not be requeued",
                    realUpdater.getNextBundle()
                );
                assertFalse("nextVersion must remain absent when metadata failed to parse", malformedStore.containsKey("nextVersion"));
                assertEquals(
                    "Previous live bundle path should still be restored when index.html is present",
                    "versions/malformed-q",
                    malformedStore.get("serverBasePath")
                );

                // Part 1c: If an earlier read (e.g., list()) already read and removed malformed metadata while
                // set("builtin") was waiting for reload, rollback must still refuse to requeue Q as synthetic PENDING,
                // while still restoring a valid stored bundle when the queue is empty.
                final java.io.File listRemovedDir = new java.io.File(new java.io.File(tempDocsDir, "versions"), "list-removed-q");
                assertTrue(listRemovedDir.mkdirs());
                java.nio.file.Files.write(
                    new java.io.File(listRemovedDir, "index.html").toPath(),
                    "<html></html>".getBytes(java.nio.charset.StandardCharsets.UTF_8)
                );
                malformedStore.put("list-removed-q_info", "{broken-json");
                realUpdater.list(false);
                assertFalse("list() must have removed malformed metadata row", malformedStore.containsKey("list-removed-q_info"));
                final CapgoUpdater.ResetState builtinRollbackState = new CapgoUpdater.ResetState(
                    "public",
                    BundleInfo.ID_BUILTIN,
                    "list-removed-q"
                );
                realUpdater.restoreResetStatePreservingNextBundle(builtinRollbackState, "list-removed-q");
                assertNull(
                    "Bundle whose malformed metadata was already removed by list() must not be requeued",
                    realUpdater.getNextBundle()
                );
                assertFalse("nextVersion must remain absent after list()-removed malformed row", malformedStore.containsKey("nextVersion"));

                // Valid stored bundle is still restored when queue is empty.
                final java.io.File validDir = new java.io.File(new java.io.File(tempDocsDir, "versions"), "valid-q");
                assertTrue(validDir.mkdirs());
                java.nio.file.Files.write(
                    new java.io.File(validDir, "index.html").toPath(),
                    "<html></html>".getBytes(java.nio.charset.StandardCharsets.UTF_8)
                );
                malformedStore.put("valid-q_info", new BundleInfo("valid-q", "3.0.0", BundleStatus.PENDING, "", "").toString());
                realUpdater.restoreResetStatePreservingNextBundle(
                    new CapgoUpdater.ResetState("public", BundleInfo.ID_BUILTIN, "valid-q"),
                    "valid-q"
                );
                assertEquals("valid-q", malformedStore.get("nextVersion"));
            } finally {
                // Async rename-aside unlinks may still be running; let them finish before deleting the tree.
                CapgoUpdater.drainPendingBundleDeletions(10_000L);
                try (java.util.stream.Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(tempDocsDir.toPath())) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach((p) -> p.toFile().delete());
                }
            }

            // Part 2 (PRRT_kwDOGRP_2c7ANJSP): Even when webViewStatsListener was dropped after load()
            // (as Capacitor 9 Bridge.Builder.create() replaces WebView listeners), installPageTransitionEventRelease()
            // installs a post-construction listener whose onPageStarted disarms the legacy readiness guard
            // via bridge.execute() so the incoming page's untagged notifyAppReady() is accepted.
            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {}
            };
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            final java.util.List<com.getcapacitor.WebViewListener> installedListeners = new java.util.ArrayList<>();
            final java.util.List<Runnable> pluginQueue = new java.util.ArrayList<>();
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((inv) -> {
                installedListeners.add(inv.getArgument(0));
                return null;
            })
                .when(bridge)
                .addWebViewListener(any(com.getcapacitor.WebViewListener.class));
            doAnswer((inv) -> {
                pluginQueue.add(inv.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "prefs", livePrefs);
            setField(plugin, "editor", livePrefs.edit());
            plugin.setLoggerForTesting(mock(Logger.class));
            // Simulate non-null webViewStatsListener whose registration was discarded by Bridge.Builder.create().
            setField(plugin, "webViewStatsListener", mock(com.getcapacitor.WebViewListener.class));

            final Method installPageListener = CapacitorUpdaterPlugin.class.getDeclaredMethod("installPageTransitionEventRelease");
            installPageListener.setAccessible(true);
            installPageListener.invoke(plugin);
            assertEquals("Post-construction pageTransitionListener must be registered", 1, installedListeners.size());

            // Arm legacy awaitingPageStart state (no DOCUMENT_START_SCRIPT).
            final Class<?> readyPageClass = Class.forName("ee.forgr.capacitor_updater.CapacitorUpdaterPlugin$ReadyPageState");
            final java.lang.reflect.Constructor<?> readyPageCtor = readyPageClass.getDeclaredConstructor(
                String.class,
                int.class,
                boolean.class,
                boolean.class,
                Class.forName("ee.forgr.capacitor_updater.CapacitorUpdaterPlugin$StagedTransition")
            );
            readyPageCtor.setAccessible(true);
            final Object liveReady = readyPageCtor.newInstance("versions/live-l", 7, true, true, null);
            setField(plugin, "readyGeneration", 7);
            setField(plugin, "readyGuardArmed", true);
            setField(plugin, "liveReadyPage", liveReady);

            // Fire onPageStarted on the post-construction listener (webViewStatsListener is NOT invoked).
            installedListeners.get(0).onPageStarted(webView);
            // Guard must remain armed until the FIFO bridge.execute() task runs (so queued outgoing calls are rejected).
            assertEquals(Boolean.TRUE, getField(plugin, "readyGuardArmed"));
            assertEquals("Disarm must be queued on plugin thread", 1, pluginQueue.size());
            // Duplicate onPageStarted from a second listener must not double-queue disarm.
            installedListeners.get(0).onPageStarted(webView);
            assertEquals("Disarm must only be queued once per ReadyPageState", 1, pluginQueue.size());

            // Drain plugin queue -> guard disarms, allowing incoming untagged notifyAppReady() to succeed.
            pluginQueue.get(0).run();
            assertEquals(Boolean.FALSE, getField(plugin, "readyGuardArmed"));
            final PluginCall readyCall = mock(PluginCall.class);
            when(readyCall.getData()).thenReturn(new JSObject());
            plugin.notifyAppReady(readyCall);
            verify(updater).setSuccess(liveBundle, true);
            verify(readyCall).resolve(any(JSObject.class));
        }
    }

    @Test
    public void previewExit_carriesFinalizationToSameStageForegroundReload_andHonorsNewerPreviewSelection() throws Exception {
        final Looper mainLooper = mock(Looper.class);
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mainLooper);
            loopers.when(Looper::myLooper).thenReturn(null);

            final java.util.concurrent.ConcurrentHashMap<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
            store.put("serverBasePath", "versions/preview-p");
            final SharedPreferences livePrefs = createInMemoryPrefs(store);

            final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
            updater.CAP_SERVER_PATH = "serverBasePath";
            updater.prefs = livePrefs;
            updater.editor = livePrefs.edit();
            final BundleInfo fallbackL = new BundleInfo("live-l", "1.0.0", BundleStatus.SUCCESS, "", "");
            final BundleInfo previewP = new BundleInfo("preview-p", "2.0.0", BundleStatus.SUCCESS, "", "");
            doReturn(true).when(updater).bundleExists("live-l");
            doReturn(true).when(updater).bundleExists("preview-p");
            doReturn(java.util.Arrays.asList(fallbackL, previewP)).when(updater).list(false);
            doReturn(fallbackL).when(updater).getBundleInfo("live-l");
            doReturn(previewP).when(updater).getBundleInfo("preview-p");
            doReturn(true).when(updater).canSet(any(BundleInfo.class));
            doReturn(fallbackL).when(updater).getPreviewFallbackBundle();
            doAnswer((inv) -> {
                final BundleInfo target = inv.getArgument(0);
                final String path = target.isBuiltin() ? "public" : "versions/" + target.getId();
                updater.editor.putString(updater.CAP_SERVER_PATH, path);
                updater.editor.commit();
                return path;
            })
                .when(updater)
                .stagePreviewFallbackReloadPath(any(BundleInfo.class));
            doNothing().when(updater).sendStats(anyString(), any(), any());
            doNothing().when(updater).notifyListeners(anyString(), any());

            final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin() {
                @Override
                protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {}

                @Override
                public Thread startNewThread(final Runnable function) {
                    return super.startNewThread(() -> {
                        try (
                            MockedStatic<Looper> tl = mockStatic(Looper.class);
                            MockedConstruction<Handler> th = mockConstruction(Handler.class)
                        ) {
                            tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                            tl.when(Looper::myLooper).thenReturn(null);
                            function.run();
                        }
                    });
                }
            };
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final com.getcapacitor.WebViewLocalServer localServer = mock(com.getcapacitor.WebViewLocalServer.class);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");

            plugin.implementation = updater;
            plugin.setPluginHandle(handle);
            setField(plugin, "bridge", bridge);
            setField(plugin, "prefs", livePrefs);
            setField(plugin, "editor", livePrefs.edit());
            setField(plugin, "allowPreview", true);
            setField(plugin, "appReadyTimeout", 5000);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.previewSessionEnabled = true;
            updater.previewSession = true;

            // Intercept the exit's UI post: before running it, launch a real foreground _reload() on another
            // thread that arms for the SAME fallback stage (advancing dispatchGeneration while keeping the stage
            // active) and pauses right before running its own UI dispatch so the exit's task skips first.
            final CountDownLatch fgReloadPosted = new CountDownLatch(1);
            final CountDownLatch releaseFgReload = new CountDownLatch(1);
            final CountDownLatch fgDispatchFinished = new CountDownLatch(1);
            final CountDownLatch fgReloadDone = new CountDownLatch(1);
            final AtomicBoolean fgReloadResult = new AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicInteger postCount = new java.util.concurrent.atomic.AtomicInteger(0);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final Runnable r = inv.getArgument(0);
                final int idx = postCount.incrementAndGet();
                if (idx == 1) {
                    // First post is the preview exit's dispatch. Start foreground _reload() now so it arms
                    // for the SAME stage and bumps dispatchGeneration before the exit's task runs.
                    final Thread fgThread = new Thread(() -> {
                        try (
                            MockedStatic<Looper> tl = mockStatic(Looper.class);
                            MockedConstruction<Handler> th = mockConstruction(Handler.class)
                        ) {
                            tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                            tl.when(Looper::myLooper).thenReturn(null);
                            fgReloadResult.set(plugin._reload());
                        } finally {
                            fgReloadDone.countDown();
                        }
                    });
                    fgThread.start();
                    assertTrue("Foreground _reload() must arm and post its UI dispatch", fgReloadPosted.await(5, TimeUnit.SECONDS));
                    // Now run the exit's task: it sees dispatchGeneration advanced and skips as superseded.
                    r.run();
                } else {
                    // Second post is foreground _reload()'s dispatch: signal exit, wait for release, then load L.
                    fgReloadPosted.countDown();
                    final Thread uiRunner = new Thread(() -> {
                        try {
                            assertTrue(releaseFgReload.await(5, TimeUnit.SECONDS));
                            r.run();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            fgDispatchFinished.countDown();
                        }
                    });
                    uiRunner.start();
                }
                return true;
            });

            // Trigger resetToPreviewFallbackBundle(() -> endPreviewSession(true)): its dispatch skips because
            // the same-stage foreground reload armed, so it must return true and hand off finalization to the stage.
            final Method resetToFallback = CapacitorUpdaterPlugin.class.getDeclaredMethod("resetToPreviewFallbackBundle", Runnable.class);
            resetToFallback.setAccessible(true);
            final boolean resetOk = Boolean.TRUE.equals(
                resetToFallback.invoke(
                    plugin,
                    (Runnable) () -> {
                        try {
                            final Method endPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod("endPreviewSession", boolean.class);
                            endPreview.setAccessible(true);
                            endPreview.invoke(plugin, true);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }
                )
            );
            assertTrue("resetToPreviewFallbackBundle must succeed when handing off to same-stage reload", resetOk);
            assertEquals("versions/live-l", store.get("serverBasePath"));
            // Session has not finalized yet because the same-stage foreground reload hasn't loaded/committed L yet.
            assertEquals(Boolean.TRUE, plugin.previewSessionEnabled);

            // Release the foreground reload so it hosts & loads fallback L, wait for dispatch to complete,
            // then deliver notifyAppReady().
            releaseFgReload.countDown();
            assertTrue("Foreground reload UI dispatch must complete", fgDispatchFinished.await(5, TimeUnit.SECONDS));
            assertNotNull("Foreground reload must host and publish liveReadyPage for fallback L", getField(plugin, "liveReadyPage"));
            final int readyGen = ((Number) getField(plugin, "readyGeneration")).intValue();
            final PluginCall readyCall = mock(PluginCall.class);
            final JSObject readyData = new JSObject();
            readyData.put("loadGeneration", readyGen);
            when(readyCall.getData()).thenReturn(readyData);
            plugin.notifyAppReady(readyCall);

            assertTrue("Foreground _reload() must finish after notifyAppReady", fgReloadDone.await(5, TimeUnit.SECONDS));
            assertTrue("Foreground _reload() must succeed", fgReloadResult.get());
            // Finalization must have run on commit: preview session ended and auto-updates unblocked!
            assertEquals("Preview session must end when same-stage reload commits fallback", Boolean.FALSE, plugin.previewSessionEnabled);
            assertFalse("Updater preview guard must clear once fallback page reports ready", updater.previewSession);
            verify(updater, atLeastOnce()).setPreviewFallbackBundle(null);
            verify(readyCall).resolve(any(JSObject.class));

            // Part 2 (PRRT_kwDOGRP_2c7AN57s + PRRT_kwDOGRP_2c7AN57i + PRRT_kwDOGRP_2c7AN57k):
            // (a) Repeat the Part 1 handoff through the REAL registered callback, increment previewSelections after
            //     the exit attaches its callback and before notifyAppReady() -> fallback path stays versions/live-l,
            //     so the captured selection-token check is what prevents finalization.
            // (b) Also verify overlapping exits for the same session finalize only once, and a newer stage
            //     advancing bundleStagingSequence prevents a stale callback from restoring pre-preview state.
            final java.util.concurrent.atomic.AtomicLong selections = (java.util.concurrent.atomic.AtomicLong) getField(
                plugin,
                "previewSelections"
            );
            selections.incrementAndGet();
            plugin.previewSessionEnabled = true;
            updater.previewSession = true;
            store.put("serverBasePath", "versions/preview-p");
            setField(plugin, "liveReadyPage", null);
            setField(plugin, "activeStagedTransition", null);

            final CountDownLatch fg2Posted = new CountDownLatch(1);
            final CountDownLatch releaseFg2 = new CountDownLatch(1);
            final CountDownLatch fg2DispatchDone = new CountDownLatch(1);
            final CountDownLatch fg2Done = new CountDownLatch(1);
            final AtomicBoolean fg2ReloadResult = new AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicInteger postCount2 = new java.util.concurrent.atomic.AtomicInteger(0);
            org.mockito.Mockito.clearInvocations(webView);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                final Runnable r = inv.getArgument(0);
                if (postCount2.incrementAndGet() == 1) {
                    new Thread(() -> {
                        try (
                            MockedStatic<Looper> tl = mockStatic(Looper.class);
                            MockedConstruction<Handler> th = mockConstruction(Handler.class)
                        ) {
                            tl.when(Looper::getMainLooper).thenReturn(mainLooper);
                            tl.when(Looper::myLooper).thenReturn(null);
                            fg2ReloadResult.set(plugin._reload());
                        } finally {
                            fg2Done.countDown();
                        }
                    }).start();
                    assertTrue(fg2Posted.await(5, TimeUnit.SECONDS));
                    r.run();
                } else {
                    fg2Posted.countDown();
                    new Thread(() -> {
                        try {
                            assertTrue(releaseFg2.await(5, TimeUnit.SECONDS));
                            r.run();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            fg2DispatchDone.countDown();
                        }
                    }).start();
                }
                return true;
            });

            final AtomicBoolean handedOffExitRanAfterNewerSelection = new AtomicBoolean(false);
            assertEquals(
                Boolean.TRUE,
                resetToFallback.invoke(
                    plugin,
                    (Runnable) () -> {
                        handedOffExitRanAfterNewerSelection.set(true);
                        plugin.previewSessionEnabled = false;
                    }
                )
            );
            // Increment previewSelections AFTER exit attached its callback and BEFORE notifyAppReady() commits it,
            // keeping store("serverBasePath") == "versions/live-l" so ONLY the selection token stops finalization.
            selections.incrementAndGet();
            releaseFg2.countDown();
            assertTrue(fg2DispatchDone.await(5, TimeUnit.SECONDS));
            assertEquals("Replacement reload must host fallback path versions/live-l", "versions/live-l", store.get("serverBasePath"));
            final Object livePage2 = getField(plugin, "liveReadyPage");
            assertNotNull("Replacement reload must publish liveReadyPage before readiness", livePage2);
            assertEquals("versions/live-l", getField(livePage2, "bundlePath"));
            verify(webView, atLeastOnce()).loadUrl(anyString());
            final int readyGen2 = ((Number) getField(plugin, "readyGeneration")).intValue();
            final PluginCall readyCall2 = mock(PluginCall.class);
            final JSObject readyData2 = new JSObject();
            readyData2.put("loadGeneration", readyGen2);
            when(readyCall2.getData()).thenReturn(readyData2);
            plugin.notifyAppReady(readyCall2);
            assertTrue(fg2Done.await(5, TimeUnit.SECONDS));
            assertTrue("Replacement foreground _reload() must commit and return true", fg2ReloadResult.get());
            verify(readyCall2).resolve(any(JSObject.class));
            assertNull("activeStagedTransition must clear once replacement reload commits", getField(plugin, "activeStagedTransition"));
            assertFalse("Handed-off exit callback must NOT run after newer preview selection", handedOffExitRanAfterNewerSelection.get());
            assertEquals(Boolean.TRUE, plugin.previewSessionEnabled);

            // Verify through the REAL registered exit callback (attachPreviewExitFinalization):
            // (1) Advancing bundleStagingSequence after the callback is taken for commit but before it runs
            //     rejects stale exit side effects even when previewSelections and displayed path are unchanged.
            // (2) Overlapping exits for the same session finalize at most once.
            // (3) Starting a new preview session via activatePreviewSessionState (startPreviewSession) renews
            //     previewSessionGeneration so exiting the new session is NOT suppressed by the prior finalized token.
            final Class<?> stagedClass = Class.forName("ee.forgr.capacitor_updater.CapacitorUpdaterPlugin$StagedTransition");
            final Method stageTracked = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageTrackedTransition",
                boolean.class,
                java.util.function.BooleanSupplier.class
            );
            stageTracked.setAccessible(true);
            final Method attachPreviewExit = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "attachPreviewExitFinalization",
                Long.class,
                String.class,
                long.class,
                long.class,
                Runnable.class
            );
            attachPreviewExit.setAccessible(true);
            final Method activateSession = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "activatePreviewSessionState",
                SharedPreferences.Editor.class,
                boolean.class
            );
            activateSession.setAccessible(true);
            final java.util.concurrent.atomic.AtomicLong sessionGenerations = (java.util.concurrent.atomic.AtomicLong) getField(
                plugin,
                "previewSessionGeneration"
            );

            final java.util.concurrent.atomic.AtomicInteger sessionFinalizeCount = new java.util.concurrent.atomic.AtomicInteger(0);
            final long currentSelToken = selections.get();
            final long currentSessionGen = sessionGenerations.get();
            final Object staleStage = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            assertNotNull(staleStage);
            final long exitSeq = ((Number) getField(plugin, "bundleStagingSequence")).longValue();
            final Object attachedStale = attachPreviewExit.invoke(
                plugin,
                Long.valueOf(exitSeq),
                "versions/live-l",
                currentSelToken,
                currentSessionGen,
                (Runnable) sessionFinalizeCount::incrementAndGet
            );
            assertNotNull(attachedStale);
            final Runnable staleRegisteredCallback = (Runnable) getField(attachedStale, "onCommitSideEffects");
            assertNotNull("attachPreviewExitFinalization must register onCommitSideEffects", staleRegisteredCallback);
            // Advance bundleStagingSequence (simulating a newer stage taking ownership before callback executes)
            // while keeping previewSelections, previewSessionGeneration, and displayed path versions/live-l unchanged.
            stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            staleRegisteredCallback.run();
            assertEquals("Registered exit callback must reject a stale staging sequence", 0, sessionFinalizeCount.get());

            // First valid exit for (currentSelToken, currentSessionGen) succeeds; second overlapping exit is ignored.
            final long activeSeq = ((Number) getField(plugin, "bundleStagingSequence")).longValue();
            final Object attachedFirst = attachPreviewExit.invoke(
                plugin,
                Long.valueOf(activeSeq),
                "versions/live-l",
                currentSelToken,
                currentSessionGen,
                (Runnable) sessionFinalizeCount::incrementAndGet
            );
            final Runnable firstExitCallback = (Runnable) getField(attachedFirst, "onCommitSideEffects");
            final Object attachedOverlap = attachPreviewExit.invoke(
                plugin,
                Long.valueOf(activeSeq),
                "versions/live-l",
                currentSelToken,
                currentSessionGen,
                (Runnable) sessionFinalizeCount::incrementAndGet
            );
            final Runnable overlappingExitCallback = (Runnable) getField(attachedOverlap, "onCommitSideEffects");
            firstExitCallback.run();
            overlappingExitCallback.run();
            assertEquals("Overlapping exits for one preview session must finalize only once", 1, sessionFinalizeCount.get());

            // Starting a new preview session (startPreviewSession -> activatePreviewSessionState) without any
            // intervening bundle selection must advance previewSessionGeneration (keeping previewSelections intact)
            // so the new session's exit finalizes cleanly while duplicate exits remain suppressed.
            activateSession.invoke(plugin, null, false);
            assertEquals("startPreviewSession must not perturb previewSelections", currentSelToken, selections.get());
            final long renewedSessionGen = sessionGenerations.get();
            assertNotEquals("New preview session must receive a fresh session generation", currentSessionGen, renewedSessionGen);
            final Object attachedRenewed = attachPreviewExit.invoke(
                plugin,
                Long.valueOf(activeSeq),
                "versions/live-l",
                currentSelToken,
                renewedSessionGen,
                (Runnable) sessionFinalizeCount::incrementAndGet
            );
            final Runnable renewedExitCallback = (Runnable) getField(attachedRenewed, "onCommitSideEffects");
            renewedExitCallback.run();
            assertEquals("Exit of a newly started preview session must finalize cleanly", 2, sessionFinalizeCount.get());
            // A duplicate exit of that renewed session is still deduplicated.
            renewedExitCallback.run();
            assertEquals("Duplicate exit of renewed session must still be suppressed", 2, sessionFinalizeCount.get());
            setField(plugin, "activeStagedTransition", null);

            // Public API consecutive-session verification: two full startPreviewSession() -> resetPreview() cycles
            // with successful dispatches and NO intervening bundle selection must each end preview mode and clear fallback.
            setField(plugin, "allowPreview", Boolean.TRUE);
            setField(plugin, "previewSessionEnabled", Boolean.FALSE);
            updater.previewSession = false;
            final AtomicReference<BundleInfo> liveFallbackRef = new AtomicReference<>(null);
            when(updater.getPreviewFallbackBundle()).thenAnswer((inv) -> liveFallbackRef.get());
            when(updater.setPreviewFallbackBundle(any())).thenAnswer((inv) -> {
                final String fbId = inv.getArgument(0);
                liveFallbackRef.set(fbId == null ? null : fallbackL);
                return true;
            });
            when(updater.getCurrentBundle()).thenReturn(fallbackL);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            final long selectionsBeforePublicCycles = selections.get();
            for (int cycle = 1; cycle <= 2; cycle++) {
                final CountDownLatch startResolved = new CountDownLatch(1);
                final PluginCall startCall = mock(PluginCall.class);
                org.mockito.Mockito.doAnswer((inv) -> {
                    startResolved.countDown();
                    return null;
                })
                    .when(startCall)
                    .resolve();
                plugin.startPreviewSession(startCall);
                assertTrue("startPreviewSession cycle " + cycle + " must resolve", startResolved.await(5, TimeUnit.SECONDS));
                assertEquals(
                    "Preview mode must be active after startPreviewSession cycle " + cycle,
                    Boolean.TRUE,
                    plugin.previewSessionEnabled
                );
                assertTrue("Updater preview guard must be active in cycle " + cycle, updater.previewSession);
                assertNotNull("Fallback must be recorded in cycle " + cycle, liveFallbackRef.get());

                final CountDownLatch resetResolved = new CountDownLatch(1);
                final PluginCall resetCall = mock(PluginCall.class);
                org.mockito.Mockito.doAnswer((inv) -> {
                    resetResolved.countDown();
                    return null;
                })
                    .when(resetCall)
                    .resolve();
                plugin.resetPreview(resetCall);
                assertTrue("resetPreview cycle " + cycle + " must resolve", resetResolved.await(5, TimeUnit.SECONDS));
                assertEquals(
                    "Preview mode must be inactive after resetPreview cycle " + cycle,
                    Boolean.FALSE,
                    plugin.previewSessionEnabled
                );
                assertFalse("hasActivePreviewSession must be false after resetPreview cycle " + cycle, plugin.hasActivePreviewSession());
                assertNull("Fallback must be cleared after resetPreview cycle " + cycle, liveFallbackRef.get());
            }
            assertEquals("Consecutive public cycles had no intervening bundle selection", selectionsBeforePublicCycles, selections.get());

            // Part 3 (PRRT_kwDOGRP_2c7AN57u + PRRT_kwDOGRP_2c7AN57x + PRRT_kwDOGRP_2c7AN57o + PRRT_kwDOGRP_2c7AONXE):
            // Arm pending wait A via armPendingNotifyAppReadyWait() before notifyAppReady(), arm replacement wait B
            // inside commitAction, verify commitAction runs WITHOUT holding the plugin monitor AND AFTER phase A
            // is acknowledged and released, verify B remains pending with unchanged acknowledgment state, AND
            // verify control without replacement releases A.
            final java.util.concurrent.Phaser phaser = (java.util.concurrent.Phaser) getField(plugin, "semaphoreReady");
            final Method armPendingWait = CapacitorUpdaterPlugin.class.getDeclaredMethod("armPendingNotifyAppReadyWait");
            armPendingWait.setAccessible(true);
            final Method attachCallbacks = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "attachTransitionLifecycleCallbacks",
                stagedClass,
                Runnable.class,
                Runnable.class,
                Runnable.class
            );
            attachCallbacks.setAccessible(true);

            // 3a. Control: arm wait A without replacement -> untagged notifyAppReady() releases A.
            store.put("serverBasePath", "versions/live-l");
            setField(plugin, "readyGuardArmed", false);
            setField(plugin, "liveReadyPage", null);
            final int controlPhaseA = ((Integer) armPendingWait.invoke(plugin)).intValue();
            assertEquals(1, phaser.getRegisteredParties());
            final PluginCall controlReady = mock(PluginCall.class);
            when(controlReady.getData()).thenReturn(new JSObject());
            plugin.notifyAppReady(controlReady);
            assertEquals("Control notifyAppReady() must release pending wait A", 0, phaser.getRegisteredParties());
            assertEquals(controlPhaseA, ((Integer) getField(plugin, "acknowledgedReadyPhase")).intValue());

            // 3b. Replacement: arm wait A, then inside commitAction assert !Thread.holdsLock(plugin), assert A is
            // already acknowledged and released (phase advanced, 0 registered parties), and arm wait B.
            final Object stage = stageTracked.invoke(plugin, false, (java.util.function.BooleanSupplier) () -> true);
            setField(stage, "dispatched", true);
            setField(stage, "navigationCommitted", true);
            setField(plugin, "readyGuardArmed", false);
            setField(plugin, "liveReadyPage", null);
            final int phaseA = ((Integer) armPendingWait.invoke(plugin)).intValue();
            final java.util.concurrent.atomic.AtomicInteger phaseBRef = new java.util.concurrent.atomic.AtomicInteger(-1);
            final java.util.concurrent.atomic.AtomicInteger ackPhaseBeforeArm = new java.util.concurrent.atomic.AtomicInteger(-1);
            final java.util.concurrent.atomic.AtomicInteger phaserPhaseBeforeArm = new java.util.concurrent.atomic.AtomicInteger(-1);
            final java.util.concurrent.atomic.AtomicInteger partiesBeforeArm = new java.util.concurrent.atomic.AtomicInteger(-1);
            final AtomicBoolean callbackHeldMonitor = new AtomicBoolean(true);
            attachCallbacks.invoke(
                plugin,
                stage,
                null,
                (Runnable) () -> {
                    callbackHeldMonitor.set(Thread.holdsLock(plugin));
                    try {
                        ackPhaseBeforeArm.set(((Integer) getField(plugin, "acknowledgedReadyPhase")).intValue());
                        phaserPhaseBeforeArm.set(phaser.getPhase());
                        partiesBeforeArm.set(phaser.getRegisteredParties());
                        phaseBRef.set(((Integer) armPendingWait.invoke(plugin)).intValue());
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                },
                null
            );
            final PluginCall untaggedReady = mock(PluginCall.class);
            when(untaggedReady.getData()).thenReturn(new JSObject());
            plugin.notifyAppReady(untaggedReady);
            assertFalse("commitAction must run outside synchronized (plugin)", callbackHeldMonitor.get());
            assertEquals("Phase A must already be acknowledged before commitAction arms B", phaseA, ackPhaseBeforeArm.get());
            assertNotEquals("Phaser must advance past phase A before commitAction arms B", phaseA, phaserPhaseBeforeArm.get());
            assertEquals("Phase A must have 0 registered parties before commitAction arms B", 0, partiesBeforeArm.get());
            assertTrue("commitAction must have armed replacement wait B", phaseBRef.get() >= 0);
            assertNotEquals("Replacement wait B must have a distinct phase from A", phaseA, phaseBRef.get());
            assertEquals("Replacement wait B must remain registered/pending", 1, phaser.getRegisteredParties());
            assertEquals(phaseBRef.get(), phaser.getPhase());
            assertEquals(
                "acknowledgedReadyPhase must stay on phase A, not overwrite with unacknowledged B",
                phaseA,
                ((Integer) getField(plugin, "acknowledgedReadyPhase")).intValue()
            );
            phaser.arriveAndDeregister();
            setField(plugin, "pendingNotifyAppReadyWait", false);
            setField(plugin, "pendingNotifyAppReadyPhase", -1);

            // Part 4a (PRRT_kwDOGRP_2c7B9y1J + PRRT_kwDOGRP_2c7B-Rcx): Register exit A's real exit callback via
            // attachPreviewExitFinalization BEFORE staging B. While B owns the stage, A must be rejected. After B
            // fails its WebView post and rolls back to A/L (advancing bundleStagingSequence), acknowledging A's
            // loaded generation through notifyAppReady() must fire A's registered callback, commit A, and end preview.
            final Method finishExitMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "finishPreviewExitOnStageCommit",
                long.class,
                stagedClass,
                String.class,
                long.class,
                long.class,
                Runnable.class
            );
            finishExitMethod.setAccessible(true);
            final Method clearUntrackedRollback = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "clearPendingUntrackedRollback",
                long.class
            );
            clearUntrackedRollback.setAccessible(true);
            final Method endPreviewMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("endPreviewSession", boolean.class);
            endPreviewMethod.setAccessible(true);
            final Method failUnownedMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("failUnownedStagedTransition", stagedClass);
            failUnownedMethod.setAccessible(true);
            final Class<?> readyPageClass = Class.forName("ee.forgr.capacitor_updater.CapacitorUpdaterPlugin$ReadyPageState");
            final java.lang.reflect.Constructor<?> readyPageCtor = readyPageClass.getDeclaredConstructor(
                String.class,
                int.class,
                boolean.class,
                boolean.class,
                stagedClass
            );
            readyPageCtor.setAccessible(true);
            final java.util.concurrent.atomic.AtomicLong sessionGen = (java.util.concurrent.atomic.AtomicLong) getField(
                plugin,
                "previewSessionGeneration"
            );
            final long selAtStart = selections.incrementAndGet();
            final long genAtStart = sessionGen.incrementAndGet();
            plugin.previewSessionEnabled = true;
            updater.previewSession = true;
            liveFallbackRef.set(fallbackL);
            store.put("serverBasePath", "versions/live-l");
            setField(plugin, "liveReadyPage", null);
            setField(plugin, "activeStagedTransition", null);

            final Object exitStageA = stageTracked.invoke(
                plugin,
                false,
                (java.util.function.BooleanSupplier) () -> {
                    store.put("serverBasePath", "versions/live-l");
                    return true;
                }
            );
            final long tokenA = ((Number) getField(exitStageA, "token")).longValue();
            final AtomicBoolean finalizedViaRegisteredCallback = new AtomicBoolean(false);
            final Runnable endPreviewA = () -> {
                finalizedViaRegisteredCallback.set(true);
                try {
                    endPreviewMethod.invoke(plugin, true);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            };
            assertSame(
                exitStageA,
                attachPreviewExit.invoke(plugin, Long.valueOf(tokenA), "versions/live-l", selAtStart, genAtStart, endPreviewA)
            );
            setField(exitStageA, "dispatched", true);
            setField(exitStageA, "navigationCommitted", true);
            final int genA = ((Number) getField(plugin, "readyGeneration")).intValue() + 1;
            setField(plugin, "readyGeneration", genA);
            setField(plugin, "readyGuardArmed", false);
            setField(plugin, "lastHostedBundlePath", "versions/live-l");
            setField(plugin, "liveReadyPage", readyPageCtor.newInstance("versions/live-l", genA, false, false, exitStageA));
            org.mockito.Mockito.clearInvocations(webView);

            // Concurrent native reset B stages builtin on top of A.
            final Object resetStageB = stageTracked.invoke(
                plugin,
                false,
                (java.util.function.BooleanSupplier) () -> {
                    store.put("serverBasePath", "public");
                    return true;
                }
            );
            assertNotNull("Concurrent stage B must be created", resetStageB);
            final AtomicBoolean finalizedWhileBOwns = new AtomicBoolean(false);
            assertEquals(
                "Exit A must be rejected while newer stage B owns the bundle",
                Boolean.FALSE,
                finishExitMethod.invoke(
                    plugin,
                    tokenA,
                    exitStageA,
                    "versions/live-l",
                    selAtStart,
                    genAtStart,
                    (Runnable) () -> finalizedWhileBOwns.set(true)
                )
            );
            assertFalse(finalizedWhileBOwns.get());
            assertEquals(Boolean.TRUE, plugin.previewSessionEnabled);

            // B fails its WebView post and rolls back to A/L without reloading L, advancing bundleStagingSequence.
            assertEquals(Boolean.TRUE, failUnownedMethod.invoke(plugin, resetStageB));
            verify(webView, never()).loadUrl(anyString());
            assertEquals("Rollback must restore fallback L", "versions/live-l", store.get("serverBasePath"));
            assertNotEquals("Rollback must advance bundleStagingSequence past tokenA", tokenA, getField(plugin, "bundleStagingSequence"));
            assertSame(
                "Rollback must restore exitStageA as activeStagedTransition",
                exitStageA,
                getField(plugin, "activeStagedTransition")
            );
            assertEquals(
                "Rollback must preserve A's original readyGeneration",
                genA,
                ((Number) getField(plugin, "readyGeneration")).intValue()
            );
            assertFalse(
                "Registered exit callback must not have fired before A acknowledges readiness",
                finalizedViaRegisteredCallback.get()
            );

            // Acknowledge A's original document (genA) through notifyAppReady(): A must commit and end preview via the real callback!
            final PluginCall readyCallA = mock(PluginCall.class);
            final JSObject readyDataA = new JSObject();
            readyDataA.put("loadGeneration", genA);
            when(readyCallA.getData()).thenReturn(readyDataA);
            plugin.notifyAppReady(readyCallA);
            assertNull("notifyAppReady() must commit restored exitStageA", getField(plugin, "activeStagedTransition"));
            assertTrue("Real registered exit callback must run on commit after B rollback", finalizedViaRegisteredCallback.get());
            assertEquals(Boolean.FALSE, plugin.previewSessionEnabled);
            assertFalse(updater.previewSession);
            assertNull("Exit fallback must be cleared when A commits", liveFallbackRef.get());

            // Part 4b (PRRT_kwDOGRP_2c7B-Rcr + PRRT_kwDOGRP_2c7B_0K8): Deferred exit commit firing during rollback
            // of a contender B that already loaded "public" into liveReadyPage and timed out readiness. Using
            // endPreviewSession(true) (matching resetPreview()/leavePreviewSessionFromShakeMenu()), A's deferred
            // finalizer must end preview mode and clear its exit fallback while keeping updater.previewSession
            // active through recovery dispatch until the recovered L document acknowledges notifyAppReady().
            final long selAtStartB = selections.incrementAndGet();
            final long genAtStartB = sessionGen.incrementAndGet();
            plugin.previewSessionEnabled = true;
            updater.previewSession = true;
            liveFallbackRef.set(fallbackL);
            store.put("serverBasePath", "versions/live-l");
            setField(plugin, "liveReadyPage", null);
            setField(plugin, "activeStagedTransition", null);

            final Object exitStageA2 = stageTracked.invoke(
                plugin,
                false,
                (java.util.function.BooleanSupplier) () -> {
                    store.put("serverBasePath", "versions/live-l");
                    return true;
                }
            );
            final long tokenA2 = ((Number) getField(exitStageA2, "token")).longValue();
            final AtomicBoolean deferredFinalized = new AtomicBoolean(false);
            attachPreviewExit.invoke(
                plugin,
                Long.valueOf(tokenA2),
                "versions/live-l",
                selAtStartB,
                genAtStartB,
                (Runnable) () -> {
                    deferredFinalized.set(true);
                    try {
                        endPreviewMethod.invoke(plugin, true);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            );

            // Native reset B2 takes ownership before A2 requests commit.
            final Object resetStageB2 = stageTracked.invoke(
                plugin,
                false,
                (java.util.function.BooleanSupplier) () -> {
                    store.put("serverBasePath", "public");
                    return true;
                }
            );
            assertNotNull("Native reset stage B2 must be created", resetStageB2);
            // A2 requests commit while B2 owns the stage -> commit is deferred on A2.
            clearUntrackedRollback.invoke(plugin, tokenA2);
            assertEquals(Boolean.TRUE, getField(exitStageA2, "deferredCommitOnRegainOwnership"));
            assertEquals("Preview mode stays active while B2 still owns the stage", Boolean.TRUE, plugin.previewSessionEnabled);

            // B2 loads "public" and publishes it as liveReadyPage, then its readiness wait times out.
            final int genB2 = ((Number) getField(plugin, "readyGeneration")).intValue() + 1;
            setField(resetStageB2, "dispatched", true);
            setField(resetStageB2, "dispatchedGeneration", genB2);
            setField(resetStageB2, "lastUserDispatchedGeneration", genB2);
            setField(plugin, "readyGeneration", genB2);
            setField(plugin, "lastHostedBundlePath", "public");
            setField(plugin, "liveReadyPage", readyPageCtor.newInstance("public", genB2, true, false, resetStageB2));

            // Observe recovery dispatch: updater.previewSession guard must still be active when recovery begins.
            org.mockito.Mockito.clearInvocations(localServer, webView);
            final AtomicBoolean guardActiveAtRecoveryDispatch = new AtomicBoolean(false);
            final AtomicBoolean recoveryDispatched = new AtomicBoolean(false);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                recoveryDispatched.set(true);
                guardActiveAtRecoveryDispatch.set(updater.previewSession);
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });

            // B2 fails on readiness timeout and unwinds back to A2/L while liveReadyPage still points to "public".
            @SuppressWarnings("unchecked")
            final ThreadLocal<Boolean> timedOutFlag = (ThreadLocal<Boolean>) getField(plugin, "reloadFailedDueToAppReadyTimeout");
            @SuppressWarnings("unchecked")
            final ThreadLocal<Integer> lastGenFlag = (ThreadLocal<Integer>) getField(plugin, "lastReloadReadyGeneration");
            timedOutFlag.set(Boolean.TRUE);
            lastGenFlag.set(Integer.valueOf(genB2));
            try {
                assertEquals(Boolean.TRUE, failUnownedMethod.invoke(plugin, resetStageB2));
            } finally {
                timedOutFlag.set(Boolean.FALSE);
                lastGenFlag.remove();
            }

            assertEquals("Rollback must restore fallback L", "versions/live-l", store.get("serverBasePath"));
            assertTrue(
                "Deferred exit finalizer must run and end preview despite contender B2's stale public liveReadyPage",
                deferredFinalized.get()
            );
            assertEquals("Preview mode must be inactive after deferred exit finalizer runs", Boolean.FALSE, plugin.previewSessionEnabled);
            assertNull("Exit fallback must be cleared after deferred exit finalizer runs", liveFallbackRef.get());
            assertNull("Committed A2 must not remain activeStagedTransition", getField(plugin, "activeStagedTransition"));
            assertTrue("Rollback from public must dispatch recovery reload for L", recoveryDispatched.get());
            assertTrue("Updater preview guard must stay active when recovery dispatch begins", guardActiveAtRecoveryDispatch.get());
            assertTrue("Updater preview guard must stay active until recovered L reports ready", updater.previewSession);

            // Verify recovery navigation hosted versions/live-l, called loadUrl(), and published liveReadyPage for L
            // before acknowledging its generation to clear updater.previewSession.
            verify(localServer).hostFiles("versions/live-l");
            verify(webView).loadUrl(anyString());
            final Object recoveredLivePage = getField(plugin, "liveReadyPage");
            assertNotNull("Recovery reload must publish liveReadyPage for L", recoveredLivePage);
            assertEquals("Recovery liveReadyPage must target fallback L", "versions/live-l", getField(recoveredLivePage, "bundlePath"));
            final int recoveredGenL = ((Number) getField(recoveredLivePage, "generation")).intValue();
            assertNotEquals("Recovery reload must load a fresh generation past B2", genB2, recoveredGenL);
            final PluginCall recoveredReadyCall = mock(PluginCall.class);
            final JSObject recoveredReadyData = new JSObject();
            recoveredReadyData.put("loadGeneration", recoveredGenL);
            when(recoveredReadyCall.getData()).thenReturn(recoveredReadyData);
            plugin.notifyAppReady(recoveredReadyCall);
            assertFalse("Updater preview guard must clear once recovered L reports ready", updater.previewSession);
        }
    }

    private static int getBlockedLockIdentityHash(final Thread thread) throws Exception {
        final Class<?> mf = Class.forName("java.lang.management.ManagementFactory");
        final Class<?> mxBeanIface = Class.forName("java.lang.management.ThreadMXBean");
        final Class<?> threadInfoClass = Class.forName("java.lang.management.ThreadInfo");
        final Class<?> lockInfoClass = Class.forName("java.lang.management.LockInfo");
        final Object bean = mf.getMethod("getThreadMXBean").invoke(null);
        final Object info = mxBeanIface.getMethod("getThreadInfo", long.class).invoke(bean, thread.getId());
        if (info == null) {
            return 0;
        }
        final Object lockInfo = threadInfoClass.getMethod("getLockInfo").invoke(info);
        if (lockInfo == null) {
            return 0;
        }
        return ((Integer) lockInfoClass.getMethod("getIdentityHashCode").invoke(lockInfo)).intValue();
    }
}
