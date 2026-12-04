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

        assertTrue(updater.setWebsiteNextBundle("webF000001", false, "app.a"));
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
    public void manualNextOfAWebsiteVersionIsNeverTreatedAsAWebsiteQueue() throws Exception {
        final CapgoUpdater updater = updater(new ConcurrentHashMap<>());
        bundle(updater, "webH000001", "web-hhhhhhhhhhhh", BundleStatus.PENDING, true);

        // Provenance, not the version prefix, identifies a Website Live queue.
        assertTrue(updater.setNextBundle("webH000001"));
        assertNull(updater.getQueuedWebsiteAppId("webH000001"));
        assertFalse(updater.clearQueuedWebsiteBundleExcept("webG000001"));
        assertFalse(updater.discardForeignWebsiteNextBundle("app.b"));
        assertEquals("webH000001", updater.getNextBundle().getId());

        // A manual next() of the same id also drops an earlier Website Live marker.
        assertTrue(updater.setWebsiteNextBundle("webH000001", false, "app.a"));
        assertEquals("app.a", updater.getQueuedWebsiteAppId("webH000001"));
        assertTrue(updater.setNextBundle("webH000001"));
        assertNull(updater.getQueuedWebsiteAppId("webH000001"));
        assertFalse(updater.clearQueuedWebsiteBundleExcept("webG000001"));
        assertEquals("webH000001", updater.getNextBundle().getId());
    }

    @Test
    public void manualStagingChecksTheQueuedBundleAndItsAppIdAtStagingTime() throws Exception {
        final CapgoUpdater updater = updater(new ConcurrentHashMap<>());
        bundle(updater, "webJ000001", "web-jjjjjjjjjjjj", BundleStatus.PENDING, true);
        bundle(updater, "manual0003", "1.2.5", BundleStatus.PENDING, true);
        final int[] staged = { 0 };

        assertTrue(updater.setWebsiteNextBundle("webJ000001", false, "app.a"));
        // setAppId("app.b") happened after the caller read the queue: reload() / reset() must not stage it.
        assertFalse(updater.stageQueuedBundle("webJ000001", "app.b", () -> ++staged[0] > 0));
        assertEquals(0, staged[0]);
        assertTrue(updater.stageQueuedBundle("webJ000001", "app.a", () -> ++staged[0] > 0));
        assertEquals(1, staged[0]);

        // A bundle that is no longer the queued one is never staged; a queue without provenance stages for any app.
        assertTrue(updater.setNextBundle("manual0003"));
        assertFalse(updater.stageQueuedBundle("webJ000001", "app.a", () -> ++staged[0] > 0));
        assertTrue(updater.stageQueuedBundle("manual0003", "app.b", () -> ++staged[0] > 0));
        assertEquals(2, staged[0]);
    }

    @Test
    public void websiteQueueIsBoundToTheAppIdThatAllowedIt() throws Exception {
        final CapgoUpdater updater = updater(new ConcurrentHashMap<>());
        bundle(updater, "webI000001", "web-iiiiiiiiiiii", BundleStatus.PENDING, true);

        assertTrue(updater.setWebsiteNextBundle("webI000001", false, "app.a"));
        // Same app ID: kept and installable.
        assertFalse(updater.discardForeignWebsiteNextBundle("app.a"));
        assertEquals("app.a", updater.getQueuedWebsiteAppId("webI000001"));
        assertTrue(updater.shouldStageClaimedBundle("webI000001", "app.a", "app.a"));
        assertFalse(updater.shouldStageClaimedBundle("webI000001", "app.a", "app.b"));

        // After setAppId("app.b") the queued crawl of app.a is discarded instead of installed.
        assertTrue(updater.discardForeignWebsiteNextBundle("app.b"));
        assertNull(updater.getNextBundle());
        // A claimed bundle that left the queue (discarded or dropped by the up-to-date path) is not staged.
        assertFalse(updater.shouldStageClaimedBundle("webI000001", "app.a", "app.a"));

        // An only-if-empty website queue does not replace a manual entry.
        bundle(updater, "manual0002", "1.2.4", BundleStatus.PENDING, true);
        assertTrue(updater.setNextBundle("manual0002"));
        assertFalse(updater.setWebsiteNextBundle("webI000001", true, "app.a"));
        assertEquals("manual0002", updater.getNextBundle().getId());
        assertTrue(updater.shouldStageClaimedBundle("manual0002", null, "app.b"));
        // A newer queue entry does not cancel a claimed install; the newer bundle installs afterwards.
        assertTrue(updater.shouldStageClaimedBundle("webI000001", "app.a", "app.a"));
        // A claim keeps its website provenance once a newer bundle took the queue slot: after setAppId("app.b") the
        // claimed app.a crawl is not staged.
        assertFalse(updater.shouldStageClaimedBundle("webI000001", "app.a", "app.b"));
    }

    @Test
    public void resetStateKeepsTheWebsiteProvenanceOfTheQueueItRestores() throws Exception {
        final CapgoUpdater updater = updater(new ConcurrentHashMap<>());
        bundle(updater, "webK000001", "web-kkkkkkkkkkkk", BundleStatus.PENDING, true);

        assertTrue(updater.setWebsiteNextBundle("webK000001", false, "app.a"));
        final CapgoUpdater.QueuedNextBundle queued = updater.getQueuedNextBundle();
        assertEquals("webK000001", queued.bundle.getId());
        assertEquals("app.a", queued.websiteAppId);
        final CapgoUpdater.ResetState websiteState = updater.captureResetState();
        assertEquals("app.a", websiteState.nextWebsiteAppId);

        // A manual queue of the same id captured during a reset is restored as manual, not as app.a's crawl.
        assertTrue(updater.setNextBundle("webK000001"));
        final CapgoUpdater.ResetState manualState = updater.captureResetState();
        assertNull(manualState.nextWebsiteAppId);
        updater.restoreResetStateRollbackTargets(websiteState);
        assertEquals("app.a", updater.getQueuedWebsiteAppId("webK000001"));
        updater.restoreResetStateRollbackTargets(manualState);
        assertNull(updater.getQueuedWebsiteAppId("webK000001"));
        assertNull(updater.getQueuedNextBundle().websiteAppId);

        // Clearing the queue clears its provenance too.
        assertTrue(updater.setWebsiteNextBundle("webK000001", false, "app.a"));
        updater.setNextBundle(null);
        assertNull(updater.getQueuedNextBundle().bundle);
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
