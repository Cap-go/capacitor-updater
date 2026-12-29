package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import android.app.ApplicationExitInfo;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Handler;
import android.os.Looper;
import android.webkit.RenderProcessGoneDetail;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginHandle;
import com.getcapacitor.WebViewListener;
import com.getcapacitor.WebViewLocalServer;
import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

/** Glue that stays in Java: bridge result mapping, hooks, events, splash screen, scripts and reflection safety. */
public class CapacitorUpdaterUnitTest {

    private static class RecordingPlugin extends CapacitorUpdaterPlugin {

        final List<String> events = new ArrayList<>();
        final Map<String, Boolean> retained = new HashMap<>();
        final Map<String, JSObject> payloads = new HashMap<>();

        @Override
        public void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {
            this.events.add(eventName);
            this.retained.put(eventName, retainUntilConsumed);
            this.payloads.put(eventName, data);
        }
    }

    /** Runs {@code body} with the current thread as the main looper (hooks run inline). */
    private interface MainThreadBody {
        void run(RecordingPlugin plugin, Bridge bridge) throws Exception;
    }

    private static void onMainThread(final MainThreadBody body) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            final RecordingPlugin plugin = new RecordingPlugin();
            final Bridge bridge = mock(Bridge.class);
            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));
            body.run(plugin, bridge);
        }
    }

    // ---- bridge results --------------------------------------------------------------------------

    @Test
    public void settleResolvesEngineObjects() throws Exception {
        final PluginCall call = mock(PluginCall.class);
        CapacitorUpdaterPlugin.settle(call, new JSONObject("{\"resolve\":{\"bundle\":{\"id\":\"builtin\"},\"native\":\"1.0.0\"}}"));
        final ArgumentCaptor<JSObject> captor = ArgumentCaptor.forClass(JSObject.class);
        verify(call).resolve(captor.capture());
        assertEquals("1.0.0", captor.getValue().getString("native"));
        assertEquals("builtin", captor.getValue().getJSONObject("bundle").getString("id"));
    }

    @Test
    public void settleResolvesNullAsVoid() throws Exception {
        final PluginCall call = mock(PluginCall.class);
        CapacitorUpdaterPlugin.settle(call, new JSONObject("{\"resolve\":null}"));
        verify(call).resolve();
        verify(call, never()).reject(anyString(), anyString(), any(), any());
    }

    @Test
    public void settleRejectsWithCodeAndData() throws Exception {
        final PluginCall call = mock(PluginCall.class);
        CapacitorUpdaterPlugin.settle(
            call,
            new JSONObject(
                "{\"reject\":{\"message\":\"private\",\"code\":\"SETCHANNEL_FAILED\",\"data\":{\"error\":\"channel_self_set_not_allowed\"}}}"
            )
        );
        final ArgumentCaptor<JSObject> data = ArgumentCaptor.forClass(JSObject.class);
        verify(call).reject(eq("private"), eq("SETCHANNEL_FAILED"), isNull(), data.capture());
        assertEquals("channel_self_set_not_allowed", data.getValue().getString("error"));
    }

    @Test
    public void settleRejectsWithoutCode() throws Exception {
        final PluginCall call = mock(PluginCall.class);
        CapacitorUpdaterPlugin.settle(call, new JSONObject("{\"reject\":{\"message\":\"Reset failed\"}}"));
        verify(call).reject(eq("Reset failed"), isNull(), isNull(), isNull());
    }

    // ---- events ----------------------------------------------------------------------------------

    @Test
    public void eventsAreForwardedAndRetainedForLateListeners() throws Exception {
        onMainThread((plugin, bridge) -> {
            plugin.forwardEvent("set", "{\"bundle\":{\"id\":\"abc\"},\"__retainUntilConsumed\":true}");
            plugin.forwardEvent("download", "{\"percent\":50}");
            plugin.forwardEvent("updateAvailable", "{\"bundle\":{\"id\":\"def\"}}");
            plugin.forwardEvent("statsSent", "{\"callbackId\":\"x\"}");
            assertEquals(List.of("set", "download", "updateAvailable"), plugin.events);
            assertTrue(plugin.retained.get("set"));
            assertFalse(plugin.payloads.get("set").has("__retainUntilConsumed"));
            assertFalse(plugin.retained.get("download"));
            // Only the engine decides: updateAvailable is retained only when flagged.
            assertFalse(plugin.retained.get("updateAvailable"));
            assertEquals(50, plugin.payloads.get("download").getInt("percent"));
        });
    }

    // ---- hooks -----------------------------------------------------------------------------------

    @Test
    public void applyBundleWithoutWebViewFails() throws Exception {
        onMainThread((plugin, bridge) -> {
            final String reply = plugin.handleHook("applyBundle", "{\"path\":\"/x\",\"isBuiltin\":false,\"readyGeneration\":1}");
            assertFalse(new JSONObject(reply).getBoolean("ok"));
        });
    }

    @Test
    public void applyBundleHostsViaLocalServerAndDispatchesSingleLoadUrl() throws Exception {
        onMainThread((plugin, bridge) -> {
            final android.webkit.WebView webView = mock(android.webkit.WebView.class);
            final WebViewLocalServer localServer = mock(WebViewLocalServer.class);
            final List<Runnable> posted = new ArrayList<>();
            final List<WebViewListener> listeners = new ArrayList<>();
            doAnswer((invocation) -> {
                listeners.add(invocation.getArgument(0));
                return null;
            })
                .when(bridge)
                .addWebViewListener(any(WebViewListener.class));
            when(webView.post(any(Runnable.class))).thenAnswer((invocation) -> {
                posted.add(invocation.getArgument(0));
                return true;
            });

            // Missing localServer or appUrl fails closed.
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(null);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            assertFalse(
                new JSONObject(
                    plugin.handleHook("applyBundle", "{\"path\":\"public\",\"isBuiltin\":true,\"readyGeneration\":1}")
                ).getBoolean("ok")
            );
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn(null);
            assertFalse(
                new JSONObject(
                    plugin.handleHook("applyBundle", "{\"path\":\"public\",\"isBuiltin\":true,\"readyGeneration\":1}")
                ).getBoolean("ok")
            );

            // Default (keepUrlPathAfterReload == false): builtin uses hostAssets, OTA uses hostFiles, one loadUrl each.
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            assertTrue(
                new JSONObject(
                    plugin.handleHook("applyBundle", "{\"path\":\"public\",\"isBuiltin\":true,\"readyGeneration\":1}")
                ).getBoolean("ok")
            );
            assertEquals(1, posted.size());
            posted.remove(0).run();
            verify(localServer).hostAssets("public");
            verify(webView).loadUrl("https://localhost");
            verify(webView).clearHistory();

            assertTrue(
                new JSONObject(
                    plugin.handleHook("applyBundle", "{\"path\":\"/data/versions/abc\",\"isBuiltin\":false,\"readyGeneration\":2}")
                ).getBoolean("ok")
            );
            assertEquals(1, posted.size());
            posted.remove(0).run();
            verify(localServer).hostFiles("/data/versions/abc");
            verify(webView, times(2)).loadUrl("https://localhost");
            verify(webView, times(2)).clearHistory();
            assertEquals(1, listeners.size());
            listeners.get(0).onPageStarted(webView);

            // keepUrlPathAfterReload == true preserves the current path with one loadUrl and no clearHistory.
            plugin.handleHook("keepUrlPath", "{\"enabled\":true}");
            posted.clear();
            when(webView.getUrl()).thenReturn("https://localhost/orders/42");
            assertTrue(
                new JSONObject(
                    plugin.handleHook("applyBundle", "{\"path\":\"/data/versions/xyz\",\"isBuiltin\":false,\"readyGeneration\":3}")
                ).getBoolean("ok")
            );
            // syncKeepUrlPathFlag posts one evaluateJavascript runnable, plus the single applyBundle navigation runnable.
            assertEquals(2, posted.size());
            while (!posted.isEmpty()) {
                posted.remove(0).run();
            }
            verify(localServer).hostFiles("/data/versions/xyz");
            verify(webView).loadUrl("https://localhost/orders/42");
            verify(webView, times(2)).clearHistory();
            verify(bridge, never()).setServerAssetPath(any());
            verify(bridge, never()).setServerBasePath(any());
        });
    }

    @Test
    public void staleReadyScriptReplacesGenerationOrFallsBackToZero() {
        final String full =
            "(function(){window.__CAPGO_READY_GEN=7;if(window.__capgoReadyBridge)return;next.loadGeneration=window.__CAPGO_READY_GEN;})();";
        final String stale = CapacitorUpdaterPlugin.staleReadyScript(full);
        assertTrue(stale.contains("window.__CAPGO_READY_GEN=0;"));
        assertFalse(stale.contains("window.__CAPGO_READY_GEN=7;"));
        assertTrue(stale.contains("next.loadGeneration=window.__CAPGO_READY_GEN"));
        assertEquals("window.__CAPGO_READY_GEN=0;", CapacitorUpdaterPlugin.staleReadyScript(""));
        assertEquals("window.__CAPGO_READY_GEN=0;", CapacitorUpdaterPlugin.staleReadyScript(null));
        assertEquals("window.__CAPGO_READY_GEN=0;", CapacitorUpdaterPlugin.staleReadyScript("console.log('hi');"));
    }

    @Test
    public void applyBundleWithoutDocumentStartScriptPreservesStalePageProtectionAcrossPageStart() throws Exception {
        final File root = Files.createTempDirectory("capgo-ready-fallback").toFile();
        final Deque<Runnable> mainQueue = new ArrayDeque<>();
        RecordingPlugin plugin = null;
        CapgoEngine engine = null;
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class, (handler, context) ->
                when(handler.post(any(Runnable.class))).thenAnswer((invocation) -> {
                    mainQueue.add(invocation.getArgument(0));
                    return true;
                })
            )
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);

            final RecordingPlugin testPlugin = new RecordingPlugin() {
                @Override
                boolean installReadyGenerationScript(final android.webkit.WebView webView, final String script) {
                    return false;
                }
            };
            plugin = testPlugin;
            final Bridge bridge = mock(Bridge.class);
            final android.webkit.WebView webView = mock(android.webkit.WebView.class);
            final WebViewLocalServer localServer = mock(WebViewLocalServer.class);
            final List<Runnable> posted = new ArrayList<>();
            final Deque<Runnable> bridgeQueue = new ArrayDeque<>();
            final List<String> evaluatedScripts = new ArrayList<>();
            final List<WebViewListener> listeners = new ArrayList<>();

            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((invocation) -> {
                listeners.add(invocation.getArgument(0));
                return null;
            })
                .when(bridge)
                .addWebViewListener(any(WebViewListener.class));
            doAnswer((invocation) -> {
                bridgeQueue.add(invocation.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(webView.post(any(Runnable.class))).thenAnswer((invocation) -> {
                posted.add(invocation.getArgument(0));
                return true;
            });
            doAnswer((invocation) -> {
                evaluatedScripts.add(invocation.getArgument(0));
                return null;
            })
                .when(webView)
                .evaluateJavascript(anyString(), any());

            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Map<String, String> store = new ConcurrentHashMap<>();
            final CapgoEngineHost host = new CapgoEngineHost() {
                @Override
                void log(final int level, final String message) {}

                @Override
                String kvGet(final String key, final String defaultValue) {
                    return store.getOrDefault(key, defaultValue);
                }

                @Override
                boolean kvContains(final String key) {
                    return store.containsKey(key);
                }

                @Override
                void kvSet(final String key, final String value) {
                    if (value == null) {
                        store.remove(key);
                    } else {
                        store.put(key, value);
                    }
                }

                @Override
                String kvKeysJson() {
                    return new JSONArray(store.keySet()).toString();
                }

                @Override
                void emit(final String event, final String payloadJson) {}

                @Override
                String hook(final String name, final String payloadJson) {
                    return testPlugin.handleHook(name, payloadJson);
                }
            };

            final File bundleDir = new File(root, "versions/bundle0001");
            assertTrue(bundleDir.mkdirs());
            Files.writeString(new File(bundleDir, "index.html").toPath(), "<html>v2</html>");
            engine = new CapgoEngine(
                CapgoCore.input(
                    "platform",
                    "android",
                    "appId",
                    "app.capgo.fallback",
                    "pluginVersion",
                    CapacitorUpdaterPlugin.PLUGIN_VERSION,
                    "versionBuild",
                    "1.0.0",
                    "versionCode",
                    "10",
                    "versionOs",
                    "14",
                    "deviceId",
                    "device-fallback",
                    "bundleRoot",
                    new File(root, "versions").getAbsolutePath(),
                    "storageRoot",
                    root.getAbsolutePath()
                ),
                host
            );
            plugin.setEngineForTesting(engine);

            engine.call(
                "bundleSave",
                CapgoCore.input(
                    "id",
                    "bundle0001",
                    "bundle",
                    CapgoCore.input("id", "bundle0001", "version", "2.0.0", "downloaded", "2024-01-01T00:00:00.000Z", "status", "pending")
                )
            );
            engine.call(
                "pluginLoad",
                CapgoCore.input(
                    "config",
                    CapgoCore.input("autoUpdate", false, "appReadyTimeout", 5000, "httpsOnly", false, "statsUrl", ""),
                    "native",
                    CapgoCore.input(
                        "versionName",
                        "1.0.0",
                        "versionCode",
                        "10",
                        "noBackupDir",
                        new File(root, "nobackup").getAbsolutePath(),
                        "reloadWaitsForAppReady",
                        false,
                        "pendingBundleMinAppReadyTimeoutMs",
                        0
                    )
                )
            );
            plugin.installPageTransitionListener();
            assertEquals(0, listeners.size());
            while (!mainQueue.isEmpty()) {
                mainQueue.removeFirst().run();
            }
            assertEquals(1, listeners.size());
            final WebViewListener pageListener = listeners.get(0);

            engine.call("pluginMethod", CapgoCore.input("name", "notifyAppReady", "args", new JSONObject()));
            // Ignore the initial keepUrlPath sync posted during pluginLoad.
            posted.clear();
            engine.call("pluginMethod", CapgoCore.input("name", "set", "args", CapgoCore.input("id", "bundle0001")));
            assertEquals(1, posted.size());
            posted.remove(0).run();

            verify(webView).stopLoading();
            verify(localServer).hostFiles(bundleDir.getAbsolutePath());
            verify(bridge, never()).setServerBasePath(any());
            verify(webView).loadUrl("https://localhost");
            assertEquals(1, evaluatedScripts.size());
            assertTrue(evaluatedScripts.get(0).contains("window.__CAPGO_READY_GEN=0;"));
            assertTrue(evaluatedScripts.get(0).contains("next.loadGeneration=window.__CAPGO_READY_GEN"));

            // Before onPageStarted: guard is still armed, so untagged and gen-0 calls are rejected.
            engine.call("pluginMethod", CapgoCore.input("name", "notifyAppReady", "args", new JSONObject()));
            assertEquals("pending", engine.call("bundleGet", CapgoCore.input("id", "bundle0001")).getString("status"));
            engine.call("pluginMethod", CapgoCore.input("name", "notifyAppReady", "args", CapgoCore.input("loadGeneration", 0)));
            assertEquals("pending", engine.call("bundleGet", CapgoCore.input("id", "bundle0001")).getString("status"));

            // An untagged notifyAppReady queued by the outgoing page runs before the FIFO disarm task.
            final CapgoEngine activeEngine = engine;
            bridgeQueue.add(() -> {
                try {
                    activeEngine.call("pluginMethod", CapgoCore.input("name", "notifyAppReady", "args", new JSONObject()));
                } catch (final CapgoCore.Failure e) {
                    throw new RuntimeException(e);
                }
            });
            pageListener.onPageStarted(webView);
            while (!mainQueue.isEmpty()) {
                mainQueue.removeFirst().run();
            }
            while (!bridgeQueue.isEmpty()) {
                bridgeQueue.removeFirst().run();
            }
            final CountDownLatch disarmed = new CountDownLatch(1);
            plugin.methodLanes.submit("fence", disarmed::countDown, disarmed::countDown);
            assertTrue(disarmed.await(5, TimeUnit.SECONDS));
            assertEquals("pending", engine.call("bundleGet", CapgoCore.input("id", "bundle0001")).getString("status"));

            // After disarm: gen-0 stays rejected, while untagged readiness from the new page succeeds.
            engine.call("pluginMethod", CapgoCore.input("name", "notifyAppReady", "args", CapgoCore.input("loadGeneration", 0)));
            assertEquals("pending", engine.call("bundleGet", CapgoCore.input("id", "bundle0001")).getString("status"));
            engine.call("pluginMethod", CapgoCore.input("name", "notifyAppReady", "args", new JSONObject()));
            assertEquals("success", engine.call("bundleGet", CapgoCore.input("id", "bundle0001")).getString("status"));
        } finally {
            if (plugin != null) {
                plugin.methodLanes.shutdown();
            }
            if (engine != null) {
                engine.close();
            }
            deleteRecursively(root);
        }
    }

    private static PluginCall notifyReadyCall(final CountDownLatch done) {
        final PluginCall call = mock(PluginCall.class);
        when(call.getMethodName()).thenReturn("notifyAppReady");
        when(call.getData()).thenReturn(new JSObject());
        doAnswer((invocation) -> {
            done.countDown();
            return null;
        })
            .when(call)
            .resolve();
        doAnswer((invocation) -> {
            done.countDown();
            return null;
        })
            .when(call)
            .resolve(any(JSObject.class));
        doAnswer((invocation) -> {
            done.countDown();
            return null;
        })
            .when(call)
            .reject(anyString());
        doAnswer((invocation) -> {
            done.countDown();
            return null;
        })
            .when(call)
            .reject(anyString(), any(), any(), any());
        return call;
    }

    @Test
    public void applyBundleWithoutDocumentStartScriptQueuesDisarmBehindBusyMethodLane() throws Exception {
        final File root = Files.createTempDirectory("capgo-ready-busy-lane").toFile();
        final Deque<Runnable> mainQueue = new ArrayDeque<>();
        final CountDownLatch laneEntered = new CountDownLatch(1);
        final CountDownLatch releaseLane = new CountDownLatch(1);
        RecordingPlugin plugin = null;
        CapgoEngine engine = null;
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class, (handler, context) ->
                when(handler.post(any(Runnable.class))).thenAnswer((invocation) -> {
                    mainQueue.add(invocation.getArgument(0));
                    return true;
                })
            )
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);

            final RecordingPlugin testPlugin = new RecordingPlugin() {
                @Override
                boolean installReadyGenerationScript(final android.webkit.WebView webView, final String script) {
                    return false;
                }
            };
            plugin = testPlugin;
            final Bridge bridge = mock(Bridge.class);
            final android.webkit.WebView webView = mock(android.webkit.WebView.class);
            final WebViewLocalServer localServer = mock(WebViewLocalServer.class);
            final List<Runnable> posted = new ArrayList<>();
            final Deque<Runnable> bridgeQueue = new ArrayDeque<>();
            final List<WebViewListener> listeners = new ArrayList<>();

            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((invocation) -> {
                listeners.add(invocation.getArgument(0));
                return null;
            })
                .when(bridge)
                .addWebViewListener(any(WebViewListener.class));
            doAnswer((invocation) -> {
                bridgeQueue.add(invocation.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(webView.post(any(Runnable.class))).thenAnswer((invocation) -> {
                posted.add(invocation.getArgument(0));
                return true;
            });

            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Map<String, String> store = new ConcurrentHashMap<>();
            final CapgoEngineHost host = new CapgoEngineHost() {
                @Override
                void log(final int level, final String message) {}

                @Override
                String kvGet(final String key, final String defaultValue) {
                    return store.getOrDefault(key, defaultValue);
                }

                @Override
                boolean kvContains(final String key) {
                    return store.containsKey(key);
                }

                @Override
                void kvSet(final String key, final String value) {
                    if (value == null) {
                        store.remove(key);
                    } else {
                        store.put(key, value);
                    }
                }

                @Override
                String kvKeysJson() {
                    return new JSONArray(store.keySet()).toString();
                }

                @Override
                void emit(final String event, final String payloadJson) {}

                @Override
                String hook(final String name, final String payloadJson) {
                    return testPlugin.handleHook(name, payloadJson);
                }
            };

            final File bundleDir = new File(root, "versions/bundle0002");
            assertTrue(bundleDir.mkdirs());
            Files.writeString(new File(bundleDir, "index.html").toPath(), "<html>v2</html>");
            engine = new CapgoEngine(
                CapgoCore.input(
                    "platform",
                    "android",
                    "appId",
                    "app.capgo.busy.lane",
                    "pluginVersion",
                    CapacitorUpdaterPlugin.PLUGIN_VERSION,
                    "versionBuild",
                    "1.0.0",
                    "versionCode",
                    "10",
                    "versionOs",
                    "14",
                    "deviceId",
                    "device-busy-lane",
                    "bundleRoot",
                    new File(root, "versions").getAbsolutePath(),
                    "storageRoot",
                    root.getAbsolutePath()
                ),
                host
            );
            plugin.setEngineForTesting(engine);

            engine.call(
                "bundleSave",
                CapgoCore.input(
                    "id",
                    "bundle0002",
                    "bundle",
                    CapgoCore.input("id", "bundle0002", "version", "2.0.0", "downloaded", "2024-01-01T00:00:00.000Z", "status", "pending")
                )
            );
            engine.call(
                "pluginLoad",
                CapgoCore.input(
                    "config",
                    CapgoCore.input("autoUpdate", false, "appReadyTimeout", 5000, "httpsOnly", false, "statsUrl", ""),
                    "native",
                    CapgoCore.input(
                        "versionName",
                        "1.0.0",
                        "versionCode",
                        "10",
                        "noBackupDir",
                        new File(root, "nobackup").getAbsolutePath(),
                        "reloadWaitsForAppReady",
                        false,
                        "pendingBundleMinAppReadyTimeoutMs",
                        0
                    )
                )
            );
            plugin.installPageTransitionListener();
            assertEquals(0, listeners.size());
            while (!mainQueue.isEmpty()) {
                mainQueue.removeFirst().run();
            }
            assertEquals(1, listeners.size());
            final WebViewListener pageListener = listeners.get(0);

            engine.call("pluginMethod", CapgoCore.input("name", "notifyAppReady", "args", new JSONObject()));
            posted.clear();
            engine.call("pluginMethod", CapgoCore.input("name", "set", "args", CapgoCore.input("id", "bundle0002")));
            assertEquals(1, posted.size());
            posted.remove(0).run();

            // Hold methodLanes busy so outgoing notifyAppReady and disarm both queue in FIFO order behind it.
            plugin.methodLanes.submit(
                "hold",
                () -> {
                    laneEntered.countDown();
                    try {
                        releaseLane.await(5, TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                },
                () -> {}
            );
            assertTrue(laneEntered.await(5, TimeUnit.SECONDS));

            final CountDownLatch outgoingDone = new CountDownLatch(1);
            final PluginCall outgoingCall = notifyReadyCall(outgoingDone);
            bridgeQueue.add(() -> testPlugin.notifyAppReady(outgoingCall));
            pageListener.onPageStarted(webView);
            while (!mainQueue.isEmpty()) {
                mainQueue.removeFirst().run();
            }
            while (!bridgeQueue.isEmpty()) {
                bridgeQueue.removeFirst().run();
            }
            assertEquals(1, outgoingDone.getCount());

            releaseLane.countDown();
            assertTrue(outgoingDone.await(5, TimeUnit.SECONDS));
            final CountDownLatch disarmed = new CountDownLatch(1);
            plugin.methodLanes.submit("fence", disarmed::countDown, disarmed::countDown);
            assertTrue(disarmed.await(5, TimeUnit.SECONDS));
            assertEquals("pending", engine.call("bundleGet", CapgoCore.input("id", "bundle0002")).getString("status"));

            // A subsequent untagged notifyAppReady submitted after onPageStarted runs after disarm and succeeds.
            final CountDownLatch newPageDone = new CountDownLatch(1);
            plugin.notifyAppReady(notifyReadyCall(newPageDone));
            assertTrue(newPageDone.await(5, TimeUnit.SECONDS));
            assertEquals("success", engine.call("bundleGet", CapgoCore.input("id", "bundle0002")).getString("status"));
        } finally {
            releaseLane.countDown();
            if (plugin != null) {
                plugin.methodLanes.shutdown();
            }
            if (engine != null) {
                engine.close();
            }
            deleteRecursively(root);
        }
    }

    public static final class FakeScriptHandler {

        int removeCount = 0;

        public void remove() {
            this.removeCount += 1;
        }
    }

    @Test
    public void applyBundleInstallsPageTransitionListenerBeforePostedLoadTaskRuns() throws Exception {
        final File root = Files.createTempDirectory("capgo-ready-early-apply").toFile();
        final Deque<Runnable> mainQueue = new ArrayDeque<>();
        RecordingPlugin plugin = null;
        CapgoEngine engine = null;
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class, (handler, context) ->
                when(handler.post(any(Runnable.class))).thenAnswer((invocation) -> {
                    mainQueue.add(invocation.getArgument(0));
                    return true;
                })
            )
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);

            final RecordingPlugin testPlugin = new RecordingPlugin() {
                @Override
                boolean installReadyGenerationScript(final android.webkit.WebView webView, final String script) {
                    return false;
                }
            };
            plugin = testPlugin;
            final Bridge bridge = mock(Bridge.class);
            final android.webkit.WebView webView = mock(android.webkit.WebView.class);
            final WebViewLocalServer localServer = mock(WebViewLocalServer.class);
            final List<Runnable> posted = new ArrayList<>();
            final Deque<Runnable> bridgeQueue = new ArrayDeque<>();
            final List<WebViewListener> listeners = new ArrayList<>();

            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((invocation) -> {
                listeners.add(invocation.getArgument(0));
                return null;
            })
                .when(bridge)
                .addWebViewListener(any(WebViewListener.class));
            doAnswer((invocation) -> {
                bridgeQueue.add(invocation.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(webView.post(any(Runnable.class))).thenAnswer((invocation) -> {
                posted.add(invocation.getArgument(0));
                return true;
            });

            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            final Map<String, String> store = new ConcurrentHashMap<>();
            final CapgoEngineHost host = new CapgoEngineHost() {
                @Override
                void log(final int level, final String message) {}

                @Override
                String kvGet(final String key, final String defaultValue) {
                    return store.getOrDefault(key, defaultValue);
                }

                @Override
                boolean kvContains(final String key) {
                    return store.containsKey(key);
                }

                @Override
                void kvSet(final String key, final String value) {
                    if (value == null) {
                        store.remove(key);
                    } else {
                        store.put(key, value);
                    }
                }

                @Override
                String kvKeysJson() {
                    return new JSONArray(store.keySet()).toString();
                }

                @Override
                void emit(final String event, final String payloadJson) {}

                @Override
                String hook(final String name, final String payloadJson) {
                    return testPlugin.handleHook(name, payloadJson);
                }
            };

            final File bundleDir = new File(root, "versions/bundle0003");
            assertTrue(bundleDir.mkdirs());
            Files.writeString(new File(bundleDir, "index.html").toPath(), "<html>v2</html>");
            engine = new CapgoEngine(
                CapgoCore.input(
                    "platform",
                    "android",
                    "appId",
                    "app.capgo.early.apply",
                    "pluginVersion",
                    CapacitorUpdaterPlugin.PLUGIN_VERSION,
                    "versionBuild",
                    "1.0.0",
                    "versionCode",
                    "10",
                    "versionOs",
                    "14",
                    "deviceId",
                    "device-early-apply",
                    "bundleRoot",
                    new File(root, "versions").getAbsolutePath(),
                    "storageRoot",
                    root.getAbsolutePath()
                ),
                host
            );
            plugin.setEngineForTesting(engine);

            engine.call(
                "bundleSave",
                CapgoCore.input(
                    "id",
                    "bundle0003",
                    "bundle",
                    CapgoCore.input("id", "bundle0003", "version", "2.0.0", "downloaded", "2024-01-01T00:00:00.000Z", "status", "pending")
                )
            );
            engine.call(
                "pluginLoad",
                CapgoCore.input(
                    "config",
                    CapgoCore.input("autoUpdate", false, "appReadyTimeout", 5000, "httpsOnly", false, "statsUrl", ""),
                    "native",
                    CapgoCore.input(
                        "versionName",
                        "1.0.0",
                        "versionCode",
                        "10",
                        "noBackupDir",
                        new File(root, "nobackup").getAbsolutePath(),
                        "reloadWaitsForAppReady",
                        false,
                        "pendingBundleMinAppReadyTimeoutMs",
                        0
                    )
                )
            );
            plugin.installPageTransitionListener();
            assertEquals(0, listeners.size());

            engine.call("pluginMethod", CapgoCore.input("name", "notifyAppReady", "args", new JSONObject()));
            posted.clear();
            engine.call("pluginMethod", CapgoCore.input("name", "set", "args", CapgoCore.input("id", "bundle0003")));
            assertEquals(1, posted.size());
            posted.remove(0).run();
            assertEquals(1, listeners.size());

            engine.call("pluginMethod", CapgoCore.input("name", "notifyAppReady", "args", new JSONObject()));
            assertEquals("pending", engine.call("bundleGet", CapgoCore.input("id", "bundle0003")).getString("status"));

            listeners.get(0).onPageStarted(webView);
            while (!mainQueue.isEmpty()) {
                mainQueue.removeFirst().run();
            }
            while (!bridgeQueue.isEmpty()) {
                bridgeQueue.removeFirst().run();
            }
            assertEquals(1, listeners.size());
            final CountDownLatch disarmed = new CountDownLatch(1);
            plugin.methodLanes.submit("fence", disarmed::countDown, disarmed::countDown);
            assertTrue(disarmed.await(5, TimeUnit.SECONDS));

            engine.call("pluginMethod", CapgoCore.input("name", "notifyAppReady", "args", new JSONObject()));
            assertEquals("success", engine.call("bundleGet", CapgoCore.input("id", "bundle0003")).getString("status"));
        } finally {
            if (plugin != null) {
                plugin.methodLanes.shutdown();
            }
            if (engine != null) {
                engine.close();
            }
            deleteRecursively(root);
        }
    }

    @Test
    public void handleOnDestroyPreventsPendingPostedPageTransitionListenerFromRegistering() throws Exception {
        final Deque<Runnable> mainQueue = new ArrayDeque<>();
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class, (handler, context) ->
                when(handler.post(any(Runnable.class))).thenAnswer((invocation) -> {
                    mainQueue.add(invocation.getArgument(0));
                    return true;
                })
            )
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);

            final RecordingPlugin plugin = new RecordingPlugin();
            final Bridge bridge = mock(Bridge.class);
            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            plugin.installPageTransitionListener();
            assertFalse(mainQueue.isEmpty());
            verify(bridge, never()).addWebViewListener(any());

            plugin.handleOnDestroy();
            while (!mainQueue.isEmpty()) {
                mainQueue.removeFirst().run();
            }
            verify(bridge, never()).addWebViewListener(any());
        }
    }

    @Test
    public void replacingReadyGenerationScriptHandlerKeepsWebViewStatsHandlerAndDestroyCleansBoth() throws Exception {
        final Deque<Runnable> mainQueue = new ArrayDeque<>();
        final FakeScriptHandler statsHandler = new FakeScriptHandler();
        final FakeScriptHandler readyHandler1 = new FakeScriptHandler();
        final FakeScriptHandler readyHandler2 = new FakeScriptHandler();
        final Deque<FakeScriptHandler> nextHandlers = new ArrayDeque<>(List.of(statsHandler, readyHandler1, readyHandler2));
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class, (handler, context) ->
                when(handler.post(any(Runnable.class))).thenAnswer((invocation) -> {
                    mainQueue.add(invocation.getArgument(0));
                    return true;
                })
            )
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);

            final RecordingPlugin plugin = new RecordingPlugin() {
                @Override
                Object registerDocumentStartScript(final android.webkit.WebView webView, final String script) {
                    return nextHandlers.removeFirst();
                }
            };
            final Bridge bridge = mock(Bridge.class);
            final android.webkit.WebView webView = mock(android.webkit.WebView.class);
            final WebViewLocalServer localServer = mock(WebViewLocalServer.class);
            final List<Runnable> posted = new ArrayList<>();
            final List<WebViewListener> listeners = new ArrayList<>();

            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((invocation) -> {
                listeners.add(invocation.getArgument(0));
                return null;
            })
                .when(bridge)
                .addWebViewListener(any(WebViewListener.class));
            when(webView.post(any(Runnable.class))).thenAnswer((invocation) -> {
                posted.add(invocation.getArgument(0));
                return true;
            });

            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            plugin.installWebViewStatsReporter();
            assertEquals(0, listeners.size());
            while (!mainQueue.isEmpty()) {
                mainQueue.removeFirst().run();
            }
            assertFalse(listeners.isEmpty());
            assertEquals(0, statsHandler.removeCount);

            final String script1 =
                "{\"path\":\"/data/versions/a\",\"isBuiltin\":false,\"readyGeneration\":1,\"readyScript\":\"window.__CAPGO_READY_GEN=1;\"}";
            final String script2 =
                "{\"path\":\"/data/versions/b\",\"isBuiltin\":false,\"readyGeneration\":2,\"readyScript\":\"window.__CAPGO_READY_GEN=2;\"}";
            assertTrue(new JSONObject(plugin.handleHook("applyBundle", script1)).getBoolean("ok"));
            while (!posted.isEmpty()) {
                posted.remove(0).run();
            }
            assertEquals(0, statsHandler.removeCount);
            assertEquals(0, readyHandler1.removeCount);

            assertTrue(new JSONObject(plugin.handleHook("applyBundle", script2)).getBoolean("ok"));
            while (!posted.isEmpty()) {
                posted.remove(0).run();
            }
            assertEquals(0, statsHandler.removeCount);
            assertEquals(1, readyHandler1.removeCount);
            assertEquals(0, readyHandler2.removeCount);

            plugin.handleOnDestroy();
            assertEquals(1, statsHandler.removeCount);
            assertEquals(1, readyHandler2.removeCount);
            for (final WebViewListener listener : listeners) {
                verify(bridge).removeWebViewListener(listener);
            }
        }
    }

    @Test
    public void overlappingApplyBundleWaitsForFirstPageStartBeforeLoadingSecond() throws Exception {
        final Deque<Runnable> mainQueue = new ArrayDeque<>();
        final Deque<Runnable> bridgeQueue = new ArrayDeque<>();
        final List<Runnable> posted = new ArrayList<>();
        final List<Runnable> delayedPosted = new ArrayList<>();
        final List<WebViewListener> listeners = new ArrayList<>();
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class, (handler, context) ->
                when(handler.post(any(Runnable.class))).thenAnswer((invocation) -> {
                    mainQueue.add(invocation.getArgument(0));
                    return true;
                })
            )
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);

            final RecordingPlugin plugin = new RecordingPlugin();
            final Bridge bridge = mock(Bridge.class);
            final android.webkit.WebView webView = mock(android.webkit.WebView.class);
            final WebViewLocalServer localServer = mock(WebViewLocalServer.class);

            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((invocation) -> {
                listeners.add(invocation.getArgument(0));
                return null;
            })
                .when(bridge)
                .addWebViewListener(any(WebViewListener.class));
            doAnswer((invocation) -> {
                bridgeQueue.add(invocation.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(webView.post(any(Runnable.class))).thenAnswer((invocation) -> {
                posted.add(invocation.getArgument(0));
                return true;
            });
            when(webView.postDelayed(any(Runnable.class), anyLong())).thenAnswer((invocation) -> {
                delayedPosted.add(invocation.getArgument(0));
                return true;
            });

            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.installPageTransitionListener();
            while (!mainQueue.isEmpty()) {
                mainQueue.removeFirst().run();
            }
            assertEquals(1, listeners.size());
            final WebViewListener pageListener = listeners.get(0);

            assertTrue(
                new JSONObject(
                    plugin.handleHook("applyBundle", "{\"path\":\"/data/versions/first\",\"isBuiltin\":false,\"readyGeneration\":1}")
                ).getBoolean("ok")
            );
            assertTrue(
                new JSONObject(
                    plugin.handleHook("applyBundle", "{\"path\":\"/data/versions/second\",\"isBuiltin\":false,\"readyGeneration\":2}")
                ).getBoolean("ok")
            );
            assertEquals(2, posted.size());

            // Dispatch #1 starts navigation; dispatch #2 must WAIT and re-post with 16ms delay.
            posted.remove(0).run();
            verify(localServer).hostFiles("/data/versions/first");
            verify(webView, times(1)).loadUrl("https://localhost");

            posted.remove(0).run();
            verify(webView).postDelayed(any(Runnable.class), eq(16L));
            assertEquals(1, delayedPosted.size());
            verify(localServer, never()).hostFiles("/data/versions/second");
            verify(webView, times(1)).loadUrl("https://localhost");

            // After #1's onPageStarted, the retried #2 dispatches cleanly without stalling.
            pageListener.onPageStarted(webView);
            while (!mainQueue.isEmpty()) {
                mainQueue.removeFirst().run();
            }
            delayedPosted.remove(0).run();
            verify(localServer).hostFiles("/data/versions/second");
            verify(webView, times(2)).loadUrl("https://localhost");

            pageListener.onPageStarted(webView);
            while (!mainQueue.isEmpty()) {
                mainQueue.removeFirst().run();
            }
            final long startMs = System.currentTimeMillis();
            while (!bridgeQueue.isEmpty()) {
                bridgeQueue.removeFirst().run();
            }
            assertTrue(System.currentTimeMillis() - startMs < 500L);
        }
    }

    @Test
    public void staleWaitingApplyBundleRetryIsSkippedAfterNewerReloadNavigates() throws Exception {
        final Deque<Runnable> mainQueue = new ArrayDeque<>();
        final Deque<Runnable> bridgeQueue = new ArrayDeque<>();
        final List<Runnable> posted = new ArrayList<>();
        final List<Runnable> delayedPosted = new ArrayList<>();
        final List<WebViewListener> listeners = new ArrayList<>();
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class, (handler, context) ->
                when(handler.post(any(Runnable.class))).thenAnswer((invocation) -> {
                    mainQueue.add(invocation.getArgument(0));
                    return true;
                })
            )
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);

            final RecordingPlugin plugin = new RecordingPlugin();
            final Bridge bridge = mock(Bridge.class);
            final android.webkit.WebView webView = mock(android.webkit.WebView.class);
            final WebViewLocalServer localServer = mock(WebViewLocalServer.class);

            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(localServer);
            when(bridge.getAppUrl()).thenReturn("https://localhost");
            doAnswer((invocation) -> {
                listeners.add(invocation.getArgument(0));
                return null;
            })
                .when(bridge)
                .addWebViewListener(any(WebViewListener.class));
            doAnswer((invocation) -> {
                bridgeQueue.add(invocation.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(webView.post(any(Runnable.class))).thenAnswer((invocation) -> {
                posted.add(invocation.getArgument(0));
                return true;
            });
            when(webView.postDelayed(any(Runnable.class), anyLong())).thenAnswer((invocation) -> {
                delayedPosted.add(invocation.getArgument(0));
                return true;
            });

            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.installPageTransitionListener();
            while (!mainQueue.isEmpty()) {
                mainQueue.removeFirst().run();
            }
            assertEquals(1, listeners.size());
            final WebViewListener pageListener = listeners.get(0);

            assertTrue(
                new JSONObject(
                    plugin.handleHook("applyBundle", "{\"path\":\"/data/versions/first\",\"isBuiltin\":false,\"readyGeneration\":1}")
                ).getBoolean("ok")
            );
            assertTrue(
                new JSONObject(
                    plugin.handleHook("applyBundle", "{\"path\":\"/data/versions/second\",\"isBuiltin\":false,\"readyGeneration\":2}")
                ).getBoolean("ok")
            );

            // Reload 1 dispatches; Reload 2 waits and schedules a delayed retry.
            posted.remove(0).run();
            verify(localServer).hostFiles("/data/versions/first");
            verify(webView, times(1)).loadUrl("https://localhost");

            posted.remove(0).run();
            assertEquals(1, delayedPosted.size());
            verify(localServer, never()).hostFiles("/data/versions/second");

            // Page 1 starts, then Reload 3 arrives and dispatches before Reload 2's retry fires.
            pageListener.onPageStarted(webView);
            while (!mainQueue.isEmpty()) {
                mainQueue.removeFirst().run();
            }
            assertTrue(
                new JSONObject(
                    plugin.handleHook("applyBundle", "{\"path\":\"/data/versions/third\",\"isBuiltin\":false,\"readyGeneration\":3}")
                ).getBoolean("ok")
            );
            posted.remove(0).run();
            verify(localServer).hostFiles("/data/versions/third");
            verify(webView, times(2)).loadUrl("https://localhost");

            // Reload 2's stale retry runs after Reload 3 navigated and must be skipped cleanly.
            delayedPosted.remove(0).run();
            verify(localServer, never()).hostFiles("/data/versions/second");
            verify(webView, times(2)).loadUrl("https://localhost");

            pageListener.onPageStarted(webView);
            while (!mainQueue.isEmpty()) {
                mainQueue.removeFirst().run();
            }
            final long startMs = System.currentTimeMillis();
            while (!bridgeQueue.isEmpty()) {
                bridgeQueue.removeFirst().run();
            }
            assertTrue(System.currentTimeMillis() - startMs < 500L);
        }
    }

    private static void deleteRecursively(final File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (final File child : children) {
                deleteRecursively(child);
            }
        }
        file.delete();
    }

    @Test
    public void unhandledHooksAnswerNull() throws Exception {
        onMainThread((plugin, bridge) -> {
            assertNull(plugin.handleHook("backgroundTask", "{\"action\":\"begin\",\"name\":\"x\"}"));
            assertNull(plugin.handleHook("excludeFromBackup", "{\"path\":\"/x\"}"));
            assertNull(plugin.handleHook("unknown", "{}"));
        });
    }

    @Test
    public void shakeMenuHookUpdatesState() throws Exception {
        onMainThread((plugin, bridge) -> {
            plugin.handleHook("shakeMenu", "{\"enabled\":true,\"channelSelector\":true,\"gesture\":\"threeFingerPinch\"}");
            assertTrue(plugin.shakeMenuEnabled);
            assertTrue(plugin.shakeChannelSelectorEnabled);
            assertEquals(CapacitorUpdaterPlugin.SHAKE_MENU_GESTURE_THREE_FINGER_PINCH, plugin.shakeMenuGesture);
            plugin.handleHook("shakeMenu", "{\"enabled\":false,\"channelSelector\":false,\"gesture\":\"shake\"}");
            assertFalse(plugin.shakeMenuEnabled);
            assertFalse(plugin.shakeChannelSelectorEnabled);
        });
    }

    @Test
    public void previewNoticeIsNotShownWithoutActivity() throws Exception {
        onMainThread((plugin, bridge) -> {
            assertFalse(new JSONObject(plugin.handleHook("previewNotice", "{\"gesture\":\"shake\"}")).getBoolean("shown"));
        });
    }

    // ---- splash screen ---------------------------------------------------------------------------

    @Test
    public void splashHideInvokesSplashPluginWithoutMessageHandler() throws Exception {
        onMainThread((plugin, bridge) -> {
            final PluginHandle splashScreenPlugin = mock(PluginHandle.class);
            when(bridge.getPlugin("SplashScreen")).thenReturn(splashScreenPlugin);

            plugin.handleHook("splash", "{\"action\":\"hide\"}");

            final ArgumentCaptor<PluginCall> callCaptor = ArgumentCaptor.forClass(PluginCall.class);
            verify(splashScreenPlugin).invoke(eq("hide"), callCaptor.capture());
            callCaptor.getValue().resolve();
            assertEquals(PluginCall.CALLBACK_ID_DANGLING, callCaptor.getValue().getCallbackId());
            assertEquals("hide", callCaptor.getValue().getMethodName());
        });
    }

    @Test
    public void splashShowDisablesPluginAutoHide() throws Exception {
        onMainThread((plugin, bridge) -> {
            final PluginHandle splashScreenPlugin = mock(PluginHandle.class);
            when(bridge.getPlugin("SplashScreen")).thenReturn(splashScreenPlugin);

            plugin.handleHook("splash", "{\"action\":\"show\"}");

            final ArgumentCaptor<PluginCall> callCaptor = ArgumentCaptor.forClass(PluginCall.class);
            verify(splashScreenPlugin).invoke(eq("show"), callCaptor.capture());
            callCaptor.getValue().resolve();
            assertEquals(Boolean.FALSE, callCaptor.getValue().getBoolean("autoHide"));
        });
    }

    @Test
    public void staleSplashscreenRetryTokenSkipsInvocation() throws Exception {
        onMainThread((plugin, bridge) -> {
            final PluginHandle splashScreenPlugin = mock(PluginHandle.class);
            when(bridge.getPlugin("SplashScreen")).thenReturn(splashScreenPlugin);

            plugin.handleHook("splash", "{\"action\":\"show\"}");
            assertFalse(plugin.isCurrentSplashscreenInvocationTokenForTesting(0));

            final Method invoke = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "invokeSplashScreenPluginMethod",
                String.class,
                JSObject.class,
                int.class,
                int.class
            );
            invoke.setAccessible(true);
            invoke.invoke(plugin, "hide", new JSObject(), 1, 0);

            verify(splashScreenPlugin, never()).invoke(eq("hide"), any(PluginCall.class));
        });
    }

    // ---- injected scripts ------------------------------------------------------------------------

    @Test
    public void webViewStatsReporterScriptCapturesRuntimeAndRestartSignals() {
        final String script = CapacitorUpdaterPlugin.buildWebViewStatsReporterScript();
        assertTrue(script.contains("unhandledrejection"));
        assertTrue(script.contains("resource_error"));
        assertTrue(script.contains("securitypolicyviolation"));
        assertTrue(script.contains("webview_unclean_restart"));
        assertTrue(script.contains("webview_dom_content_loaded"));
        assertTrue(script.contains("reportWebViewError"));
    }

    // ---- JavaScript logging ----------------------------------------------------------------------

    /** {@code disableJSLogging} keeps native logs out of the WebView console (the logger never gets the bridge). */
    @Test
    public void disabledJavaScriptLoggingNeverForwardsLogsToTheWebView() throws Exception {
        for (final boolean enabled : new boolean[] { false, true }) {
            onMainThread((plugin, bridge) -> {
                when(bridge.getWebView()).thenReturn(mock(android.webkit.WebView.class));
                final Logger logger = mock(Logger.class);
                plugin.setLoggerForTesting(logger);
                final java.lang.reflect.Field jsLogging = CapacitorUpdaterPlugin.class.getDeclaredField("jsLoggingEnabled");
                jsLogging.setAccessible(true);
                jsLogging.setBoolean(plugin, enabled);
                final Method ensureBridgeSet = CapacitorUpdaterPlugin.class.getDeclaredMethod("ensureBridgeSet");
                ensureBridgeSet.setAccessible(true);

                assertEquals(enabled, ensureBridgeSet.invoke(plugin));
                verify(logger, times(enabled ? 1 : 0)).setBridge(bridge);
            });
        }
    }

    // ---- reflection safety -----------------------------------------------------------------------

    /** Capacitor reflects every plugin method: types missing on old Android versions must not appear in signatures. */
    @Test
    public void pluginMethodsDoNotExposeNewPlatformTypesToReflection() {
        final List<String> forbidden = List.of(ApplicationExitInfo.class.getName(), RenderProcessGoneDetail.class.getName());
        for (final Method method : CapacitorUpdaterPlugin.class.getDeclaredMethods()) {
            assertFalse(method.toString(), forbidden.contains(componentType(method.getReturnType()).getName()));
            for (final Class<?> parameterType : method.getParameterTypes()) {
                assertFalse(method.toString(), forbidden.contains(componentType(parameterType).getName()));
            }
        }
    }

    private static Class<?> componentType(final Class<?> type) {
        Class<?> current = type;
        while (current.isArray()) {
            current = current.getComponentType();
        }
        return current;
    }

    /**
     * Regression test for NoSuchMethodError on Android 8.0/8.1 (API 26/27): getLongVersionCode() is API 28, so the
     * plugin uses PackageInfoCompat, which falls back to the deprecated versionCode field.
     */
    @Test
    @SuppressWarnings("deprecation")
    public void getVersionCodeUsesPackageInfoCompat() throws Exception {
        final PackageInfo packageInfo = new PackageInfo();
        packageInfo.versionCode = 42;
        final Method getVersionCode = CapacitorUpdaterPlugin.class.getDeclaredMethod("getVersionCode", PackageInfo.class);
        getVersionCode.setAccessible(true);
        assertEquals("42", getVersionCode.invoke(null, packageInfo));
    }

    // ---- CapgoUpdater (engine host) ----------------------------------------------------------------

    @Test
    public void preferencesStoredWithLegacyTypesAreReadAsStrings() {
        final SharedPreferences prefs = mock(SharedPreferences.class);
        when(prefs.getString(eq("CapacitorUpdater.previewSession"), any())).thenThrow(new ClassCastException("Boolean"));
        when(prefs.getString(eq("CapacitorUpdater.lastReportedAppExitTimestamp"), any())).thenThrow(new ClassCastException("Long"));
        when(prefs.getString(eq("missing"), any())).thenReturn("fallback");
        final Map<String, Object> all = new HashMap<>();
        all.put("CapacitorUpdater.previewSession", Boolean.TRUE);
        all.put("CapacitorUpdater.lastReportedAppExitTimestamp", 1700000000000L);
        doReturn(all).when(prefs).getAll();

        assertEquals("true", CapgoUpdater.readPreference(prefs, "CapacitorUpdater.previewSession", null));
        assertEquals("1700000000000", CapgoUpdater.readPreference(prefs, "CapacitorUpdater.lastReportedAppExitTimestamp", null));
        assertEquals("fallback", CapgoUpdater.readPreference(prefs, "missing", "fallback"));
    }

    @Test
    public void tlsAuthTypeFollowsTheLeafKey() {
        assertEquals("ECDHE_ECDSA", CapgoEngineHost.authType(leafWithKey("EC")));
        assertEquals("ECDHE_RSA", CapgoEngineHost.authType(leafWithKey("RSA")));
        assertEquals("GENERIC", CapgoEngineHost.authType(leafWithKey("Ed25519")));
    }

    private static java.security.cert.X509Certificate leafWithKey(final String algorithm) {
        final java.security.PublicKey key = mock(java.security.PublicKey.class);
        when(key.getAlgorithm()).thenReturn(algorithm);
        final java.security.cert.X509Certificate leaf = mock(java.security.cert.X509Certificate.class);
        when(leaf.getPublicKey()).thenReturn(key);
        return leaf;
    }

    @Test
    public void preferencesKeepTheTypesEarlierVersionsRead() {
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        CapgoUpdater.putPreference(editor, "CapacitorUpdater.previewSession", "true");
        CapgoUpdater.putPreference(editor, "CapacitorUpdater.defaultChannelInstallMarkerCreated", "false");
        CapgoUpdater.putPreference(editor, "BACKGROUND_TIMESTAMP_KEY_CAPGO", "1700000000000");
        CapgoUpdater.putPreference(editor, "CapacitorUpdater.lastReportedAppExitTimestamp", "not-a-number");
        CapgoUpdater.putPreference(editor, "CapacitorUpdater.defaultChannel", "beta");
        verify(editor).putBoolean("CapacitorUpdater.previewSession", true);
        verify(editor).putBoolean("CapacitorUpdater.defaultChannelInstallMarkerCreated", false);
        verify(editor).putLong("BACKGROUND_TIMESTAMP_KEY_CAPGO", 1700000000000L);
        verify(editor).putString("CapacitorUpdater.lastReportedAppExitTimestamp", "not-a-number");
        verify(editor).putString("CapacitorUpdater.defaultChannel", "beta");
    }

    @Test
    public void backgroundRunnerLabelIsReadFromConfig() {
        assertEquals(
            "com.example.runner",
            CapgoUpdater.getBackgroundRunnerWorkConfigFromConfig(
                "{\"plugins\":{\"BackgroundRunner\":{\"label\":\"com.example.runner\",\"src\":\"runner.js\",\"autoStart\":true}}}"
            ).label
        );
        assertNull(CapgoUpdater.getBackgroundRunnerWorkConfigFromConfig("{\"plugins\":{\"CapacitorUpdater\":{\"autoUpdate\":true}}}"));
        assertNull(
            CapgoUpdater.getBackgroundRunnerWorkConfigFromConfig(
                "{\"plugins\":{\"BackgroundRunner\":{\"label\":\"  \",\"src\":\"runner.js\"}}}"
            )
        );
        assertNull(CapgoUpdater.getBackgroundRunnerWorkConfigFromConfig(""));
    }

    @Test
    public void backgroundRunnerScheduleFieldsAreParsed() {
        final CapgoUpdater.BackgroundRunnerWorkConfig parsed = CapgoUpdater.getBackgroundRunnerWorkConfigFromConfig(
            "{\"plugins\":{\"BackgroundRunner\":{\"label\":\"com.example.runner\",\"src\":\"runner.js\",\"event\":\"myEvent\",\"autoStart\":true,\"repeat\":true,\"interval\":15}}}"
        );
        assertNotNull(parsed);
        assertEquals("com.example.runner", parsed.label);
        assertEquals("runner.js", parsed.src);
        assertEquals("myEvent", parsed.event);
        assertTrue(parsed.autoStart);
        assertTrue(parsed.repeat);
        assertEquals(15, parsed.interval);
    }

    @Test
    public void installSourceMapsKnownStores() {
        assertEquals("google_play", CapgoUpdater.installSourceForInstallerPackage("com.android.vending"));
        assertEquals("amazon_appstore", CapgoUpdater.installSourceForInstallerPackage("com.amazon.venezia"));
        assertEquals("samsung_galaxy_store", CapgoUpdater.installSourceForInstallerPackage("com.sec.android.app.samsungapps"));
        assertEquals("huawei_appgallery", CapgoUpdater.installSourceForInstallerPackage("com.huawei.appmarket"));
        assertEquals("", CapgoUpdater.installSourceForInstallerPackage(null));
        assertEquals("", CapgoUpdater.installSourceForInstallerPackage(" "));
        assertEquals("", CapgoUpdater.installSourceForInstallerPackage("com.example.sideload"));
    }

    @Test
    public void updaterEventPayloadWrapsTypeAndData() {
        final com.getcapacitor.JSObject data = new com.getcapacitor.JSObject();
        data.put("percent", 42);
        final com.getcapacitor.JSObject wrapped = CapacitorUpdaterPlugin.updaterEventPayload("download", data);
        assertEquals("download", wrapped.getString("type"));
        assertEquals(42, wrapped.getJSObject("data").getInteger("percent").intValue());
        final com.getcapacitor.JSObject empty = CapacitorUpdaterPlugin.updaterEventPayload("appReloaded", null);
        assertEquals("appReloaded", empty.getString("type"));
        assertNotNull(empty.getJSObject("data"));
    }

    @Test
    public void pluginVersionMatchesPackageJson() throws Exception {
        final String pkg = new String(
            java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("../package.json")),
            java.nio.charset.StandardCharsets.UTF_8
        );
        final String expected = new org.json.JSONObject(pkg).getString("version");
        final String source = new String(
            java.nio.file.Files.readAllBytes(
                java.nio.file.Paths.get("src/main/java/ee/forgr/capacitor_updater/CapacitorUpdaterPlugin.java")
            ),
            java.nio.charset.StandardCharsets.UTF_8
        );
        final java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
            "private final String pluginVersion = \"([^\"]+)\";"
        ).matcher(source);
        assertTrue(matcher.find());
        assertEquals(expected, matcher.group(1));
    }
}
