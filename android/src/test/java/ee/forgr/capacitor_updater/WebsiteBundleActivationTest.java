package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import android.content.SharedPreferences;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Website bundle re-arming and queue hygiene in {@link CapgoUpdater}, plus rollback page resolution. */
public class WebsiteBundleActivationTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private CapgoUpdater updater(final Map<String, String> store) throws Exception {
        final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
        updater.documentsDir = temporary.newFolder().toPath().toFile();
        updater.CAP_SERVER_PATH = "server-path";
        updater.prefs = mock(SharedPreferences.class);
        updater.editor = mock(SharedPreferences.Editor.class);
        when(updater.prefs.edit()).thenReturn(updater.editor);
        when(updater.prefs.contains(anyString())).thenAnswer((inv) -> store.containsKey(inv.getArgument(0)));
        when(updater.prefs.getString(anyString(), any())).thenAnswer((inv) -> store.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        when(updater.editor.putString(anyString(), anyString())).thenAnswer((inv) -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return updater.editor;
        });
        when(updater.editor.remove(anyString())).thenAnswer((inv) -> {
            store.remove(inv.getArgument(0));
            return updater.editor;
        });
        when(updater.editor.commit()).thenReturn(true);
        doReturn(null).when(updater).context();
        return updater;
    }

    private void bundle(final CapgoUpdater updater, final String id, final String version, final BundleStatus status, final boolean files)
        throws Exception {
        if (files) {
            final Path folder = updater.documentsDir.toPath().resolve("versions").resolve(id);
            Files.createDirectories(folder);
            Files.write(folder.resolve("index.html"), "site".getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(updater.saveBundleInfo(id, new BundleInfo(id, version, status, new Date(), "")));
    }

    @Test
    public void reArmsAnEligibleCachedWebsiteBundle() throws Exception {
        final CapgoUpdater updater = updater(new ConcurrentHashMap<>());
        bundle(updater, "webA000001", "web-aaaaaaaaaaaa", BundleStatus.SUCCESS, true);
        final BundleInfo activation = updater.markWebsiteBundlePending("webA000001");
        assertNotNull(activation);
        assertEquals(BundleStatus.PENDING, activation.getStatus());
        assertEquals(BundleStatus.PENDING, updater.getBundleInfo("webA000001").getStatus());
    }

    @Test
    public void neverReArmsADeletingFailedOrMissingBundle() throws Exception {
        final CapgoUpdater updater = updater(new ConcurrentHashMap<>());
        bundle(updater, "webB000001", "web-bbbbbbbbbbbb", BundleStatus.DELETING, true);
        bundle(updater, "webC000001", "web-cccccccccccc", BundleStatus.ERROR, true);
        bundle(updater, "webD000001", "web-dddddddddddd", BundleStatus.SUCCESS, false);
        assertNull(updater.markWebsiteBundlePending("webB000001"));
        assertEquals(BundleStatus.DELETING, updater.getBundleInfo("webB000001").getStatus());
        assertNull(updater.markWebsiteBundlePending("webC000001"));
        assertEquals(BundleStatus.ERROR, updater.getBundleInfo("webC000001").getStatus());
        assertNull(updater.markWebsiteBundlePending("webD000001"));
        assertEquals(BundleStatus.SUCCESS, updater.getBundleInfo("webD000001").getStatus());
        // A deleted bundle (metadata gone) is not restored as PENDING.
        assertNull(updater.markWebsiteBundlePending("webE000001"));
        assertFalse(updater.prefs.contains("webE000001_info"));
    }

    @Test
    public void clearsOnlyAnOutdatedQueuedWebsiteBundle() throws Exception {
        final CapgoUpdater updater = updater(new ConcurrentHashMap<>());
        bundle(updater, "webF000001", "web-ffffffffffff", BundleStatus.PENDING, true);
        bundle(updater, "manual0001", "1.2.3", BundleStatus.PENDING, true);

        assertTrue(updater.setNextBundle("webF000001"));
        // The running bundle itself stays queued.
        assertFalse(updater.clearQueuedWebsiteBundleExcept("webF000001"));
        assertEquals("webF000001", updater.getNextBundle().getId());
        assertTrue(updater.clearQueuedWebsiteBundleExcept("webG000001"));
        assertNull(updater.getNextBundle());

        assertTrue(updater.setNextBundle("manual0001"));
        assertFalse(updater.clearQueuedWebsiteBundleExcept("webG000001"));
        assertEquals("manual0001", updater.getNextBundle().getId());
    }

    @Test
    public void rollbackPagePathMustExistInTheTargetBundle() {
        final Set<String> files = Set.of("index.html", "new.html", "docs/index.html", "assets/app.js");
        assertTrue(CapacitorUpdaterPlugin.pagePathExists("/", files::contains));
        assertTrue(CapacitorUpdaterPlugin.pagePathExists("", files::contains));
        assertTrue(CapacitorUpdaterPlugin.pagePathExists("/new.html", files::contains));
        assertTrue(CapacitorUpdaterPlugin.pagePathExists("/docs", files::contains));
        assertTrue(CapacitorUpdaterPlugin.pagePathExists("/docs/", files::contains));
        assertFalse(CapacitorUpdaterPlugin.pagePathExists("/old.html", files::contains));
        assertFalse(CapacitorUpdaterPlugin.pagePathExists("/../new.html", files::contains));
    }
}
