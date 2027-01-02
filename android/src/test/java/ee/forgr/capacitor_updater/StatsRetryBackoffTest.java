package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** Drives the stats queue one simulated second at a time. */
@RunWith(RobolectricTestRunner.class)
public class StatsRetryBackoffTest {

    private static final int MAX_BACKOFF_SECONDS = 60;

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private final AtomicLong nowNanos = new AtomicLong();
    private final AtomicInteger attempts = new AtomicInteger();
    private final List<List<String>> received = new CopyOnWriteArrayList<>();
    private final List<CapgoUpdater> updaters = new ArrayList<>();
    /** Runs on the server while a stats request is in flight. */
    private volatile Runnable whileSending = () -> {};
    private volatile MockResponse response = new MockResponse().setResponseCode(200);
    private MockWebServer server;
    private OkHttpClient originalClient;
    private File directory;

    @Before
    public void setUp() throws Exception {
        CapgoUpdater.configureStatsFlushForTests(null, false);
        DownloadService.setHttpsOnly(false);
        setStatic("rateLimitBlockedUntilMs", 0L);
        // The one-off rate_limit_reached event is not part of the queue.
        setStatic("rateLimitStatisticSent", true);
        directory = temporary.newFolder();
        originalClient = DownloadService.sharedClient;
        DownloadService.sharedClient = originalClient
            .newBuilder()
            .readTimeout(150, TimeUnit.MILLISECONDS)
            .addInterceptor((chain) -> {
                attempts.incrementAndGet();
                return chain.proceed(chain.request());
            })
            .build();
        server = new MockWebServer();
        server.setDispatcher(
            new Dispatcher() {
                @Override
                public MockResponse dispatch(final RecordedRequest request) {
                    if (!"/stats".equals(request.getPath())) return new MockResponse().setResponseCode(200).setBody("{}");
                    try {
                        final JSONArray events = new JSONArray(request.getBody().clone().readUtf8());
                        received.add(eventField(events, "action"));
                    } catch (final Exception e) {
                        throw new IllegalStateException(e);
                    }
                    whileSending.run();
                    return response.clone();
                }
            }
        );
        server.start();
    }

    @After
    public void tearDown() throws Exception {
        for (final CapgoUpdater updater : updaters) updater.shutdown(false);
        DownloadService.sharedClient = originalClient;
        DownloadService.setHttpsOnly(true);
        CapgoUpdater.resetStatsFlushForTests();
        setStatic("rateLimitBlockedUntilMs", 0L);
        setStatic("rateLimitStatisticSent", false);
        server.shutdown();
    }

    @Test
    public void flushSplitsMixedAppIdBatches() throws Exception {
        final CapgoUpdater updater = newUpdater();
        updater.appId = "app.b";
        updater.deviceID = "device";
        updater.enqueueStats("from_a", "1.0.0", "", null, null, "app.a");
        updater.enqueueStats("from_b", "1.0.0", "", null, null, "app.b");
        tick(updater);
        tick(updater);
        assertEquals(2, received.size());
        assertEquals(List.of("from_a"), received.get(0));
        assertEquals(List.of("from_b"), received.get(1));
        assertEquals(List.of(), updater.pendingStatsActionsForTests());
        assertEquals("app.a", requestAppId());
        assertEquals("app.b", requestAppId());
    }

    @Test
    public void http500RetriesBackOffToTheCap() throws Exception {
        response = new MockResponse().setResponseCode(500);
        assertHourLongOutageBacksOff(newUpdater());
    }

    @Test
    public void http408RetriesBackOffToTheCap() throws Exception {
        response = new MockResponse().setResponseCode(408).setSocketPolicy(SocketPolicy.DISCONNECT_AT_END);
        final CapgoUpdater updater = newUpdater();
        updater.enqueuePendingStatsEventForTests("a");
        ticks(updater, 60);
        assertTrue("attempts " + attempts.get(), attempts.get() <= 9);
        assertEquals(List.of("a"), updater.pendingStatsActionsForTests());
    }

    @Test
    public void http429WithoutHintBacksOffToTheCap() throws Exception {
        response = new MockResponse().setResponseCode(429).setBody("{\"error\":\"busy\"}");
        assertHourLongOutageBacksOff(newUpdater());
    }

    @Test
    public void refusedConnectionBacksOffToTheCap() throws Exception {
        final CapgoUpdater updater = newUpdater();
        server.shutdown();
        assertHourLongOutageBacksOff(updater);
    }

    @Test
    public void timeoutBacksOff() throws Exception {
        response = new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE);
        final CapgoUpdater updater = newUpdater();
        updater.enqueuePendingStatsEventForTests("a");
        ticks(updater, 30);
        assertTrue("attempts " + attempts.get(), attempts.get() >= 4 && attempts.get() <= 7);
        assertEquals(List.of("a"), updater.pendingStatsActionsForTests());
    }

    @Test
    public void healthyServerReceivesEachEventOnTheNextTick() throws Exception {
        final CapgoUpdater updater = newUpdater();
        for (int i = 0; i < 5; i++) {
            updater.enqueuePendingStatsEventForTests("event" + i);
            tick(updater);
            assertEquals(List.of("event" + i), received.get(i));
        }
        ticks(updater, 5);
        assertEquals(5, attempts.get());
        assertEquals(List.of(), persistedActions());
    }

    @Test
    public void recoveryAfterOutageDeliversEveryEventOnceInOrder() throws Exception {
        response = new MockResponse().setResponseCode(503);
        final CapgoUpdater updater = newUpdater();
        final AtomicInteger callbacks = new AtomicInteger();
        updater.sendStats("first", "1.0.0", "", Collections.emptyMap(), callbacks::incrementAndGet);
        ticks(updater, 1200);
        updater.sendStats("second", "1.0.0", "", Collections.emptyMap(), callbacks::incrementAndGet);
        assertEquals(0, callbacks.get());

        received.clear();
        response = new MockResponse().setResponseCode(200);
        ticks(updater, MAX_BACKOFF_SECONDS + 1);
        assertEquals(List.of(List.of("first", "second")), received);
        assertEquals(2, callbacks.get());
        assertEquals(List.of(), persistedActions());

        // Success ends the backoff: the next event leaves on the next tick.
        updater.enqueuePendingStatsEventForTests("third");
        tick(updater);
        assertEquals(List.of("third"), received.get(1));
    }

    @Test
    public void permanentRejectionEndsTheBackoff() throws Exception {
        response = new MockResponse().setResponseCode(500);
        final CapgoUpdater updater = newUpdater();
        updater.enqueuePendingStatsEventForTests("dropped");
        ticks(updater, 100);
        response = new MockResponse().setResponseCode(400);
        ticks(updater, MAX_BACKOFF_SECONDS);
        assertEquals(0, updater.pendingStatsCount());

        received.clear();
        response = new MockResponse().setResponseCode(200);
        updater.enqueuePendingStatsEventForTests("next");
        tick(updater);
        assertEquals(List.of(List.of("next")), received);
    }

    @Test
    public void resetSendsOnTheNextTickAndRestartsTheBackoff() throws Exception {
        response = new MockResponse().setResponseCode(500);
        final CapgoUpdater updater = newUpdater();
        updater.enqueuePendingStatsEventForTests("a");
        ticks(updater, 600);
        final int before = attempts.get();
        updater.resetStatsBackoff();
        tick(updater);
        assertEquals(before + 1, attempts.get());
        tick(updater);
        assertEquals("the first delay after a reset is at most 1 s", before + 2, attempts.get());
    }

    @Test
    public void retryAfterStillControlsTheRetryWhenPresent() throws Exception {
        response = new MockResponse().setResponseCode(429).setHeader("Retry-After", "60");
        final CapgoUpdater updater = newUpdater();
        updater.enqueuePendingStatsEventForTests("a");
        ticks(updater, 600);
        updater.resetStatsBackoff();
        tick(updater);
        assertEquals("neither the backoff nor a reset may bypass Retry-After", 1, attempts.get());

        setStatic("rateLimitBlockedUntilMs", 1L);
        response = new MockResponse().setResponseCode(200);
        tick(updater);
        assertEquals(List.of("a"), received.get(1));
    }

    @Test
    public void eventsQueuedDuringRetryAfterAreSaved() throws Exception {
        response = new MockResponse().setResponseCode(429).setHeader("Retry-After", "60");
        final CapgoUpdater updater = newUpdater();
        updater.enqueuePendingStatsEventForTests("old");
        tick(updater);
        updater.enqueuePendingStatsEventForTests("new");
        tick(updater);
        assertEquals("saving must not send", 1, attempts.get());
        assertEquals(List.of("old", "new"), persistedActions());
    }

    @Test
    public void eventsQueuedDuringBackoffSurviveAnAppKill() throws Exception {
        response = new MockResponse().setResponseCode(500);
        final CapgoUpdater updater = newUpdater();
        updater.enqueuePendingStatsEventForTests("old");
        ticks(updater, 600);
        waitForBackoffStart(updater);
        final int before = attempts.get();
        updater.enqueuePendingStatsEventForTests("new1");
        updater.enqueuePendingStatsEventForTests("new2");
        tick(updater);
        assertEquals("saving must not send", before, attempts.get());
        assertEquals(List.of("old", "new1", "new2"), persistedActions());

        // No shutdown: the process just dies. The next launch starts without a backoff.
        received.clear();
        response = new MockResponse().setResponseCode(200);
        final CapgoUpdater restarted = newUpdater();
        restarted.restorePendingStats();
        tick(restarted);
        assertEquals(List.of(List.of("old", "new1", "new2")), received);
    }

    @Test
    public void shutdownDuringBackoffPersistsUnsavedEvents() throws Exception {
        response = new MockResponse().setResponseCode(500);
        final CapgoUpdater updater = newUpdater();
        updater.enqueuePendingStatsEventForTests("old");
        ticks(updater, 600);
        updater.enqueuePendingStatsEventForTests("new");
        updater.shutdown(true);
        assertEquals(List.of("old", "new"), persistedActions());
    }

    @Test
    public void fullQueueKeepsTheNewestEventsDuringBackoff() throws Exception {
        response = new MockResponse().setResponseCode(500);
        final CapgoUpdater updater = newUpdater();
        final List<String> expected = new ArrayList<>();
        for (int i = 0; i < 205; i++) {
            updater.sendStats("event" + i, "1.0.0");
            if (i % 50 == 0) tick(updater);
            if (i >= 5) expected.add("event" + i);
        }
        ticks(updater, 30);
        assertEquals(expected, updater.pendingStatsActionsForTests());
        assertEquals(expected, persistedActions());
    }

    @Test
    public void waitingTicksDoNotRewriteTheUnchangedFile() throws Exception {
        response = new MockResponse().setResponseCode(500);
        final CapgoUpdater updater = newUpdater();
        updater.enqueuePendingStatsEventForTests("a");
        ticks(updater, 600);
        waitForBackoffStart(updater);
        final int before = attempts.get();
        assertTrue(pendingFile().setLastModified(1_000_000L));
        ticks(updater, 20);
        assertEquals("nothing may be sent while waiting", before, attempts.get());
        assertEquals("nothing new to save while waiting", 1_000_000L, pendingFile().lastModified());

        updater.enqueuePendingStatsEventForTests("b");
        tick(updater);
        assertNotEquals(1_000_000L, pendingFile().lastModified());
        assertEquals(List.of("a", "b"), persistedActions());
    }

    @Test
    public void batchSurvivesAnotherWriterDuringAFailedSendAndAnAppKill() throws Exception {
        response = new MockResponse().setResponseCode(500);
        final CapgoUpdater updater = newUpdater();
        final CapgoUpdater older = newUpdater();
        final List<List<String>> replaced = new CopyOnWriteArrayList<>();
        whileSending = () -> {
            older.shutdown(true);
            try {
                replaced.add(persistedActions());
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        };
        updater.enqueuePendingStatsEventForTests("a");
        tick(updater);
        assertEquals("the other writer must have erased the batch", List.of(List.of()), replaced);

        // No shutdown: the process just dies before the retry.
        whileSending = () -> {};
        received.clear();
        response = new MockResponse().setResponseCode(200);
        final CapgoUpdater restarted = newUpdater();
        restarted.restorePendingStats();
        tick(restarted);
        assertEquals(List.of(List.of("a")), received);
    }

    @Test
    public void deleteBurstPreservesInFlightFailureAcrossRetry() throws Exception {
        final CapgoUpdater updater = newUpdater();
        final List<String> versions = new ArrayList<>();
        versions.add("previous");
        updater.sendStats("download_fail", "previous");
        for (int i = 0; i < 198; i++) {
            versions.add("obsolete-" + i);
            updater.sendStats("delete", "obsolete-" + i);
        }
        final List<String> firstBatch = new ArrayList<>();
        firstBatch.add("download_fail");
        firstBatch.addAll(Collections.nCopies(198, "delete"));

        response = new MockResponse().setResponseCode(503);
        whileSending = () -> {
            updater.sendStats("delete", "last-slot");
            updater.sendStats("delete", "overflow");
        };
        tick(updater);
        assertEquals(List.of(firstBatch), received);
        assertEquals(versions, requestVersions());
        versions.add("last-slot");
        assertEquals(versions, eventField(new JSONArray(Files.readString(pendingFile().toPath())), "version_name"));
        final List<String> expected = new ArrayList<>(firstBatch);
        expected.add("delete");
        assertEquals(expected, persistedActions());
        assertEquals(expected, updater.pendingStatsActionsForTests());

        whileSending = () -> {};
        response = new MockResponse().setResponseCode(200);
        ticks(updater, MAX_BACKOFF_SECONDS + 1);
        assertEquals(List.of(firstBatch, expected), received);
        assertEquals(versions, requestVersions());
        assertEquals(List.of(), persistedActions());
    }

    @Test
    public void eventQueuedWhileASendFailsIsSaved() throws Exception {
        response = new MockResponse().setResponseCode(500);
        final CapgoUpdater updater = newUpdater();
        whileSending = () -> updater.enqueuePendingStatsEventForTests("during");
        updater.enqueuePendingStatsEventForTests("a");
        tick(updater);
        assertEquals(1, attempts.get());
        assertEquals(List.of("a", "during"), persistedActions());
    }

    @Test
    public void failedWriteIsRetriedDuringBackoff() throws Exception {
        response = new MockResponse().setResponseCode(500);
        final CapgoUpdater updater = newUpdater();
        updater.documentsDir = new File(directory, "missing/dir");
        updater.enqueuePendingStatsEventForTests("a");
        ticks(updater, 20);
        updater.documentsDir = directory;
        waitForBackoffStart(updater);
        assertTrue(pendingFile().delete());
        updater.documentsDir = new File(directory, "missing/dir");
        updater.enqueuePendingStatsEventForTests("b");
        tick(updater);
        final int before = attempts.get();
        updater.documentsDir = directory;
        tick(updater);
        assertEquals("the retry of the write must not need a send", before, attempts.get());
        assertEquals(List.of("a", "b"), persistedActions());
    }

    @Test
    public void successfulUpdatePollingDoesNotDefeatTheBackoff() throws Exception {
        response = new MockResponse().setResponseCode(500);
        final CapgoUpdater updater = newUpdater();
        updater.enqueuePendingStatsEventForTests("a");
        for (int i = 0; i < 60; i++) {
            checkForUpdate(updater);
            tick(updater);
        }
        assertTrue("stats requests " + received.size(), received.size() >= 5 && received.size() <= 9);
    }

    @Test
    public void fileChangedByAnotherWriterIsRewritten() throws Exception {
        response = new MockResponse().setResponseCode(500);
        final CapgoUpdater updater = newUpdater();
        updater.enqueuePendingStatsEventForTests("a");
        tick(updater);

        final CapgoUpdater other = newUpdater();
        other.enqueuePendingStatsEventForTests("b");
        other.persistPendingStats();
        assertEquals(List.of("b"), persistedActions());
        updater.persistPendingStats();
        assertEquals(List.of("a"), persistedActions());

        assertTrue(pendingFile().delete());
        updater.persistPendingStats();
        assertEquals(List.of("a"), persistedActions());
    }

    @Test
    public void recoveryIncludesFailuresRecordedAfterLaunchSnapshot() throws Exception {
        final CapgoUpdater updater = newUpdater();
        final CapgoUpdater.LaunchPrefsSnapshot snapshot = updater.captureLaunchPrefsSnapshot();
        final String key = "capgo_recovered_failure_attempt02";
        assertTrue(updater.prefs.edit().putString(key, "3.0.0").commit());
        updater.reconcileInterruptedDownloadsOnLaunch(snapshot, Collections.emptySet());
        assertEquals(List.of("download_fail"), persistedActions());
        assertFalse(updater.prefs.contains(key));
    }

    @Test
    public void recoveredFailureHandoffIsNotDelayedByBackoff() throws Exception {
        final String key = "capgo_recovered_failure_attempt01";
        response = new MockResponse().setResponseCode(500);
        final CapgoUpdater updater = newUpdater();
        updater.enqueuePendingStatsEventForTests("a");
        ticks(updater, 600);
        waitForBackoffStart(updater);
        // A failed write keeps the preference as the source of truth.
        updater.documentsDir = new File(directory, "missing/dir");
        updater.prefs.edit().putString(key, "3.0.0").commit();
        updater.reconcileInterruptedDownloadsOnLaunch();
        assertTrue(updater.prefs.contains(key));

        final int before = attempts.get();
        updater.documentsDir = directory;
        tick(updater);
        assertEquals("the tick must be inside an active backoff", before, attempts.get());
        assertFalse("the handoff must finish on the next tick", updater.prefs.contains(key));
        final List<String> saved = persistedActions();
        Collections.sort(saved);
        assertEquals(List.of("a", "download_fail"), saved);
    }

    @Test
    @Config(sdk = 28)
    public void persistPendingStatsSkipsRedundantWritesAndRetriesFailures() throws Exception {
        final CapgoUpdater updater = newUpdater();
        updater.restorePendingStats();

        // 1. Clean/empty repeated persists perform 0 disk writes and leave file absent.
        for (int i = 0; i < 20; i++) updater.persistPendingStats();
        assertFalse(pendingFile().exists());

        // 2. Enqueue marks dirty and writes once; repeated calls leave file key and mtime untouched.
        updater.enqueuePendingStatsEventForTests("queued");
        updater.persistPendingStats();
        assertEquals(List.of("queued"), persistedActions());
        final BasicFileAttributes savedAttrs = Files.readAttributes(pendingFile().toPath(), BasicFileAttributes.class);
        for (int i = 0; i < 20; i++) updater.persistPendingStats();
        final BasicFileAttributes afterRepeat = Files.readAttributes(pendingFile().toPath(), BasicFileAttributes.class);
        assertEquals(savedAttrs.fileKey(), afterRepeat.fileKey());
        assertEquals(savedAttrs.lastModifiedTime(), afterRepeat.lastModifiedTime());

        // 3. Flushing to empty writes [] once; subsequent calls perform 0 disk writes.
        tick(updater);
        assertEquals(List.of(), persistedActions());
        final BasicFileAttributes emptyAttrs = Files.readAttributes(pendingFile().toPath(), BasicFileAttributes.class);
        for (int i = 0; i < 20; i++) updater.persistPendingStats();
        final BasicFileAttributes afterEmptyRepeat = Files.readAttributes(pendingFile().toPath(), BasicFileAttributes.class);
        assertEquals(emptyAttrs.fileKey(), afterEmptyRepeat.fileKey());
        assertEquals(emptyAttrs.lastModifiedTime(), afterEmptyRepeat.lastModifiedTime());

        // 4. Failed persist keeps dirty flag set so the next persistPendingStats retries and succeeds.
        updater.enqueuePendingStatsEventForTests("retried");
        updater.documentsDir = new File(directory, "missing/dir");
        updater.persistPendingStats();
        assertEquals(List.of(), persistedActions());
        updater.documentsDir = directory;
        updater.persistPendingStats();
        assertEquals(List.of("retried"), persistedActions());

        // 5. Restoring a clean non-empty file immediately skips redundant persists,
        //    and external modification or deletion invalidates the clean-skip.
        final CapgoUpdater restored = newUpdater();
        restored.restorePendingStats();
        assertEquals(List.of("retried"), restored.pendingStatsActionsForTests());
        final BasicFileAttributes restoredAttrs = Files.readAttributes(pendingFile().toPath(), BasicFileAttributes.class);
        for (int i = 0; i < 10; i++) restored.persistPendingStats();
        final BasicFileAttributes afterRestorePersist = Files.readAttributes(pendingFile().toPath(), BasicFileAttributes.class);
        assertEquals(restoredAttrs.fileKey(), afterRestorePersist.fileKey());
        assertEquals(restoredAttrs.lastModifiedTime(), afterRestorePersist.lastModifiedTime());

        Files.writeString(pendingFile().toPath(), "[]");
        restored.persistPendingStats();
        assertEquals(List.of("retried"), persistedActions());

        assertTrue(pendingFile().delete());
        restored.persistPendingStats();
        assertEquals(List.of("retried"), persistedActions());
    }

    @Test
    public void restorePrunesOnlyAbandonedStatsStagingFiles() throws Exception {
        final CapgoUpdater updater = newUpdater();
        final String prefix = pendingFile().getName() + ".";
        final File legacy = new File(directory, prefix + "tmp");
        final File orphan = new File(directory, prefix + java.util.UUID.randomUUID() + ".tmp");
        final File fresh = new File(directory, prefix + java.util.UUID.randomUUID() + ".tmp");
        final File unrelated = new File(directory, prefix + "other.tmp");
        final File own = CapgoUpdater.pendingStatsTempFile(directory);
        for (final File file : List.of(legacy, orphan, unrelated, own)) {
            assertTrue(file.createNewFile());
            assertTrue(file.setLastModified(1000000L));
        }
        assertTrue(fresh.createNewFile());
        Files.writeString(pendingFile().toPath(), "[{\"action\":\"kept\"}]");
        updater.restorePendingStats();
        assertFalse(legacy.exists());
        assertFalse(orphan.exists());
        assertTrue(fresh.exists());
        assertTrue(unrelated.exists());
        assertTrue(own.exists());
        assertEquals(List.of("kept"), updater.pendingStatsActionsForTests());
        assertEquals(List.of("kept"), persistedActions());
    }

    @Test
    public void restoreLeavesEvenAnOldLockedStatsWriteAlone() throws Exception {
        final File active = new File(directory, pendingFile().getName() + "." + java.util.UUID.randomUUID() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(active); FileLock lock = out.getChannel().lock()) {
            out.write(42);
            assertTrue(active.setLastModified(1000000L));
            newUpdater().restorePendingStats();
            assertTrue(lock.isValid());
            assertTrue(active.exists());
        }
    }

    @Test
    @Config(sdk = 24)
    public void legacyAndroidPersistsWithoutNioAttributes() throws Exception {
        final CapgoUpdater updater = newUpdater();
        Files.writeString(pendingFile().toPath(), "[{\"action\":\"aaa\"}]");
        updater.restorePendingStats();
        Files.writeString(pendingFile().toPath(), "[{\"action\":\"bbb\"}]");
        updater.persistPendingStats();
        assertEquals(List.of("aaa"), persistedActions());
    }

    @Test
    @Config(sdk = 28)
    public void restoreDoesNotCacheAReplacementMadeAfterReading() throws Exception {
        final CapgoUpdater updater = newUpdater();
        Files.writeString(pendingFile().toPath(), "[{\"action\":\"original\"}]");
        final File replacement = temporary.newFile();
        Files.writeString(replacement.toPath(), "[]");
        updater.afterPendingStatsReadForTests = () -> assertTrue(replacement.renameTo(pendingFile()));
        updater.restorePendingStats();
        assertEquals(List.of("original"), updater.pendingStatsActionsForTests());
        assertEquals(List.of(), persistedActions());
        updater.persistPendingStats();
        assertEquals(List.of("original"), persistedActions());
    }

    @Test
    @Config(sdk = 28)
    public void writeDoesNotCacheAReplacementMadeAfterRename() throws Exception {
        final CapgoUpdater updater = newUpdater();
        updater.restorePendingStats();
        updater.enqueuePendingStatsEventForTests("original");
        final File replacement = temporary.newFile();
        Files.writeString(replacement.toPath(), "[]");
        updater.afterPendingStatsRenameForTests = () -> assertTrue(replacement.renameTo(pendingFile()));
        updater.persistPendingStats();
        updater.afterPendingStatsRenameForTests = null;
        assertEquals(List.of(), persistedActions());
        updater.persistPendingStats();
        assertEquals(List.of("original"), persistedActions());
    }

    @Test
    @Config(sdk = 28)
    public void equalSizeInPlaceRewriteWithinOneMillisecondInvalidatesStamp() throws Exception {
        final CapgoUpdater updater = newUpdater();
        final Path path = pendingFile().toPath();
        Files.writeString(path, "[{\"action\":\"aaa\"}]");
        Files.setLastModifiedTime(path, FileTime.from(1000000100L, TimeUnit.MICROSECONDS));
        final FileTime before = Files.getLastModifiedTime(path);
        updater.restorePendingStats();
        Files.writeString(path, "[{\"action\":\"bbb\"}]");
        Files.setLastModifiedTime(path, FileTime.from(1000000900L, TimeUnit.MICROSECONDS));
        final FileTime after = Files.getLastModifiedTime(path);
        assertEquals(before.toMillis(), after.toMillis());
        org.junit.Assume.assumeFalse("filesystem lacks sub-millisecond precision", before.equals(after));
        updater.persistPendingStats();
        assertEquals(List.of("aaa"), persistedActions());
    }

    @Test
    @Config(sdk = 28)
    public void equalSizeInPlaceRewriteRestoringExactTimeIsPersisted() throws Exception {
        final CapgoUpdater updater = newUpdater();
        final Path path = pendingFile().toPath();
        Files.writeString(path, "[{\"action\":\"aaa\"}]");
        final FileTime before = Files.getLastModifiedTime(path);
        updater.restorePendingStats();
        // Same inode, size and exact modification time: only the bytes differ.
        Files.writeString(path, "[{\"action\":\"bbb\"}]");
        Files.setLastModifiedTime(path, before);
        assertEquals(before, Files.getLastModifiedTime(path));
        updater.persistPendingStats();
        assertEquals(List.of("aaa"), persistedActions());
    }

    @Test
    @Config(sdk = 28)
    public void equalSizeInPlaceRewriteAfterOwnWriteRestoringExactTimeIsPersisted() throws Exception {
        final CapgoUpdater updater = newUpdater();
        updater.enqueuePendingStatsEventForTests("aaa");
        updater.persistPendingStats();
        final Path path = pendingFile().toPath();
        final String written = Files.readString(path);
        final FileTime before = Files.getLastModifiedTime(path);
        Files.writeString(path, written.replace("aaa", "bbb"));
        Files.setLastModifiedTime(path, before);
        updater.persistPendingStats();
        assertEquals(List.of("aaa"), persistedActions());
    }

    @Test
    @Config(sdk = 28)
    public void equalSizeReplacementWithIdenticalTimeInvalidatesStampByIdentity() throws Exception {
        final CapgoUpdater updater = newUpdater();
        final Path path = pendingFile().toPath();
        Files.writeString(path, "[{\"action\":\"aaa\"}]");
        final BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class);
        org.junit.Assume.assumeNotNull(before.fileKey());
        updater.restorePendingStats();
        final File replacement = temporary.newFile();
        Files.writeString(replacement.toPath(), "[{\"action\":\"bbb\"}]");
        Files.setLastModifiedTime(replacement.toPath(), before.lastModifiedTime());
        assertTrue(replacement.renameTo(pendingFile()));
        assertEquals(before.lastModifiedTime(), Files.getLastModifiedTime(path));
        updater.persistPendingStats();
        assertEquals(List.of("aaa"), persistedActions());
    }

    @Test
    @Config(sdk = 28)
    public void cachedEmptyOverwrittenExternallyIsCleared() throws Exception {
        final CapgoUpdater updater = newUpdater();
        updater.restorePendingStats();
        updater.persistPendingStats();
        assertFalse(pendingFile().exists());

        // External write after clean-absent empty state must be cleared to [].
        Files.writeString(pendingFile().toPath(), "[{\"action\":\"stale_absent\",\"timestamp\":1}]");
        updater.persistPendingStats();
        assertEquals(List.of(), persistedActions());

        // External write after flush-to-empty must also be invalidated and cleared to [].
        updater.enqueuePendingStatsEventForTests("live");
        tick(updater);
        assertEquals(List.of(), persistedActions());
        Files.writeString(pendingFile().toPath(), "[{\"action\":\"already_sent\",\"timestamp\":2}]");
        updater.persistPendingStats();
        assertEquals(List.of(), persistedActions());

        // Out-of-band backup file appearing while cached empty must also be cleared.
        final File backup = new File(pendingFile().getAbsolutePath() + ".bak");
        Files.writeString(backup.toPath(), "[{\"action\":\"stale_bak\",\"timestamp\":3}]");
        updater.persistPendingStats();
        assertFalse(backup.exists());
        assertEquals(List.of(), persistedActions());
    }

    @Test
    public void adoptPendingStatsOverflowPreservesOrderCapAndRollback() throws Exception {
        final Method adopt = CapgoUpdater.class.getDeclaredMethod("adoptPendingStats", List.class);
        adopt.setAccessible(true);
        final CapgoUpdater live = newUpdater();
        final CapgoUpdater challenger = newUpdater();
        live.claimStatsOwnership();
        try {
            // Seed 150 existing events, then adopt a 2,000-event burst; newest 200 incoming must win in order.
            for (int i = 0; i < 150; i++) live.enqueuePendingStatsEventForTests("seed_" + i);
            final List<JSONObject> burst = new ArrayList<>(2000);
            for (int i = 0; i < 2000; i++) {
                burst.add(new JSONObject().put("action", "burst_" + i).put("timestamp", i + 1));
            }
            assertTrue((boolean) adopt.invoke(live, burst));
            final List<String> expectedBurst = new ArrayList<>(200);
            for (int i = 1800; i < 2000; i++) expectedBurst.add("burst_" + i);
            assertEquals(expectedBurst, live.pendingStatsActionsForTests());
            assertEquals(expectedBurst, persistedActions());

            // Partial eviction: adopt 50 events into full 200-item queue -> oldest 50 dropped, 150 kept + 50 new.
            final List<JSONObject> partial = new ArrayList<>(50);
            for (int i = 0; i < 50; i++) {
                partial.add(new JSONObject().put("action", "partial_" + i).put("timestamp", 3000 + i));
            }
            assertTrue((boolean) adopt.invoke(live, partial));
            final List<String> expectedPartial = new ArrayList<>(200);
            for (int i = 1850; i < 2000; i++) expectedPartial.add("burst_" + i);
            for (int i = 0; i < 50; i++) expectedPartial.add("partial_" + i);
            assertEquals(expectedPartial, live.pendingStatsActionsForTests());
            assertEquals(expectedPartial, persistedActions());

            // Rejected 500-event overflow must roll back completely and restore all 200 displaced events in order.
            final List<JSONObject> rejected = new ArrayList<>(500);
            for (int i = 0; i < 500; i++) {
                rejected.add(new JSONObject().put("action", "rejected_" + i).put("timestamp", 4000 + i));
            }
            CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = challenger::claimStatsOwnership;
            assertFalse((boolean) adopt.invoke(live, rejected));
            assertEquals(expectedPartial, live.pendingStatsActionsForTests());
        } finally {
            CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = null;
            challenger.releaseStatsOwnership();
            live.releaseStatsOwnership();
            setStatic("statsOwner", null);
        }
    }

    private void assertHourLongOutageBacksOff(final CapgoUpdater updater) throws Exception {
        updater.enqueuePendingStatsEventForTests("a");
        updater.enqueuePendingStatsEventForTests("b");
        int last = 0;
        int lastAttemptAt = 0;
        int longestGap = 0;
        for (int second = 1; second <= 3600; second++) {
            tick(updater);
            if (attempts.get() != last) {
                assertEquals(last + 1, attempts.get());
                last = attempts.get();
                longestGap = Math.max(longestGap, second - lastAttemptAt);
                lastAttemptAt = second;
            }
        }
        assertTrue("attempts in an hour: " + last, last >= 60 && last <= 126);
        assertTrue("longest gap: " + longestGap, longestGap >= 30 && longestGap <= MAX_BACKOFF_SECONDS + 1);
        assertEquals(List.of("a", "b"), updater.pendingStatsActionsForTests());
        assertEquals(List.of("a", "b"), persistedActions());
    }

    private CapgoUpdater newUpdater() {
        final Context context = RuntimeEnvironment.getApplication();
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.appContext = context;
        updater.prefs = context.getSharedPreferences("stats-backoff", Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();
        updater.documentsDir = directory;
        updater.httpsOnly = false;
        updater.statsUrl = server.url("/stats").toString();
        updater.statsBackoffClock = nowNanos::get;
        updaters.add(updater);
        return updater;
    }

    /** Ticks until an attempt has just failed, so the following tick is inside a long backoff. */
    private void waitForBackoffStart(final CapgoUpdater updater) throws Exception {
        final int before = attempts.get();
        for (int i = 0; i <= MAX_BACKOFF_SECONDS && attempts.get() == before; i++) tick(updater);
        assertEquals(before + 1, attempts.get());
    }

    private void ticks(final CapgoUpdater updater, final int seconds) throws Exception {
        for (int i = 0; i < seconds; i++) tick(updater);
    }

    /** One periodic flush, one second after the previous one, including the response when it sends. */
    private void tick(final CapgoUpdater updater) throws Exception {
        nowNanos.addAndGet(TimeUnit.SECONDS.toNanos(1));
        updater.flushStatsQueueForTests();
        final Field field = CapgoUpdater.class.getDeclaredField("statsFlushInFlight");
        field.setAccessible(true);
        final AtomicBoolean inFlight = (AtomicBoolean) field.get(updater);
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (inFlight.get()) {
            assertTrue("stats flush did not finish", System.nanoTime() < deadline);
            Thread.sleep(1);
        }
    }

    private void checkForUpdate(final CapgoUpdater updater) throws Exception {
        final CountDownLatch done = new CountDownLatch(1);
        updater.getLatest(server.url("/updates").toString(), null, (result) -> done.countDown());
        assertTrue("update check did not finish", done.await(10, TimeUnit.SECONDS));
    }

    private File pendingFile() {
        return new File(directory, "capgo_pending_stats.json");
    }

    private List<String> persistedActions() throws Exception {
        return eventField(new JSONArray(Files.readString(pendingFile().toPath())), "action");
    }

    private List<String> requestVersions() throws Exception {
        final RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull("expected stats request", request);
        return eventField(new JSONArray(request.getBody().readUtf8()), "version_name");
    }

    private String requestAppId() throws Exception {
        final RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull("expected stats request", request);
        final JSONArray events = new JSONArray(request.getBody().readUtf8());
        assertEquals(1, events.length());
        return events.getJSONObject(0).getString("app_id");
    }

    private static List<String> eventField(final JSONArray events, final String field) throws Exception {
        final List<String> values = new ArrayList<>();
        for (int i = 0; i < events.length(); i++) values.add(events.getJSONObject(i).getString(field));
        return values;
    }

    private static void setStatic(final String name, final Object value) throws Exception {
        final Field field = CapgoUpdater.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }
}
