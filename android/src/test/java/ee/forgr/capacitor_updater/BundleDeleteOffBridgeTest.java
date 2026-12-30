package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

/** delete() removes files off Capacitor's bridge thread; calls that depend on stored bundles keep their order. */
public class BundleDeleteOffBridgeTest {

    private static final String A = "bundleA001";
    private static final String B = "bundleB002";

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    // Capacitor runs every plugin's methods on one thread.
    private final ExecutorService bridge = Executors.newSingleThreadExecutor();
    private final Map<String, String> store = new ConcurrentHashMap<>();
    private final CountDownLatch removalStarted = new CountDownLatch(1);
    private final CountDownLatch releaseRemoval = new CountDownLatch(1);
    private Path versions;
    private CapgoUpdater updater;
    private CapacitorUpdaterPlugin plugin;
    private MockedStatic<Looper> loopers;
    private MockedConstruction<Handler> handlers;

    @Before
    public void setUp() throws Exception {
        loopers = mockStatic(Looper.class);
        loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
        handlers = mockConstruction(Handler.class);
        versions = temporary.getRoot().toPath().resolve("versions");
        updater = updater();
        bundle(A);
        bundle(B);
        plugin = new CapacitorUpdaterPlugin() {
            @Override
            public androidx.appcompat.app.AppCompatActivity getActivity() {
                return null;
            }
        };
        plugin.implementation = updater;
        plugin.setLoggerForTesting(mock(Logger.class));
        // Hold the first removal on disk until the test releases it.
        doAnswer((inv) -> {
            removalStarted.countDown();
            assertTrue(releaseRemoval.await(20, TimeUnit.SECONDS));
            return inv.callRealMethod();
        })
            .when(updater)
            .deleteDirectory(any(File.class));
    }

    @After
    public void tearDown() {
        releaseRemoval.countDown();
        bridge.shutdownNow();
        handlers.close();
        loopers.close();
    }

    private CapgoUpdater updater() throws Exception {
        final CapgoUpdater created = spy(new CapgoUpdater(mock(Logger.class)));
        created.documentsDir = temporary.getRoot();
        created.CAP_SERVER_PATH = "server-path";
        created.prefs = mock(SharedPreferences.class);
        created.editor = mock(SharedPreferences.Editor.class);
        when(created.prefs.edit()).thenReturn(created.editor);
        when(created.prefs.contains(anyString())).thenAnswer((inv) -> store.containsKey(inv.<String>getArgument(0)));
        when(created.prefs.getString(anyString(), any())).thenAnswer((inv) ->
            store.getOrDefault(inv.<String>getArgument(0), inv.getArgument(1))
        );
        when(created.prefs.getAll()).thenAnswer((inv) -> Map.copyOf(store));
        when(created.editor.putString(anyString(), anyString())).thenAnswer((inv) -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return created.editor;
        });
        when(created.editor.remove(anyString())).thenAnswer((inv) -> {
            store.remove(inv.<String>getArgument(0));
            return created.editor;
        });
        when(created.editor.commit()).thenReturn(true);
        doReturn(null).when(created).context();
        doNothing().when(created).sendStats(anyString(), anyString());
        return created;
    }

    private void bundle(final String id) throws Exception {
        Files.createDirectories(versions.resolve(id).resolve("assets"));
        Files.write(versions.resolve(id).resolve("index.html"), new byte[] { 1 });
        Files.write(versions.resolve(id).resolve("assets").resolve("app.js"), new byte[] { 1 });
        assertTrue(updater.saveBundleInfo(id, new BundleInfo(id, "2.0.0", BundleStatus.PENDING, new Date(), "")));
    }

    private static final class Answer {

        final JSObject data;
        final String error;

        Answer(final JSObject data, final String error) {
            this.data = data;
            this.error = error;
        }
    }

    /** Posts a plugin call to the bridge thread like Capacitor does, without waiting for its answer. */
    private CompletableFuture<Answer> post(final Consumer<PluginCall> method, final String id) {
        final CompletableFuture<Answer> answer = new CompletableFuture<>();
        final PluginCall call = new PluginCall(null, "CapacitorUpdater", "1", "test", new JSObject()) {
            @Override
            public String getString(final String name) {
                return "id".equals(name) ? id : null;
            }

            @Override
            public Boolean getBoolean(final String name, final Boolean defaultValue) {
                return defaultValue;
            }

            @Override
            public void resolve() {
                answer.complete(new Answer(null, null));
            }

            @Override
            public void resolve(final JSObject data) {
                answer.complete(new Answer(data, null));
            }

            @Override
            public void reject(final String message, final String code, final Exception exception, final JSObject data) {
                answer.complete(new Answer(null, message));
            }

            @Override
            public void reject(final String message) {
                answer.complete(new Answer(null, message));
            }

            @Override
            public void reject(final String message, final Exception exception) {
                answer.complete(new Answer(null, message));
            }
        };
        bridge.execute(() -> method.accept(call));
        return answer;
    }

    private static Answer get(final CompletableFuture<Answer> answer) throws Exception {
        return answer.get(20, TimeUnit.SECONDS);
    }

    @Test
    public void otherPluginCallsDoNotWaitForTheRemoval() throws Exception {
        final CompletableFuture<Answer> deleted = post(plugin::delete, A);
        assertTrue(removalStarted.await(20, TimeUnit.SECONDS));

        // Any other plugin's call, then a call of this plugin that does not depend on the deleted bundle.
        bridge.submit(() -> {}).get(20, TimeUnit.SECONDS);
        assertNull(get(post(plugin::current, null)).error);
        assertFalse("delete() answers only once the files are gone", deleted.isDone());

        releaseRemoval.countDown();
        assertNull(get(deleted).error);
        assertFalse(Files.exists(versions.resolve(A)));
    }

    @Test
    public void unawaitedDeleteKeepsTheResultsOfTheCallsBehindIt() throws Exception {
        final CompletableFuture<Answer> deleted = post(plugin::delete, A);
        final CompletableFuture<Answer> nextDeleted = post(plugin::next, A);
        final CompletableFuture<Answer> listed = post(plugin::list, null);
        final CompletableFuture<Answer> deletedAgain = post(plugin::delete, A);
        final CompletableFuture<Answer> nextOther = post(plugin::next, B);
        final CompletableFuture<Answer> deletedNext = post(plugin::delete, B);
        assertTrue(removalStarted.await(20, TimeUnit.SECONDS));
        releaseRemoval.countDown();

        assertNull(get(deleted).error);
        assertEquals("Set next id failed. Bundle " + A + " does not exist.", get(nextDeleted).error);
        final JSONArray bundles = get(listed).data.getJSONArray("bundles");
        assertEquals(1, bundles.length());
        assertEquals(B, bundles.getJSONObject(0).getString("id"));
        final String refused = " does not exist or it cannot be deleted (perhaps it is the 'next' bundle)";
        assertEquals("Delete failed, id " + A + refused, get(deletedAgain).error);
        assertNull(get(nextOther).error);
        assertEquals("Delete failed, id " + B + refused, get(deletedNext).error);
        assertEquals(B, updater.getNextBundle().getId());
    }

    @Test
    public void removalCutShortRejectsAndResumesInTheNextProcess() throws Exception {
        doAnswer((inv) -> {
            // Some files are gone when the removal stops, as after a kill.
            Files.delete(versions.resolve(A).resolve("index.html"));
            throw new IOException("stopped");
        })
            .when(updater)
            .deleteDirectory(any(File.class));

        final CompletableFuture<Answer> deleted = post(plugin::delete, A);
        final CompletableFuture<Answer> next = post(plugin::next, A);
        assertEquals(
            "Delete failed, id " + A + " does not exist or it cannot be deleted (perhaps it is the 'next' bundle)",
            get(deleted).error
        );
        assertNotNull("A half-removed bundle must not be installable", get(next).error);
        assertEquals(BundleStatus.DELETING, updater.getBundleInfo(A).getStatus());

        final CapgoUpdater relaunched = updater();
        relaunched.drainPendingDeletes();
        assertFalse(Files.exists(versions.resolve(A)));
        assertFalse(store.containsKey(A + "_info"));
        assertTrue(Files.exists(versions.resolve(B)));
    }

    @Test
    public void bundleIsMarkedBeforeItsFilesAreTouched() throws Exception {
        post(plugin::delete, A);
        assertTrue(removalStarted.await(20, TimeUnit.SECONDS));
        // What a kill at this point leaves behind for the next launch to resume.
        assertEquals(BundleStatus.DELETING, updater.getBundleInfo(A).getStatus());
        assertTrue(store.values().contains(A));
    }

    @Test
    public void idOutsideTheBundleFolderIsStillRejected() throws Exception {
        releaseRemoval.countDown();
        final Path outside = Files.createDirectories(temporary.getRoot().toPath().resolve("outside"));
        assertNotNull(get(post(plugin::delete, "../outside")).error);
        assertTrue(Files.exists(outside));
        verify(updater, never()).deleteDirectory(any(File.class));
    }
}
