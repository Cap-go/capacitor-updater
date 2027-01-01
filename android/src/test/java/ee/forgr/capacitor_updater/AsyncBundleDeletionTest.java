package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class AsyncBundleDeletionTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @After
    public void tearDown() {
        CapgoUpdater.asyncDeleteRenameOverrideForTesting = null;
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = null;
        CapgoUpdater.asyncDeleteDrainEnteredHookForTesting = null;
        CapgoUpdater.drainPendingBundleDeletions(10_000L);
    }

    private CapgoUpdater makeUpdater(final File documentsDir, final File cacheDir, final Map<String, String> store) {
        final CapgoUpdater updater = spy(new CapgoUpdater(mock(Logger.class)));
        updater.documentsDir = documentsDir;
        updater.CAP_SERVER_PATH = "serverBasePath";
        updater.prefs = mock(SharedPreferences.class);
        updater.editor = mock(SharedPreferences.Editor.class);
        when(updater.prefs.edit()).thenReturn(updater.editor);
        when(updater.prefs.contains(anyString())).thenAnswer((inv) -> store.containsKey(inv.getArgument(0)));
        when(updater.prefs.getString(anyString(), any())).thenAnswer((inv) -> store.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        when(updater.prefs.getAll()).thenAnswer((inv) -> Collections.unmodifiableMap(new ConcurrentHashMap<>(store)));
        when(updater.editor.putString(anyString(), anyString())).thenAnswer((inv) -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return updater.editor;
        });
        when(updater.editor.remove(anyString())).thenAnswer((inv) -> {
            store.remove(inv.getArgument(0));
            return updater.editor;
        });
        when(updater.editor.commit()).thenReturn(true);

        if (cacheDir != null) {
            final Context ctx = mock(Context.class);
            when(ctx.getCacheDir()).thenReturn(cacheDir);
            doReturn(ctx).when(updater).context();
        } else {
            doReturn(null).when(updater).context();
        }
        return updater;
    }

    private File populateBundle(final CapgoUpdater updater, final String id, final int fileCount) throws Exception {
        final File folder = new File(new File(updater.documentsDir, "versions"), id);
        final File assets = new File(folder, "assets");
        assertTrue(assets.mkdirs());
        Files.write(new File(folder, "index.html").toPath(), "<html>bundle</html>".getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < fileCount; i++) {
            Files.write(new File(assets, "chunk_" + i + ".js").toPath(), ("var x=" + i + ";").getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(updater.saveBundleInfo(id, new BundleInfo(id, "1.0." + fileCount, BundleStatus.PENDING, new Date(), "")));
        return folder;
    }

    @Test
    public void deleteReturnsImmediatelyAfterRenameWhileBackgroundUnlinks() throws Exception {
        final File docs = temporary.newFolder("docs");
        final Map<String, String> store = new ConcurrentHashMap<>();
        final CapgoUpdater updater = makeUpdater(docs, null, store);
        final String id = "bundleA001";
        final File bundleDir = populateBundle(updater, id, 40);

        final CountDownLatch unlinkStarted = new CountDownLatch(1);
        final CountDownLatch allowUnlink = new CountDownLatch(1);
        final AtomicReference<File> trashRef = new AtomicReference<>();

        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = (trashDir) -> {
            trashRef.set(trashDir);
            unlinkStarted.countDown();
            try {
                assertTrue(allowUnlink.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        try {
            assertTrue(updater.delete(id, true, false));
            // Target path and registry are gone immediately before background unlink runs.
            assertFalse("Target bundle path must be absent immediately", bundleDir.exists());
            assertFalse("Bundle info must be removed from prefs immediately", store.containsKey(id + "_info"));
            assertNull("Bundle must not be found by version name immediately", updater.getBundleInfoByName("1.0.40"));
            assertFalse(
                "Bundle must not appear in list(false)",
                updater
                    .list(false)
                    .stream()
                    .anyMatch((b) -> id.equals(b.getId()))
            );
            assertFalse(
                "Bundle must not appear in list(true)",
                updater
                    .list(true)
                    .stream()
                    .anyMatch((b) -> id.equals(b.getId()))
            );
            assertTrue("Background deletion must be pending", CapgoUpdater.hasPendingBundleDeletions());

            assertTrue("Background worker should reach unlink hook", unlinkStarted.await(5, TimeUnit.SECONDS));
            final File trashDir = trashRef.get();
            assertNotNull(trashDir);
            assertTrue("Renamed trash folder must be UUID-named", CapgoUpdater.isUpdaterTrashFolderName(trashDir.getName()));
            assertEquals(new File(docs, CapgoUpdater.TRASH_DIRECTORY_NAME).getCanonicalFile(), trashDir.getParentFile().getCanonicalFile());
            assertTrue("Trash folder must still hold files while hook is paused", new File(trashDir, "index.html").exists());
            assertTrue("In-flight trash must be tracked", CapgoUpdater.isTrashPathInFlight(trashDir));
            // Trash directory must never appear in list().
            for (BundleInfo listed : updater.list(false)) {
                assertFalse("list() must never expose trash folders", listed.getId().equals(CapgoUpdater.TRASH_DIRECTORY_NAME));
            }
        } finally {
            allowUnlink.countDown();
        }

        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
        assertFalse(CapgoUpdater.hasPendingBundleDeletions());
        assertFalse("Trash folder must be completely unlinked after drain", trashRef.get().exists());
        assertFalse(CapgoUpdater.isTrashPathInFlight(trashRef.get()));
    }

    @Test
    public void cleanupDeltaCacheRenamesAsideAndAllowsImmediateRecreate() throws Exception {
        final File docs = temporary.newFolder("docs-cache");
        final File cache = temporary.newFolder("cache");
        final File deltaCache = new File(cache, "capgo_downloads");
        assertTrue(deltaCache.mkdirs());
        for (int i = 0; i < 25; i++) {
            Files.write(new File(deltaCache, "hash_" + i + "_asset.js").toPath(), "cached".getBytes(StandardCharsets.UTF_8));
        }

        final CapgoUpdater updater = makeUpdater(docs, cache, new ConcurrentHashMap<>());
        final CountDownLatch unlinkStarted = new CountDownLatch(1);
        final CountDownLatch allowUnlink = new CountDownLatch(1);
        final AtomicReference<File> trashRef = new AtomicReference<>();

        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = (trashDir) -> {
            trashRef.set(trashDir);
            unlinkStarted.countDown();
            try {
                assertTrue(allowUnlink.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        try {
            updater.cleanupDeltaCache();
            assertFalse("capgo_downloads must be gone immediately", deltaCache.exists());
            assertTrue(unlinkStarted.await(5, TimeUnit.SECONDS));
            assertEquals(
                new File(cache, CapgoUpdater.TRASH_DIRECTORY_NAME).getCanonicalFile(),
                trashRef.get().getParentFile().getCanonicalFile()
            );
            assertTrue(trashRef.get().exists());

            // A new download recreating capgo_downloads must not collide with background unlink.
            assertTrue(deltaCache.mkdirs());
            final File freshFile = new File(deltaCache, "fresh.js");
            Files.write(freshFile.toPath(), "new-data".getBytes(StandardCharsets.UTF_8));
            allowUnlink.countDown();

            assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
            assertFalse("Old cache trash must be removed", trashRef.get().exists());
            assertTrue("Newly recreated cache file must remain intact", freshFile.exists());
        } finally {
            allowUnlink.countDown();
        }
    }

    @Test
    public void startupSweepRemovesOrphanedTrashAndSkipsInFlightTrash() throws Exception {
        final File docs = temporary.newFolder("docs-sweep");
        final File cache = temporary.newFolder("cache-sweep");
        final CapgoUpdater updater = makeUpdater(docs, cache, new ConcurrentHashMap<>());
        final String id = "bundleB002";
        populateBundle(updater, id, 10);

        // Simulate orphaned trash folders left behind by a previous process kill/OOM.
        final File orphanedBundleTrash = new File(CapgoUpdater.ownedTrashRoot(docs, true), java.util.UUID.randomUUID().toString());
        final File orphanedCacheTrash = new File(CapgoUpdater.ownedTrashRoot(cache, true), java.util.UUID.randomUUID().toString());
        // App-owned neighbors outside the dedicated trash directory must survive, even when same-shaped.
        final File appOwnedNeighbor = new File(docs, "capgo_trash_" + java.util.UUID.randomUUID());
        final File appOwnedUuidNeighbor = new File(docs, java.util.UUID.randomUUID().toString());
        assertTrue(appOwnedNeighbor.mkdirs());
        assertTrue(appOwnedUuidNeighbor.mkdirs());
        assertTrue(orphanedBundleTrash.mkdirs());
        assertTrue(orphanedCacheTrash.mkdirs());
        Files.write(new File(orphanedBundleTrash, "stale.js").toPath(), "stale".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(orphanedCacheTrash, "stale.js").toPath(), "stale".getBytes(StandardCharsets.UTF_8));

        final CountDownLatch unlinkStarted = new CountDownLatch(1);
        final CountDownLatch allowUnlink = new CountDownLatch(1);
        final AtomicReference<File> inFlightTrash = new AtomicReference<>();

        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = (trashDir) -> {
            inFlightTrash.set(trashDir);
            unlinkStarted.countDown();
            try {
                assertTrue(allowUnlink.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        try {
            assertTrue(updater.delete(id, true, false));
            assertTrue(unlinkStarted.await(5, TimeUnit.SECONDS));
            assertNotNull(inFlightTrash.get());
            assertTrue(inFlightTrash.get().exists());

            // Concurrent startup sweep must remove orphans but skip the in-flight trash folder.
            updater.cleanupOrphanedTempFolders(null);
            assertFalse("Orphaned bundle trash must be swept on startup", orphanedBundleTrash.exists());
            assertFalse("Orphaned cache trash must be swept on startup", orphanedCacheTrash.exists());
            assertTrue("App-owned prefix neighbor must survive the sweep", appOwnedNeighbor.exists());
            assertTrue("App-owned UUID neighbor must survive the sweep", appOwnedUuidNeighbor.exists());
            assertTrue("In-flight trash folder must be skipped by concurrent sweep", inFlightTrash.get().exists());
        } finally {
            allowUnlink.countDown();
        }

        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
        assertFalse("In-flight trash folder must be deleted once background worker finishes", inFlightTrash.get().exists());
    }

    @Test
    public void renameFailureFallsBackToSynchronousDelete() throws Exception {
        final File docs = temporary.newFolder("docs-fallback");
        final File cache = temporary.newFolder("cache-fallback");
        final Map<String, String> store = new ConcurrentHashMap<>();
        final CapgoUpdater updater = makeUpdater(docs, cache, store);
        final String id = "bundleC003";
        final File bundleDir = populateBundle(updater, id, 15);
        final File deltaCache = new File(cache, "capgo_downloads");
        assertTrue(deltaCache.mkdirs());
        Files.write(new File(deltaCache, "item.js").toPath(), "x".getBytes(StandardCharsets.UTF_8));

        final AtomicInteger renameAttempts = new AtomicInteger();
        CapgoUpdater.asyncDeleteRenameOverrideForTesting = (src, dst) -> {
            renameAttempts.incrementAndGet();
            return false; // Simulate EXDEV / rename failure
        };

        assertTrue(updater.delete(id, true, false));
        assertFalse("Bundle must be deleted synchronously on rename fallback", bundleDir.exists());
        assertFalse("Bundle info must be removed from prefs on fallback", store.containsKey(id + "_info"));
        assertFalse(CapgoUpdater.hasPendingBundleDeletions());

        updater.cleanupDeltaCache();
        assertFalse("Delta cache must be deleted synchronously on rename fallback", deltaCache.exists());
        assertFalse(CapgoUpdater.hasPendingBundleDeletions());
        assertEquals(2, renameAttempts.get());

        // Zero leftover trash directories.
        final File[] docsEntries = new File(docs, CapgoUpdater.TRASH_DIRECTORY_NAME).listFiles(
            (dir, name) -> !name.equals(CapgoUpdater.TRASH_OWNER_MARKER_NAME)
        );
        assertTrue(docsEntries == null || docsEntries.length == 0);
        final File[] cacheEntries = new File(cache, CapgoUpdater.TRASH_DIRECTORY_NAME).listFiles(
            (dir, name) -> !name.equals(CapgoUpdater.TRASH_OWNER_MARKER_NAME)
        );
        assertTrue(cacheEntries == null || cacheEntries.length == 0);
    }

    @Test
    public void lowDiskSpaceCheckDrainsPendingDeletionsBeforeFailing() throws Exception {
        final File docs = temporary.newFolder("docs-lowdisk");
        final AtomicBoolean freed = new AtomicBoolean(false);
        final File spyDocs = spy(docs);
        doAnswer((inv) -> freed.get() ? DownloadService.MIN_ZIP_FREE_BYTES * 2 : DownloadService.MIN_ZIP_FREE_BYTES / 4)
            .when(spyDocs)
            .getUsableSpace();

        final CapgoUpdater updater = makeUpdater(spyDocs, null, new ConcurrentHashMap<>());
        final String id = "bundleD004";
        populateBundle(updater, id, 10);

        final CountDownLatch unlinkStarted = new CountDownLatch(1);
        final CountDownLatch allowUnlink = new CountDownLatch(1);
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = (trashDir) -> {
            unlinkStarted.countDown();
            try {
                assertTrue(allowUnlink.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            freed.set(true);
        };

        try {
            assertTrue(updater.delete(id, true, false));
            assertTrue(unlinkStarted.await(5, TimeUnit.SECONDS));
            assertTrue(CapgoUpdater.hasPendingBundleDeletions());

            // Drain with tiny timeout while blocked returns false cleanly.
            assertFalse(CapgoUpdater.drainPendingBundleDeletions(20L));

            final CountDownLatch drainEntered = new CountDownLatch(1);
            CapgoUpdater.asyncDeleteDrainEnteredHookForTesting = drainEntered::countDown;
            final Thread releaser = new Thread(() -> {
                try {
                    drainEntered.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                allowUnlink.countDown();
            });
            releaser.start();

            assertTrue(
                "hasDiskSpaceForZipDownload must drain pending deletions and re-check free space",
                updater.hasDiskSpaceForZipDownload()
            );
            releaser.join(5_000L);
            assertFalse(CapgoUpdater.hasPendingBundleDeletions());
        } finally {
            allowUnlink.countDown();
        }
    }

    @Test
    public void pathTraversalAndSymlinkSandboxInvariantsRemainIntact() throws Exception {
        final File docs = temporary.newFolder("docs-sec");
        final File outside = temporary.newFolder("outside-sec");
        final File sentinel = new File(outside, "sentinel.txt");
        Files.write(sentinel.toPath(), "keep".getBytes(StandardCharsets.UTF_8));

        final CapgoUpdater updater = makeUpdater(docs, null, new ConcurrentHashMap<>());
        final String[] invalidIds = { "", ".", "..", "../outside-sec", "a/b", "a\\b", outside.getAbsolutePath() };
        for (final String badId : invalidIds) {
            assertFalse("Invalid bundle id must be rejected: " + badId, updater.delete(badId, true, false));
        }
        assertTrue("External sentinel must remain untouched", sentinel.exists());

        // Symlink inside bundle pointing outside must never delete target files during async unlink.
        final String symBundleId = "bundleE005";
        final File bundleDir = populateBundle(updater, symBundleId, 3);
        final Path link = bundleDir.toPath().resolve("escape-link");
        Files.createSymbolicLink(link, outside.toPath());

        assertTrue(updater.delete(symBundleId, true, false));
        assertFalse(bundleDir.exists());
        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
        assertTrue("Async background unlink must never traverse symlinks outside sandbox", sentinel.exists());
    }

    @Test
    public void cleanupDownloadDirectoriesUsesRenameAsideForOrphans() throws Exception {
        final File docs = temporary.newFolder("docs-orphans");
        final CapgoUpdater updater = makeUpdater(docs, null, new ConcurrentHashMap<>());
        final File versions = new File(docs, "versions");
        final File keepDir = new File(versions, "keepBdl001");
        final File orphanDir = new File(versions, "orphBdl002");
        assertTrue(keepDir.mkdirs());
        assertTrue(orphanDir.mkdirs());
        Files.write(new File(keepDir, "index.html").toPath(), "keep".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(orphanDir, "index.html").toPath(), "orphan".getBytes(StandardCharsets.UTF_8));

        final CountDownLatch unlinkStarted = new CountDownLatch(1);
        final CountDownLatch allowUnlink = new CountDownLatch(1);
        final AtomicReference<File> trashRef = new AtomicReference<>();

        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = (trashDir) -> {
            trashRef.set(trashDir);
            unlinkStarted.countDown();
            try {
                assertTrue(allowUnlink.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        try {
            updater.cleanupDownloadDirectories(Collections.singleton("keepBdl001"));
            assertTrue("Allowed bundle must remain", keepDir.exists());
            assertFalse("Orphan bundle must be absent immediately", orphanDir.exists());
            assertTrue(unlinkStarted.await(5, TimeUnit.SECONDS));
            assertEquals(
                new File(docs, CapgoUpdater.TRASH_DIRECTORY_NAME).getCanonicalFile(),
                trashRef.get().getParentFile().getCanonicalFile()
            );
            final List<BundleInfo> listed = updater.list(false);
            assertEquals(1, listed.size());
            assertEquals("keepBdl001", listed.get(0).getId());
        } finally {
            allowUnlink.countDown();
        }

        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
        assertFalse(trashRef.get().exists());
    }

    @Test
    public void manifestLowDiskSpaceDrainsPendingDeletionsAndRespectsAmpleSpace() throws Exception {
        final File docs = temporary.newFolder("docs-manifest-lowdisk");
        final AtomicBoolean freed = new AtomicBoolean(false);
        final File spyDocs = spy(docs);
        final long requiredForSmallManifest = DownloadService.manifestMinFreeBytes(10);
        assertEquals(2L * 50L * 1024L * 1024L, requiredForSmallManifest);
        final long requiredForLargeManifest = DownloadService.manifestMinFreeBytes(1_000);
        assertEquals(2L * 1_000L * 100L * 1024L, requiredForLargeManifest);

        doAnswer((inv) -> freed.get() ? requiredForSmallManifest * 2L : requiredForSmallManifest / 4L)
            .when(spyDocs)
            .getUsableSpace();

        final CapgoUpdater updater = makeUpdater(spyDocs, null, new ConcurrentHashMap<>());
        final String id = "bundleF006";
        populateBundle(updater, id, 10);

        final CountDownLatch unlinkStarted = new CountDownLatch(1);
        final CountDownLatch allowUnlink = new CountDownLatch(1);
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = (trashDir) -> {
            unlinkStarted.countDown();
            try {
                assertTrue(allowUnlink.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            freed.set(true);
        };

        try {
            assertTrue(updater.delete(id, true, false));
            assertTrue(unlinkStarted.await(5, TimeUnit.SECONDS));
            assertTrue(CapgoUpdater.hasPendingBundleDeletions());

            final CountDownLatch drainEntered = new CountDownLatch(1);
            CapgoUpdater.asyncDeleteDrainEnteredHookForTesting = drainEntered::countDown;
            final Thread releaser = new Thread(() -> {
                try {
                    drainEntered.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                allowUnlink.countDown();
            });
            releaser.start();

            assertTrue(
                "Manifest preflight must drain pending deletions when free space is below threshold",
                DownloadService.drainPendingDeletionsIfLowSpaceForManifest(spyDocs, 10, () -> false)
            );
            releaser.join(5_000L);
            assertFalse(CapgoUpdater.hasPendingBundleDeletions());
            assertTrue(spyDocs.getUsableSpace() >= requiredForSmallManifest);

            // When space is ample, manifest helper returns false without waiting even if deletions are pending.
            final String id2 = "bundleG007";
            populateBundle(updater, id2, 5);
            final CountDownLatch secondStarted = new CountDownLatch(1);
            final CountDownLatch releaseSecond = new CountDownLatch(1);
            CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = (trashDir) -> {
                secondStarted.countDown();
                try {
                    assertTrue(releaseSecond.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            try {
                assertTrue(updater.delete(id2, true, false));
                assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
                assertFalse(
                    "Manifest preflight must not wait when free space is already sufficient",
                    DownloadService.drainPendingDeletionsIfLowSpaceForManifest(spyDocs, 10, () -> false)
                );
                assertTrue(CapgoUpdater.hasPendingBundleDeletions());
            } finally {
                releaseSecond.countDown();
            }
        } finally {
            allowUnlink.countDown();
        }
        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
    }

    @Test
    public void unzipDrainStopsPromptlyWhenCancelled() throws Exception {
        final File docs = temporary.newFolder("docs-unzip-cancel");
        final File spyDocs = spy(docs);
        doReturn(DownloadService.MIN_ZIP_FREE_BYTES / 4L)
            .when(spyDocs)
            .getUsableSpace();

        final CapgoUpdater updater = makeUpdater(spyDocs, null, new ConcurrentHashMap<>());
        final String id = "bundleH008";
        populateBundle(updater, id, 10);

        final CountDownLatch unlinkStarted = new CountDownLatch(1);
        final CountDownLatch allowUnlink = new CountDownLatch(1);
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = (trashDir) -> {
            unlinkStarted.countDown();
            try {
                assertTrue(allowUnlink.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        try {
            assertTrue(updater.delete(id, true, false));
            assertTrue(unlinkStarted.await(5, TimeUnit.SECONDS));
            assertTrue(CapgoUpdater.hasPendingBundleDeletions());

            final AtomicBoolean stopped = new AtomicBoolean(false);
            final CountDownLatch drainEntered = new CountDownLatch(1);
            CapgoUpdater.asyncDeleteDrainEnteredHookForTesting = drainEntered::countDown;
            final Thread canceller = new Thread(() -> {
                try {
                    drainEntered.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                stopped.set(true);
            });
            final File dummyZip = new File(docs, "dummy.zip");
            Files.write(dummyZip.toPath(), new byte[] { 1, 2, 3, 4 });

            final long startNanos = System.nanoTime();
            canceller.start();
            assertThrows(java.util.concurrent.CancellationException.class, () ->
                updater.unzip("u-cancel", dummyZip, "capgo_unzip_cancel", 4096, stopped::get)
            );
            final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            canceller.join(5_000L);
            assertTrue("Cancelled unzip drain must return well under 2s (took " + elapsedMs + "ms)", elapsedMs < 2_000L);
        } finally {
            allowUnlink.countDown();
        }
        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
    }

    @Test
    public void zipZeroUsableSpaceStillDrainsAndRechecksBeforeExtracting() throws Exception {
        final File docs = temporary.newFolder("docs-zip-zero");
        final AtomicBoolean freed = new AtomicBoolean(false);
        final AtomicInteger usableChecks = new AtomicInteger(0);
        final File spyDocs = spy(docs);
        final CountDownLatch allowUnlink = new CountDownLatch(1);
        doAnswer((inv) -> {
            if (usableChecks.incrementAndGet() == 1) {
                return 0L;
            }
            return freed.get() ? DownloadService.MIN_ZIP_FREE_BYTES * 8L : 0L;
        })
            .when(spyDocs)
            .getUsableSpace();

        final CapgoUpdater updater = makeUpdater(spyDocs, null, new ConcurrentHashMap<>());
        final String id = "bundleZ000";
        populateBundle(updater, id, 10);

        final CountDownLatch unlinkStarted = new CountDownLatch(1);
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = (trashDir) -> {
            unlinkStarted.countDown();
            try {
                assertTrue(allowUnlink.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            freed.set(true);
        };

        try {
            assertTrue(updater.delete(id, true, false));
            assertTrue(unlinkStarted.await(5, TimeUnit.SECONDS));
            // Trash still counts as pending (not yet freed) while the unlink is blocked.
            assertTrue(CapgoUpdater.hasPendingBundleDeletions());

            final File dummyZip = new File(docs, "dummy-zero.zip");
            Files.write(dummyZip.toPath(), new byte[] { 1, 2, 3, 4 });
            final CountDownLatch drainEntered = new CountDownLatch(1);
            final AtomicBoolean pendingWhenDrainEntered = new AtomicBoolean(false);
            CapgoUpdater.asyncDeleteDrainEnteredHookForTesting = () -> {
                pendingWhenDrainEntered.set(CapgoUpdater.hasPendingBundleDeletions());
                drainEntered.countDown();
            };
            final Thread releaser = new Thread(() -> {
                try {
                    drainEntered.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                allowUnlink.countDown();
            });
            releaser.start();
            try {
                updater.unzip("u-zero", dummyZip, "capgo_unzip_zero", 4096, () -> false);
            } catch (Exception ignored) {
                // The dummy archive is invalid; only the drain/recheck ordering matters here.
            }
            releaser.join(5_000L);
            assertEquals(0L, drainEntered.getCount());
            assertTrue("Drain must start while the blocked deletion is still pending", pendingWhenDrainEntered.get());
            assertTrue("Zero usable bytes must wait for pending trash to be freed", freed.get());
            assertTrue("Free space must be re-checked after the drain", usableChecks.get() >= 2);
            assertFalse(CapgoUpdater.hasPendingBundleDeletions());
        } finally {
            allowUnlink.countDown();
        }
    }

    @Test
    public void highlyCompressibleZipRetriesAfterDrainWhenFreeSpaceCapWasStale() throws Exception {
        final File docs = temporary.newFolder("docs-zip-retry");
        final AtomicBoolean freed = new AtomicBoolean(false);
        final File spyDocs = spy(docs);
        // Not "low" by the compressed-size heuristic (>= MIN_ZIP_FREE_BYTES), yet below the expanded size.
        final AtomicInteger reads = new AtomicInteger(0);
        final CountDownLatch allowUnlink = new CountDownLatch(1);
        doAnswer((inv) -> {
            if (reads.incrementAndGet() == 1) {
                return DownloadService.MIN_ZIP_FREE_BYTES;
            }
            return freed.get() ? DownloadService.MIN_ZIP_FREE_BYTES * 3L : DownloadService.MIN_ZIP_FREE_BYTES;
        })
            .when(spyDocs)
            .getUsableSpace();

        final CapgoUpdater updater = makeUpdater(spyDocs, null, new ConcurrentHashMap<>());
        final String id = "bundleZR01";
        populateBundle(updater, id, 5);

        final CountDownLatch unlinkStarted = new CountDownLatch(1);
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = (trashDir) -> {
            unlinkStarted.countDown();
            try {
                assertTrue(allowUnlink.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            freed.set(true);
        };

        final File zip = new File(temporary.getRoot(), "compressible.zip");
        final int entries = writeCompressibleZip(zip);
        assertTrue(zip.length() * 4L < DownloadService.MIN_ZIP_FREE_BYTES);

        try {
            assertTrue(updater.delete(id, true, false));
            assertTrue(unlinkStarted.await(5, TimeUnit.SECONDS));
            final CountDownLatch drainEntered = new CountDownLatch(1);
            final AtomicBoolean pendingWhenDrainEntered = new AtomicBoolean(false);
            CapgoUpdater.asyncDeleteDrainEnteredHookForTesting = () -> {
                pendingWhenDrainEntered.set(CapgoUpdater.hasPendingBundleDeletions());
                drainEntered.countDown();
            };
            final Thread releaser = new Thread(() -> {
                try {
                    drainEntered.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                allowUnlink.countDown();
            });
            releaser.start();
            final File extracted = updater.unzip("u-retry", zip, "capgo_unzip_retry", 64 * 1024, () -> false);
            releaser.join(5_000L);
            assertEquals(0L, drainEntered.getCount());
            assertTrue("Drain must start while the blocked deletion is still pending", pendingWhenDrainEntered.get());
            assertTrue("The stale free-space cap must be retried after draining pending trash", freed.get());
            assertEquals(entries, new File(extracted, "dist").list().length);
            assertFalse(CapgoUpdater.hasPendingBundleDeletions());
            assertTrue("The cap must be re-sampled after the size-limit failure", reads.get() >= 2);
            verify(updater, never()).sendStats("unzip_fail");
        } finally {
            allowUnlink.countDown();
        }
    }

    @Test
    public void serialUnzipRetryDoesNotReportProgressBackwards() throws Exception {
        final File docs = temporary.newFolder("docs-zip-retry-serial");
        final AtomicInteger reads = new AtomicInteger(0);
        final File spyDocs = spy(docs);
        doAnswer((inv) -> reads.getAndIncrement() == 0 ? DownloadService.MIN_ZIP_FREE_BYTES : DownloadService.MIN_ZIP_FREE_BYTES * 3L)
            .when(spyDocs)
            .getUsableSpace();
        final CapgoUpdater updater = makeUpdater(spyDocs, null, new ConcurrentHashMap<>());
        final List<Integer> percents = Collections.synchronizedList(new java.util.ArrayList<>());
        doAnswer((inv) -> {
            percents.add(inv.getArgument(1));
            return null;
        })
            .when(updater)
            .notifyDownload(anyString(), anyInt());

        final File zip = new File(temporary.getRoot(), "compressible-serial.zip");
        final int entries = writeSerialCompressibleZip(zip);
        assertTrue(zip.length() * 4L < DownloadService.MIN_ZIP_FREE_BYTES);

        final File extracted = updater.unzip("u-serial-retry", zip, "capgo_unzip_serial_retry", 64 * 1024, () -> false);
        assertEquals(entries, new File(extracted, "dist").list().length);
        assertTrue("Free space must be re-sampled after the size-limit failure", reads.get() >= 2);
        int previous = 0;
        for (final int percent : percents) {
            assertTrue("Unzip retry must not report progress backwards: " + percents, percent >= previous);
            previous = percent;
        }
        assertFalse(percents.isEmpty());
    }

    /** 2 entries of zeros, slightly above MIN_ZIP_FREE_BYTES expanded, tiny compressed (serial path). */
    private int writeSerialCompressibleZip(final File zip) throws Exception {
        final int entries = 2;
        final int entryBytes = (int) (DownloadService.MIN_ZIP_FREE_BYTES / entries) + 64 * 1024;
        final byte[] zeros = new byte[entryBytes];
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(zip))) {
            for (int i = 0; i < entries; i++) {
                zos.putNextEntry(new java.util.zip.ZipEntry("dist/chunk_" + i + ".bin"));
                zos.write(zeros);
                zos.closeEntry();
            }
        }
        return entries;
    }

    /** 32 entries of zeros, slightly above MIN_ZIP_FREE_BYTES expanded, tiny compressed (ParallelZip path). */
    private int writeCompressibleZip(final File zip) throws Exception {
        final int entries = 32;
        final int entryBytes = (int) (DownloadService.MIN_ZIP_FREE_BYTES / entries) + 64 * 1024;
        final byte[] zeros = new byte[entryBytes];
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(zip))) {
            for (int i = 0; i < entries; i++) {
                zos.putNextEntry(new java.util.zip.ZipEntry("dist/chunk_" + i + ".bin"));
                zos.write(zeros);
                zos.closeEntry();
            }
        }
        return entries;
    }

    @Test
    public void staleFreeSpaceCapIsRetriedEvenWhenTrashFinishedBeforeTheFailure() throws Exception {
        final File docs = temporary.newFolder("docs-zip-retry-freed");
        final AtomicInteger reads = new AtomicInteger(0);
        final File spyDocs = spy(docs);
        // First reading predates the release of trash blocks; nothing is pending when the cap is hit.
        doAnswer((inv) -> reads.getAndIncrement() == 0 ? DownloadService.MIN_ZIP_FREE_BYTES : DownloadService.MIN_ZIP_FREE_BYTES * 3L)
            .when(spyDocs)
            .getUsableSpace();
        final CapgoUpdater updater = makeUpdater(spyDocs, null, new ConcurrentHashMap<>());
        final File zip = new File(temporary.getRoot(), "compressible-freed.zip");
        final int entries = writeCompressibleZip(zip);
        assertFalse(CapgoUpdater.hasPendingBundleDeletions());

        final File extracted = updater.unzip("u-freed", zip, "capgo_unzip_freed", 64 * 1024, () -> false);
        assertEquals(entries, new File(extracted, "dist").list().length);
        assertTrue("Free space must be re-sampled after the size-limit failure", reads.get() >= 2);
        verify(updater, never()).sendStats("unzip_fail");
    }

    @Test
    public void persistentFreeSpaceCapReportsUnzipFailOnce() throws Exception {
        final File docs = temporary.newFolder("docs-zip-cap-persistent");
        final File spyDocs = spy(docs);
        doReturn(DownloadService.MIN_ZIP_FREE_BYTES).when(spyDocs).getUsableSpace();
        final CapgoUpdater updater = makeUpdater(spyDocs, null, new ConcurrentHashMap<>());
        final File zip = new File(temporary.getRoot(), "compressible-persistent.zip");
        writeCompressibleZip(zip);
        try {
            updater.unzip("u-persist", zip, "capgo_unzip_persist", 64 * 1024, () -> false);
            fail("Expected the free-space cap to reject the archive");
        } catch (java.io.IOException expected) {
            assertTrue(CapgoUpdater.isZipSizeLimitFailure(expected));
        }
        verify(updater, times(1)).sendStats("unzip_fail");
    }

    @Test
    public void freeSpaceJitterAfterCapFailureDoesNotTriggerASecondPass() throws Exception {
        final File docs = temporary.newFolder("docs-zip-cap-jitter");
        final AtomicInteger reads = new AtomicInteger(0);
        final File spyDocs = spy(docs);
        // Readings move by a few KB only: not a real release of blocks.
        doAnswer((inv) -> DownloadService.MIN_ZIP_FREE_BYTES + reads.getAndIncrement() * 4096L)
            .when(spyDocs)
            .getUsableSpace();
        final CapgoUpdater updater = makeUpdater(spyDocs, null, new ConcurrentHashMap<>());
        final File zip = new File(temporary.getRoot(), "compressible-jitter.zip");
        writeCompressibleZip(zip);
        try {
            updater.unzip("u-jitter", zip, "capgo_unzip_jitter", 64 * 1024, () -> false);
            fail("Expected the free-space cap to reject the archive");
        } catch (java.io.IOException expected) {
            assertTrue(CapgoUpdater.isZipSizeLimitFailure(expected));
        }
        assertEquals("Jitter must not cause a second extraction pass", 2, reads.get());
        // Each extraction attempt reports 75% once: exactly one call proves a single attempt ran.
        verify(updater, times(1)).notifyDownload("u-jitter", 75);
        verify(updater, times(1)).sendStats("unzip_fail");
    }

    @Test
    public void trashRootIsPublishedAtomicallyAndStaleStagingIsSweptSafely() throws Exception {
        final File docs = temporary.newFolder("docs-staging");
        final File root = CapgoUpdater.ownedTrashRoot(docs, true);
        assertNotNull(root);
        assertTrue(new File(root, CapgoUpdater.TRASH_OWNER_MARKER_NAME).isFile());
        for (final String name : docs.list()) {
            assertFalse("No staging may remain after publication", name.startsWith(CapgoUpdater.TRASH_STAGING_PREFIX));
        }

        // A crash between building and publishing leaves only a marker-only staging directory.
        final File stale = new File(docs, CapgoUpdater.TRASH_STAGING_PREFIX + java.util.UUID.randomUUID());
        assertTrue(stale.mkdir());
        assertTrue(new File(stale, CapgoUpdater.TRASH_OWNER_MARKER_NAME).createNewFile());
        // Same prefix but with other content, or a non-UUID suffix: never touched.
        final File withData = new File(docs, CapgoUpdater.TRASH_STAGING_PREFIX + java.util.UUID.randomUUID());
        assertTrue(new File(withData, "user.db").getParentFile().mkdirs());
        Files.write(new File(withData, "user.db").toPath(), "data".getBytes(StandardCharsets.UTF_8));
        final File notUuid = new File(docs, CapgoUpdater.TRASH_STAGING_PREFIX + "app");
        assertTrue(notUuid.mkdir());

        final CapgoUpdater updater = makeUpdater(docs, null, new ConcurrentHashMap<>());
        updater.cleanupOrphanedTempFolders(null);
        assertFalse(stale.exists());
        assertTrue(new File(withData, "user.db").exists());
        assertTrue(notUuid.exists());
        assertEquals(root, CapgoUpdater.ownedTrashRoot(docs, false));
    }

    @Test
    public void trashMarkerStaysNewerThanTrashSoOldestFirstEvictionCannotOrphanIt() throws Exception {
        final File cache = temporary.newFolder("cache-marker-age");
        final File root = CapgoUpdater.ownedTrashRoot(cache, true);
        assertNotNull(root);
        final File marker = new File(root, CapgoUpdater.TRASH_OWNER_MARKER_NAME);
        final long old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30);
        assertTrue(marker.setLastModified(old));
        // Every deletion that uses the root refreshes the marker, so it is never the oldest cache entry.
        assertEquals(root, CapgoUpdater.ownedTrashRoot(cache, true));
        assertTrue(marker.lastModified() > old + TimeUnit.DAYS.toMillis(29));
    }

    @Test
    public void zipSizeLimitFailureIsDetectedThroughWrappedCauses() throws Exception {
        assertTrue(CapgoUpdater.isZipSizeLimitFailure(new java.io.IOException("wrapped", new CapgoUpdater.ZipSizeLimitException(1L))));
        assertFalse(CapgoUpdater.isZipSizeLimitFailure(new java.io.IOException("other")));
    }

    @Test
    public void drainReservationIsPublishedBeforeRenameAndReleasedOnFailure() throws Exception {
        final File docs = temporary.newFolder("docs-reserve");
        final CapgoUpdater updater = makeUpdater(docs, null, new ConcurrentHashMap<>());
        final AtomicBoolean pendingDuringRename = new AtomicBoolean(false);
        CapgoUpdater.asyncDeleteRenameOverrideForTesting = (src, dst) -> {
            pendingDuringRename.set(CapgoUpdater.hasPendingBundleDeletions());
            return false; // Simulate a failed rename: reservation must be released and sync delete used.
        };
        populateBundle(updater, "bundleR001", 5);
        assertTrue(updater.delete("bundleR001", true, false));
        assertTrue("Low-space checks must see the reservation while the tree is being moved", pendingDuringRename.get());
        assertFalse("Failed rename must release the reservation", CapgoUpdater.hasPendingBundleDeletions());
        assertTrue(CapgoUpdater.drainPendingBundleDeletions(1_000L));
    }

    @Test
    public void zipPreflightResamplesFreeSpaceEvenWithoutPendingDeletions() throws Exception {
        final File docs = temporary.newFolder("docs-resample");
        final File spyDocs = spy(docs);
        final AtomicInteger reads = new AtomicInteger(0);
        // First reading is stale-low (an unlink finished right after it); the re-sample sees the freed space.
        doAnswer((inv) -> reads.getAndIncrement() == 0 ? DownloadService.MIN_ZIP_FREE_BYTES / 4L : DownloadService.MIN_ZIP_FREE_BYTES * 2L)
            .when(spyDocs)
            .getUsableSpace();
        final CapgoUpdater updater = makeUpdater(spyDocs, null, new ConcurrentHashMap<>());
        assertFalse(CapgoUpdater.hasPendingBundleDeletions());
        assertTrue(updater.hasDiskSpaceForZipDownload());
        assertTrue(reads.get() >= 2);
    }

    @Test
    public void unownedPreexistingTrashNamedDirectoryIsNeverAdoptedOrSwept() throws Exception {
        final File docs = temporary.newFolder("docs-unowned");
        final File cache = temporary.newFolder("cache-unowned");
        // App data that happens to live at the exact trash path, with UUID-shaped children.
        final File appRoot = new File(docs, CapgoUpdater.TRASH_DIRECTORY_NAME);
        final File appChild = new File(appRoot, java.util.UUID.randomUUID().toString());
        assertTrue(appChild.mkdirs());
        Files.write(new File(appChild, "user.db").toPath(), "data".getBytes(StandardCharsets.UTF_8));
        assertNull(CapgoUpdater.ownedTrashRoot(docs, true));

        final CapgoUpdater updater = makeUpdater(docs, cache, new ConcurrentHashMap<>());
        populateBundle(updater, "bundleU001", 5);
        assertTrue(updater.delete("bundleU001", true, false));
        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
        updater.cleanupOrphanedTempFolders(null);
        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
        assertTrue("App data at the trash path must survive", new File(appChild, "user.db").exists());
        assertFalse(
            "The updater must not mark an app directory as its own",
            new File(appRoot, CapgoUpdater.TRASH_OWNER_MARKER_NAME).exists()
        );
    }

    @Test
    public void emptyPreexistingTrashNamedDirectoryIsNotAdopted() throws Exception {
        final File docs = temporary.newFolder("docs-empty-unowned");
        final File cache = temporary.newFolder("cache-empty-unowned");
        final File appRoot = new File(docs, CapgoUpdater.TRASH_DIRECTORY_NAME);
        assertTrue(appRoot.mkdirs());
        // Empty now, but the app may populate it later: it must never become sweepable updater trash.
        assertNull(CapgoUpdater.ownedTrashRoot(docs, true));

        final CapgoUpdater updater = makeUpdater(docs, cache, new ConcurrentHashMap<>());
        final File bundleDir = populateBundle(updater, "bundleE001", 3);
        assertTrue(updater.delete("bundleE001", true, false));
        assertFalse(bundleDir.exists());
        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
        final File appChild = new File(appRoot, java.util.UUID.randomUUID().toString());
        assertTrue(appChild.mkdirs());
        updater.cleanupOrphanedTempFolders(null);
        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
        assertTrue(appChild.exists());
        assertFalse(new File(appRoot, CapgoUpdater.TRASH_OWNER_MARKER_NAME).exists());
    }

    @Test
    public void relaunchSweepRecoversPartialTrashLeftByKillDuringUnlinkIdempotently() throws Exception {
        final File docs = temporary.newFolder("docs-kill");
        final File cache = temporary.newFolder("cache-kill");

        // Simulate a process kill mid-unlink: a renamed-aside trash folder with a partially deleted tree.
        final File partialTrash = new File(CapgoUpdater.ownedTrashRoot(docs, true), java.util.UUID.randomUUID().toString());
        final File nested = new File(partialTrash, "assets/js");
        assertTrue(nested.mkdirs());
        Files.write(new File(nested, "left.js").toPath(), "left".getBytes(StandardCharsets.UTF_8));
        assertTrue(new File(partialTrash, "assets/empty-dir").mkdirs());
        final File partialCacheTrash = new File(CapgoUpdater.ownedTrashRoot(cache, true), java.util.UUID.randomUUID().toString());
        assertTrue(partialCacheTrash.mkdirs());
        // A symlink inside trash must be unlinked, never followed.
        final File outside = temporary.newFolder("outside-kill");
        final File outsideFile = new File(outside, "keep.txt");
        Files.write(outsideFile.toPath(), "keep".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(new File(partialTrash, "link-out").toPath(), outside.toPath());

        // "Relaunch": a fresh updater instance on the same directories.
        final CapgoUpdater relaunched = makeUpdater(docs, cache, new ConcurrentHashMap<>());
        for (final BundleInfo listed : relaunched.list(true)) {
            assertFalse("list() must never expose trash folders", listed.getId().equals(CapgoUpdater.TRASH_DIRECTORY_NAME));
        }
        relaunched.cleanupOrphanedTempFolders(null);
        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
        assertFalse("Partial trash must be removed on relaunch", partialTrash.exists());
        assertFalse(partialCacheTrash.exists());
        assertTrue("Symlink targets outside the sandbox must survive", outsideFile.exists());

        // Idempotent: a second sweep (e.g. another relaunch) is a no-op and does not throw.
        relaunched.cleanupOrphanedTempFolders(null);
        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
        assertFalse(partialTrash.exists());
        assertTrue(outsideFile.exists());
    }

    @Test
    public void zipLowSpaceDrainThrowsDownloadStoppedWhenWorkerStops() throws Exception {
        final File docs = temporary.newFolder("docs-zip-stop");
        final File spyDocs = spy(docs);
        doReturn(DownloadService.MIN_ZIP_FREE_BYTES / 4L)
            .when(spyDocs)
            .getUsableSpace();

        final CapgoUpdater updater = makeUpdater(spyDocs, null, new ConcurrentHashMap<>());
        final String id = "bundleI009";
        populateBundle(updater, id, 10);

        final CountDownLatch unlinkStarted = new CountDownLatch(1);
        final CountDownLatch allowUnlink = new CountDownLatch(1);
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = (trashDir) -> {
            unlinkStarted.countDown();
            try {
                assertTrue(allowUnlink.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        try {
            assertTrue(updater.delete(id, true, false));
            assertTrue(unlinkStarted.await(5, TimeUnit.SECONDS));
            assertTrue(CapgoUpdater.hasPendingBundleDeletions());

            final AtomicBoolean stopped = new AtomicBoolean(false);
            final CountDownLatch drainEntered = new CountDownLatch(1);
            CapgoUpdater.asyncDeleteDrainEnteredHookForTesting = drainEntered::countDown;
            final Thread stopper = new Thread(() -> {
                try {
                    drainEntered.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                stopped.set(true);
            });
            stopper.start();

            final DownloadService.DownloadRetryException err = assertThrows(DownloadService.DownloadRetryException.class, () ->
                DownloadService.checkZipSpaceWithDrain(spyDocs, DownloadService.MIN_ZIP_FREE_BYTES, stopped::get)
            );
            assertEquals("download_stopped", err.getMessage());
            stopper.join(5_000L);
        } finally {
            allowUnlink.countDown();
        }
        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
    }

    @Test
    public void manifestLowSpaceDrainThrowsDownloadStoppedWhenWorkerStops() throws Exception {
        final File docs = temporary.newFolder("docs-manifest-stop");
        final File spyDocs = spy(docs);
        doReturn(DownloadService.manifestMinFreeBytes(10) / 4L)
            .when(spyDocs)
            .getUsableSpace();

        final CapgoUpdater updater = makeUpdater(spyDocs, null, new ConcurrentHashMap<>());
        final String id = "bundleJ010";
        populateBundle(updater, id, 10);

        final CountDownLatch unlinkStarted = new CountDownLatch(1);
        final CountDownLatch allowUnlink = new CountDownLatch(1);
        CapgoUpdater.asyncDeleteBeforeUnlinkHookForTesting = (trashDir) -> {
            unlinkStarted.countDown();
            try {
                assertTrue(allowUnlink.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        try {
            assertTrue(updater.delete(id, true, false));
            assertTrue(unlinkStarted.await(5, TimeUnit.SECONDS));
            assertTrue(CapgoUpdater.hasPendingBundleDeletions());

            final AtomicBoolean stopped = new AtomicBoolean(false);
            final CountDownLatch drainEntered = new CountDownLatch(1);
            CapgoUpdater.asyncDeleteDrainEnteredHookForTesting = drainEntered::countDown;
            final Thread stopper = new Thread(() -> {
                try {
                    drainEntered.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                stopped.set(true);
            });
            stopper.start();

            final DownloadService.DownloadRetryException err = assertThrows(DownloadService.DownloadRetryException.class, () ->
                DownloadService.drainPendingDeletionsIfLowSpaceForManifest(spyDocs, 10, stopped::get)
            );
            assertEquals("download_stopped", err.getMessage());
            stopper.join(5_000L);
        } finally {
            allowUnlink.countDown();
        }
        assertTrue(CapgoUpdater.drainPendingBundleDeletions(10_000L));
    }
}
