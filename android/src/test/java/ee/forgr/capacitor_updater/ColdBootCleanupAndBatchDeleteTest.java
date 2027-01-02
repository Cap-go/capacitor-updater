package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.MockedStatic;

public class ColdBootCleanupAndBatchDeleteTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private static final class TrackingPrefsHarness {

        final CapgoUpdater updater;
        final Map<String, Object> store = new ConcurrentHashMap<>();
        final Map<String, Object> durable = new ConcurrentHashMap<>();
        final AtomicInteger getAllCalls = new AtomicInteger();
        final AtomicInteger commitCalls = new AtomicInteger();
        final AtomicBoolean failNextCommit = new AtomicBoolean(false);
        final AtomicBoolean swallowInterruptOnCommit = new AtomicBoolean(false);

        TrackingPrefsHarness(final File root) {
            this.updater = spy(new CapgoUpdater(mock(Logger.class)));
            this.updater.documentsDir = root;
            this.updater.CAP_SERVER_PATH = "server-path";
            this.updater.statsUrl = "";
            this.store.put("server-path", "public");
            this.durable.put("server-path", "public");

            final SharedPreferences prefs = mock(SharedPreferences.class);
            final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
            this.updater.prefs = prefs;
            this.updater.editor = editor;

            when(prefs.edit()).thenReturn(editor);
            when(prefs.getAll()).thenAnswer((inv) -> {
                this.getAllCalls.incrementAndGet();
                return new HashMap<>(this.store);
            });
            when(prefs.contains(anyString())).thenAnswer((inv) -> this.store.containsKey(inv.getArgument(0)));
            when(prefs.getString(anyString(), any())).thenAnswer((inv) -> {
                final Object v = this.store.get(inv.getArgument(0));
                return v instanceof String ? (String) v : inv.getArgument(1);
            });
            when(prefs.getBoolean(anyString(), anyBoolean())).thenAnswer((inv) -> {
                final Object v = this.store.get(inv.getArgument(0));
                return v instanceof Boolean ? (Boolean) v : inv.getArgument(1);
            });
            when(prefs.getInt(anyString(), anyInt())).thenAnswer((inv) -> {
                final Object v = this.store.get(inv.getArgument(0));
                return v instanceof Integer ? (Integer) v : inv.getArgument(1);
            });
            when(prefs.getLong(anyString(), anyLong())).thenAnswer((inv) -> {
                final Object v = this.store.get(inv.getArgument(0));
                return v instanceof Long ? (Long) v : inv.getArgument(1);
            });

            final Map<String, Object> pendingWrites = new ConcurrentHashMap<>();
            final Object removedSentinel = new Object();
            when(editor.putString(anyString(), any())).thenAnswer((inv) -> {
                final Object val = inv.getArgument(1);
                pendingWrites.put(inv.getArgument(0), val == null ? removedSentinel : val);
                return editor;
            });
            when(editor.putBoolean(anyString(), anyBoolean())).thenAnswer((inv) -> {
                pendingWrites.put(inv.getArgument(0), inv.getArgument(1));
                return editor;
            });
            when(editor.putInt(anyString(), anyInt())).thenAnswer((inv) -> {
                pendingWrites.put(inv.getArgument(0), inv.getArgument(1));
                return editor;
            });
            when(editor.putLong(anyString(), anyLong())).thenAnswer((inv) -> {
                pendingWrites.put(inv.getArgument(0), inv.getArgument(1));
                return editor;
            });
            when(editor.remove(anyString())).thenAnswer((inv) -> {
                pendingWrites.put(inv.getArgument(0), removedSentinel);
                return editor;
            });
            when(editor.commit()).thenAnswer((inv) -> {
                this.commitCalls.incrementAndGet();
                // Mirror AOSP SharedPreferencesImpl: apply writes to memory before reporting disk commit result.
                for (final Map.Entry<String, Object> e : pendingWrites.entrySet()) {
                    if (e.getValue() == removedSentinel) {
                        this.store.remove(e.getKey());
                    } else {
                        this.store.put(e.getKey(), e.getValue());
                    }
                }
                pendingWrites.clear();
                if (this.failNextCommit.getAndSet(false)) {
                    return false;
                }
                // Android SharedPreferences.commit() clears a pending interrupt and returns false.
                if (this.swallowInterruptOnCommit.get() && Thread.interrupted()) {
                    return false;
                }
                this.durable.clear();
                this.durable.putAll(this.store);
                return true;
            });

            doReturn(null).when(this.updater).context();
        }

        File createBundle(final String id, final String version, final BundleStatus status) throws IOException {
            final File dir = new File(this.updater.documentsDir, "versions/" + id);
            assertTrue(dir.mkdirs() || dir.isDirectory());
            Files.write(new File(dir, "index.html").toPath(), "<html>ok</html>".getBytes(StandardCharsets.UTF_8));
            final BundleInfo info = new BundleInfo(id, version, status, new Date(), "chk-" + id);
            this.store.put(id + "_info", info.toString());
            this.durable.put(id + "_info", info.toString());
            return dir;
        }
    }

    @Test
    public void keyHelpersMatchExactTenCharAlnumGrammar() {
        assertTrue(CapgoUpdater.isBundleInfoKey("Ab01234567_info"));
        assertFalse(CapgoUpdater.isBundleInfoKey(null));
        assertFalse(CapgoUpdater.isBundleInfoKey("short_info"));
        assertFalse(CapgoUpdater.isBundleInfoKey("toolong1234_info"));
        assertFalse(CapgoUpdater.isBundleInfoKey("Ab0123456-_info"));
        assertFalse(CapgoUpdater.isBundleInfoKey("Ab0123456é_info"));
        assertFalse(CapgoUpdater.isBundleInfoKey("Ab01234567_INFO"));
        assertFalse(CapgoUpdater.isBundleInfoKey("Ab01234567_info2"));

        assertTrue(CapgoUpdater.isZipDestKey("Ab01234567_zip_dest"));
        assertFalse(CapgoUpdater.isZipDestKey(null));
        assertFalse(CapgoUpdater.isZipDestKey("short_zip_dest"));
        assertFalse(CapgoUpdater.isZipDestKey("retry_Ab01234567_zip_dest"));
        assertFalse(CapgoUpdater.isZipDestKey("Ab0123456-_zip_dest"));
        assertFalse(CapgoUpdater.isZipDestKey("Ab0123456é_zip_dest"));
    }

    @Test
    public void sharedLaunchSnapshotMinimizesPrefsScansWhileUsingLiveAllowedIdsForOrphanSweep() throws Exception {
        final File root = temporary.newFolder();
        final TrackingPrefsHarness h = new TrackingPrefsHarness(root);
        h.createBundle("bnd0000001", "1.0.1", BundleStatus.SUCCESS);
        h.createBundle("bnd0000002", "1.0.2", BundleStatus.ERROR);
        h.createBundle("bnd0000003", "1.0.3", BundleStatus.DELETING);
        for (int i = 0; i < 200; i++) {
            h.store.put("unrelated_pref_" + i, "val_" + i);
        }

        h.getAllCalls.set(0);
        final CapgoUpdater.LaunchPrefsSnapshot snapshot = h.updater.captureLaunchPrefsSnapshot();
        final Set<String> drained = h.updater.drainPendingDeletes(snapshot);
        // Simulate bundles registered after snapshot capture (e.g. during drainPendingDeletes).
        final File lateDir = h.createBundle("bnd0000004", "1.0.4", BundleStatus.SUCCESS);
        h.createBundle("bnd0000005", "1.0.5", BundleStatus.DOWNLOADING);
        final String lateStagingName = CapgoUpdater.MANIFEST_STAGING_PREFIX + "bnd0000005";
        final File lateStagingDir = new File(root, lateStagingName);
        assertTrue(lateStagingDir.mkdirs() || lateStagingDir.isDirectory());
        h.store.put("bnd0000005_manifest_dest", lateStagingName);

        final File orphan = new File(root, CapgoUpdater.MANIFEST_STAGING_PREFIX + "bnd0000006");
        assertTrue(orphan.mkdir());
        final Set<String> allowed = h.updater.allowedBundleIdsForCleanup();
        h.updater.cleanupDownloadDirectories(allowed);
        h.updater.cleanupOrphanedManifestStagingFolders(null);
        h.updater.reconcileInterruptedDownloadsOnLaunch(snapshot, drained);

        assertEquals(
            "Launch cleanup with stats disabled must use 3 prefs.getAll() scans (shared snapshot + live allowedIds + live manifest staging sweep)",
            3,
            h.getAllCalls.get()
        );
        assertTrue(drained.contains("bnd0000003"));
        assertFalse("Drained bundle must not remain in allowedIds", allowed.contains("bnd0000003"));
        assertTrue(allowed.contains("bnd0000001"));
        assertTrue(allowed.contains("bnd0000002"));
        assertTrue("Bundle registered after snapshot must be protected by live allowedIds", allowed.contains("bnd0000004"));
        assertTrue("Bundle folder registered after snapshot must not be swept as orphan", lateDir.exists());
        assertFalse("The sweep must delete unregistered staging folders", orphan.exists());
        assertTrue("Manifest staging folder registered after snapshot must be protected by live sweep", lateStagingDir.exists());
        assertFalse(new File(root, "versions/bnd0000003").exists());
        assertFalse(h.store.containsKey("bnd0000003_info"));
    }

    @Test
    public void reconcileCleansCappedInterruptedErrorAndPreservesUncappedError() throws Exception {
        final File root = temporary.newFolder();
        final TrackingPrefsHarness h = new TrackingPrefsHarness(root);
        final File cappedDir = h.createBundle("cap0000001", "2.0.0", BundleStatus.ERROR);
        final File uncappedDir = h.createBundle("unc0000002", "2.0.1", BundleStatus.ERROR);
        final File ordinaryDir = h.createBundle("ord0000003", "2.0.2", BundleStatus.ERROR);

        h.updater.markInterruptedDownloadBundle("cap0000001");
        for (int i = 0; i < CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES; i++) {
            h.updater.incrementIncompleteDownloadRetryCount("2.0.0");
        }
        h.updater.markInterruptedDownloadBundle("unc0000002");
        h.updater.incrementIncompleteDownloadRetryCount("2.0.1");

        h.updater.reconcileInterruptedDownloadsOnLaunch();

        assertFalse("Capped interrupted ERROR bundle directory must be removed", cappedDir.exists());
        assertTrue("Uncapped interrupted ERROR bundle directory must be kept", uncappedDir.exists());
        assertTrue("Ordinary non-interrupted ERROR bundle directory must be kept", ordinaryDir.exists());
    }

    @Test
    public void reconcileKeepsCurrentCappedInterruptedErrorDirectory() throws Exception {
        final File root = temporary.newFolder();
        final TrackingPrefsHarness h = new TrackingPrefsHarness(root);
        final File currentDir = h.createBundle("cur0000001", "2.1.0", BundleStatus.ERROR);
        h.store.put("server-path", currentDir.getAbsolutePath());
        h.updater.markInterruptedDownloadBundle("cur0000001");
        for (int i = 0; i < CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES; i++) {
            h.updater.incrementIncompleteDownloadRetryCount("2.1.0");
        }

        h.updater.reconcileInterruptedDownloadsOnLaunch();

        assertTrue("Current capped interrupted ERROR bundle directory must be kept", currentDir.exists());

        // Recheck under deleteLock: even if the launch snapshot still names another current bundle,
        // cleanup must keep a directory that became current before the locked removal.
        h.store.put("server-path", "public");
        h.updater.reconcileInterruptedDownloadsOnLaunch();
        assertFalse("Capped interrupted ERROR directory is removed while it is not current", currentDir.exists());
        assertTrue(currentDir.mkdirs() || currentDir.isDirectory());
        Files.write(new File(currentDir, "index.html").toPath(), "<html>ok</html>".getBytes(StandardCharsets.UTF_8));
        h.store.put("server-path", currentDir.getAbsolutePath());
        h.updater.removeCappedInterruptedBundleFiles("cur0000001", "2.1.0");
        assertTrue("Locked cleanup must keep a bundle that became current after the snapshot", currentDir.exists());
    }

    @Test
    public void deleteObsoleteBundlesUsesTwoCommitsAndProtectsCurrentNextAndBuiltin() throws Exception {
        final File root = temporary.newFolder();
        final TrackingPrefsHarness h = new TrackingPrefsHarness(root);

        final File currentDir = h.createBundle("cur0000001", "1.0.0", BundleStatus.SUCCESS);
        final File nextDir = h.createBundle("nxt0000002", "1.0.1", BundleStatus.PENDING);
        h.store.put("server-path", new File(root, "versions/cur0000001").getAbsolutePath());
        h.store.put("nextVersion", "nxt0000002");

        final File unknownDir = new File(root, "versions/" + BundleInfo.VERSION_UNKNOWN);
        assertTrue(unknownDir.mkdirs() || unknownDir.isDirectory());

        final List<String> allIds = new ArrayList<>();
        allIds.add(BundleInfo.ID_BUILTIN);
        allIds.add(BundleInfo.VERSION_UNKNOWN);
        allIds.add("cur0000001");
        allIds.add("nxt0000002");
        for (int i = 0; i < 40; i++) {
            final String id = String.format(Locale.US, "obs%07d", i);
            h.createBundle(id, "0.9." + i, BundleStatus.SUCCESS);
            allIds.add(id);
        }
        h.store.put("obs0000000_failure_settlement", "pending");
        h.store.put("obs0000000_failure_settlement_count", 2);
        h.store.put("obs0000000_failure_settlement_detail", "download failed");

        h.commitCalls.set(0);
        final Set<String> deleted = h.updater.deleteObsoleteBundles(allIds);

        assertEquals(40, deleted.size());
        assertEquals("Batch deletion of 40 bundles must execute exactly 2 commits (admit + finalize)", 2, h.commitCalls.get());
        assertTrue("Current bundle must be preserved", currentDir.exists());
        assertTrue("Next bundle must be preserved", nextDir.exists());
        assertTrue("Unknown folder must not be admitted by batch delete", unknownDir.exists());
        assertFalse("unknown_info row must never be written", h.store.containsKey(BundleInfo.VERSION_UNKNOWN + "_info"));
        assertTrue(h.store.containsKey("cur0000001_info"));
        assertTrue(h.store.containsKey("nxt0000002_info"));
        assertFalse(h.store.containsKey("pendingDeleteIds"));
        for (int i = 0; i < 40; i++) {
            final String id = String.format(Locale.US, "obs%07d", i);
            assertFalse(new File(root, "versions/" + id).exists());
            assertFalse(h.store.containsKey(id + "_info"));
        }
        assertFalse(h.store.containsKey("obs0000000_failure_settlement"));
        assertFalse(h.store.containsKey("obs0000000_failure_settlement_count"));
        assertFalse("Batch finalization must clear the failure detail", h.store.containsKey("obs0000000_failure_settlement_detail"));
    }

    @Test
    public void batchDeletePreservesCrashRecoveryWhenOneDirectoryDeleteFails() throws Exception {
        final File root = temporary.newFolder();
        final TrackingPrefsHarness h = new TrackingPrefsHarness(root);

        final List<String> ids = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            final String id = String.format(Locale.US, "bat%07d", i);
            h.createBundle(id, "1.1." + i, BundleStatus.SUCCESS);
            ids.add(id);
        }
        final File failingDir = new File(root, "versions/bat0000003").getCanonicalFile();
        doThrow(new IOException("Simulated locked folder")).when(h.updater).deleteDirectory(eq(failingDir));

        h.commitCalls.set(0);
        final Set<String> deleted = h.updater.deleteObsoleteBundles(ids);

        assertEquals(5, deleted.size());
        assertFalse(deleted.contains("bat0000003"));
        assertEquals(2, h.commitCalls.get());
        assertTrue("Failed bundle folder must remain", failingDir.exists());
        assertEquals(BundleStatus.DELETING, h.updater.getBundleInfo("bat0000003").getStatus());
        assertEquals("bat0000003", h.store.get("pendingDeleteIds"));

        // On next launch, after the lock clears, drainPendingDeletes finishes the leftover cleanly.
        doCallRealMethod().when(h.updater).deleteDirectory(eq(failingDir));
        h.updater.drainPendingDeletes();
        assertFalse(failingDir.exists());
        assertFalse(h.store.containsKey("bat0000003_info"));
        assertFalse(h.store.containsKey("pendingDeleteIds"));
    }

    @Test
    public void batchDeleteIsolatesRuntimeExceptionPerBundleWithoutAbortingRestOfBatch() throws Exception {
        final File root = temporary.newFolder();
        final TrackingPrefsHarness h = new TrackingPrefsHarness(root);

        final List<String> ids = Arrays.asList("rtx0000001", "rtx0000002", "rtx0000003");
        for (int i = 0; i < ids.size(); i++) {
            h.createBundle(ids.get(i), "1.2." + i, BundleStatus.SUCCESS);
        }
        final File middleDir = new File(root, "versions/rtx0000002").getCanonicalFile();
        doThrow(new SecurityException("Simulated denied access")).when(h.updater).deleteDirectory(eq(middleDir));

        h.commitCalls.set(0);
        final Set<String> deleted = h.updater.deleteObsoleteBundles(ids);

        assertEquals(new HashSet<>(Arrays.asList("rtx0000001", "rtx0000003")), deleted);
        assertEquals(2, h.commitCalls.get());
        assertFalse(new File(root, "versions/rtx0000001").exists());
        assertFalse(new File(root, "versions/rtx0000003").exists());
        assertFalse(h.store.containsKey("rtx0000001_info"));
        assertFalse(h.store.containsKey("rtx0000003_info"));
        assertTrue("Failing middle bundle folder must remain", middleDir.exists());
        assertEquals(BundleStatus.DELETING, h.updater.getBundleInfo("rtx0000002").getStatus());
        assertEquals("rtx0000002", h.store.get("pendingDeleteIds"));

        // Retry after the transient permission issue clears.
        doCallRealMethod().when(h.updater).deleteDirectory(eq(middleDir));
        h.updater.drainPendingDeletes();
        assertFalse(middleDir.exists());
        assertFalse(h.store.containsKey("rtx0000002_info"));
        assertFalse(h.store.containsKey("pendingDeleteIds"));
    }

    @Test
    public void batchDeleteAbortsBeforeDiskTouchWhenAdmissionCommitFails() throws Exception {
        final File root = temporary.newFolder();
        final TrackingPrefsHarness h = new TrackingPrefsHarness(root);
        final File dirA = h.createBundle("adm0000001", "1.0.0", BundleStatus.SUCCESS);
        final File dirB = h.createBundle("adm0000002", "1.0.1", BundleStatus.SUCCESS);

        h.failNextCommit.set(true);
        final Set<String> deleted = h.updater.deleteObsoleteBundles(Arrays.asList("adm0000001", "adm0000002"));

        assertTrue(deleted.isEmpty());
        verify(h.updater, never()).deleteDirectory(any(File.class));
        assertTrue(dirA.exists());
        assertTrue(dirB.exists());
        assertEquals(BundleStatus.DELETING, h.updater.getBundleInfo("adm0000001").getStatus());
        assertEquals("adm0000001,adm0000002", h.store.get("pendingDeleteIds"));
        assertFalse("Failed admission commit must leave durable prefs unchanged", h.durable.containsKey("pendingDeleteIds"));
        assertEquals(BundleStatus.SUCCESS, BundleInfo.fromJSON((String) h.durable.get("adm0000001_info")).getStatus());

        // The failed admission commit must be tracked so a later identical save retries the disk write.
        h.commitCalls.set(0);
        final BundleInfo same = h.updater.getBundleInfo("adm0000001");
        assertTrue(h.updater.saveBundleInfo("adm0000001", same));
        assertEquals("Identical save after a failed batch commit must repair disk", 1, h.commitCalls.get());
    }

    @Test
    public void drainPendingDeletesHonorsPerBundleCancellationPolicyInBatch() throws Exception {
        final File root = temporary.newFolder();
        final TrackingPrefsHarness h = new TrackingPrefsHarness(root);
        final File cancelDir = h.createBundle("can0000001", "3.0.0", BundleStatus.DELETING);
        final File keepDir = h.createBundle("kep0000002", "3.0.1", BundleStatus.DELETING);
        h.store.put("pendingDeleteIds", "can0000001,kep0000002");
        h.store.put("pendingDeleteNoCancelIds", "kep0000002");

        final Context ctx = mock(Context.class);
        doReturn(ctx).when(h.updater).context();

        h.commitCalls.set(0);
        try (MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class)) {
            downloads.when(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(ctx, "can0000001", "3.0.0")).thenReturn(true);
            h.updater.drainPendingDeletes();
            downloads.verify(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(ctx, "can0000001", "3.0.0"), times(1));
            downloads.verify(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(eq(ctx), eq("kep0000002"), anyString()), never());
        }

        assertEquals(2, h.commitCalls.get());
        assertFalse(cancelDir.exists());
        assertFalse(keepDir.exists());
        assertFalse(h.store.containsKey("pendingDeleteIds"));
        assertFalse(h.store.containsKey("pendingDeleteNoCancelIds"));
    }

    @Test
    public void rawListReusesDecodedCacheForUnchangedSnapshotRows() throws Exception {
        final File root = temporary.newFolder();
        final TrackingPrefsHarness h = new TrackingPrefsHarness(root);
        h.createBundle("raw0000001", "3.1.4", BundleStatus.SUCCESS);

        final BundleInfo first = h.updater.getBundleInfo("raw0000001");
        BundleInfo listed = null;
        for (final BundleInfo info : h.updater.list(true)) {
            if ("raw0000001".equals(info.getId())) {
                listed = info;
                break;
            }
        }
        assertNotNull(listed);
        assertEquals("3.1.4", listed.getVersionName());
        assertSame("Raw list must reuse the decoded cache for an unchanged prefs row", first, listed);
    }

    @Test
    public void batchDeletePreservesInterruptPresentBeforeFinalizeCommit() throws Exception {
        final File root = temporary.newFolder();
        final TrackingPrefsHarness h = new TrackingPrefsHarness(root);
        final File firstDir = h.createBundle("int0000001", "1.0.0", BundleStatus.SUCCESS);
        final File secondDir = h.createBundle("int0000002", "1.0.1", BundleStatus.SUCCESS);
        h.swallowInterruptOnCommit.set(true);

        final AtomicInteger directoryDeletes = new AtomicInteger();
        doAnswer((inv) -> {
            inv.callRealMethod();
            if (directoryDeletes.incrementAndGet() == 1) {
                Thread.currentThread().interrupt();
            }
            return null;
        })
            .when(h.updater)
            .deleteDirectory(any(File.class));

        try {
            final Set<String> deleted = h.updater.deleteObsoleteBundles(Arrays.asList("int0000001", "int0000002"));
            assertEquals(Set.of("int0000001"), deleted);
            assertTrue(
                "Interrupt raised during disk delete must be restored after the finalize commit",
                Thread.currentThread().isInterrupted()
            );
            assertFalse(firstDir.exists());
            assertTrue(secondDir.exists());
            assertEquals("int0000002", h.store.get("pendingDeleteIds"));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void batchDeleteKeepsDurablePendingStateWhenFinalizeCommitFails() throws Exception {
        final File root = temporary.newFolder();
        final TrackingPrefsHarness h = new TrackingPrefsHarness(root);
        final File dir = h.createBundle("fin0000001", "1.0.0", BundleStatus.SUCCESS);

        doAnswer((inv) -> {
            inv.callRealMethod();
            h.failNextCommit.set(true);
            return null;
        })
            .when(h.updater)
            .deleteDirectory(any(File.class));

        final Set<String> deleted = h.updater.deleteObsoleteBundles(Arrays.asList("fin0000001"));

        assertTrue(deleted.isEmpty());
        assertFalse(dir.exists());
        assertEquals("fin0000001", h.durable.get("pendingDeleteIds"));
        assertEquals(BundleStatus.DELETING, BundleInfo.fromJSON((String) h.durable.get("fin0000001_info")).getStatus());
    }
}
