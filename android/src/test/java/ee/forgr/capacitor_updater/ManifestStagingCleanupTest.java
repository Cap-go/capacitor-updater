package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.arch.core.executor.testing.InstantTaskExecutorRule;
import androidx.lifecycle.MutableLiveData;
import androidx.work.Data;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.mockito.MockedStatic;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ManifestStagingCleanupTest {

    @Rule
    public final InstantTaskExecutorRule instantTaskExecutorRule = new InstantTaskExecutorRule();

    private static ExecutorService directExecutor() {
        return new AbstractExecutorService() {
            @Override
            public void shutdown() {}

            @Override
            public List<Runnable> shutdownNow() {
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(final long timeout, final TimeUnit unit) {
                return true;
            }

            @Override
            public void execute(final Runnable command) {
                command.run();
            }
        };
    }

    private static void setIoExecutor(final CapgoUpdater updater, final ExecutorService executor) throws Exception {
        final Field ioField = CapgoUpdater.class.getDeclaredField("io");
        ioField.setAccessible(true);
        ioField.set(updater, executor);
    }

    private static final class PrefsHarness {

        final CapgoUpdater updater;
        final Map<String, String> store;

        private PrefsHarness(final CapgoUpdater updater, final Map<String, String> store) {
            this.updater = updater;
            this.store = store;
        }
    }

    private static PrefsHarness updaterWithPrefs(final Path documentsDir) {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = documentsDir.toFile();
        updater.CAP_SERVER_PATH = "server-path";
        final Map<String, String> store = new HashMap<>();
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        updater.prefs = prefs;
        updater.editor = editor;
        when(prefs.getAll()).thenAnswer((invocation) -> {
            final Map<String, Object> all = new HashMap<>();
            all.putAll(store);
            return all;
        });
        when(prefs.getString(any(String.class), any())).thenAnswer((inv) -> store.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        when(prefs.contains(any(String.class))).thenAnswer((inv) -> store.containsKey(inv.getArgument(0)));
        when(editor.putString(any(String.class), any(String.class))).thenAnswer((inv) -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return editor;
        });
        when(editor.remove(any(String.class))).thenAnswer((inv) -> {
            store.remove(inv.getArgument(0));
            return editor;
        });
        when(editor.commit()).thenReturn(true);
        when(prefs.getString("server-path", "public")).thenReturn("public");
        when(prefs.getString("pastVersion", BundleInfo.ID_BUILTIN)).thenReturn(BundleInfo.ID_BUILTIN);
        when(prefs.getString("nextVersion", null)).thenReturn(null);
        when(prefs.getString("previewFallbackVersion", null)).thenReturn(null);
        return new PrefsHarness(updater, store);
    }

    private static String stagingDest(final String tenCharSuffix) {
        assertEquals(10, tenCharSuffix.length());
        return CapgoUpdater.MANIFEST_STAGING_PREFIX + tenCharSuffix;
    }

    private static void markDownloadingManifestDest(final PrefsHarness harness, final String bundleId, final String dest) {
        harness.store.put(bundleId + "_info", new BundleInfo(bundleId, "1.0.0", BundleStatus.DOWNLOADING, new Date(), "").toString());
        harness.store.put(bundleId + CapgoUpdater.MANIFEST_DEST_SUFFIX, dest);
    }

    @Rule
    public final org.junit.rules.TemporaryFolder stagingRoot = new org.junit.rules.TemporaryFolder();

    @Test
    public void stagingSweepSkipsHistoryWithoutCandidateDirectoriesOrWhenCancelled() throws Exception {
        final Path root = stagingRoot.newFolder().toPath();
        final PrefsHarness harness = updaterWithPrefs(root);
        Files.createDirectory(root.resolve("versions"));
        Files.createFile(root.resolve(stagingDest("modernFile")));
        Files.createFile(root.resolve("legacyFile"));
        harness.updater.cleanupOrphanedManifestStagingFolders(null);

        for (int i = 0; i < 1000; i++) {
            final String id = "b" + (100000000 + i);
            harness.store.put(id + "_info", new BundleInfo(id, "1.0.0", BundleStatus.DELETED, new Date(), "").toString());
        }
        harness.updater.cleanupOrphanedManifestStagingFolders(null);
        final Path orphan = Files.createDirectory(root.resolve(stagingDest("orphan0001")));
        final Thread cancelled = mock(Thread.class);
        when(cancelled.isInterrupted()).thenReturn(true);
        harness.updater.cleanupOrphanedManifestStagingFolders(cancelled);
        assertTrue(Files.exists(orphan));
        verify(harness.updater.prefs, never()).getAll();
    }

    private static Path oldStagingFolder(final Path root, final String name) throws Exception {
        final Path folder = Files.createDirectory(root.resolve(name));
        Files.createFile(folder.resolve("index.html"));
        return Files.setLastModifiedTime(folder, FileTime.from(Instant.now().minusSeconds(25 * 3600)));
    }

    @Test
    public void stagingSweepSharesOneFreshHistoryReadAcrossBothFolderFormats() throws Exception {
        final Path root = stagingRoot.newFolder().toPath();
        final PrefsHarness harness = updaterWithPrefs(root);
        final Path legacy = oldStagingFolder(root, "legacy0001");
        final Path orphan = oldStagingFolder(root, "legacy0002");
        markDownloadingManifestDest(harness, "download01", legacy.getFileName().toString());
        harness.updater.cleanupOrphanedManifestStagingFolders(null);
        assertTrue(Files.exists(legacy));
        assertFalse(Files.exists(orphan));
        verify(harness.updater.prefs).getAll();

        final Path modern = oldStagingFolder(root, stagingDest("modern0001"));
        final Path modernOrphan = oldStagingFolder(root, stagingDest("modern0002"));
        markDownloadingManifestDest(harness, "download02", modern.getFileName().toString());
        harness.updater.cleanupOrphanedManifestStagingFolders(null);
        assertTrue(Files.exists(legacy));
        assertTrue(Files.exists(modern));
        assertFalse(Files.exists(modernOrphan));
        verify(harness.updater.prefs, times(2)).getAll();

        harness.store.clear();
        harness.updater.cleanupOrphanedManifestStagingFolders(null);
        assertFalse(Files.exists(legacy));
        assertFalse(Files.exists(modern));
        verify(harness.updater.prefs, times(3)).getAll();
    }

    @Test
    public void cleanupOrphanedManifestStagingFoldersPreservesInFlightFolder() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-inflight-staging");
        tempDir.toFile().deleteOnExit();
        final String activeDest = stagingDest("inFlight01");
        final Path activeStaging = tempDir.resolve(activeDest);
        Files.createDirectories(activeStaging.resolve("assets"));
        final Path orphanStaging = tempDir.resolve(stagingDest("orphanFl01"));
        Files.createDirectories(orphanStaging);

        final PrefsHarness harness = updaterWithPrefs(tempDir);
        markDownloadingManifestDest(harness, "downldId01", activeDest);

        harness.updater.cleanupOrphanedManifestStagingFolders(null);

        assertTrue("In-flight manifest staging must survive cleanup", Files.exists(activeStaging));
        assertFalse("Orphan manifest staging should be removed", Files.exists(orphanStaging));
    }

    @Test
    public void cleanupPreservesManifestDestsForCurrentNextAndFallbackDownloads() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-protected-staging");
        tempDir.toFile().deleteOnExit();
        final String currentDest = stagingDest("currentD01");
        final String nextDest = stagingDest("nextDown01");
        final String fallbackDest = stagingDest("fallback01");
        for (final String dest : List.of(currentDest, nextDest, fallbackDest)) {
            Files.createDirectories(tempDir.resolve(dest));
        }

        final PrefsHarness harness = updaterWithPrefs(tempDir);
        markDownloadingManifestDest(harness, "curntId001", currentDest);
        markDownloadingManifestDest(harness, "nextId0001", nextDest);
        markDownloadingManifestDest(harness, "fallback01", fallbackDest);

        harness.updater.cleanupOrphanedManifestStagingFolders(null);

        assertTrue(Files.exists(tempDir.resolve(currentDest)));
        assertTrue(Files.exists(tempDir.resolve(nextDest)));
        assertTrue(Files.exists(tempDir.resolve(fallbackDest)));
    }

    @Test
    public void deleteManifestStagingTreeUnlinksSymlinkWithoutDeletingTarget() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-symlink-staging");
        tempDir.toFile().deleteOnExit();
        final Path external = tempDir.resolve("external_data");
        Files.createDirectories(external);
        final Path externalFile = external.resolve("keep.txt");
        Files.write(externalFile, "keep".getBytes(StandardCharsets.UTF_8));

        final Path staging = tempDir.resolve(stagingDest("symLink001"));
        Files.createDirectories(staging);
        Files.createSymbolicLink(staging.resolve("assets"), external);

        CapgoUpdater.deleteManifestStagingFolderAt(tempDir.toFile(), staging.getFileName().toString(), mock(Logger.class));

        assertFalse(Files.exists(staging));
        assertTrue("Symlink target must remain intact", Files.exists(externalFile));
    }

    @Test
    public void deleteManifestStagingFolderAtRefusesPathTraversalDest() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-traversal");
        tempDir.toFile().deleteOnExit();
        final Path outside = Files.createTempDirectory("capgo-outside");
        outside.toFile().deleteOnExit();
        Files.write(outside.resolve("secret.txt"), "secret".getBytes(StandardCharsets.UTF_8));

        CapgoUpdater.deleteManifestStagingFolderAt(tempDir.toFile(), "../" + outside.getFileName() + "/secret.txt", mock(Logger.class));

        assertTrue("Traversal dest must not delete files outside documents dir", Files.exists(outside.resolve("secret.txt")));
    }

    @Test
    public void cleanupLegacyBareStagingRequiresOldFolder() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-legacy-age");
        tempDir.toFile().deleteOnExit();
        final Path freshLegacy = tempDir.resolve("freshLeg01");
        Files.createDirectories(freshLegacy);
        Files.write(freshLegacy.resolve("index.html"), "<html></html>".getBytes(StandardCharsets.UTF_8));

        final PrefsHarness harness = updaterWithPrefs(tempDir);
        harness.updater.cleanupOrphanedManifestStagingFolders(null);

        assertTrue("Fresh legacy-like folder must not be deleted without age gate", Files.exists(freshLegacy));

        Files.setLastModifiedTime(freshLegacy, FileTime.from(Instant.now().minusSeconds(25 * 3600)));
        harness.updater.cleanupOrphanedManifestStagingFolders(null);

        assertFalse("Stale legacy staging should be deleted after age gate", Files.exists(freshLegacy));
    }

    @Rule
    public final TemporaryFolder bundles = new TemporaryFolder();

    private Path finishRoot(boolean manifest, boolean success, String... names) throws Exception {
        final Path documents = bundles.newFolder().toPath();
        final PrefsHarness harness = updaterWithPrefs(documents);
        setIoExecutor(harness.updater, directExecutor());
        final String dest = manifest ? stagingDest("root000001") : "bundle.zip";
        final Path staging = documents.resolve(dest);
        if (manifest) {
            Files.createDirectory(staging);
            for (String name : names) {
                final Path file = staging.resolve(name);
                Files.createDirectories(file.getParent());
                Files.writeString(file, name);
            }
        } else {
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(staging))) {
                for (String name : names) {
                    zip.putNextEntry(new ZipEntry(name));
                    zip.write(name.getBytes(StandardCharsets.UTF_8));
                    zip.closeEntry();
                }
            }
        }
        final String checksum = manifest ? "" : CryptoCipher.calcChecksum(staging.toFile());
        assertEquals(success, harness.updater.finishDownload("root000001", dest, "2.0.0", "", checksum, false, manifest));
        final Path installed = documents.resolve("versions/root000001");
        assertEquals(success, Files.exists(installed));
        if (!success || !manifest) {
            assertFalse(Files.exists(staging));
        }
        return installed;
    }

    @Test
    public void finishDownloadSelectsTheSameRootForZipAndManifest() throws Exception {
        for (boolean manifest : new boolean[] { true, false }) {
            assertEquals("index.html", Files.readString(finishRoot(manifest, true, "index.html").resolve("index.html")));
            assertEquals("only.js", Files.readString(finishRoot(manifest, true, "only.js")));
            final Path wrapped = finishRoot(manifest, true, ".hidden", "__MACOSX-extra/meta", "www/index.html");
            assertEquals("www/index.html", Files.readString(wrapped.resolve("index.html")));
            final Path mixed = finishRoot(manifest, true, "www/index.html", "main.js");
            assertEquals("www/index.html", Files.readString(mixed.resolve("www/index.html")));
            assertEquals("main.js", Files.readString(mixed.resolve("main.js")));
            finishRoot(manifest, false, ".DS_Store", "__MACOSX/meta");
        }
    }

    @Test
    public void finishDownloadKeepsEveryFileInWideRoots() throws Exception {
        final String[] names = new String[10000];
        for (int i = 0; i < names.length; i++) {
            names[i] = "chunk-" + i + ".js";
        }
        for (boolean manifest : new boolean[] { true, false }) {
            final Path installed = finishRoot(manifest, true, names);
            try (var files = Files.list(installed)) {
                assertEquals(names.length, files.count());
            }
        }
    }

    @Test
    public void failedRenameCleansStagingAndPreservesExistingBundle() throws Exception {
        final Path documents = bundles.newFolder().toPath();
        final String dest = stagingDest("root000001");
        final Path staging = Files.createDirectory(documents.resolve(dest));
        Files.writeString(staging.resolve("index.html"), "new");
        final Path installed = Files.createDirectories(documents.resolve("versions/root000001"));
        Files.writeString(installed.resolve("index.html"), "old");

        assertFalse(updaterWithPrefs(documents).updater.finishDownload("root000001", dest, "2.0.0", "", "", false, true));
        assertFalse(Files.exists(staging));
        assertEquals("old", Files.readString(installed.resolve("index.html")));
    }

    @Test
    public void finishDownloadManifestFailureDeletesStagingFolder() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-finish-fail");
        tempDir.toFile().deleteOnExit();
        final String bundleId = "finishFail";
        final String dest = stagingDest("finish0001");
        final Path staging = tempDir.resolve(dest);
        Files.createDirectories(staging);

        final PrefsHarness harness = updaterWithPrefs(tempDir);
        final Path bundleDir = tempDir.resolve("versions").resolve(bundleId);
        Files.createDirectories(bundleDir.getParent());

        assertFalse(harness.updater.finishDownload(bundleId, dest, "2.0.0", "", "", false, true));
        assertFalse("Manifest staging folder must be removed after finishDownload failure", Files.exists(staging));
    }

    @Test
    public void cleanupAfterDownloadFailedRemovesManifestStaging() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-failed-cleanup");
        tempDir.toFile().deleteOnExit();
        final String dest = stagingDest("failed0001");
        Files.createDirectories(tempDir.resolve(dest));

        final PrefsHarness harness = updaterWithPrefs(tempDir);
        harness.updater.cleanupManifestStagingAfterDownloadFailed("bundleFail", dest, true);

        assertFalse(Files.exists(tempDir.resolve(dest)));
    }

    @Test
    public void cleanupAfterDownloadCancelledRemovesManifestStaging() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-cancel-cleanup");
        tempDir.toFile().deleteOnExit();
        final String dest = stagingDest("cancel0001");
        Files.createDirectories(tempDir.resolve(dest));

        final PrefsHarness harness = updaterWithPrefs(tempDir);
        harness.store.put("bundleCan1" + CapgoUpdater.MANIFEST_DEST_SUFFIX, dest);

        harness.updater.cleanupManifestStagingAfterDownloadCancelled("bundleCan1");

        assertFalse(Files.exists(tempDir.resolve(dest)));
    }

    @Test
    public void cancellationWaitsForLastRunButPreemptionRetainsStaging() throws Exception {
        Path root = Files.createTempDirectory("capgo-cancel-drain");
        root.toFile().deleteOnExit();
        String dest = stagingDest("cancel0002");
        Path staging = Files.createDirectories(root.resolve(dest));
        PrefsHarness harness = updaterWithPrefs(root);
        harness.store.put("bundleCan2" + CapgoUpdater.MANIFEST_DEST_SUFFIX, dest);
        DownloadService.registerManifestStagingRun(dest);
        DownloadService.unregisterManifestStagingRun(dest);
        assertTrue(Files.exists(staging));
        DownloadService.registerManifestStagingRun(dest);
        try {
            harness.updater.cleanupManifestStagingAfterDownloadCancelled("bundleCan2");
            assertTrue(Files.exists(staging));
        } finally {
            DownloadService.unregisterManifestStagingRun(dest);
        }
        assertFalse(Files.exists(staging));
    }

    @Test
    public void downloadBackgroundOrphanRestartClearsStaleManifestStaging() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-orphan-bg");
        tempDir.toFile().deleteOnExit();
        final String bundleId = "orphnBnd01";
        final String version = "2.0.0";
        final String dest = stagingDest("orphnStg01");
        Files.createDirectories(tempDir.resolve(dest));

        final PrefsHarness harness = updaterWithPrefs(tempDir);
        harness.store.put(bundleId + "_info", new BundleInfo(bundleId, version, BundleStatus.DOWNLOADING, new Date(), "").toString());
        harness.store.put(bundleId + CapgoUpdater.MANIFEST_DEST_SUFFIX, dest);
        setIoExecutor(harness.updater, directExecutor());

        final Context appContext = mock(Context.class);
        when(appContext.getApplicationContext()).thenReturn(appContext);
        harness.updater.appContext = appContext;

        final MutableLiveData<List<WorkInfo>> liveData = new MutableLiveData<>(Collections.emptyList());
        final JSONArray manifest = new JSONArray();

        try (
            MockedStatic<WorkManager> workManagerStatic = mockStatic(WorkManager.class);
            MockedStatic<DownloadWorkerManager> downloadWorkerStatic = mockStatic(DownloadWorkerManager.class)
        ) {
            downloadWorkerStatic.when(() -> DownloadWorkerManager.isVersionDownloading(any(Context.class), eq(version))).thenReturn(true);
            downloadWorkerStatic
                .when(() -> DownloadWorkerManager.cancelOrphanedDownloads(any(Context.class), eq(version), any(), any()))
                .thenAnswer((invocation) -> {
                    invocation.<java.util.function.Consumer<String>>getArgument(3).accept(bundleId);
                    return true;
                });
            downloadWorkerStatic
                .when(() ->
                    DownloadWorkerManager.enqueueDownload(
                        any(Context.class),
                        any(String.class),
                        any(String.class),
                        any(String.class),
                        any(String.class),
                        any(String.class),
                        any(String.class),
                        any(String.class),
                        any(String.class),
                        anyBoolean(),
                        anyBoolean(),
                        any(String.class),
                        any(String.class),
                        anyBoolean(),
                        any(String.class),
                        any(String.class),
                        any(String.class),
                        any(String.class),
                        any(String.class),
                        any(String.class),
                        any(String.class),
                        any(String.class),
                        anyBoolean(),
                        org.mockito.ArgumentMatchers.anyLong(),
                        any(),
                        any(),
                        any(),
                        anyBoolean()
                    )
                )
                .thenAnswer((invocation) -> null);
            final WorkManager workManager = mock(WorkManager.class);
            workManagerStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(workManager);
            when(workManager.getWorkInfosForUniqueWorkLiveData(any(String.class))).thenReturn(liveData);

            final String newId = harness.updater.downloadBackground("https://example.com/update.zip", version, "", "", manifest, false);
            assertNotNull(newId);
            assertFalse(bundleId.equals(newId));
        }

        assertFalse("Stale manifest staging folder must be removed on orphan restart", Files.exists(tempDir.resolve(dest)));
        assertFalse(
            "Stale manifest dest record must be cleared on orphan restart",
            harness.store.containsKey(bundleId + CapgoUpdater.MANIFEST_DEST_SUFFIX)
        );
        assertEquals(BundleStatus.ERROR, harness.updater.getBundleInfo(bundleId).getStatus());
        assertFalse(
            "Stale manifest staging dest must not remain active after orphan restart",
            harness.updater.activeManifestStagingDests().contains(dest)
        );
        assertEquals(
            "Restarted manifest download should track one new staging dest",
            1,
            harness.updater.activeManifestStagingDests().size()
        );
    }

    @Test
    public void observeWorkProgressFailedManifestRemovesStagingFolder() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-work-failed");
        tempDir.toFile().deleteOnExit();
        final String bundleId = "workFailed";
        final String dest = stagingDest("workFail01");
        Files.createDirectories(tempDir.resolve(dest));

        final PrefsHarness harness = updaterWithPrefs(tempDir);
        setIoExecutor(harness.updater, directExecutor());

        final Context appContext = mock(Context.class);
        when(appContext.getApplicationContext()).thenReturn(appContext);
        harness.updater.appContext = appContext;

        final MutableLiveData<List<WorkInfo>> liveData = new MutableLiveData<>();
        final WorkInfo workInfo = mock(WorkInfo.class);
        final Data failedData = new Data.Builder()
            .putString(DownloadService.FILEDEST, dest)
            .putString(DownloadService.VERSION, "3.0.0")
            .putBoolean(DownloadService.IS_MANIFEST, true)
            .putString(DownloadService.ERROR, "download_fail")
            .build();
        when(workInfo.getState()).thenReturn(WorkInfo.State.FAILED);
        when(workInfo.getOutputData()).thenReturn(failedData);
        when(workInfo.getProgress()).thenReturn(Data.EMPTY);

        try (
            MockedStatic<WorkManager> workManagerStatic = mockStatic(WorkManager.class);
            MockedStatic<DownloadWorkerManager> downloadWorkerStatic = mockStatic(DownloadWorkerManager.class)
        ) {
            downloadWorkerStatic
                .when(() -> DownloadWorkerManager.cancelBundleDownload(any(Context.class), any(String.class), any(String.class)))
                .thenAnswer((invocation) -> null);
            final WorkManager workManager = mock(WorkManager.class);
            workManagerStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(workManager);
            when(workManager.getWorkInfosForUniqueWorkLiveData("bundle_" + bundleId + "_3.0.0")).thenReturn(liveData);

            final Method observe = CapgoUpdater.class.getDeclaredMethod(
                "observeWorkProgress",
                Context.class,
                String.class,
                String.class,
                boolean.class
            );
            observe.setAccessible(true);
            observe.invoke(harness.updater, appContext, bundleId, "3.0.0", false);

            ShadowLooper.idleMainLooper();
            liveData.setValue(List.of(workInfo));
            ShadowLooper.idleMainLooper();
        }

        assertFalse("FAILED work progress must delete manifest staging", Files.exists(tempDir.resolve(dest)));
    }

    @Test
    public void observeWorkProgressCancelledManifestRemovesStagingFolder() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-work-cancel");
        tempDir.toFile().deleteOnExit();
        final String bundleId = "workCan001";
        final String dest = stagingDest("workCanc01");
        Files.createDirectories(tempDir.resolve(dest));

        final PrefsHarness harness = updaterWithPrefs(tempDir);
        setIoExecutor(harness.updater, directExecutor());
        harness.store.put(bundleId + CapgoUpdater.MANIFEST_DEST_SUFFIX, dest);

        final Context appContext = mock(Context.class);
        when(appContext.getApplicationContext()).thenReturn(appContext);
        harness.updater.appContext = appContext;

        final MutableLiveData<List<WorkInfo>> liveData = new MutableLiveData<>();
        final WorkInfo workInfo = mock(WorkInfo.class);
        when(workInfo.getState()).thenReturn(WorkInfo.State.CANCELLED);
        when(workInfo.getProgress()).thenReturn(Data.EMPTY);

        try (MockedStatic<WorkManager> workManagerStatic = mockStatic(WorkManager.class)) {
            final WorkManager workManager = mock(WorkManager.class);
            workManagerStatic.when(() -> WorkManager.getInstance(any(Context.class))).thenReturn(workManager);
            when(workManager.getWorkInfosForUniqueWorkLiveData("bundle_" + bundleId + "_4.0.0")).thenReturn(liveData);

            final Method observe = CapgoUpdater.class.getDeclaredMethod(
                "observeWorkProgress",
                Context.class,
                String.class,
                String.class,
                boolean.class
            );
            observe.setAccessible(true);
            observe.invoke(harness.updater, appContext, bundleId, "4.0.0", false);

            ShadowLooper.idleMainLooper();
            liveData.setValue(List.of(workInfo));
            ShadowLooper.idleMainLooper();
        }

        assertFalse("CANCELLED work progress must delete manifest staging", Files.exists(tempDir.resolve(dest)));
    }
}
