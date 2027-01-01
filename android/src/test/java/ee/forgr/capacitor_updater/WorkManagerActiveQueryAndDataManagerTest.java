package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;

import android.content.Context;
import androidx.work.Configuration;
import androidx.work.Data;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import androidx.work.WorkQuery;
import androidx.work.impl.WorkManagerImpl;
import androidx.work.impl.WorkManagerImplExtKt;
import androidx.work.impl.model.WorkName;
import androidx.work.impl.model.WorkNameDao;
import androidx.work.impl.model.WorkSpec;
import androidx.work.impl.model.WorkSpecDao;
import androidx.work.impl.model.WorkTag;
import androidx.work.impl.model.WorkTagDao;
import androidx.work.impl.utils.taskexecutor.TaskExecutor;
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public class WorkManagerActiveQueryAndDataManagerTest {

    private Context context;
    private WorkManagerImpl workManager;
    private ExecutorService bgExecutor;

    static WorkQuery unfinishedTagQuery(String tag) {
        return argThat((query) -> matchesUnfinishedStates(query) && Collections.singletonList(tag).equals(query.getTags()));
    }

    static WorkQuery anyUnfinishedTagQuery() {
        return argThat((query) -> matchesUnfinishedStates(query) && query.getTags().size() == 1);
    }

    private static boolean matchesUnfinishedStates(WorkQuery query) {
        return (
            query != null &&
            query.getStates().size() == 3 &&
            query.getStates().contains(WorkInfo.State.ENQUEUED) &&
            query.getStates().contains(WorkInfo.State.RUNNING) &&
            query.getStates().contains(WorkInfo.State.BLOCKED)
        );
    }

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        resetWorkManager();
        bgExecutor = Executors.newSingleThreadExecutor();
        Configuration config = new Configuration.Builder().setExecutor(bgExecutor).setTaskExecutor(bgExecutor).build();
        WorkManagerTaskExecutor taskExecutor = new WorkManagerTaskExecutor(bgExecutor);
        Class<?> dbClass = Class.forName("androidx.work.impl.WorkDatabase");
        Object db = dbClass
            .getMethod("create", Context.class, java.util.concurrent.Executor.class, androidx.work.Clock.class, boolean.class)
            .invoke(null, context, taskExecutor.getSerialTaskExecutor(), config.getClock(), false);
        Object trackers = Class.forName("androidx.work.impl.constraints.trackers.Trackers")
            .getConstructor(Context.class, TaskExecutor.class)
            .newInstance(context, taskExecutor);
        Object processor = Class.forName("androidx.work.impl.Processor")
            .getConstructor(Context.class, Configuration.class, TaskExecutor.class, dbClass)
            .newInstance(context, config, taskExecutor, db);
        workManager = (WorkManagerImpl) WorkManagerImplExtKt.class
            .getMethod(
                "createWorkManager",
                Context.class,
                Configuration.class,
                TaskExecutor.class,
                dbClass,
                trackers.getClass(),
                processor.getClass(),
                kotlin.jvm.functions.Function6.class
            )
            .invoke(null, context, config, taskExecutor, db, trackers, processor, WorkManagerImplExtKt.schedulers());
        WorkManagerImpl.setDelegate(workManager);
        setDownloadWorkerManagerInitialized(true);
        DataManager.getInstance().clearAllManifests();
    }

    @After
    public void tearDown() throws Exception {
        DataManager.getInstance().clearAllManifests();
        if (workManager != null) {
            workManager.closeDatabase();
            workManager = null;
        }
        if (bgExecutor != null) {
            bgExecutor.shutdownNow();
            bgExecutor.awaitTermination(5, TimeUnit.SECONDS);
            bgExecutor = null;
        }
        resetWorkManager();
    }

    private static void resetWorkManager() throws Exception {
        WorkManagerImpl.setDelegate(null);
        setDownloadWorkerManagerInitialized(false);
    }

    private static void setDownloadWorkerManagerInitialized(boolean value) throws Exception {
        Field initialized = DownloadWorkerManager.class.getDeclaredField("isInitialized");
        initialized.setAccessible(true);
        initialized.setBoolean(null, value);
    }

    private UUID insertWorkRow(
        WorkSpecDao workSpecDao,
        WorkTagDao workTagDao,
        WorkNameDao workNameDao,
        String id,
        String version,
        WorkInfo.State state,
        boolean includePluginTag
    ) {
        OneTimeWorkRequest.Builder builder = new OneTimeWorkRequest.Builder(DownloadService.class)
            .setInputData(new Data.Builder().putString(DownloadService.ID, id).putString(DownloadService.VERSION, version).build())
            .addTag(id)
            .addTag(version);
        if (includePluginTag) {
            builder.addTag("capacitor_updater_download");
        }
        OneTimeWorkRequest req = builder.build();
        WorkSpec spec = req.getWorkSpec();
        spec.state = state;
        workSpecDao.insertWorkSpec(spec);
        for (String tag : req.getTags()) {
            workTagDao.insert(new WorkTag(tag, spec.id));
        }
        workNameDao.insert(new WorkName(DownloadWorkerManager.uniqueDownloadName(id, version), spec.id));
        return req.getId();
    }

    private void runDbTransaction(DbWork action) throws Exception {
        Object db = workManager.getWorkDatabase();
        Class<?> dbClass = db.getClass();
        Method clearAllTables = dbClass.getMethod("clearAllTables");
        Method runInTransaction = dbClass.getMethod("runInTransaction", Runnable.class);
        WorkSpecDao workSpecDao = (WorkSpecDao) dbClass.getMethod("workSpecDao").invoke(db);
        WorkTagDao workTagDao = (WorkTagDao) dbClass.getMethod("workTagDao").invoke(db);
        WorkNameDao workNameDao = (WorkNameDao) dbClass.getMethod("workNameDao").invoke(db);
        bgExecutor
            .submit(() -> {
                try {
                    clearAllTables.invoke(db);
                    runInTransaction.invoke(db, (Runnable) () -> action.run(workSpecDao, workTagDao, workNameDao));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            })
            .get(10, TimeUnit.SECONDS);
    }

    @FunctionalInterface
    private interface DbWork {
        void run(WorkSpecDao workSpecDao, WorkTagDao workTagDao, WorkNameDao workNameDao);
    }

    private static JSONArray sampleManifest(int entries, String prefix) throws Exception {
        JSONArray manifest = new JSONArray();
        String hash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        for (int i = 0; i < entries; i++) {
            JSONObject entry = new JSONObject();
            entry.put("file_name", prefix + "/chunk-" + i + ".js.br");
            entry.put("file_hash", hash);
            entry.put("download_url", "https://cdn.example.com/" + prefix + "/chunk-" + i + ".js.br");
            manifest.put(entry);
        }
        return manifest;
    }

    @Test
    @SuppressWarnings("unchecked")
    public void unfinishedWorkQueryFiltersStrictlyToActiveStates() throws Exception {
        WorkManager mocked = org.mockito.Mockito.mock(WorkManager.class);
        com.google.common.util.concurrent.ListenableFuture<List<WorkInfo>> emptyFuture = org.mockito.Mockito.mock(
            com.google.common.util.concurrent.ListenableFuture.class
        );
        org.mockito.Mockito.when(
            emptyFuture.get(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(TimeUnit.class))
        ).thenReturn(Collections.emptyList());
        org.mockito.ArgumentCaptor<WorkQuery> captor = org.mockito.ArgumentCaptor.forClass(WorkQuery.class);
        org.mockito.Mockito.when(mocked.getWorkInfos(captor.capture())).thenReturn(emptyFuture);

        try (var wmStatic = org.mockito.Mockito.mockStatic(WorkManager.class)) {
            wmStatic.when(() -> WorkManager.getInstance(context)).thenReturn(mocked);
            Set<String> tags = DownloadWorkerManager.getAllUnfinishedDownloadTags(context);
            assertNotNull(tags);
            assertTrue(tags.isEmpty());
            assertEquals(DownloadWorkerManager.ActiveDownloadState.UNKNOWN, DownloadWorkerManager.getVersionDownloadState(context, null));
        }

        WorkQuery query = captor.getValue();
        assertEquals(Collections.singletonList("capacitor_updater_download"), query.getTags());
        assertEquals(3, query.getStates().size());
        assertTrue(query.getStates().contains(WorkInfo.State.ENQUEUED));
        assertTrue(query.getStates().contains(WorkInfo.State.RUNNING));
        assertTrue(query.getStates().contains(WorkInfo.State.BLOCKED));
        assertFalse(query.getStates().contains(WorkInfo.State.SUCCEEDED));
        assertFalse(query.getStates().contains(WorkInfo.State.FAILED));
        assertFalse(query.getStates().contains(WorkInfo.State.CANCELLED));
    }

    @Test
    public void activeWorkQueriesIgnoreHundredsOfTerminalRowsAndPreserveHostWorkers() throws Exception {
        final UUID[] ids = new UUID[5];
        runDbTransaction((specDao, tagDao, nameDao) -> {
            WorkInfo.State[] terminalStates = new WorkInfo.State[] {
                WorkInfo.State.SUCCEEDED,
                WorkInfo.State.FAILED,
                WorkInfo.State.CANCELLED
            };
            for (int i = 0; i < 600; i++) {
                String version = i % 20 == 0 ? "v-terminal-shared" : "v-done-" + i;
                insertWorkRow(specDao, tagDao, nameDao, "done-" + i, version, terminalStates[i % terminalStates.length], true);
            }
            // Add one finished host-app worker (must NOT be pruned).
            ids[3] = insertWorkRow(specDao, tagDao, nameDao, "host-app-job", "host-v1", WorkInfo.State.SUCCEEDED, false);
            // Add one finished plugin worker to verify terminal-state queries still see it.
            ids[4] = insertWorkRow(specDao, tagDao, nameDao, "terminal-observed", "v-term-obs", WorkInfo.State.SUCCEEDED, true);
            // Add all three unfinished states: ENQUEUED, RUNNING, BLOCKED.
            ids[0] = insertWorkRow(specDao, tagDao, nameDao, "active-enqueued", "v-enq", WorkInfo.State.ENQUEUED, true);
            ids[1] = insertWorkRow(specDao, tagDao, nameDao, "active-running", "v-run", WorkInfo.State.RUNNING, true);
            ids[2] = insertWorkRow(specDao, tagDao, nameDao, "active-blocked", "v-blk", WorkInfo.State.BLOCKED, true);
        });

        Set<String> allTags = DownloadWorkerManager.getAllUnfinishedDownloadTags(context);
        assertNotNull(allTags);
        assertTrue(allTags.contains("capacitor_updater_download"));
        assertTrue(allTags.contains("active-enqueued"));
        assertTrue(allTags.contains("active-running"));
        assertTrue(allTags.contains("active-blocked"));
        assertTrue(allTags.contains("v-enq"));
        assertTrue(allTags.contains("v-run"));
        assertTrue(allTags.contains("v-blk"));
        assertFalse(allTags.contains("done-0"));
        assertFalse(allTags.contains("done-599"));
        assertFalse(allTags.contains("v-terminal-shared"));
        assertFalse(allTags.contains("terminal-observed"));
        assertFalse(allTags.contains("host-app-job"));

        Set<String> userTags = DownloadWorkerManager.getUnfinishedDownloadTags(context);
        assertNotNull(userTags);
        assertFalse(userTags.contains("capacitor_updater_download"));
        assertTrue(userTags.contains("active-enqueued"));
        assertTrue(userTags.contains("active-running"));
        assertTrue(userTags.contains("active-blocked"));

        assertEquals(DownloadWorkerManager.ActiveDownloadState.ACTIVE, DownloadWorkerManager.getVersionDownloadState(context, "v-enq"));
        assertEquals(DownloadWorkerManager.ActiveDownloadState.ACTIVE, DownloadWorkerManager.getVersionDownloadState(context, "v-run"));
        assertEquals(DownloadWorkerManager.ActiveDownloadState.ACTIVE, DownloadWorkerManager.getVersionDownloadState(context, "v-blk"));
        assertEquals(
            DownloadWorkerManager.ActiveDownloadState.INACTIVE,
            DownloadWorkerManager.getVersionDownloadState(context, "v-terminal-shared")
        );
        assertEquals(
            DownloadWorkerManager.ActiveDownloadState.INACTIVE,
            DownloadWorkerManager.getVersionDownloadState(context, "v-done-42")
        );

        assertTrue(DownloadWorkerManager.isBundleWorkUnfinished(context, "active-enqueued"));
        assertFalse(DownloadWorkerManager.isBundleWorkUnfinished(context, "active-enqueued", ids[0]));
        assertTrue(DownloadWorkerManager.isBundleWorkUnfinished(context, "active-running"));
        assertTrue(DownloadWorkerManager.isBundleWorkUnfinished(context, "active-blocked"));
        assertFalse(DownloadWorkerManager.isBundleWorkUnfinished(context, "done-0"));
        assertFalse(DownloadWorkerManager.isBundleWorkUnfinished(context, "terminal-observed"));

        // Verify unique-work / by-ID callers that inspect terminal states still see SUCCEEDED work,
        // and host-app finished work is untouched (pruneWork was never called).
        List<WorkInfo> terminalUnique = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(DownloadWorkerManager.uniqueDownloadName("terminal-observed", "v-term-obs"))
            .get(5, TimeUnit.SECONDS);
        assertEquals(1, terminalUnique.size());
        assertEquals(WorkInfo.State.SUCCEEDED, terminalUnique.get(0).getState());
        DownloadWorkerManager.ObservedWork observed = new DownloadWorkerManager.ObservedWork(
            DownloadWorkerManager.uniqueDownloadName("terminal-observed", "v-term-obs"),
            ids[4]
        );
        assertEquals(ids[4], observed.select(terminalUnique).getId());

        WorkInfo hostWork = WorkManager.getInstance(context).getWorkInfoById(ids[3]).get(5, TimeUnit.SECONDS);
        assertNotNull(hostWork);
        assertEquals(WorkInfo.State.SUCCEEDED, hostWork.getState());
    }

    @Test
    public void cleanupFinishedManifestsSweepsTerminalSnapshotsAndKeepsActiveOnes() throws Exception {
        runDbTransaction((specDao, tagDao, nameDao) -> {
            for (int i = 0; i < 200; i++) {
                insertWorkRow(specDao, tagDao, nameDao, "old-" + i, "v-old-" + i, WorkInfo.State.SUCCEEDED, true);
            }
            insertWorkRow(specDao, tagDao, nameDao, "active-snap", "v-active", WorkInfo.State.RUNNING, true);
        });

        DataManager data = DataManager.getInstance();
        try {
            data.setManifest("old-1", sampleManifest(5, "old"));
            data.persistManifest(context, "old-1");
            data.setManifest("active-snap", sampleManifest(5, "active"));
            data.persistManifest(context, "active-snap");
            // Simulate cold launch: in-memory maps cleared, disk snapshots remain.
            data.clearAllManifests();
            assertTrue(DataManager.hasSnapshot(context, "old-1"));
            assertTrue(DataManager.hasSnapshot(context, "active-snap"));

            data.cleanupFinishedManifests(context);
            assertFalse(DataManager.hasSnapshot(context, "old-1"));
            assertTrue(DataManager.hasSnapshot(context, "active-snap"));
        } finally {
            data.clearManifest(context, "old-1");
            data.clearManifest(context, "active-snap");
        }
    }

    @Test
    public void queuedManifestUsesInMemoryFastPathIsolatesMutationInvalidatesAndFallsBackToDisk() throws Exception {
        DataManager data = DataManager.getInstance();
        String id = "fastpath-01";
        String version = "3.0.0";
        UUID req1 = UUID.randomUUID();
        UUID req2 = UUID.randomUUID();
        try {
            JSONArray original = sampleManifest(50, "v3");
            String expectedJson = original.toString();
            data.setManifest(id, original);
            byte[] captured = data.captureManifest(id);

            // Mutate caller's staged JSONArray (both nested entry and array length) BEFORE prepareManifest.
            original.getJSONObject(0).put("file_name", "mutated-before-prepare.js");
            original.put(new JSONObject().put("file_name", "extra-before-prepare.js"));

            String digest1 = data.prepareManifest(context, id, req1, captured, version, original, new Data.Builder());

            // Mutate caller's staged JSONArray AGAIN AFTER prepareManifest.
            original.getJSONObject(1).put("file_name", "mutated-after-prepare.js");

            JSONArray firstRead = data.queuedManifest(id, digest1, req1, version);
            JSONArray secondRead = data.queuedManifest(id, digest1, req1, version);
            assertNotNull(firstRead);
            assertSame("Same-process retries should reuse cached parsed JSONArray", firstRead, secondRead);
            assertNotSame("Cached snapshot must be isolated from caller's mutable JSONArray", original, firstRead);
            assertEquals(50, firstRead.length());
            assertEquals(expectedJson, firstRead.toString());
            assertEquals("v3/chunk-0.js.br", firstRead.getJSONObject(0).getString("file_name"));
            assertEquals("v3/chunk-1.js.br", firstRead.getJSONObject(1).getString("file_name"));

            // Digest mismatch or unknown requestId must return null.
            assertNull(data.queuedManifest(id, "0".repeat(64), req1, version));
            assertNull(data.queuedManifest(id, digest1, UUID.randomUUID(), version));

            // Overwriting with a new manifest + requestId keeps req1 isolated and serves req2 cleanly.
            JSONArray updated = sampleManifest(20, "v4");
            String updatedJson = updated.toString();
            data.setManifest(id, updated);
            byte[] captured2 = data.captureManifest(id);
            String digest2 = data.prepareManifest(context, id, req2, captured2, "4.0.0", updated, new Data.Builder());
            assertEquals(expectedJson, data.queuedManifest(id, digest1, req1, version).toString());
            assertEquals(updatedJson, data.queuedManifest(id, digest2, req2, "4.0.0").toString());

            // Rollback invalidates req1 without disturbing req2.
            data.rollbackEnqueue(id, req1);
            assertNull(data.queuedManifest(id, digest1, req1, version));
            assertEquals(updatedJson, data.queuedManifest(id, digest2, req2, "4.0.0").toString());

            // Simulate process restart: clear all in-memory state, verify queuedManifest returns null
            // and loadManifest seamlessly restores exact entries from disk.
            data.clearAllManifests();
            assertNull(data.queuedManifest(id, digest2, req2, "4.0.0"));
            JSONArray fromDisk = data.loadManifest(context, id, digest2);
            assertNotNull(fromDisk);
            assertEquals(20, fromDisk.length());
            assertEquals(updatedJson, fromDisk.toString());
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void queuedManifestRawBytesFallbackCachesLazilyAndRejectsInvalidJson() throws Exception {
        DataManager data = DataManager.getInstance();
        String id = "rawbytes-01";
        UUID validReq = UUID.randomUUID();
        UUID invalidReq = UUID.randomUUID();
        try {
            byte[] rawValid = sampleManifest(10, "raw").toString().getBytes(StandardCharsets.UTF_8);
            String validDigest = data.persistManifest(context, id, validReq, rawValid, "1.0.0");
            JSONArray first = data.queuedManifest(id, validDigest, validReq, "1.0.0");
            JSONArray second = data.queuedManifest(id, validDigest, validReq, "1.0.0");
            assertNotNull(first);
            assertSame(first, second);
            assertEquals(10, first.length());

            byte[] rawInvalid = "{not-a-json-array".getBytes(StandardCharsets.UTF_8);
            String invalidDigest = data.persistManifest(context, id, invalidReq, rawInvalid, "1.0.1");
            assertThrows(IOException.class, () -> data.queuedManifest(id, invalidDigest, invalidReq, "1.0.1"));
        } finally {
            data.clearManifest(context, id);
        }
    }

    @Test
    public void detachManifestObserverPreservesSiblingCachedFastPath() throws Exception {
        DataManager data = DataManager.getInstance();
        String id = "detach-cache-01";
        UUID first = UUID.randomUUID();
        UUID sibling = UUID.randomUUID();
        try {
            JSONArray manifest = sampleManifest(15, "shared");
            String expected = manifest.toString();
            data.setManifest(id, manifest);
            byte[] captured = data.captureManifest(id);
            String digest = data.prepareManifest(context, id, first, captured, "1.0.0", manifest, new Data.Builder());
            data.markSubmitted(id, first);
            assertEquals(digest, data.prepareManifest(context, id, sibling, captured, "2.0.0", manifest, new Data.Builder()));
            data.markSubmitted(id, sibling);

            JSONArray beforeDetach = data.queuedManifest(id, digest, sibling, "2.0.0");
            assertEquals(first, data.detachManifestObserver(id, "1.0.0", first));
            assertNull(data.queuedManifest(id, digest, first, "1.0.0"));
            JSONArray afterDetach = data.queuedManifest(id, digest, sibling, "2.0.0");
            assertSame(beforeDetach, afterDetach);
            assertEquals(expected, afterDetach.toString());
        } finally {
            data.clearManifest(context, id);
        }
    }
}
