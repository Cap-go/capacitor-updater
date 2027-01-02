/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.annotation.NonNull;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.ListenableWorker;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.FilenameFilter;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import okhttp3.*;
import okhttp3.HttpUrl;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

public class CapgoUpdater {

    private final Logger logger;

    private static final String AB = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final SecureRandom rnd = new SecureRandom();

    private static final String INFO_SUFFIX = "_info";
    static final int BUNDLE_INFO_CACHE_MAX_ENTRIES = 128;

    private static final class CachedBundleInfo {

        final String rawJson;
        final BundleInfo bundleInfo;

        CachedBundleInfo(final String rawJson, final BundleInfo bundleInfo) {
            this.rawJson = rawJson;
            this.bundleInfo = bundleInfo;
        }
    }

    private final ConcurrentHashMap<String, CachedBundleInfo> bundleInfoCache = new ConcurrentHashMap<>();

    private static final String FALLBACK_VERSION = "pastVersion";
    private static final String NEXT_VERSION = "nextVersion";
    private static final String REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID = "capgo_rejected_below_floor_next_bundle_id";
    static final String PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY = "CapacitorUpdater.previewPreviousNextBundle";
    static final String PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY = "CapacitorUpdater.previewNextBundleRestorePending";
    static final Object nextBundleLock = new Object();

    private final ThreadLocal<Boolean> trackingClearedNextBundle = new ThreadLocal<>();
    private final ThreadLocal<String> trackedClearedNextBundleId = new ThreadLocal<>();
    // Fixed-size striped leaf lock serializing per-bundle metadata writes (saveBundleInfo) against
    // setNextBundle rollback checks without leaking per-id lock objects or inverting lock order
    // (deleteLock -> nextBundleLock -> bundleInfoLockFor(id)).
    private static final Object[] bundleInfoLocks = new Object[16];

    static {
        for (int i = 0; i < bundleInfoLocks.length; i++) {
            bundleInfoLocks[i] = new Object();
        }
    }

    private static Object bundleInfoLockFor(final String id) {
        return bundleInfoLocks[(id.hashCode() & Integer.MAX_VALUE) % bundleInfoLocks.length];
    }

    private static final String PREVIEW_FALLBACK_VERSION = "previewFallbackVersion";
    private static final String PENDING_DELETE_IDS = "pendingDeleteIds";
    private static final String PENDING_DELETE_NO_CANCEL_IDS = "pendingDeleteNoCancelIds";
    private static final Object pendingDeleteLock = new Object();
    private static final String bundleDirectory = "versions";
    private static final String TEMP_UNZIP_PREFIX = "capgo_unzip_";
    /** Dedicated updater-owned trash directory created next to the deleted tree (same volume for atomic rename). */
    static final String TRASH_DIRECTORY_NAME = "capgo_trash";
    private static final java.util.regex.Pattern TRASH_NAME_PATTERN = java.util.regex.Pattern.compile(
        "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
    );

    /** Marker proving the updater created {@link #TRASH_DIRECTORY_NAME}; same-named app directories are never adopted. */
    static final String TRASH_OWNER_MARKER_NAME = ".capgo_trash_owner";

    /**
     * Returns the updater-owned trash root in {@code parent}, creating it (with its owner marker) when allowed.
     * A new root is built with its marker under a private staging name and published with a non-replacing move,
     * so a crash never leaves an unmarked root; stale staging is swept. A pre-existing directory without the marker
     * is never adopted, even when empty, because the app may populate it later.
     */
    static File ownedTrashRoot(final File parent, final boolean createIfNeeded) {
        if (parent == null) {
            return null;
        }
        // Serialized with removeStaleTrashStaging so a sweep never deletes a live publisher's staging marker.
        synchronized (TRASH_ROOT_PUBLICATION_LOCK) {
            return ownedTrashRootLocked(parent, createIfNeeded);
        }
    }

    /** Serializes trash-root publication with stale-staging cleanup (both only run in this process). */
    private static final Object TRASH_ROOT_PUBLICATION_LOCK = new Object();

    private static File ownedTrashRootLocked(final File parent, final boolean createIfNeeded) {
        final File root = new File(parent, TRASH_DIRECTORY_NAME);
        final File marker = new File(root, TRASH_OWNER_MARKER_NAME);
        if (!root.exists() && !isSymbolicLinkEntry(root)) {
            if (!createIfNeeded) {
                return null;
            }
            // Build the root with its marker under a private staging name, then publish it with a non-replacing
            // move: a crash can never leave an unmarked capgo_trash behind (stale staging is swept).
            final File staging = new File(parent, TRASH_STAGING_PREFIX + java.util.UUID.randomUUID());
            if (!staging.mkdir()) {
                return null;
            }
            final File stagingMarker = new File(staging, TRASH_OWNER_MARKER_NAME);
            boolean published = false;
            try {
                if (stagingMarker.createNewFile()) {
                    java.nio.file.Files.move(staging.toPath(), root.toPath());
                    published = true;
                }
            } catch (IOException | RuntimeException ignored) {
                // Lost a race or the move failed: fall back to the marker check below.
            }
            if (published) {
                return root;
            }
            stagingMarker.delete();
            staging.delete();
            if (!root.exists() && !isSymbolicLinkEntry(root)) {
                return null;
            }
        }
        if (isSymbolicLinkEntry(root) || !root.isDirectory()) {
            return null;
        }
        if (!marker.isFile() || isSymbolicLinkEntry(marker)) {
            return null;
        }
        // Cache eviction removes the oldest files first: keep the marker newer than any trash it guards, so the
        // marker never disappears while UUID trash folders remain (which would disable the sweep for that root).
        if (createIfNeeded) {
            marker.setLastModified(System.currentTimeMillis());
        }
        return root;
    }

    /** Staging name used while publishing a new trash root; it only ever holds the owner marker. */
    static final String TRASH_STAGING_PREFIX = "capgo_trash.staging-";

    /**
     * Removes staging roots left by a crash during publication. Only {@code TRASH_STAGING_PREFIX<UUID>} directories
     * whose sole entry is the owner marker are removed, so nothing else in {@code parent} is ever touched.
     */
    static void removeStaleTrashStaging(final File parent) {
        synchronized (TRASH_ROOT_PUBLICATION_LOCK) {
            removeStaleTrashStagingLocked(parent);
        }
    }

    private static void removeStaleTrashStagingLocked(final File parent) {
        final String[] names = parent == null ? null : parent.list();
        if (names == null) {
            return;
        }
        for (final String name : names) {
            if (!name.startsWith(TRASH_STAGING_PREFIX) || !isUpdaterTrashFolderName(name.substring(TRASH_STAGING_PREFIX.length()))) {
                continue;
            }
            final File staging = new File(parent, name);
            if (isSymbolicLinkEntry(staging) || !staging.isDirectory()) {
                continue;
            }
            final String[] contents = staging.list();
            if (contents == null) {
                continue;
            }
            boolean onlyMarker = true;
            for (final String entry : contents) {
                onlyMarker &= TRASH_OWNER_MARKER_NAME.equals(entry);
            }
            if (onlyMarker) {
                new File(staging, TRASH_OWNER_MARKER_NAME).delete();
                staging.delete();
            }
        }
    }

    /** Only UUID-named children of {@link #TRASH_DIRECTORY_NAME} are swept; nothing outside it is ever touched. */
    static boolean isUpdaterTrashFolderName(final String name) {
        return name != null && TRASH_NAME_PATTERN.matcher(name).matches();
    }

    static final long DEFAULT_ASYNC_DELETE_DRAIN_TIMEOUT_MS = 30_000L;
    private static final long ASYNC_DELETE_DRAIN_POLL_SLICE_MS = 100L;
    private static final Set<String> inFlightTrashPaths = ConcurrentHashMap.newKeySet();
    private static final Object asyncDeleteWaitLock = new Object();
    private static int pendingAsyncDeleteCount = 0;
    private static final ThreadLocal<Boolean> ON_ASYNC_DELETE_THREAD = new ThreadLocal<>();
    private static final ExecutorService asyncDeleteExecutor = createAsyncDeleteExecutor();
    static volatile java.util.function.BiPredicate<File, File> asyncDeleteRenameOverrideForTesting = null;
    static volatile java.util.function.Consumer<File> asyncDeleteBeforeUnlinkHookForTesting = null;
    static volatile Runnable asyncDeleteDrainEnteredHookForTesting = null;
    static final long MAX_UNZIP_BYTES = 1024L * 1024L * 1024L;
    static final int MAX_UNZIP_ENTRIES = 50_000;
    static final long DOWNLOAD_FUTURE_TIMEOUT_MINUTES = 10;
    static final String MANIFEST_STAGING_PREFIX = "capgo_manifest_";
    private static final String FAILURE_DETAIL_SUFFIX = "_failure_settlement_detail";
    private static final String RECOVERED_DISK_PREFIX = "capgo_recovered_disk_";
    private static final String FAILURE_COUNT_SUFFIX = "_failure_settlement_count";
    private static final String FAILURE_SETTLEMENT_SUFFIX = "_failure_settlement";
    private static final String RECOVERY_RECEIPT_SUFFIX = "_manifest_publication";
    private static final String DOWNLOAD_GENERATION_SUFFIX = "_download_generation";
    static final String MANIFEST_DEST_SUFFIX = "_manifest_dest";
    /** ZIP archive name (under documentsDir) a background download renames its temp file to before unzip. */
    static final String ZIP_DEST_SUFFIX = "_zip_dest";
    static final ReentrantLock deleteLock = new ReentrantLock();
    private static final Set<File> activeBundleDeletes = ConcurrentHashMap.newKeySet();
    // Plugin and headless observers share storage, including work queued before handover.
    private static final Map<File, Set<DownloadFinalization>> downloadFinalizations = new HashMap<>();

    private enum DeletionDownloadPolicy {
        CANCEL,
        KEEP,
        RESUME
    }

    enum DownloadTerminalDecision {
        IN_PROGRESS,
        PUBLISHING,
        FINALIZED,
        REPORTING_FAILURE,
        MISSING_WORK,
        TIMED_OUT
    }

    private static final class ManualDecision extends AtomicReference<DownloadTerminalDecision> {

        final boolean recoverable;
        volatile long generation;

        ManualDecision(boolean recoverable) {
            super(DownloadTerminalDecision.IN_PROGRESS);
            this.recoverable = recoverable;
        }
    }

    private static final class DownloadFinalization {

        final File bundle;
        final boolean headless;
        Runnable detachObserver;
        java.util.function.Consumer<DownloadWorkerManager.ObservedWork> observe;
        java.util.function.BiConsumer<String, Boolean> cancelBeforeObservation;
        java.util.function.BiConsumer<Data, WorkInfo> failDownload;
        long manifestGeneration;
        boolean supersededByReset;
        String recoveryReceipt;
        java.util.function.BooleanSupplier recoveryStopped;
        final AtomicReference<DownloadTerminalDecision> terminalDecision;
        final CountDownLatch finished = new CountDownLatch(1);
        volatile boolean cancelled;
        volatile boolean published;
        volatile boolean installDispatchFailed;
        boolean automaticInstallAllowed = true;
        Thread running;

        DownloadFinalization(final File bundle, final boolean headless, final AtomicReference<DownloadTerminalDecision> terminalDecision) {
            this.bundle = bundle;
            this.headless = headless;
            this.terminalDecision = terminalDecision;
        }

        boolean isTimedOut() {
            return terminalDecision != null && terminalDecision.get() == DownloadTerminalDecision.TIMED_OUT;
        }

        boolean isFinalized() {
            return published || (terminalDecision != null && terminalDecision.get() == DownloadTerminalDecision.FINALIZED);
        }

        // The manual waiter claims TIMED_OUT on this same gate. Neither side waits for callbacks.
        boolean hasManualWaiter() {
            return terminalDecision != null && terminalDecision.get() != DownloadTerminalDecision.MISSING_WORK;
        }

        boolean claimFailureReport() {
            return (
                !hasManualWaiter() ||
                terminalDecision.compareAndSet(DownloadTerminalDecision.IN_PROGRESS, DownloadTerminalDecision.REPORTING_FAILURE)
            );
        }

        boolean tryBeginPublishing() {
            return (
                !hasManualWaiter() ||
                terminalDecision.compareAndSet(DownloadTerminalDecision.IN_PROGRESS, DownloadTerminalDecision.PUBLISHING)
            );
        }

        boolean tryMarkFinalized() {
            if (
                hasManualWaiter() &&
                !terminalDecision.compareAndSet(DownloadTerminalDecision.PUBLISHING, DownloadTerminalDecision.FINALIZED)
            ) {
                return false;
            }
            published = true;
            return true;
        }

        void abortPublishing() {
            if (terminalDecision != null) {
                terminalDecision.compareAndSet(DownloadTerminalDecision.PUBLISHING, DownloadTerminalDecision.IN_PROGRESS);
            }
        }
    }

    private static final String BACKGROUND_RUNNER_CONFIG_KEY = "BackgroundRunner";
    private static final String BACKGROUND_RUNNER_WORKER_CLASS = "io.ionic.backgroundrunner.plugin.RunnerWorker";

    public static final String TAG = "Capacitor-updater";
    public SharedPreferences.Editor editor;

    /** Optional gate run before any download touches disk (e.g. wait for launch cleanup). */
    public Runnable downloadGate = null;
    public SharedPreferences prefs;

    public File documentsDir;
    public File noBackupDir;
    public Boolean directUpdate = false;
    public Activity activity;
    // Application context: lets downloads run and finish without an Activity (app in the
    // background, or a process woken by a push with no UI at all).
    public Context appContext;
    public String pluginVersion = "";
    public String versionBuild = "";
    public String versionCode = "";
    public String versionOs = "";
    public String CAP_SERVER_PATH = "";

    public String customId = "";
    public String statsUrl = "";
    public String channelUrl = "";
    public String defaultChannel = "";
    public String appId = "";
    public volatile boolean previewSession = false;
    public String publicKey = "";
    public String deviceID = "";
    public int timeout = 20000;
    /** Refuse bundles whose version is below the native app version (versionBuild). Config builtinMinimum, default true. */
    public volatile boolean builtinMinimum = true;
    private String lastVersionFloorRejection;
    /**
     * Require https for every URL the updater downloads from. Config httpsOnly, default true. Mirrors
     * DownloadService.httpsOnly (the OkHttp interceptor); this field gates URLs before any network IO.
     */
    public volatile boolean httpsOnly = true;

    // Cached key ID and parsed public key calculated once from publicKey
    private String cachedKeyId = "";
    private volatile PublicKey cachedPublicKey = null;
    private volatile String cachedPublicKeyPem = "";

    // Temporary 429 block until this epoch ms (Retry-After / rateLimitResetAt). No sticky latch.
    // Guarded by rateLimitStateLock so concurrent 429s cannot shorten the window or mix metadata.
    private static final Object rateLimitStateLock = new Object();
    private static long rateLimitBlockedUntilMs = 0L;
    private static String rateLimitBlockedError = "too_many_requests";
    private static String rateLimitBlockedMessage = "Too many requests";

    // Flag to track if we've already sent the rate limit statistic - prevents infinite loop.
    // Released again when the send fails, so a later 429 can retry it.
    private static boolean rateLimitStatisticSent = false;

    // Upper bound for a client-side 429 block, so a bogus Retry-After cannot block the app for days.
    private static final long MAX_RATE_LIMIT_WINDOW_MS = 24 * 60 * 60 * 1000L;

    // Stats batching - queue events and send max once per second
    private final List<QueuedStatsEvent> statsQueue = new CopyOnWriteArrayList<>();
    private final List<QueuedStatsEvent> statsInFlight = new ArrayList<>();
    private static final Object pendingStatsPersistLock = new Object();
    private final Object statsSchedulerLock = new Object();
    private final ScheduledExecutorService statsScheduler = Executors.newSingleThreadScheduledExecutor();
    private ScheduledFuture<?> statsFlushTask = null;
    private final AtomicBoolean statsFlushInFlight = new AtomicBoolean(false);
    private final AtomicBoolean statsStopped = new AtomicBoolean(false);
    private static final long STATS_FLUSH_INTERVAL_MS = 1000;
    // Failed sends wait about 1, 2, 4 ... s, up to this cap. A server Retry-After can be longer.
    private static final long STATS_BACKOFF_MAX_MS = 60 * 1000L;
    private final Object statsBackoffLock = new Object();
    private int statsFailedAttempts = 0;
    private long statsRetryAtNanos = 0L;
    /** Monotonic clock for the retry backoff, so wall clock changes cannot stretch it. Replaced in unit tests only. */
    LongSupplier statsBackoffClock = System::nanoTime;
    private static volatile Long statsFlushIntervalOverrideMs = null;
    private static volatile boolean statsFlushSchedulingDisabledForTests = false;
    private static volatile boolean statsFailureElapsedRealtimeStubForTests = false;
    /** Unit tests only: runs after queue mutation and before the stats owner check. */
    static volatile Runnable statsAdoptionBeforeOwnerCheckForTests = null;
    private static final String PENDING_STATS_FILE = "capgo_pending_stats.json";
    private static final int MAX_PENDING_STATS = 200;
    // True when the queue may hold events that this instance's last file write did not include.
    private volatile boolean statsUnsaved = false;
    // Guarded by pendingStatsPersistLock. Incremented on every stats file write by any instance.
    private static long pendingStatsWriteGeneration = 0L;
    private static File lastSweptPendingStatsDirectory;
    private PendingStatsFileStamp lastPersistedStatsStamp = null;
    private PendingStatsFileStamp lastPersistedEmptyStamp = null;

    Runnable afterPendingStatsReadForTests;
    Runnable afterPendingStatsRenameForTests;

    private static final class PendingStatsFileStamp {

        final String path;
        final long writeGeneration;
        final long size;
        final long lastModifiedNanos;
        final Object fileKey;
        // The bytes behind this stamp. Metadata alone misses in-place edits that keep size and mtime.
        final byte[] content;

        PendingStatsFileStamp(
            final String path,
            final long writeGeneration,
            final long size,
            final long lastModifiedNanos,
            final Object fileKey
        ) {
            this(path, writeGeneration, size, lastModifiedNanos, fileKey, null);
        }

        private PendingStatsFileStamp(
            final String path,
            final long writeGeneration,
            final long size,
            final long lastModifiedNanos,
            final Object fileKey,
            final byte[] content
        ) {
            this.path = path;
            this.writeGeneration = writeGeneration;
            this.size = size;
            this.lastModifiedNanos = lastModifiedNanos;
            this.fileKey = fileKey;
            this.content = content;
        }

        PendingStatsFileStamp withContent(final byte[] bytes) {
            return new PendingStatsFileStamp(path, writeGeneration, size, lastModifiedNanos, fileKey, bytes);
        }

        boolean matchesFile(final File file) {
            if (content == null || !matches(readPendingStatsFileStamp(file, writeGeneration))) return false;
            try {
                return Arrays.equals(content, Files.readAllBytes(file.toPath()));
            } catch (IOException | SecurityException | OutOfMemoryError ignored) {
                return false;
            }
        }

        boolean matches(final PendingStatsFileStamp other) {
            return (
                other != null &&
                this.writeGeneration == other.writeGeneration &&
                this.size == other.size &&
                this.lastModifiedNanos == other.lastModifiedNanos &&
                Objects.equals(this.fileKey, other.fileKey) &&
                this.path.equals(other.path)
            );
        }
    }

    // The live plugin instance owns the stats file. A headless worker hands its unsent events to it
    // instead of writing the file; events handed over before the plugin claims ownership wait here.
    private static final Object statsOwnerLock = new Object();
    private static CapgoUpdater statsOwner = null;
    // A worker can outlive an entire foreground session, including its release.
    private static volatile long statsOwnershipGeneration;
    // Guarded by pendingStatsPersistLock. A later handoff can retry unsaved foreground events.
    private boolean shutdownStatsWriteFailed;
    private volatile long restoredStatsGeneration = statsOwnershipGeneration;
    private static final List<JSONObject> orphanedStats = new ArrayList<>();

    private static final class QueuedStatsEvent {

        private final JSONObject event;
        private final Runnable onSent;
        /** True when the event was loaded from the shared pending-stats file (not created by this instance). */
        private final boolean restored;

        private QueuedStatsEvent(final JSONObject event, final Runnable onSent) {
            this(event, onSent, false);
        }

        private QueuedStatsEvent(final JSONObject event, final Runnable onSent, final boolean restored) {
            this.event = event;
            this.onSent = onSent;
            this.restored = restored;
        }
    }

    private final Map<String, CompletableFuture<BundleInfo>> downloadFutures = new ConcurrentHashMap<>();
    private final Map<String, AtomicReference<DownloadTerminalDecision>> downloadTerminalDecisions = new ConcurrentHashMap<>();
    private final Set<String> unreportedDownloadFailures = ConcurrentHashMap.newKeySet();
    long downloadFutureTimeoutMs = TimeUnit.MINUTES.toMillis(DOWNLOAD_FUTURE_TIMEOUT_MINUTES);

    static final class UnconfirmedDownloadException extends IOException {

        UnconfirmedDownloadException() {
            this(null);
        }

        UnconfirmedDownloadException(Exception cause) {
            super("Download status could not be confirmed. The transfer may still finish.", cause);
        }
    }

    /** Extraction stopped at the uncompressed-size cap (hard limit or free space at extraction time). */
    static final class ZipSizeLimitException extends IOException {

        ZipSizeLimitException(final long limit) {
            super("Zip archive exceeds maximum uncompressed size (" + limit + " bytes)");
        }
    }

    /** A download failure whose downloadFailed event and stats were already sent by the updater. */
    static final class ReportedDownloadFailureException extends IOException {

        ReportedDownloadFailureException(final String message) {
            super(message);
        }
    }

    // Same-name attempts can overlap. Each observer releases only its own registration.
    private final Map<Object, String> observedDownloadVersions = new ConcurrentHashMap<>();
    private final Set<Runnable> activeObserverTeardowns = ConcurrentHashMap.newKeySet();
    private final Map<String, BackgroundDownloadContext> backgroundDownloadContexts = new ConcurrentHashMap<>();
    private final Object backgroundDownloadRegistrationLock = new Object();
    private final ExecutorService io = createIoExecutor();

    private static ExecutorService createAsyncDeleteExecutor() {
        final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), (runnable) -> {
            final Thread thread = new Thread(runnable, "capgo-async-delete");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY);
            return thread;
        });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    static String canonicalTrashKey(final File parent, final String name) {
        if (parent != null) {
            try {
                return new File(parent.getCanonicalFile(), name).getPath();
            } catch (IOException ignored) {
                return new File(parent.getAbsoluteFile(), name).getPath();
            }
        }
        return name;
    }

    static String canonicalTrashKey(final File file) {
        if (file == null) {
            return "";
        }
        final File parent = file.getParentFile();
        if (parent != null) {
            return canonicalTrashKey(parent, file.getName());
        }
        try {
            return file.getCanonicalPath();
        } catch (IOException ignored) {
            return file.getAbsolutePath();
        }
    }

    static boolean isTrashPathInFlight(final File file) {
        return file != null && inFlightTrashPaths.contains(canonicalTrashKey(file));
    }

    static boolean hasPendingBundleDeletions() {
        synchronized (asyncDeleteWaitLock) {
            return pendingAsyncDeleteCount > 0;
        }
    }

    static boolean drainPendingBundleDeletions() {
        return drainPendingBundleDeletions(DEFAULT_ASYNC_DELETE_DRAIN_TIMEOUT_MS, null);
    }

    static boolean drainPendingBundleDeletions(final long timeoutMs) {
        return drainPendingBundleDeletions(timeoutMs, null);
    }

    static boolean drainPendingBundleDeletions(final long timeoutMs, final java.util.function.BooleanSupplier stopped) {
        if (Boolean.TRUE.equals(ON_ASYNC_DELETE_THREAD.get())) {
            return true;
        }
        final boolean pendingAtEntry;
        synchronized (asyncDeleteWaitLock) {
            pendingAtEntry = pendingAsyncDeleteCount > 0;
        }
        if (pendingAtEntry) {
            final Runnable drainHook = asyncDeleteDrainEnteredHookForTesting;
            if (drainHook != null) {
                drainHook.run();
            }
        }
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        final long sliceCapNanos = TimeUnit.MILLISECONDS.toNanos(ASYNC_DELETE_DRAIN_POLL_SLICE_MS);
        synchronized (asyncDeleteWaitLock) {
            while (pendingAsyncDeleteCount > 0) {
                if ((stopped != null && stopped.getAsBoolean()) || Thread.currentThread().isInterrupted()) {
                    return false;
                }
                final long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return false;
                }
                final long waitSliceNanos = stopped != null ? Math.min(remainingNanos, sliceCapNanos) : remainingNanos;
                final long waitMs = waitSliceNanos / 1_000_000L;
                final int waitNanos = (int) (waitSliceNanos % 1_000_000L);
                try {
                    asyncDeleteWaitLock.wait(waitMs, waitNanos);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    private static ExecutorService createIoExecutor() {
        final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private volatile Handler mainHandler;

    public CapgoUpdater(Logger logger) {
        this.logger = logger;
    }

    private final FilenameFilter filter = (f, name) -> {
        // ignore directories generated by mac os x
        return !name.startsWith("__MACOSX") && !name.startsWith(".") && !name.startsWith(".DS_Store");
    };

    /** The Activity when the app has one, otherwise the application context. */
    Context context() {
        final Activity current = this.activity;
        if (current != null) {
            return current;
        }
        return this.appContext;
    }

    /**
     * Tracks failed {@link SharedPreferences.Editor#commit()} calls (AOSP updates in-memory prefs before a disk write
     * fails and returns {@code false}). Clean-state shortcuts stay bypassed until a subsequent commit succeeds.
     */
    private static final class PrefsCommitRepairState {

        final AtomicLong failed = new AtomicLong(0);
        final AtomicLong repaired = new AtomicLong(0);
    }

    /**
     * Repair state is shared by every updater using the same preferences store (for example the headless worker and
     * the UI plugin), so a failed commit recorded by one instance makes the next successful commit on any instance
     * flush the store to disk.
     */
    private static final Map<SharedPreferences, PrefsCommitRepairState> PREFS_COMMIT_REPAIR_STATES = Collections.synchronizedMap(
        new WeakHashMap<>()
    );
    private final PrefsCommitRepairState localPrefsCommitRepairState = new PrefsCommitRepairState();

    private PrefsCommitRepairState prefsCommitRepairState() {
        final SharedPreferences store = this.prefs;
        if (store == null) {
            return this.localPrefsCommitRepairState;
        }
        synchronized (PREFS_COMMIT_REPAIR_STATES) {
            PrefsCommitRepairState state = PREFS_COMMIT_REPAIR_STATES.get(store);
            if (state == null) {
                state = new PrefsCommitRepairState();
                PREFS_COMMIT_REPAIR_STATES.put(store, state);
            }
            return state;
        }
    }

    private boolean needsPrefsCommitRepair() {
        final PrefsCommitRepairState state = this.prefsCommitRepairState();
        return state.failed.get() > state.repaired.get();
    }

    private boolean commitPrefs(final SharedPreferences.Editor prefsEditor) {
        if (prefsEditor == null) {
            return false;
        }
        final PrefsCommitRepairState state = this.prefsCommitRepairState();
        final long observedFailures = state.failed.get();
        final boolean committed = prefsEditor.commit();
        if (!committed) {
            state.failed.incrementAndGet();
        } else if (observedFailures > 0) {
            state.repaired.accumulateAndGet(observedFailures, Math::max);
        }
        return committed;
    }

    /**
     * Returns a fresh {@link SharedPreferences.Editor} per transaction so concurrent threads never share or tear
     * each other's commits. Falls back to {@link #editor} when tests mock {@link #prefs} without stubbing {@code edit()}.
     */
    private SharedPreferences.Editor editPrefs() {
        if (this.prefs != null) {
            final SharedPreferences.Editor fresh = this.prefs.edit();
            if (fresh != null) {
                return fresh;
            }
        }
        return this.editor;
    }

    private boolean isProd() {
        try {
            final Context context = this.context();
            if (context == null) {
                return true; // Default to production if no context
            }
            return (context.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0;
        } catch (Exception e) {
            return true; // Default to production if we can't determine
        }
    }

    static String installSourceForInstallerPackage(final String installerPackageName) {
        if (installerPackageName == null || installerPackageName.trim().isEmpty()) {
            return "";
        }

        switch (installerPackageName) {
            case "com.android.vending":
                // Android exposes the Google Play installer package, but not whether the app came from production, alpha, beta, or internal testing.
                return "google_play";
            case "com.amazon.venezia":
                return "amazon_appstore";
            case "com.sec.android.app.samsungapps":
                return "samsung_galaxy_store";
            case "com.huawei.appmarket":
                return "huawei_appgallery";
            default:
                return "";
        }
    }

    @SuppressWarnings("deprecation")
    private String getInstallSource() {
        final Context context = this.context();
        if (context == null) {
            return "";
        }

        try {
            PackageManager packageManager = context.getPackageManager();
            String packageName = context.getPackageName();
            String installerPackageName;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.content.pm.InstallSourceInfo installSourceInfo = packageManager.getInstallSourceInfo(packageName);
                installerPackageName = installSourceInfo.getInstallingPackageName();
                if (installerPackageName == null || installerPackageName.trim().isEmpty()) {
                    installerPackageName = installSourceInfo.getInitiatingPackageName();
                }
            } else {
                installerPackageName = packageManager.getInstallerPackageName(packageName);
            }
            return installSourceForInstallerPackage(installerPackageName);
        } catch (Exception e) {
            return "";
        }
    }

    private boolean isEmulator() {
        final String brand = String.valueOf(Build.BRAND);
        final String device = String.valueOf(Build.DEVICE);
        final String fingerprint = String.valueOf(Build.FINGERPRINT);
        final String hardware = String.valueOf(Build.HARDWARE);
        final String model = String.valueOf(Build.MODEL);
        final String manufacturer = String.valueOf(Build.MANUFACTURER);
        final String product = String.valueOf(Build.PRODUCT);

        return (
            (brand.startsWith("generic") && device.startsWith("generic")) ||
            fingerprint.startsWith("generic") ||
            fingerprint.startsWith("unknown") ||
            hardware.contains("goldfish") ||
            hardware.contains("ranchu") ||
            model.contains("google_sdk") ||
            model.contains("Emulator") ||
            model.contains("Android SDK built for x86") ||
            manufacturer.contains("Genymotion") ||
            product.contains("sdk_google") ||
            product.contains("google_sdk") ||
            product.contains("sdk") ||
            product.contains("sdk_x86") ||
            product.contains("sdk_gphone64_arm64") ||
            product.contains("vbox86p") ||
            product.contains("emulator") ||
            product.contains("simulator")
        );
    }

    private int calcTotalPercent(final int percent, final int min, final int max) {
        return (percent * (max - min)) / 100 + min;
    }

    void notifyDownload(final String id, final int percent) {}

    void directUpdateFinish(final BundleInfo latest) {}

    /** One automatic check's install plan; its identity must survive download retries and later checks. */
    static final class BackgroundDownloadContext {

        final long timeoutGeneration;
        final long checkSequence;
        final boolean directUpdate;
        volatile boolean deferredForRetry;

        BackgroundDownloadContext(final long timeoutGeneration, final boolean directUpdate) {
            this(timeoutGeneration, directUpdate, 0);
        }

        BackgroundDownloadContext(final long timeoutGeneration, final boolean directUpdate, final long checkSequence) {
            this.checkSequence = checkSequence;
            this.timeoutGeneration = timeoutGeneration;
            this.directUpdate = directUpdate;
        }
    }

    static final class BackgroundDownloadResult {

        enum Status {
            STARTED,
            REUSED,
            NOT_STARTED
        }

        static final BackgroundDownloadResult REUSED = new BackgroundDownloadResult(Status.REUSED, null);
        static final BackgroundDownloadResult NOT_STARTED = new BackgroundDownloadResult(Status.NOT_STARTED, null);

        final Status status;
        final String bundleId;

        private BackgroundDownloadResult(final Status status, final String bundleId) {
            this.status = status;
            this.bundleId = bundleId;
        }

        static BackgroundDownloadResult started(final String bundleId) {
            return new BackgroundDownloadResult(Status.STARTED, bundleId);
        }
    }

    void directUpdateFinish(final BundleInfo latest, final BackgroundDownloadContext downloadContext) {
        this.directUpdateFinish(latest);
    }

    /** Launch downloads have no waiter. The plugin emits appReady from here when WorkManager settles. */
    void backgroundDownloadSettled(final BundleInfo bundle, final String status) {}

    void backgroundDownloadSettled(final BundleInfo bundle, final String status, final BackgroundDownloadContext downloadContext) {
        this.backgroundDownloadSettled(bundle, status);
    }

    void backgroundDownloadStarted(final BackgroundDownloadContext downloadContext) {}

    void backgroundDownloadReused(final BackgroundDownloadContext original, final BackgroundDownloadContext replacement) {}

    boolean reuseBackgroundDownload(final String version, final BackgroundDownloadContext replacement) {
        final BackgroundDownloadContext original = this.backgroundDownloadContexts.get(version);
        if (original == null) {
            return false;
        }
        // Serialize the ownership handoff with terminal dispatch, without holding the plugin monitor while waiting.
        synchronized (original) {
            if (this.backgroundDownloadContexts.get(version) != original) {
                return false;
            }
            this.backgroundDownloadReused(original, replacement);
            return true;
        }
    }

    private void completeBackgroundDownload(
        final String version,
        final BackgroundDownloadContext downloadContext,
        final Runnable completion
    ) {
        if (downloadContext == null) {
            completion.run();
            return;
        }
        synchronized (downloadContext) {
            this.backgroundDownloadContexts.remove(version, downloadContext);
            completion.run();
        }
    }

    void notifyListeners(final String id, final Map<String, Object> res) {}

    /** A downloaded bundle was stored as next bundle and waits for its install moment. */
    void nextBundleReady(final BundleInfo bundle) {}

    static boolean shouldNotifyLaunchDownloadReady(
        final boolean awaitedByCaller,
        final boolean success,
        final boolean directInstall,
        final boolean previewSession
    ) {
        if (awaitedByCaller) {
            return false;
        }
        if (!success) {
            return true;
        }
        return !directInstall && !previewSession;
    }

    static boolean shouldRestartOrphanedDownload(final boolean observedByThisProcess) {
        return !observedByThisProcess;
    }

    /** Retries for interrupted downloads only. Checksum/signature blocks use {@link #markIntegrityBlockedVersion}. */
    public static final int MAX_INCOMPLETE_DOWNLOAD_RETRIES = 3;
    private static final String INCOMPLETE_RETRY_COUNT_PREFIX = "capgo_incomplete_retry_count_";
    private static final String RECOVERED_FAILURE_PREFIX = "capgo_recovered_failure_";
    private static final String INCOMPLETE_FAIL_REPORTED_PREFIX = "capgo_incomplete_fail_reported_";
    private static final String INTEGRITY_BLOCKED_VERSION_PREFIX = "capgo_integrity_blocked_version_";
    private static final String INTERRUPTED_DOWNLOAD_BUNDLE_PREFIX = "capgo_interrupted_download_bundle_";
    private static final String INCOMPLETE_RETRY_RESERVATION_PREFIX = "capgo_incomplete_retry_reserved_";

    /** Preview sessions keep their own retry budget, reservation and integrity block (same scope as the block). */
    private String retryScopedVersion(final String version) {
        return (Boolean.TRUE.equals(this.previewSession) ? "preview:" : "") + version;
    }

    int incompleteDownloadRetryCount(final String version) {
        if (this.prefs == null || version == null || version.isEmpty()) {
            return 0;
        }
        return Math.max(0, this.prefs.getInt(INCOMPLETE_RETRY_COUNT_PREFIX + this.retryScopedVersion(version), 0));
    }

    void incrementIncompleteDownloadRetryCount(final String version) {
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null || version == null || version.isEmpty()) {
            return;
        }
        final int next = this.incompleteDownloadRetryCount(version) + 1;
        prefsEditor.putInt(INCOMPLETE_RETRY_COUNT_PREFIX + this.retryScopedVersion(version), next);
        this.commitPrefs(prefsEditor);
    }

    private boolean hasIncompleteDownloadRetryState(final String version) {
        if (version == null || version.isEmpty()) {
            return false;
        }
        if (this.prefs == null) {
            return true;
        }
        final String scoped = this.retryScopedVersion(version);
        return (
            this.prefs.contains(INCOMPLETE_RETRY_COUNT_PREFIX + scoped) ||
            this.prefs.contains(INCOMPLETE_RETRY_RESERVATION_PREFIX + scoped) ||
            this.prefs.contains(RETRY_CHARGE_PENDING_PREFIX + scoped) ||
            this.prefs.contains(this.integrityBlockedVersionKey(version))
        );
    }

    private boolean stageResetIncompleteDownloadRetryCount(final SharedPreferences.Editor prefsEditor, final String version) {
        if (prefsEditor == null || version == null || version.isEmpty()) {
            return false;
        }
        final String scoped = this.retryScopedVersion(version);
        final String[] keys = new String[] {
            INCOMPLETE_RETRY_COUNT_PREFIX + scoped,
            INCOMPLETE_RETRY_RESERVATION_PREFIX + scoped,
            RETRY_CHARGE_PENDING_PREFIX + scoped,
            this.integrityBlockedVersionKey(version)
        };
        boolean dirty = false;
        for (final String key : keys) {
            if (this.prefs == null || this.prefs.contains(key)) {
                prefsEditor.remove(key);
                dirty = true;
            }
        }
        return dirty;
    }

    void resetIncompleteDownloadRetryCount(final String version) {
        final boolean repairDisk = this.needsPrefsCommitRepair();
        if (!repairDisk && !this.hasIncompleteDownloadRetryState(version)) {
            return;
        }
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null) {
            return;
        }
        if (this.stageResetIncompleteDownloadRetryCount(prefsEditor, version) || repairDisk) {
            this.commitPrefs(prefsEditor);
        }
    }

    /**
     * Persist that the next download of {@code version} replaces a failed or interrupted attempt, before the
     * old record is deleted. The reservation survives process death, so the replacement is still charged.
     */
    void reserveIncompleteDownloadRetry(final String version) {
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null || version == null || version.isEmpty()) {
            return;
        }
        prefsEditor.putBoolean(INCOMPLETE_RETRY_RESERVATION_PREFIX + this.retryScopedVersion(version), true);
        this.commitPrefs(prefsEditor);
    }

    boolean hasIncompleteDownloadRetryReservation(final String version) {
        return (
            this.prefs != null &&
            version != null &&
            !version.isEmpty() &&
            this.prefs.getBoolean(INCOMPLETE_RETRY_RESERVATION_PREFIX + this.retryScopedVersion(version), false)
        );
    }

    /**
     * Charge one retry slot before a replacement download starts. Returns whether a slot was charged so the
     * caller can settle it with {@link #settleIncompleteDownloadRetry} once it knows whether work started.
     */
    static final int RETRY_NOT_CHARGED = 0;
    static final int RETRY_CHARGED = 1;
    /** The retry cap was reached (for example by a concurrent charge): the replacement must not start. */
    static final int RETRY_REFUSED = 2;
    private static final Object RETRY_ACCOUNTING_LOCK = new Object();
    /**
     * Pending charge of a version: "" until the charging thread enqueues its attempt, then that attempt's bundle id.
     * Only the worker of that attempt can retire (or refund) it, never another same-version attempt.
     */
    private static final String RETRY_CHARGE_PENDING_PREFIX = "capgo_incomplete_retry_charge_attempt_";
    /** Scoped version charged on this thread and not yet bound to the attempt this thread enqueues. */
    private static final ThreadLocal<String> CHARGE_AWAITING_ATTEMPT = new ThreadLocal<>();

    /**
     * Same minimum free-space admission {@link DownloadService} applies before a ZIP request (twice the 50MB estimate),
     * so a retry is not charged for a worker that would refuse to start.
     */
    boolean hasDiskSpaceForZipDownload() {
        // getUsableSpace() is 0 for a missing path: unknown space is admitted and the worker still checks it.
        if (this.documentsDir == null || !this.documentsDir.exists()) {
            return true;
        }
        if (this.documentsDir.getUsableSpace() >= DownloadService.MIN_ZIP_FREE_BYTES) {
            return true;
        }
        if (hasPendingBundleDeletions()) {
            drainPendingBundleDeletions();
        }
        // Always re-sample: the last unlink may have finished between the first reading and the pending check.
        return this.documentsDir.getUsableSpace() >= DownloadService.MIN_ZIP_FREE_BYTES;
    }

    int chargeIncompleteDownloadRetry(final String version, final boolean admittedRetry) {
        if (version == null || version.isEmpty()) {
            return RETRY_NOT_CHARGED;
        }
        synchronized (RETRY_ACCOUNTING_LOCK) {
            if (!admittedRetry && !this.hasIncompleteDownloadRetryReservation(version)) {
                return RETRY_NOT_CHARGED;
            }
            // Check and charge in one step so concurrent plugin/headless checks cannot exceed the cap.
            if (this.incompleteDownloadRetryCount(version) >= MAX_INCOMPLETE_DOWNLOAD_RETRIES) {
                return RETRY_REFUSED;
            }
            this.incrementIncompleteDownloadRetryCount(version);
            // The charge consumes the reservation; settling a not-started attempt restores it.
            // Remember the charge until the attempt's worker reports: a confirmed pre-request refusal refunds it once.
            // It is bound to the attempt this thread enqueues next (bindChargedRetryAttempt).
            final SharedPreferences.Editor prefsEditor = this.editPrefs();
            if (prefsEditor != null) {
                prefsEditor.remove(INCOMPLETE_RETRY_RESERVATION_PREFIX + this.retryScopedVersion(version));
                prefsEditor.putString(RETRY_CHARGE_PENDING_PREFIX + this.retryScopedVersion(version), "");
                this.commitPrefs(prefsEditor);
            }
            CHARGE_AWAITING_ATTEMPT.set(this.retryScopedVersion(version));
            return RETRY_CHARGED;
        }
    }

    /**
     * Ends the pending charge of the version's attempt once its worker reported. {@code refund} is true only for a
     * confirmed pre-request refusal (no byte requested): the slot is returned and the reservation restored, once.
     * Any other outcome keeps the charge.
     */
    void retireChargedRetryAttempt(final String version, final String attemptId, final boolean refund) {
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null || this.prefs == null || version == null || version.isEmpty() || attemptId == null) {
            return;
        }
        synchronized (RETRY_ACCOUNTING_LOCK) {
            final String pendingKey = RETRY_CHARGE_PENDING_PREFIX + this.retryScopedVersion(version);
            if (attemptId.isEmpty() || !attemptId.equals(this.pendingRetryChargeAttempt(version))) {
                // Not the charged attempt (another same-version download): its outcome does not settle the charge.
                return;
            }
            prefsEditor.remove(pendingKey);
            if (refund) {
                final int refunded = Math.max(0, this.incompleteDownloadRetryCount(version) - 1);
                if (refunded == 0) {
                    prefsEditor.remove(INCOMPLETE_RETRY_COUNT_PREFIX + this.retryScopedVersion(version));
                } else {
                    prefsEditor.putInt(INCOMPLETE_RETRY_COUNT_PREFIX + this.retryScopedVersion(version), refunded);
                }
                prefsEditor.putBoolean(INCOMPLETE_RETRY_RESERVATION_PREFIX + this.retryScopedVersion(version), true);
            }
            this.commitPrefs(prefsEditor);
        }
    }

    boolean hasPendingRetryCharge(final String version) {
        return this.pendingRetryChargeAttempt(version) != null;
    }

    /** The attempt id bound to the version's pending charge ("" while unbound), or null when none is pending. */
    String pendingRetryChargeAttempt(final String version) {
        if (this.prefs == null || version == null || version.isEmpty()) {
            return null;
        }
        try {
            return this.prefs.getString(RETRY_CHARGE_PENDING_PREFIX + this.retryScopedVersion(version), null);
        } catch (final ClassCastException e) {
            return null;
        }
    }

    /**
     * Binds the charge taken on this thread to the attempt it is enqueuing, before the attempt's observer exists.
     * Attempts enqueued from other threads (for example a manual download of the same version) stay unbound.
     */
    void bindChargedRetryAttempt(final String version, final String attemptId) {
        final String awaiting = CHARGE_AWAITING_ATTEMPT.get();
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (awaiting == null || prefsEditor == null || version == null || !awaiting.equals(this.retryScopedVersion(version))) {
            return;
        }
        CHARGE_AWAITING_ATTEMPT.remove();
        synchronized (RETRY_ACCOUNTING_LOCK) {
            if (this.pendingRetryChargeAttempt(version) != null) {
                prefsEditor.putString(RETRY_CHARGE_PENDING_PREFIX + this.retryScopedVersion(version), attemptId);
                this.commitPrefs(prefsEditor);
            }
        }
    }

    /**
     * A started replacement keeps its charge and consumes the reservation. A download that did not start
     * (refused, or an existing bundle was reused) is refunded; only a reuse clears the reservation.
     */
    void settleIncompleteDownloadRetry(final String version, final boolean charged, final boolean started, final boolean reused) {
        if (charged) {
            // Whatever happened, this thread's charge no longer waits for an attempt to bind to.
            CHARGE_AWAITING_ATTEMPT.remove();
        }
        if (version == null || version.isEmpty() || !charged) {
            return;
        }
        synchronized (RETRY_ACCOUNTING_LOCK) {
            this.settleChargedRetry(version, started, reused);
        }
    }

    private void settleChargedRetry(final String version, final boolean started, final boolean reused) {
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null) {
            return;
        }
        if (!started || reused) {
            // Nothing was enqueued: no worker will report for this charge.
            prefsEditor.remove(RETRY_CHARGE_PENDING_PREFIX + this.retryScopedVersion(version));
        }
        if (!started) {
            final int refunded = Math.max(0, this.incompleteDownloadRetryCount(version) - 1);
            if (refunded == 0) {
                prefsEditor.remove(INCOMPLETE_RETRY_COUNT_PREFIX + this.retryScopedVersion(version));
            } else {
                prefsEditor.putInt(INCOMPLETE_RETRY_COUNT_PREFIX + this.retryScopedVersion(version), refunded);
            }
            if (!reused) {
                // Refused before starting: the replacement is still owed, so the next start is charged again.
                prefsEditor.putBoolean(INCOMPLETE_RETRY_RESERVATION_PREFIX + this.retryScopedVersion(version), true);
            }
        }
        this.commitPrefs(prefsEditor);
    }

    private String integrityBlockedVersionKey(final String version) {
        if (version == null || version.isEmpty()) {
            return INTEGRITY_BLOCKED_VERSION_PREFIX;
        }
        return INTEGRITY_BLOCKED_VERSION_PREFIX + (Boolean.TRUE.equals(this.previewSession) ? "preview:" : "") + version;
    }

    void markIntegrityBlockedVersion(final String version) {
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null || version == null || version.isEmpty()) {
            return;
        }
        prefsEditor.putBoolean(this.integrityBlockedVersionKey(version), true);
        this.commitPrefs(prefsEditor);
    }

    boolean isIntegrityBlockedVersion(final String version) {
        return (
            this.prefs != null &&
            version != null &&
            !version.isEmpty() &&
            this.prefs.getBoolean(this.integrityBlockedVersionKey(version), false)
        );
    }

    /**
     * One persisted record ("version\nchecksum") of the last bundle rolled back for missing notifyAppReady. A single
     * key keeps storage bounded; a different offer, an explicit set/next/reset/setChannel or a native app update
     * clears it.
     */
    static final String FAILED_ACTIVATION_KEY = "capgo_failed_activation";
    /** Bumped on every recorded failure so an in-flight up_to_date check cannot erase a newer one. */
    static final String FAILED_ACTIVATION_GENERATION_KEY = "capgo_failed_activation_generation";
    private static final Object FAILED_ACTIVATION_LOCK = new Object();

    void markFailedActivation(final BundleInfo bundle) {
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null || bundle == null || bundle.isBuiltin()) {
            return;
        }
        final String version = bundle.getVersionName();
        if (version == null || version.isEmpty()) {
            return;
        }
        final String checksum = bundle.getChecksum() == null ? "" : bundle.getChecksum();
        synchronized (FAILED_ACTIVATION_LOCK) {
            prefsEditor.putString(FAILED_ACTIVATION_KEY, version + "\n" + checksum);
            prefsEditor.putLong(FAILED_ACTIVATION_GENERATION_KEY, this.failedActivationGeneration() + 1);
            this.commitPrefs(prefsEditor);
        }
    }

    long failedActivationGeneration() {
        return this.prefs == null ? 0L : this.prefs.getLong(FAILED_ACTIVATION_GENERATION_KEY, 0L);
    }

    /**
     * Snapshot taken before an update check; pass it to {@link #clearFailedActivationOnUpToDate}. It changes when a
     * failure is recorded or the running bundle changes (e.g. a rollback) while the check is in flight.
     */
    String failedActivationSnapshot() {
        synchronized (FAILED_ACTIVATION_LOCK) {
            return this.failedActivationGeneration() + ":" + this.getCurrentBundle().getId();
        }
    }

    /**
     * True when the automatic offer is the exact bundle that already failed activation. Any other offer clears the
     * record so the next failure starts fresh. A null/empty offered checksum matches on version.
     */
    boolean isFailedActivationOffer(final String version, final String offeredChecksum) {
        final String record = this.prefs == null ? null : this.prefs.getString(FAILED_ACTIVATION_KEY, null);
        if (record == null || version == null || version.isEmpty()) {
            return false;
        }
        final int split = record.indexOf('\n');
        final String failedVersion = split < 0 ? record : record.substring(0, split);
        final String failedChecksum = split < 0 ? "" : record.substring(split + 1);
        final String offered = offeredChecksum == null ? "" : offeredChecksum;
        final boolean sameChecksum = failedChecksum.isEmpty() || offered.isEmpty() || failedChecksum.equalsIgnoreCase(offered);
        if (failedVersion.equals(version) && sameChecksum) {
            return true;
        }
        this.clearFailedActivation();
        return false;
    }

    static final String CHANNEL_PAUSED_ERROR = "channel_paused";

    /**
     * An up_to_date answer means the channel stopped offering the failed bundle, so a later re-promotion may
     * download it again. A paused channel still targets it: unpausing must not retry the same broken bundle.
     * A non-2xx status (429, 5xx, ...) is a failed check: the channel did not move. 0 means unknown.
     */
    void clearFailedActivationOnUpToDate(final String error, final String snapshotAtCheckStart, final int statusCode) {
        if (CHANNEL_PAUSED_ERROR.equals(error) || statusCode >= 300) {
            return;
        }
        synchronized (FAILED_ACTIVATION_LOCK) {
            // A failure recorded, or a rollback done, while the check was in flight is newer than this answer: keep it.
            if (!this.failedActivationSnapshot().equals(snapshotAtCheckStart)) {
                return;
            }
            this.clearFailedActivation();
        }
    }

    void clearFailedActivation() {
        if (this.prefs == null || !this.prefs.contains(FAILED_ACTIVATION_KEY)) {
            return;
        }
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null) {
            return;
        }
        prefsEditor.remove(FAILED_ACTIVATION_KEY);
        this.commitPrefs(prefsEditor);
    }

    void markInterruptedDownloadBundle(final String bundleId) {
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null || bundleId == null || bundleId.isEmpty()) {
            return;
        }
        prefsEditor.putBoolean(INTERRUPTED_DOWNLOAD_BUNDLE_PREFIX + bundleId, true);
        this.commitPrefs(prefsEditor);
    }

    boolean isInterruptedDownloadBundle(final String bundleId) {
        return (
            this.prefs != null &&
            bundleId != null &&
            !bundleId.isEmpty() &&
            this.prefs.getBoolean(INTERRUPTED_DOWNLOAD_BUNDLE_PREFIX + bundleId, false)
        );
    }

    private boolean hasInterruptedDownloadBundleKey(final String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) {
            return false;
        }
        return this.prefs == null || this.prefs.contains(INTERRUPTED_DOWNLOAD_BUNDLE_PREFIX + bundleId);
    }

    private boolean stageClearInterruptedDownloadBundle(final SharedPreferences.Editor prefsEditor, final String bundleId) {
        if (prefsEditor == null || !this.hasInterruptedDownloadBundleKey(bundleId)) {
            return false;
        }
        prefsEditor.remove(INTERRUPTED_DOWNLOAD_BUNDLE_PREFIX + bundleId);
        return true;
    }

    void clearInterruptedDownloadBundle(final String bundleId) {
        final boolean repairDisk = this.needsPrefsCommitRepair();
        if (!repairDisk && !this.hasInterruptedDownloadBundleKey(bundleId)) {
            return;
        }
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null) {
            return;
        }
        if (this.stageClearInterruptedDownloadBundle(prefsEditor, bundleId) || repairDisk) {
            this.commitPrefs(prefsEditor);
        }
    }

    boolean isVersionDownloadObservedInThisProcess(final String version) {
        return version != null && !version.isEmpty() && this.observedDownloadVersions.containsValue(version);
    }

    DownloadWorkerManager.ActiveDownloadState getVersionDownloadState(final String version) {
        if (this.isVersionDownloadObservedInThisProcess(version)) {
            return DownloadWorkerManager.ActiveDownloadState.ACTIVE;
        }
        if (this.context() == null) {
            return DownloadWorkerManager.ActiveDownloadState.INACTIVE;
        }
        final DownloadWorkerManager.ActiveDownloadState state = DownloadWorkerManager.getVersionDownloadState(this.context(), version);
        if (state != null) {
            return state;
        }
        // Backward compatibility for tests that mock only the legacy boolean helper.
        return DownloadWorkerManager.isVersionDownloading(this.context(), version)
            ? DownloadWorkerManager.ActiveDownloadState.ACTIVE
            : DownloadWorkerManager.ActiveDownloadState.INACTIVE;
    }

    boolean isVersionDownloadActive(final String version) {
        return this.getVersionDownloadState(version) != DownloadWorkerManager.ActiveDownloadState.INACTIVE;
    }

    // The map is mutated with both locks held. Readers must hold deleteLock or nextBundleLock.
    private boolean hasUnpublishedDownloadFinalizationLocked(final String id) {
        if (id == null || id.isEmpty()) {
            return false;
        }
        try {
            final File bundleDir = this.getBundleDirectory(id);
            final Set<DownloadFinalization> pending = downloadFinalizations.get(bundleDir);
            if (pending == null || pending.isEmpty()) {
                return false;
            }
            for (final DownloadFinalization finalization : pending) {
                if (!finalization.isFinalized()) {
                    return true;
                }
            }
            return false;
        } catch (final IOException e) {
            return false;
        }
    }

    boolean hasPendingDownloadFinalizationForBundleId(final String id) {
        if (id == null || id.isEmpty()) {
            return false;
        }
        deleteLock.lock();
        try {
            try {
                final File bundleDir = this.getBundleDirectory(id);
                final Set<DownloadFinalization> pending = downloadFinalizations.get(bundleDir);
                return pending != null && !pending.isEmpty();
            } catch (final IOException e) {
                return false;
            }
        } finally {
            deleteLock.unlock();
        }
    }

    /**
     * True when a stored bundle for the offered version must be removed and downloaded again.
     * Integrity blocks retries only while a failed bundle is still on disk.
     */
    public static boolean shouldRetryDownloadForExistingBundle(
        final BundleInfo bundle,
        final boolean bundleOnDisk,
        final int incompleteRetryCount,
        final boolean integrityBlocked,
        final boolean interruptedDownloadFailure,
        final boolean isCurrentBundle,
        final boolean isQueuedNext
    ) {
        if (incompleteRetryCount >= MAX_INCOMPLETE_DOWNLOAD_RETRIES) {
            return false;
        }
        if (bundle == null) {
            return true;
        }
        // An integrity block (left by an earlier attempt) stops on-disk rows from being reused, but a later attempt
        // that was interrupted is still a retry candidate: its files are deleted and the replacement is verified again.
        if (integrityBlocked && !(bundle.isErrorStatus() && (!bundleOnDisk || interruptedDownloadFailure))) {
            return false;
        }
        if (bundle.isDeleted() || bundle.isDeleting() || BundleStatus.DOWNLOADING == bundle.getStatus()) {
            return incompleteRetryCount < MAX_INCOMPLETE_DOWNLOAD_RETRIES;
        }
        if (bundle.isErrorStatus()) {
            if (!bundleOnDisk) {
                return incompleteRetryCount < MAX_INCOMPLETE_DOWNLOAD_RETRIES;
            }
            return interruptedDownloadFailure;
        }
        if (BundleStatus.SUCCESS == bundle.getStatus()) {
            if (isCurrentBundle || bundleOnDisk) {
                return false;
            }
            return incompleteRetryCount < MAX_INCOMPLETE_DOWNLOAD_RETRIES;
        }
        if (BundleStatus.PENDING == bundle.getStatus()) {
            if (bundleOnDisk) {
                return false;
            }
            return true;
        }
        return false;
    }

    boolean isBundleOnDisk(final String id) {
        return id != null && !id.isEmpty() && this.bundleExists(id);
    }

    private boolean hasDurableManifest(String id) {
        return (
            prefs != null &&
            isManifestStagingFolderName(prefs.getString(id + MANIFEST_DEST_SUFFIX, null)) &&
            DataManager.hasSnapshot(context(), id)
        );
    }

    boolean hasQueuedManifest(String id, String version) {
        return (
            (hasDurableManifest(id) || (prefs != null && prefs.contains(id + FAILURE_SETTLEMENT_SUFFIX))) &&
            DownloadWorkerManager.hasUnfinishedRequest(context(), id, version)
        );
    }

    // A failed commit can expose ERROR while the worker is retrying. Query outside
    // deleteLock and recheck the exact attempt before retiring its staging files.
    private void retireOrphanedSettlement(String id, String version) {
        String marker = prefs == null ? null : prefs.getString(id + FAILURE_SETTLEMENT_SUFFIX, null);
        if (marker == null || hasQueuedManifest(id, version)) return;
        deleteLock.lock();
        try {
            if (
                !marker.equals(prefs.getString(id + FAILURE_SETTLEMENT_SUFFIX, null)) ||
                getBundleInfo(id).getStatus() != BundleStatus.ERROR ||
                hasPendingDownloadFinalizationForBundleId(id) ||
                DownloadWorkerManager.isCancelling(id)
            ) return;
            String dest = prefs.getString(id + MANIFEST_DEST_SUFFIX, null);
            SharedPreferences.Editor cleanup = prefs.edit();
            if (isManifestStagingFolderName(dest) && marker.endsWith(":" + dest)) {
                if (DownloadService.hasActiveManifestStagingDest(dest)) return;
                deleteManifestStagingFolder(dest);
                cleanup.remove(id + MANIFEST_DEST_SUFFIX);
            }
            cleanup.remove(id + FAILURE_SETTLEMENT_SUFFIX);
            cleanup.remove(id + FAILURE_COUNT_SUFFIX);
            cleanup.remove(id + FAILURE_DETAIL_SUFFIX);
            this.commitPrefs(cleanup);
        } finally {
            deleteLock.unlock();
        }
    }

    /**
     * Interrupted {@link BundleStatus#DOWNLOADING} records (e.g. process kill) emit {@code download_fail}
     * once on the next launch, then move to ERROR so a later update check can retry.
     */
    public void reconcileInterruptedDownloadsOnLaunch() {
        this.reconcileInterruptedDownloadsOnLaunch(null, null);
    }

    void reconcileInterruptedDownloadsOnLaunch(final LaunchPrefsSnapshot providedSnapshot, final Set<String> excludedIds) {
        final LaunchPrefsSnapshot snapshot = providedSnapshot != null ? providedSnapshot : this.captureLaunchPrefsSnapshot();
        final String currentBundleId = this.getCurrentBundleId();
        for (final BundleInfo info : snapshot.bundles) {
            if (info == null || info.isBuiltin() || info.getId() == null || info.getId().isEmpty()) {
                continue;
            }
            if (excludedIds != null && excludedIds.contains(info.getId())) {
                continue;
            }
            if (info.getId().equals(currentBundleId)) {
                continue;
            }
            final String version = info.getVersionName();
            if (this.isVersionDownloadObservedInThisProcess(version)) {
                continue;
            }
            if (info.getStatus() == BundleStatus.ERROR) {
                retireOrphanedSettlement(info.getId(), version);
                // Fast pre-check before taking deleteLock and re-parsing JSON for ordinary ERROR rows.
                if (
                    this.isInterruptedDownloadBundle(info.getId()) &&
                    this.incompleteDownloadRetryCount(version) >= MAX_INCOMPLETE_DOWNLOAD_RETRIES
                ) {
                    // Recoverable capped cleanup: a previous launch may have died after the ERROR write, or failed to
                    // remove the directory. Retry on every launch until the files are gone.
                    this.removeCappedInterruptedBundleFiles(info.getId(), version);
                }
                continue;
            }
            if (info.getStatus() != BundleStatus.DOWNLOADING) {
                continue;
            }
            // Query WorkManager outside deleteLock. An offline request may have no live observer yet.
            if (hasQueuedManifest(info.getId(), version)) continue;
            final String reportedKey = INCOMPLETE_FAIL_REPORTED_PREFIX + info.getId();
            boolean reportFailure = false;
            // A headless download registers its finalization under deleteLock, possibly after a lock-free check.
            // Claim the stale row (and its one download_fail report) under that lock before touching its staging,
            // worker or row; the report is sent outside the lock.
            deleteLock.lock();
            try {
                final BundleInfo currentInfo = this.getBundleInfo(info.getId());
                if (
                    DownloadWorkerManager.isCancelling(info.getId()) ||
                    this.hasPendingDownloadFinalizationForBundleId(info.getId()) ||
                    this.isVersionDownloadObservedInThisProcess(version) ||
                    currentInfo == null ||
                    currentInfo.isDeleted() ||
                    currentInfo.isDeleting() ||
                    BundleStatus.DOWNLOADING != currentInfo.getStatus()
                ) {
                    continue;
                }
                // A process can exit after retiring the payload but before committing ERROR.
                // Legacy rows without a generation still count as genuinely interrupted.
                long generation = prefs.getLong(RESET_GENERATION, 0);
                boolean reset = prefs.getLong(info.getId() + DOWNLOAD_GENERATION_SUFFIX, generation) != generation;
                this.cleanupManifestStagingAfterDownloadCancelled(info.getId());
                if (this.context() != null) {
                    // Cancel only the stale bundle's unique work, never a newer same-version download.
                    DownloadWorkerManager.cancelBundleDownload(this.context(), info.getId(), version);
                }
                this.markInterruptedDownloadBundle(info.getId());
                this.saveBundleInfo(info.getId(), currentInfo.setStatus(BundleStatus.ERROR));
                this.removeCappedInterruptedBundleFilesLocked(info.getId(), version);
                if (!reset && this.prefs != null && !this.prefs.getBoolean(reportedKey, false)) {
                    reportFailure = true;
                    final SharedPreferences.Editor prefsEditor = this.editPrefs();
                    if (prefsEditor != null) {
                        prefsEditor.putBoolean(reportedKey, true);
                        this.commitPrefs(prefsEditor);
                    }
                }
            } finally {
                deleteLock.unlock();
            }
            if (reportFailure) {
                this.sendStats("download_fail", version);
            }
        }
        // Workers can record failures after the launch snapshot was taken.
        this.reportRecoveredFailures();
        this.sweepAbandonedZips(snapshot.zipDestKeys);
    }

    private static String recoveredFailureId(JSONObject event) {
        if (event == null) return null;
        String action = event.optString("action");
        if (!"download_fail".equals(action) && !"insufficient_disk_space".equals(action)) return null;
        JSONObject metadata = event.optJSONObject("metadata");
        return metadata == null ? null : metadata.optString("attempt_id", null);
    }

    // The preference remains the source of truth until the exact event is in the
    // persisted queue. A crash between those writes leaves a deduplicable pair.
    private volatile boolean recoveredReportsWaiting;

    private void reportRecoveredFailures() {
        if (prefs == null || !canQueueStats()) return;
        synchronized (pendingStatsPersistLock) {
            recoveredReportsWaiting = false;
            Set<String> queued = new HashSet<>();
            synchronized (statsQueue) {
                for (QueuedStatsEvent item : statsQueue) queued.add(recoveredFailureId(item.event));
                for (QueuedStatsEvent item : statsInFlight) queued.add(recoveredFailureId(item.event));
            }
            Map<String, String> reports = new HashMap<>();
            Set<String> diskFailures = new HashSet<>();
            for (String key : prefs.getAll().keySet()) {
                if (key == null || !key.startsWith(RECOVERED_FAILURE_PREFIX)) continue;
                String id = key.substring(RECOVERED_FAILURE_PREFIX.length());
                String version = prefs.getString(key, null);
                if (version == null) continue;
                if (prefs.getBoolean(RECOVERED_DISK_PREFIX + id, false)) diskFailures.add(id);
                if (!queued.contains(id)) {
                    if (
                        statsQueue.size() >= MAX_PENDING_STATS ||
                        !enqueueStats(
                            diskFailures.contains(id) ? "insufficient_disk_space" : "download_fail",
                            version,
                            "",
                            java.util.Collections.singletonMap("attempt_id", id),
                            null
                        )
                    ) {
                        recoveredReportsWaiting = true;
                        continue;
                    }
                }
                reports.put(id, version);
            }
            if (reports.isEmpty()) return;
            JSONArray saved = persistStatsQueue(false, null, true);
            if (saved == null) return;
            SharedPreferences.Editor acknowledged = prefs.edit();
            for (int i = 0; i < saved.length(); i++) {
                JSONObject event = saved.optJSONObject(i);
                String id = recoveredFailureId(event);
                String version = reports.get(id);
                if (version != null && version.equals(event.optString("version_name"))) {
                    String key = RECOVERED_FAILURE_PREFIX + id;
                    if (version.equals(prefs.getString(key, null))) acknowledged.remove(key).remove(RECOVERED_DISK_PREFIX + id);
                }
            }
            // SharedPreferences can update memory before commit reports a disk
            // failure. Restore the dispatch gate before a flush can see that gap.
            synchronized (statsQueue) {
                if (!this.commitPrefs(acknowledged)) {
                    SharedPreferences.Editor restore = prefs.edit();
                    reports.forEach((id, version) -> {
                        String key = RECOVERED_FAILURE_PREFIX + id;
                        if (!prefs.contains(key)) {
                            restore.putString(key, version);
                            if (diskFailures.contains(id)) restore.putBoolean(RECOVERED_DISK_PREFIX + id, true);
                        }
                    });
                    restore.apply();
                }
            }
        }
    }

    void removeCappedInterruptedBundleFiles(final String id, final String version) {
        deleteLock.lock();
        try {
            final BundleInfo currentInfo = this.getBundleInfo(id);
            if (
                id.equals(this.getCurrentBundleId()) ||
                this.hasPendingDownloadFinalizationForBundleId(id) ||
                currentInfo == null ||
                currentInfo.getStatus() != BundleStatus.ERROR
            ) {
                return;
            }
            this.removeCappedInterruptedBundleFilesLocked(id, version);
        } finally {
            deleteLock.unlock();
        }
    }

    /**
     * No retry will replace a capped interrupted bundle and cleanup protects every non-deleted row: drop its
     * abandoned files (sandboxed bundle dir). The row and marker stay for retry accounting. Caller holds deleteLock.
     */
    private void removeCappedInterruptedBundleFilesLocked(final String id, final String version) {
        if (
            id.equals(this.getCurrentBundleId()) ||
            !this.isInterruptedDownloadBundle(id) ||
            this.incompleteDownloadRetryCount(version) < MAX_INCOMPLETE_DOWNLOAD_RETRIES
        ) {
            return;
        }
        try {
            final File bundleDir = this.getBundleDirectory(id);
            if (!bundleDir.exists()) {
                return;
            }
            this.safeDelete(bundleDir);
            if (bundleDir.exists()) {
                logger.error("Failed to remove abandoned bundle directory, will retry next launch: " + id);
            }
        } catch (final IOException e) {
            logger.error("Failed to remove abandoned bundle directory: " + id);
        }
    }

    static boolean shouldReleaseLaunchWhileRetrying(
        final boolean awaitedByCaller,
        final boolean setNext,
        final boolean directUpdate,
        final boolean previewSession
    ) {
        return !awaitedByCaller && setNext && directUpdate && !previewSession;
    }

    static String launchDownloadReadyStatus(final boolean success, final boolean setNext) {
        if (!success) {
            return "Error downloading file";
        }
        if (setNext) {
            return "update downloaded, will install next background";
        }
        return "update downloaded, autoUpdate onlyDownload";
    }

    public String randomString() {
        final StringBuilder sb = new StringBuilder(10);
        for (int i = 0; i < 10; i++) sb.append(AB.charAt(rnd.nextInt(AB.length())));
        return sb.toString();
    }

    private static boolean isAsciiAlnum(final char c) {
        return (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    private static boolean isTenCharAlnum(final String value, final int offset) {
        if (value == null || value.length() < offset + 10) {
            return false;
        }
        for (int i = 0; i < 10; i++) {
            if (!isAsciiAlnum(value.charAt(offset + i))) {
                return false;
            }
        }
        return true;
    }

    static boolean isBundleInfoKey(final String key) {
        return key != null && key.length() == 10 + INFO_SUFFIX.length() && key.endsWith(INFO_SUFFIX) && isTenCharAlnum(key, 0);
    }

    static boolean isManifestStagingFolderName(final String name) {
        return (
            name != null &&
            name.length() == MANIFEST_STAGING_PREFIX.length() + 10 &&
            name.startsWith(MANIFEST_STAGING_PREFIX) &&
            isTenCharAlnum(name, MANIFEST_STAGING_PREFIX.length())
        );
    }

    String manifestStagingDest() {
        return MANIFEST_STAGING_PREFIX + this.randomString();
    }

    private static boolean isLegacyBareManifestStagingFolderName(final String name) {
        return name != null && name.length() == 10 && isTenCharAlnum(name, 0);
    }

    private static boolean isSymbolicLinkEntry(final File file) {
        return Files.isSymbolicLink(file.toPath());
    }

    private static boolean isRegularFileEntry(final File file) {
        return file.isFile() && !isSymbolicLinkEntry(file);
    }

    private static boolean isRegularDirectoryEntry(final File file) {
        return file.isDirectory() && !isSymbolicLinkEntry(file);
    }

    private static final long LEGACY_MANIFEST_STAGING_MIN_AGE_MS = 24L * 60L * 60L * 1000L;

    private static boolean looksLikeLeakedManifestStaging(final File dir) {
        if (dir == null || !isRegularDirectoryEntry(dir)) {
            return false;
        }
        if (isRegularFileEntry(new File(dir, "index.html"))) {
            return true;
        }
        if (isRegularDirectoryEntry(new File(dir, "assets"))) {
            return true;
        }
        return isRegularDirectoryEntry(new File(dir, "www"));
    }

    private static boolean isOldEnoughForLegacyManifestCleanup(final File dir) {
        final long ageMs = System.currentTimeMillis() - dir.lastModified();
        return ageMs >= LEGACY_MANIFEST_STAGING_MIN_AGE_MS;
    }

    void clearManifestStagingDest(final String bundleId) {
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null || bundleId == null) {
            return;
        }
        prefsEditor.remove(bundleId + MANIFEST_DEST_SUFFIX);
        prefsEditor.remove(bundleId + FAILURE_SETTLEMENT_SUFFIX);
        prefsEditor.remove(bundleId + FAILURE_COUNT_SUFFIX);
        prefsEditor.remove(bundleId + FAILURE_DETAIL_SUFFIX);
        // The renamed ZIP is only temporary: retire its record once the archive is confirmed gone and the attempt's
        // worker has finished (a cancelled worker may still rename it), otherwise keep it for the launch sweep.
        if (this.removeAbandonedZip(bundleId) && !this.isBundleWorkUnfinished(bundleId)) {
            prefsEditor.remove(bundleId + ZIP_DEST_SUFFIX);
        }
        this.commitPrefs(prefsEditor);
    }

    void saveDownloadDestination(final String bundleId, final String dest, boolean manifest, long generation) {
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null || bundleId == null || dest == null || dest.isEmpty()) {
            return;
        }
        prefsEditor.putString(bundleId + (manifest ? MANIFEST_DEST_SUFFIX : ZIP_DEST_SUFFIX), dest);
        prefsEditor.putLong(bundleId + DOWNLOAD_GENERATION_SUFFIX, generation);
        this.commitPrefs(prefsEditor);
    }

    /**
     * Removes the renamed ZIP an abandoned attempt may have left at {@code documentsDir/<dest>} (sandboxed).
     * Returns false while the archive still exists, so the caller keeps the cleanup record.
     */
    private boolean removeAbandonedZip(final String bundleId) {
        String zipDest = null;
        try {
            zipDest = this.prefs != null ? this.prefs.getString(bundleId + ZIP_DEST_SUFFIX, null) : null;
        } catch (final ClassCastException e) {
            // Not an archive record: leave the preference alone.
            logger.warn("Ignoring non-string abandoned download record");
            return false;
        }
        if (zipDest == null || zipDest.isEmpty() || this.documentsDir == null) {
            return true;
        }
        try {
            final File archive = resolvePathInsideDirectory(this.documentsDir, zipDest);
            if (archive.isFile()) {
                this.safeDelete(archive);
            }
            return !archive.exists();
        } catch (final IOException e) {
            logger.warn("Ignoring invalid abandoned download destination");
            return true;
        }
    }

    void cleanupManifestStagingAfterDownloadFailed(final String bundleId, final String failedDest, final boolean failedManifest) {
        if (failedManifest) {
            this.deleteManifestStagingFolder(failedDest);
        }
        this.clearManifestStagingDest(bundleId);
    }

    private void settleCancelledManifest(String id, String dest, String version) {
        settleCancelledManifest(id, dest, version, false);
    }

    private void settleCancelledManifest(String id, String dest, String version, boolean preRequestRefusal) {
        deleteLock.lock();
        try {
            // Terminal rows still own their staging files and retry marker. A replacement
            // may have claimed the same bundle ID while this callback waited for I/O.
            if (!dest.equals(prefs.getString(id + MANIFEST_DEST_SUFFIX, null)) || hasPendingDownloadFinalizationForBundleId(id)) return;
            // delete(id) may have removed the row while this cleanup waited. The
            // matching destination still owns its files, but must not recreate the row.
            if (hasStoredBundleInfo(id)) {
                BundleInfo row = getBundleInfo(id);
                if (!version.equals(row.getVersionName())) return;
                // DELETING owns the row transition, but this attempt still owns its staging and charge.
                if (row.getStatus() == BundleStatus.DOWNLOADING) {
                    // CANCELLED is terminal even before the cancelling caller releases its claim.
                    if (!matchesDownloadingRow(id, dest, version)) return;
                    markDownloadErrorUnlessDeleted(id, version);
                }
            }
            this.commitPrefs(prefs.edit().remove(id + MANIFEST_DEST_SUFFIX));
            // Settle before releasing the destination guard to a replacement.
            retireChargedRetryAttempt(version, id, preRequestRefusal);
        } finally {
            deleteLock.unlock();
        }
        DownloadService.deleteCancelledStaging(documentsDir, dest);
    }

    void cleanupManifestStagingAfterDownloadCancelled(final String bundleId) {
        final String cancelledDest = this.prefs != null ? this.prefs.getString(bundleId + MANIFEST_DEST_SUFFIX, null) : null;
        DownloadService.deleteCancelledStaging(documentsDir, cancelledDest);
        this.clearManifestStagingDest(bundleId);
    }

    private boolean isBundleWorkUnfinished(final String bundleId) {
        final Context context = this.context();
        return context != null && DownloadWorkerManager.isBundleWorkUnfinished(context, bundleId);
    }

    static boolean isZipDestKey(final String key) {
        return key != null && key.length() == 10 + ZIP_DEST_SUFFIX.length() && key.endsWith(ZIP_DEST_SUFFIX) && isTenCharAlnum(key, 0);
    }

    /** Launch sweep: retries removal of every recorded ZIP and orphaned ZIP temp/info files for non-active bundles. */
    void sweepAbandonedZips() {
        this.sweepAbandonedZips(null);
    }

    void sweepAbandonedZips(final List<String> candidateZipDestKeys) {
        if (this.prefs != null) {
            final Iterable<String> keysToInspect =
                candidateZipDestKeys != null ? candidateZipDestKeys : new ArrayList<>(this.prefs.getAll().keySet());
            for (final String key : keysToInspect) {
                if (!isZipDestKey(key)) {
                    // Only ZIP keys written by saveDownloadDestination (ten-character bundle id + suffix): other preferences such as
                    // retry counters of a version named "x_zip_dest" share the suffix but are not archive records.
                    continue;
                }
                final String id = key.substring(0, 10);
                deleteLock.lock();
                try {
                    final BundleInfo info = this.getBundleInfo(id);
                    if (
                        this.hasPendingDownloadFinalizationForBundleId(id) ||
                        (info != null && BundleStatus.DOWNLOADING == info.getStatus()) ||
                        (info != null && this.isVersionDownloadObservedInThisProcess(info.getVersionName()))
                    ) {
                        continue;
                    }
                    if (this.removeAbandonedZip(id) && !this.isBundleWorkUnfinished(id)) {
                        final SharedPreferences.Editor prefsEditor = this.editPrefs();
                        if (prefsEditor != null) {
                            prefsEditor.remove(key);
                            this.commitPrefs(prefsEditor);
                        }
                    }
                } finally {
                    deleteLock.unlock();
                }
            }
        }
        this.sweepOrphanedZipTempFiles();
    }

    private static String extractZipTempBundleId(final String fileName) {
        if (fileName == null) {
            return null;
        }
        if (fileName.length() == 19 && fileName.startsWith("temp_") && fileName.endsWith(".tmp")) {
            return isTenCharAlnum(fileName, 5) ? fileName.substring(5, 15) : null;
        }
        if (fileName.length() == 21 && fileName.startsWith("update_") && fileName.endsWith(".dat")) {
            return isTenCharAlnum(fileName, 7) ? fileName.substring(7, 17) : null;
        }
        return null;
    }

    private void sweepOrphanedZipTempFiles() {
        final File root = this.documentsDir;
        if (root == null || !root.isDirectory()) {
            return;
        }
        final String[] entries = root.list();
        if (entries == null) {
            return;
        }
        // Group temp files by bundle ID first so WorkManager is queried at most once outside deleteLock.
        final Map<String, List<File>> filesByBundleId = new HashMap<>();
        for (final String name : entries) {
            final String id = extractZipTempBundleId(name);
            if (id == null) {
                continue;
            }
            final File entry = new File(root, name);
            if (!entry.isFile()) {
                continue;
            }
            filesByBundleId.computeIfAbsent(id, (k) -> new ArrayList<>()).add(entry);
        }
        if (filesByBundleId.isEmpty()) {
            return;
        }
        final Context context = this.context();
        final Set<String> unfinishedTags = context != null ? DownloadWorkerManager.getUnfinishedDownloadTags(context) : new HashSet<>();
        if (unfinishedTags == null) {
            // WorkManager state is unknown; keep candidate temp files until a later launch sweep succeeds.
            return;
        }
        for (final Map.Entry<String, List<File>> group : filesByBundleId.entrySet()) {
            final String id = group.getKey();
            if (unfinishedTags.contains(id)) {
                continue;
            }
            deleteLock.lock();
            try {
                final BundleInfo info = this.prefs != null ? this.getBundleInfo(id) : null;
                if (
                    this.hasPendingDownloadFinalizationForBundleId(id) ||
                    (info != null && BundleStatus.DOWNLOADING == info.getStatus()) ||
                    (info != null && this.isVersionDownloadObservedInThisProcess(info.getVersionName()))
                ) {
                    continue;
                }
                for (final File entry : group.getValue()) {
                    this.safeDelete(entry);
                }
            } finally {
                deleteLock.unlock();
            }
        }
    }

    Set<String> activeManifestStagingDests() {
        final Set<String> activeDests = new HashSet<>(DownloadService.getActiveManifestStagingDests());
        if (this.prefs == null) {
            return activeDests;
        }
        for (final BundleInfo info : this.list(true)) {
            if (info == null || info.getId() == null || info.getId().isEmpty()) {
                continue;
            }
            if (info.getStatus() != BundleStatus.DOWNLOADING) {
                continue;
            }
            final String dest = this.prefs.getString(info.getId() + MANIFEST_DEST_SUFFIX, null);
            if (dest != null && !dest.isEmpty()) {
                activeDests.add(dest);
            }
        }
        return activeDests;
    }

    public void deleteManifestStagingFolder(final String dest) {
        if (this.documentsDir == null || dest == null || dest.isEmpty() || !isManifestStagingFolderName(dest)) {
            return;
        }
        if (DownloadService.hasActiveManifestStagingDest(dest)) {
            logger.warn("Deferring manifest staging deletion because worker tasks are still stopping");
            return;
        }
        final File folder = new File(this.documentsDir, dest);
        try {
            this.assertPathInsideDocumentsDir(folder);
            deleteManifestStagingTree(folder);
        } catch (IOException e) {
            logger.warn("Failed to delete manifest staging folder: " + e.getMessage());
        }
    }

    static void deleteManifestStagingFolderAt(final File documentsDir, final String dest, final Logger log) {
        if (documentsDir == null || dest == null || dest.isEmpty() || !isManifestStagingFolderName(dest)) {
            return;
        }
        if (DownloadService.hasActiveManifestStagingDest(dest)) {
            if (log != null) {
                log.warn("Deferring manifest staging deletion because worker tasks are still active");
            }
            return;
        }
        final File folder = new File(documentsDir, dest);
        if (!folder.exists()) {
            return;
        }
        try {
            final File canonicalBase = documentsDir.getCanonicalFile();
            final File canonicalTarget = folder.getCanonicalFile();
            final String basePath = canonicalBase.getPath();
            final String normalizedBasePath = basePath.endsWith(File.separator) ? basePath : basePath + File.separator;
            final String targetPath = canonicalTarget.getPath();
            if (!targetPath.startsWith(normalizedBasePath)) {
                if (log != null) {
                    log.warn("Refusing unsafe manifest staging delete: " + folder.getAbsolutePath());
                }
                return;
            }
            if (canonicalTarget.isDirectory()) {
                deleteManifestStagingTree(canonicalTarget);
            } else if (!canonicalTarget.delete()) {
                if (log != null) {
                    log.warn("Failed to delete manifest staging file: " + canonicalTarget.getAbsolutePath());
                }
            }
        } catch (IOException e) {
            if (log != null) {
                log.warn("Failed to delete manifest staging folder: " + e.getMessage());
            }
        }
    }

    private static void deleteManifestStagingTree(final File file) throws IOException {
        if (isSymbolicLinkEntry(file)) {
            if (!file.delete()) {
                throw new IOException("Failed to delete symlink: " + file);
            }
            return;
        }
        if (file.isDirectory()) {
            final File[] entries = file.listFiles();
            if (entries != null) {
                for (final File entry : entries) {
                    deleteManifestStagingTree(entry);
                }
            }
        }
        if (!file.delete()) {
            throw new IOException("Failed to delete: " + file);
        }
    }

    public void cleanupOrphanedManifestStagingFolders(final Thread threadToCheck) {
        final File root = this.documentsDir;
        if (root == null) {
            logger.warn("Documents directory is null, skipping manifest staging cleanup");
            return;
        }

        final String[] entries = root.list();
        if (entries == null) {
            return;
        }

        DataManager.getInstance().cleanupFinishedManifests(this.context());
        final Set<String> protectedDests = this.activeManifestStagingDests();

        for (final String folderName : entries) {
            if (threadToCheck != null && threadToCheck.isInterrupted()) {
                logger.warn("cleanupOrphanedManifestStagingFolders was cancelled");
                return;
            }
            if (!isManifestStagingFolderName(folderName)) {
                continue;
            }
            final File entry = new File(root, folderName);
            if (!entry.isDirectory()) {
                continue;
            }
            if (protectedDests.contains(folderName)) {
                continue;
            }
            try {
                deleteManifestStagingTree(entry);
                logger.info("Deleted orphaned manifest staging folder");
                logger.debug("Folder: " + folderName);
            } catch (IOException e) {
                logger.error("Failed to delete orphaned manifest staging folder");
                logger.debug("Folder: " + folderName + ", Error: " + e.getMessage());
            }
        }

        this.cleanupLegacyBareManifestStagingFolders(threadToCheck, protectedDests);
    }

    private void cleanupLegacyBareManifestStagingFolders(final Thread threadToCheck, final Set<String> protectedDests) {
        final File root = this.documentsDir;
        final String[] entries = root.list();
        if (entries == null) {
            return;
        }

        for (final String folderName : entries) {
            if (threadToCheck != null && threadToCheck.isInterrupted()) {
                logger.warn("cleanupLegacyBareManifestStagingFolders was cancelled");
                return;
            }
            // Only ten-character names can match. Avoid compiling the legacy regex for regular files.
            if (folderName.length() != 10) {
                continue;
            }
            final File entry = new File(root, folderName);
            if (!entry.isDirectory() || !isLegacyBareManifestStagingFolderName(folderName)) {
                continue;
            }
            if (protectedDests.contains(folderName)) {
                continue;
            }
            if (!looksLikeLeakedManifestStaging(entry)) {
                continue;
            }
            if (!isOldEnoughForLegacyManifestCleanup(entry)) {
                continue;
            }
            try {
                deleteManifestStagingTree(entry);
                logger.info("Deleted legacy bare manifest staging folder");
                logger.debug("Folder: " + folderName);
            } catch (IOException e) {
                logger.error("Failed to delete legacy bare manifest staging folder");
                logger.debug("Folder: " + folderName + ", Error: " + e.getMessage());
            }
        }
    }

    public void setPublicKey(String publicKey) {
        // Empty string means no encryption - proceed normally
        if (publicKey == null || publicKey.isEmpty()) {
            this.publicKey = "";
            this.cachedKeyId = "";
            this.cachedPublicKey = null;
            this.cachedPublicKeyPem = "";
            return;
        }

        // Non-empty: must be a valid RSA key or crash
        final PublicKey parsedKey;
        try {
            parsedKey = CryptoCipher.stringToPublicKey(publicKey);
        } catch (Exception e) {
            throw new RuntimeException(
                "Invalid public key in capacitor.config.json: failed to parse RSA key. Remove the key or provide a valid PEM-formatted RSA public key.",
                e
            );
        }

        this.publicKey = publicKey;
        this.cachedKeyId = CryptoCipher.calcKeyId(publicKey);
        this.cachedPublicKey = parsedKey;
        this.cachedPublicKeyPem = publicKey;
    }

    private PublicKey getOrParsePublicKey() throws Exception {
        final String keyPem = this.publicKey;
        if (keyPem == null || keyPem.isEmpty()) {
            return null;
        }
        PublicKey key = this.cachedPublicKey;
        if (key != null && keyPem.equals(this.cachedPublicKeyPem)) {
            return key;
        }
        key = CryptoCipher.stringToPublicKey(keyPem);
        this.cachedPublicKey = key;
        this.cachedPublicKeyPem = keyPem;
        return key;
    }

    private void requireSessionKeyForEncryptedUpdate(final String sessionKey) throws IOException {
        if (!this.publicKey.isEmpty() && !CryptoCipher.isValidSessionKey(sessionKey)) {
            logger.error("Public key present but no valid session key provided");
            this.sendStats("session_key_required");
            throw new IOException("Session key required when public key is present");
        }
    }

    private void requireBundleChecksum(final String checksum) throws IOException {
        if (checksum == null || checksum.isEmpty()) {
            logger.error("No checksum provided");
            this.sendStats("checksum_required");
            throw new IOException("Checksum required");
        }
    }

    static boolean isHttpsUrl(final String url) {
        if (url == null) {
            return false;
        }
        final String trimmed = url.trim();
        return trimmed.regionMatches(true, 0, "https://", 0, "https://".length());
    }

    static String httpsOnlyMessage(final String url) {
        return "httpsOnly is enabled and " + url + " is not https";
    }

    /** httpsOnly gate for the zip url and every manifest download_url, run before any network IO. */
    void requireHttpsUrls(final String url, final JSONArray manifest) throws IOException {
        if (!this.httpsOnly) {
            return;
        }
        if (manifest == null || manifest.length() == 0) {
            if (!isHttpsUrl(url)) {
                logger.error(httpsOnlyMessage(url));
                throw new IOException(httpsOnlyMessage(url));
            }
            return;
        }
        for (int i = 0; i < manifest.length(); i++) {
            final JSONObject entry = manifest.optJSONObject(i);
            final String downloadUrl = entry == null ? null : entry.optString("download_url", "");
            if (!isHttpsUrl(downloadUrl)) {
                logger.error(httpsOnlyMessage(downloadUrl));
                throw new IOException(httpsOnlyMessage(downloadUrl));
            }
        }
    }

    static String stripBuildMetadata(final String version) {
        if (version == null) {
            return null;
        }
        final int plus = version.indexOf('+');
        return plus >= 0 ? version.substring(0, plus) : version;
    }

    /** Compares major.minor.patch only (missing components count as 0); suffix and extra components are ignored. */
    static int compareCoreVersion(final Version left, final Version right) {
        for (int i = 0; i < 3; i++) {
            final long a = i < left.getSubversionNumbers().size() ? left.getSubversionNumbers().get(i) : 0L;
            final long b = i < right.getSubversionNumbers().size() ? right.getSubversionNumbers().get(i) : 0L;
            if (a != b) {
                return Long.compare(a, b);
            }
        }
        return 0;
    }

    /** Returns whether {@code c} is an ASCII decimal digit ({@code 0} through {@code 9}). */
    private static boolean isAsciiDigit(final char c) {
        return c >= '0' && c <= '9';
    }

    /**
     * Parses major, minor, patch as arbitrary-precision integers; returns null when the core is not numeric.
     * The first character after whitespace removal must be an ASCII digit. Each dot-separated component uses only its
     * leading run of ASCII {@code 0-9} digits (Unicode decimal digits elsewhere in the component are ignored).
     */
    static BigInteger[] parseCoreVersionComponents(final String version) {
        final String withoutBuild = stripBuildMetadata(version);
        if (withoutBuild == null) {
            return null;
        }
        // Drop leading, trailing, and delimiter whitespace, but end the numeric prefix when ASCII or Unicode whitespace separates digits.
        final String core = Version.stripWhitespaceWithoutJoiningDigits(withoutBuild);
        if (core.isEmpty() || !isAsciiDigit(core.charAt(0))) {
            return null;
        }
        // Cut the prerelease before splitting, so "1.2-rc.7" reads as 1.2.0, not 1.2.7.
        final String numeric = core.split("-", 2)[0];
        final String[] tokens = numeric.split("\\.");
        final BigInteger[] components = new BigInteger[3];
        for (int i = 0; i < 3; i++) {
            if (i < tokens.length) {
                final String token = tokens[i];
                int end = 0;
                while (end < token.length() && isAsciiDigit(token.charAt(end))) {
                    end++;
                }
                if (end == 0) {
                    components[i] = BigInteger.ZERO;
                } else {
                    try {
                        components[i] = new BigInteger(token.substring(0, end));
                    } catch (final NumberFormatException e) {
                        return null;
                    }
                }
            } else {
                components[i] = BigInteger.ZERO;
            }
        }
        return components;
    }

    /**
     * Compares major.minor.patch without {@link Long} limits. Returns {@code Integer.MIN_VALUE} when either
     * version core is not parseable.
     */
    static int compareCoreVersionStrings(final String left, final String right) {
        final BigInteger[] a = parseCoreVersionComponents(left);
        final BigInteger[] b = parseCoreVersionComponents(right);
        if (a == null || b == null) {
            return Integer.MIN_VALUE;
        }
        for (int i = 0; i < 3; i++) {
            final int cmp = a[i].compareTo(b[i]);
            if (cmp != 0) {
                return cmp;
            }
        }
        return 0;
    }

    private void logBuiltinMinimumParseSkipped(final String version) {
        logger.debug("builtinMinimum skipped: cannot parse bundle version '" + version + "' or native version '" + this.versionBuild + "'");
    }

    /** Pure version-floor predicate with no logging or stats side effects, for rollback eligibility checks. */
    boolean isVersionBelowBuiltin(final String version) {
        if (!this.builtinMinimum) {
            return false;
        }
        final int cmp = compareCoreVersionStrings(version, this.versionBuild);
        return cmp != Integer.MIN_VALUE && cmp < 0;
    }

    /**
     * builtinMinimum gate: a bundle may never roll the app below its native version. Skipped (debug log) when
     * either version string does not parse, so unversioned bundles keep working. Consecutive identical
     * rejections report one stat per updater instance; every attempt still validates and throws.
     */
    synchronized void requireVersionNotBelowBuiltin(final String version) throws IOException {
        if (!this.builtinMinimum) {
            this.lastVersionFloorRejection = null;
            return;
        }
        final int cmp = compareCoreVersionStrings(version, this.versionBuild);
        if (cmp == Integer.MIN_VALUE) {
            this.lastVersionFloorRejection = null;
            logBuiltinMinimumParseSkipped(version);
            return;
        }
        // Only major.minor.patch matter: prerelease suffixes and a fourth component are not a rollback.
        if (cmp < 0) {
            final String message = "Bundle version " + version + " is below native version " + this.versionBuild + " (builtinMinimum)";
            logger.error(message);
            // Latch only a stat that will be queued, so a rejection dropped by preview or a missing stats URL
            // is still reported once stats become available.
            if (!message.equals(this.lastVersionFloorRejection) && this.enqueueStats("version_below_native", version, "", null, null)) {
                this.lastVersionFloorRejection = message;
            }
            throw new IOException(message);
        }
        this.lastVersionFloorRejection = null;
    }

    /** Pre-network download gates shared by every entry point: httpsOnly and builtinMinimum. */
    void runPreDownloadSecurityGates(final String url, final String version, final JSONArray manifest) throws IOException {
        this.requireHttpsUrls(url, manifest);
        this.requireVersionNotBelowBuiltin(version);
    }

    static boolean containsPathTraversalSegment(final String relativePath) {
        for (final String segment : relativePath.split("/")) {
            if ("..".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    static File resolvePathInsideDirectory(final File baseDirectory, final String relativePath) throws IOException {
        return resolveInsideCanonicalBase(baseDirectory.getCanonicalFile(), relativePath);
    }

    static File resolveInsideFreshCanonicalBase(final File canonicalBase, final String relativePath) throws IOException {
        if (canonicalBase == null) {
            throw new IOException("Invalid base directory");
        }
        if (relativePath == null || relativePath.isEmpty()) {
            throw new IOException("Invalid empty path");
        }
        final int len = relativePath.length();
        if (relativePath.charAt(0) == '/' || (File.separatorChar != '/' && new File(relativePath).isAbsolute())) {
            throw new IOException("Absolute paths are not allowed");
        }
        final String basePath = canonicalBase.getPath();
        final String normalizedBasePath = basePath.endsWith(File.separator) ? basePath : basePath + File.separator;
        final StringBuilder normalized = new StringBuilder(normalizedBasePath.length() + len);
        normalized.append(normalizedBasePath);
        int segmentCount = 0;
        int start = 0;
        for (int i = 0; i <= len; i++) {
            final char c = i < len ? relativePath.charAt(i) : '/';
            if (c == '\\' || c == '\0') {
                throw new IOException("Invalid path separator");
            }
            if (c == '/') {
                final int segLen = i - start;
                if (segLen == 2 && relativePath.charAt(start) == '.' && relativePath.charAt(start + 1) == '.') {
                    throw new IOException("Path traversal segments are not allowed");
                }
                if (segLen > 0 && !(segLen == 1 && relativePath.charAt(start) == '.')) {
                    if (segmentCount > 0) {
                        normalized.append(File.separatorChar);
                    }
                    normalized.append(relativePath, start, i);
                    segmentCount++;
                }
                start = i + 1;
            }
        }
        if (segmentCount == 0) {
            throw new IOException("Path escapes base directory: " + relativePath);
        }
        final String targetPath = normalized.toString();
        if (!targetPath.startsWith(normalizedBasePath) || targetPath.length() <= normalizedBasePath.length()) {
            throw new IOException("Path escapes base directory: " + relativePath);
        }
        return new File(targetPath);
    }

    static File resolveInsideCanonicalBase(final File canonicalBase, final String relativePath) throws IOException {
        final File lexicalTarget = resolveInsideFreshCanonicalBase(canonicalBase, relativePath);
        final File canonicalTarget = lexicalTarget.getCanonicalFile();
        final String basePath = canonicalBase.getPath();
        final String targetPath = canonicalTarget.getPath();
        final String normalizedBasePath = basePath.endsWith(File.separator) ? basePath : basePath + File.separator;

        // Require a strict child of the base. Equality would accept "." and wipe/write the root.
        if (!targetPath.startsWith(normalizedBasePath)) {
            throw new IOException("Path escapes base directory: " + relativePath);
        }

        return canonicalTarget;
    }

    static File resolveBundleDirectory(final File documentsDir, final String bundleId) throws IOException {
        return resolvePathInsideDirectory(new File(documentsDir, bundleDirectory), bundleId);
    }

    public String getKeyId() {
        return this.cachedKeyId;
    }

    File resolveZipEntry(File root, String name, boolean canonicalRoot) throws IOException {
        return resolveZipEntry(root, name, canonicalRoot, false);
    }

    File resolveZipEntry(File root, String name, boolean canonicalRoot, boolean freshRoot) throws IOException {
        try {
            if (freshRoot && canonicalRoot) {
                return resolveInsideFreshCanonicalBase(root, name);
            }
            return canonicalRoot ? resolveInsideCanonicalBase(root, name) : resolvePathInsideDirectory(root, name);
        } catch (IOException error) {
            if (name != null && name.contains("\\")) {
                logger.error("Unzip failed: Windows path not supported");
                logger.debug("Invalid path: " + name);
                sendStats("windows_path_fail");
            } else {
                sendStats("canonical_path_fail");
            }
            throw error;
        }
    }

    void ensureZipDirectory(File directory) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) {
            sendStats("directory_path_fail");
            throw new FileNotFoundException("Failed to ensure directory: " + directory.getAbsolutePath());
        }
    }

    File unzip(final String id, final File zipFile, final String dest) throws IOException {
        return unzip(id, zipFile, dest, CryptoCipher.ioBufferBytes());
    }

    File unzip(final String id, final File zipFile, final String dest, final int bufferSize) throws IOException {
        return unzip(id, zipFile, dest, bufferSize, () -> false);
    }

    File unzip(String id, File zipFile, String dest, int bufferSize, java.util.function.BooleanSupplier stopped) throws IOException {
        if (stopped != null && stopped.getAsBoolean()) {
            throw new CancellationException();
        }
        long maxBytes = MAX_UNZIP_BYTES;
        if (this.documentsDir != null && this.documentsDir.exists()) {
            long usableSpace = this.documentsDir.getUsableSpace();
            final long zipLength = zipFile != null && zipFile.exists() ? zipFile.length() : 0L;
            final long lowSpaceThreshold = Math.max(DownloadService.MIN_ZIP_FREE_BYTES, zipLength > 0L ? zipLength * 4L : 0L);
            // Zero usable bytes must still drain: async trash may be about to release the needed blocks.
            if (usableSpace >= 0 && usableSpace < lowSpaceThreshold) {
                if (hasPendingBundleDeletions()) {
                    drainPendingBundleDeletions(DEFAULT_ASYNC_DELETE_DRAIN_TIMEOUT_MS, stopped);
                    if (stopped != null && stopped.getAsBoolean()) {
                        throw new CancellationException();
                    }
                }
                // Always re-sample on the low-space path: an unlink may have finished after the first reading.
                usableSpace = this.documentsDir.getUsableSpace();
            }
            if (usableSpace > 0) {
                maxBytes = Math.min(MAX_UNZIP_BYTES, usableSpace);
            }
        }
        final boolean capFromFreeSpace = maxBytes < MAX_UNZIP_BYTES && this.documentsDir != null;
        final java.util.concurrent.atomic.AtomicInteger progressFloor = new java.util.concurrent.atomic.AtomicInteger(75);
        try {
            // A free-space-capped size-limit failure may be retried, so it is not reported as unzip_fail yet.
            return unzip(id, zipFile, dest, bufferSize, maxBytes, MAX_UNZIP_ENTRIES, stopped, !capFromFreeSpace, progressFloor);
        } catch (IOException limitError) {
            if (!capFromFreeSpace || !isZipSizeLimitFailure(limitError)) {
                throw limitError;
            }
            // The compressed-size heuristic can skip the drain for highly compressible archives. Pending trash may
            // have been freed meanwhile (or still be pending): drain if needed, always re-sample, and retry once
            // when the free-space cap grew. The hard MAX_UNZIP_BYTES limit is unchanged.
            if (hasPendingBundleDeletions()) {
                drainPendingBundleDeletions(DEFAULT_ASYNC_DELETE_DRAIN_TIMEOUT_MS, stopped);
            }
            if (stopped != null && stopped.getAsBoolean()) {
                throw new CancellationException();
            }
            final long retryMaxBytes = Math.min(MAX_UNZIP_BYTES, this.documentsDir.getUsableSpace());
            // Free-space readings jitter by a few KB; only a real release of blocks justifies a second pass.
            if (retryMaxBytes - maxBytes < MIN_UNZIP_RETRY_GROWTH_BYTES) {
                this.sendStats("unzip_fail");
                throw limitError;
            }
            return unzip(id, zipFile, dest, bufferSize, retryMaxBytes, MAX_UNZIP_ENTRIES, stopped, true, progressFloor);
        }
    }

    /** Minimum free-space growth after a drain before a free-space-capped unzip is retried. */
    static final long MIN_UNZIP_RETRY_GROWTH_BYTES = 1024L * 1024L;

    static boolean isZipSizeLimitFailure(final Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof ZipSizeLimitException) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    File unzip(
        final String id,
        final File zipFile,
        final String dest,
        final int bufferSize,
        final long maxUnzipBytes,
        final int maxUnzipEntries
    ) throws IOException {
        return unzip(
            id,
            zipFile,
            dest,
            bufferSize,
            maxUnzipBytes,
            maxUnzipEntries,
            () -> false,
            true,
            new java.util.concurrent.atomic.AtomicInteger(75)
        );
    }

    private File unzip(
        String id,
        File zipFile,
        String dest,
        int bufferSize,
        long maxUnzipBytes,
        int maxUnzipEntries,
        java.util.function.BooleanSupplier stopped,
        boolean reportSizeLimitFailure,
        java.util.concurrent.atomic.AtomicInteger progressFloor
    ) throws IOException {
        final File targetDirectory = resolvePathInsideDirectory(this.documentsDir, dest);
        final boolean freshRoot = !java.nio.file.Files.exists(targetDirectory.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS);
        boolean succeeded = false;
        try {
            final int startPercent = progressFloor.get();
            if (startPercent <= 75) {
                this.notifyDownload(id, 75);
            }
            if (
                ParallelZip.extract(
                    this,
                    zipFile,
                    targetDirectory,
                    bufferSize,
                    maxUnzipBytes,
                    maxUnzipEntries,
                    stopped,
                    new java.util.function.IntConsumer() {
                        int completed;
                        int previous = progressFloor.get();

                        @Override
                        public synchronized void accept(int total) {
                            int percent = calcTotalPercent((++completed * 100) / total, 75, 90);
                            if (percent > previous) {
                                previous = percent;
                                progressFloor.set(percent);
                                notifyDownload(id, percent);
                            }
                        }
                    }
                )
            ) {
                succeeded = true;
                return targetDirectory;
            }
            try (
                final BufferedInputStream bis = new BufferedInputStream(new FileInputStream(zipFile), bufferSize);
                final ZipInputStream zis = new ZipInputStream(bis)
            ) {
                int count;
                final byte[] buffer = new byte[bufferSize];
                final long lengthTotal = zipFile.length();
                long lengthRead = 0;
                long totalUncompressedBytes = 0;
                int entryCount = 0;
                int lastNotifiedPercent = progressFloor.get();

                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (stopped.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                    entryCount++;
                    if (maxUnzipEntries > 0 && entryCount > maxUnzipEntries) {
                        throw new IOException("Zip archive exceeds maximum entry count (" + maxUnzipEntries + ")");
                    }
                    final File file = resolveZipEntry(targetDirectory, entry.getName(), true, freshRoot);
                    final File dir = entry.isDirectory() ? file : file.getParentFile();
                    assert dir != null;
                    ensureZipDirectory(dir);

                    if (entry.isDirectory()) {
                        while ((count = zis.read(buffer)) != -1) {
                            if (stopped.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                            totalUncompressedBytes += count;
                            if (maxUnzipBytes > 0 && totalUncompressedBytes > maxUnzipBytes) {
                                throw new ZipSizeLimitException(maxUnzipBytes);
                            }
                        }
                        continue;
                    }

                    try (final FileOutputStream outputStream = new FileOutputStream(file)) {
                        while ((count = zis.read(buffer)) != -1) {
                            if (stopped.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                            totalUncompressedBytes += count;
                            if (maxUnzipBytes > 0 && totalUncompressedBytes > maxUnzipBytes) {
                                throw new ZipSizeLimitException(maxUnzipBytes);
                            }
                            outputStream.write(buffer, 0, count);
                        }
                    }

                    final long compressedSize = entry.getCompressedSize();
                    if (compressedSize > 0) {
                        lengthRead += compressedSize;
                    }
                    if (lengthTotal > 0) {
                        final int rawPercent = Math.max(0, Math.min(100, (int) ((lengthRead * 100L) / lengthTotal)));
                        final int percent = this.calcTotalPercent(rawPercent, 75, 90);
                        if (percent > lastNotifiedPercent) {
                            lastNotifiedPercent = percent;
                            progressFloor.set(percent);
                            this.notifyDownload(id, percent);
                        }
                    }
                }
            }
            succeeded = true;
            return targetDirectory;
        } catch (IOException e) {
            if (reportSizeLimitFailure || !isZipSizeLimitFailure(e)) {
                this.sendStats("unzip_fail");
            }
            throw new IOException("Failed to unzip: " + zipFile.getPath() + ": " + e.getMessage(), e);
        } finally {
            if (!succeeded) {
                safeDelete(targetDirectory);
            }
        }
    }

    private void flattenAssets(final File sourceFile, final File destinationFile) throws IOException {
        if (!sourceFile.exists()) {
            throw new FileNotFoundException("Source file not found: " + sourceFile.getPath());
        }
        assertPathInsideBundleRoot(destinationFile);
        Objects.requireNonNull(destinationFile.getParentFile()).mkdirs();
        final File root = selectBundleRoot(sourceFile);
        if (!root.renameTo(destinationFile)) {
            throw new IOException("Failed to move bundle contents: " + root.getPath() + " -> " + destinationFile.getPath());
        }
        sourceFile.delete();
    }

    private File selectBundleRoot(final File sourceFile) throws IOException {
        // Only a single non-index entry can be unwrapped. Close the stream before moving it.
        String first = null;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(sourceFile.toPath())) {
            for (final Path entry : entries) {
                final String name = entry.getFileName().toString();
                if (!this.filter.accept(sourceFile, name)) {
                    continue;
                }
                if (first != null || "index.html".equals(name)) {
                    return sourceFile;
                }
                first = name;
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        if (first == null) {
            throw new IOException("Source file was not a directory or was empty: " + sourceFile.getPath());
        }
        return new File(sourceFile, first);
    }

    private void cacheBundleFilesAsync(final String id) {
        io.execute(() -> cacheBundleFiles(id));
    }

    void cacheBundleFiles(final String id) {
        if (this.context() == null) {
            logger.debug("Skip delta cache population: no context");
            return;
        }

        final File bundleDir;
        try {
            bundleDir = this.getBundleDirectory(id);
        } catch (IOException e) {
            logger.debug("Skip delta cache population: invalid bundle id");
            return;
        }
        if (!bundleDir.exists()) {
            logger.debug("Skip delta cache population: bundle dir missing");
            return;
        }

        final File cacheDir = new File(this.context().getCacheDir(), "capgo_downloads");
        if (cacheDir.exists() && !cacheDir.isDirectory()) {
            logger.debug("Skip delta cache population: cache dir is not a directory");
            return;
        }
        if (!cacheDir.exists() && !cacheDir.mkdirs()) {
            logger.debug("Skip delta cache population: failed to create cache dir");
            return;
        }

        final File builtinFolder = new File(this.context().getFilesDir(), "public");

        final List<File> files = new ArrayList<>();
        collectFiles(bundleDir, files);
        final int bundlePrefixLength = bundleDir.getAbsolutePath().length() + 1;
        for (File file : files) {
            final String checksum = CryptoCipher.calcChecksum(file);
            if (checksum.isEmpty()) {
                continue;
            }

            // Builtin is already a permanent reuse source (see isManifestEntryAvailableLocally),
            // so there's no need to also duplicate a byte-identical file into the delta cache.
            final String relativePath = file.getAbsolutePath().substring(bundlePrefixLength);
            final File builtinFile = new File(builtinFolder, relativePath);
            if (verifyChecksum(builtinFile, checksum)) {
                continue;
            }

            final String cacheName = checksum + "_" + file.getName();
            final File cacheFile = new File(cacheDir, cacheName);
            if (cacheFile.exists()) {
                continue;
            }
            try {
                DownloadService.linkOrCopyImmutableFile(file, cacheFile);
            } catch (IOException e) {
                logger.debug("Delta cache copy failed: " + file.getPath());
            }
        }
    }

    private void collectFiles(final File dir, final List<File> files) {
        final File[] entries = dir.listFiles();
        if (entries == null) {
            return;
        }
        for (File entry : entries) {
            if (!this.filter.accept(dir, entry.getName())) {
                continue;
            }
            if (entry.isDirectory()) {
                collectFiles(entry, files);
            } else if (entry.isFile()) {
                files.add(entry);
            }
        }
    }

    private void copyFile(final File source, final File dest) throws IOException {
        try (final FileInputStream input = new FileInputStream(source); final FileOutputStream output = new FileOutputStream(dest)) {
            final byte[] buffer = new byte[CryptoCipher.copyBufferBytes()];
            int length;
            while ((length = input.read(buffer)) != -1) {
                output.write(buffer, 0, length);
            }
        }
    }

    static final int MISSING_FILES_PARALLEL_THRESHOLD = 64;
    private static final int MISSING_FILES_MAX_WORKERS = 4;
    private static final AtomicInteger MISSING_FILES_THREAD_SEQ = new AtomicInteger(1);
    private static final ExecutorService MISSING_FILES_EXECUTOR = createMissingFilesExecutor();

    private static ExecutorService createMissingFilesExecutor() {
        final int workers = missingFilesWorkerCount();
        final ThreadPoolExecutor executor = new ThreadPoolExecutor(
            workers,
            workers,
            30L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            (runnable) -> {
                final Thread thread = new Thread(runnable, "capgo-missing-files-" + MISSING_FILES_THREAD_SEQ.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            }
        );
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    static int missingFilesWorkerCount() {
        return Math.max(1, Math.min(MISSING_FILES_MAX_WORKERS, Runtime.getRuntime().availableProcessors()));
    }

    private boolean verifyChecksum(final File file, final String expectedHash) {
        if (expectedHash == null || expectedHash.isEmpty() || file == null || !file.exists()) {
            return false;
        }
        final String actualHash = CryptoCipher.calcChecksum(file);
        return expectedHash.equalsIgnoreCase(actualHash);
    }

    private static final int FILE_KIND_MISSING = 0;
    private static final int FILE_KIND_REGULAR = 1;
    private static final int FILE_KIND_SYMLINK = 2;
    private static final int FILE_KIND_OTHER = 3;
    private static final File INVALID_CANONICAL_DIR = new File("");

    private static int inspectFileNoFollow(final File file, final long maxBytes) {
        // Fast negative check via File.isFile(): avoids Path allocation and NoSuchFileException stack traces on misses.
        if (!file.isFile()) {
            return FILE_KIND_MISSING;
        }
        try {
            final BasicFileAttributes attrs = Files.readAttributes(file.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink()) {
                return FILE_KIND_SYMLINK;
            }
            if (attrs.isRegularFile()) {
                return attrs.size() <= maxBytes ? FILE_KIND_REGULAR : FILE_KIND_OTHER;
            }
            return FILE_KIND_OTHER;
        } catch (IOException | SecurityException missing) {
            return FILE_KIND_MISSING;
        }
    }

    /**
     * Lexically normalizes a manifest relative path (after optional {@code .br} stripping), rejecting empty,
     * backslash, NUL, absolute, and {@code ..} traversal paths without invoking filesystem {@code realpath}.
     */
    static String normalizeManifestRelativePath(final String relativePath) {
        if (relativePath == null || relativePath.isEmpty()) {
            return null;
        }
        if (relativePath.indexOf('\\') >= 0 || relativePath.indexOf('\0') >= 0 || relativePath.charAt(0) == '/') {
            return null;
        }
        final int len = relativePath.length();
        StringBuilder normalized = null;
        int segmentStart = 0;
        for (int i = 0; i <= len; i++) {
            if (i < len && relativePath.charAt(i) != '/') {
                continue;
            }
            final int segLen = i - segmentStart;
            if (segLen == 2 && relativePath.charAt(segmentStart) == '.' && relativePath.charAt(segmentStart + 1) == '.') {
                return null;
            }
            if (segLen == 0 || (segLen == 1 && relativePath.charAt(segmentStart) == '.')) {
                if (normalized == null) {
                    normalized = new StringBuilder(len);
                    if (segmentStart > 0) {
                        // Copy already-validated prefix before the skipped empty/dot segment.
                        normalized.append(relativePath, 0, segmentStart - 1);
                    }
                }
            } else if (normalized != null) {
                if (normalized.length() > 0) {
                    normalized.append('/');
                }
                normalized.append(relativePath, segmentStart, i);
            }
            segmentStart = i + 1;
        }
        if (normalized == null) {
            return relativePath;
        }
        return normalized.length() == 0 ? null : normalized.toString();
    }

    private static boolean containsDotPathSegment(final String relativePath) {
        final int len = relativePath.length();
        int segmentStart = 0;
        for (int i = 0; i <= len; i++) {
            if (i < len && relativePath.charAt(i) != '/') {
                continue;
            }
            if (i - segmentStart == 1 && relativePath.charAt(segmentStart) == '.') {
                return true;
            }
            segmentStart = i + 1;
        }
        return false;
    }

    private static final class ManifestLookupContext {

        final Context context;
        final AssetManager assets;
        final File cacheFolder;
        /** Snapshot of filenames in {@code cacheFolder}; {@code null} only if directory listing failed (fall back to stat). */
        final Set<String> cacheEntries;
        final File canonicalPublicDir;
        final String normalizedPublicRoot;
        final File canonicalCurrentBundle;
        final String normalizedCurrentRoot;
        private Map<String, File> publicParentCache;
        private Map<String, Boolean> currentParentCache;
        private MessageDigest sha256;
        private byte[] hashBuffer;

        ManifestLookupContext(final Context context, final File currentBundle) {
            this.context = context;
            this.assets = context != null ? context.getAssets() : null;
            this.cacheFolder = context != null ? new File(context.getCacheDir(), "capgo_downloads") : null;
            this.cacheEntries = snapshotDirectoryEntries(this.cacheFolder);

            File resolvedPublic = null;
            if (context != null) {
                final File publicDir = new File(context.getFilesDir(), "public");
                if (publicDir.isDirectory()) {
                    try {
                        resolvedPublic = publicDir.getCanonicalFile();
                    } catch (IOException ignored) {
                        resolvedPublic = null;
                    }
                }
            }
            this.canonicalPublicDir = resolvedPublic;
            this.normalizedPublicRoot = resolvedPublic != null ? withTrailingSeparator(resolvedPublic.getPath()) : null;

            File resolvedCurrent = null;
            if (currentBundle != null && currentBundle.isDirectory()) {
                try {
                    resolvedCurrent = currentBundle.getCanonicalFile();
                } catch (IOException ignored) {
                    resolvedCurrent = null;
                }
            }
            this.canonicalCurrentBundle = resolvedCurrent;
            this.normalizedCurrentRoot = resolvedCurrent != null ? withTrailingSeparator(resolvedCurrent.getPath()) : null;
        }

        // Share the directory snapshot, but keep mutable parent caches and hashing state worker-local.
        ManifestLookupContext(final ManifestLookupContext source) {
            this.context = source.context;
            this.assets = source.assets;
            this.cacheFolder = source.cacheFolder;
            this.cacheEntries = source.cacheEntries;
            this.canonicalPublicDir = source.canonicalPublicDir;
            this.normalizedPublicRoot = source.normalizedPublicRoot;
            this.canonicalCurrentBundle = source.canonicalCurrentBundle;
            this.normalizedCurrentRoot = source.normalizedCurrentRoot;
        }

        private static String withTrailingSeparator(final String path) {
            return path.endsWith(File.separator) ? path : path + File.separator;
        }

        private static Set<String> snapshotDirectoryEntries(final File dir) {
            if (dir == null || !dir.isDirectory()) {
                return Collections.emptySet();
            }
            final String[] listed = dir.list();
            if (listed == null) {
                // Existing directory could not be listed (e.g. execute-only permissions): fall back to direct stat.
                return null;
            }
            if (listed.length == 0) {
                return Collections.emptySet();
            }
            final HashSet<String> entries = new HashSet<>((int) (listed.length / 0.75f) + 1);
            Collections.addAll(entries, listed);
            return entries;
        }

        boolean isCacheFileReusable(final String candidateName, final String expectedHash) {
            if (this.cacheFolder == null) {
                return false;
            }
            if (this.cacheEntries != null && !this.cacheEntries.contains(candidateName)) {
                return false;
            }
            return isReusableCacheFile(new File(this.cacheFolder, candidateName), expectedHash);
        }

        boolean verifyStreamChecksum(final InputStream input, final String expectedHash) {
            if (!CryptoCipher.isSha256Hex(expectedHash) || Thread.currentThread().isInterrupted()) {
                return false;
            }
            try {
                if (this.sha256 == null) {
                    this.sha256 = MessageDigest.getInstance("SHA-256");
                }
                if (this.hashBuffer == null) {
                    this.hashBuffer = new byte[CryptoCipher.checksumBufferBytes()];
                }
                this.sha256.reset();
                int read;
                while ((read = input.read(this.hashBuffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) {
                        return false;
                    }
                    this.sha256.update(this.hashBuffer, 0, read);
                }
                if (Thread.currentThread().isInterrupted()) {
                    return false;
                }
                return expectedHash.equalsIgnoreCase(CryptoCipher.digestToHex(this.sha256));
            } catch (IOException | NoSuchAlgorithmException ignored) {
                return false;
            }
        }

        boolean verifyFileChecksum(final File file, final String expectedHash) {
            if (file == null || !CryptoCipher.isSha256Hex(expectedHash) || Thread.currentThread().isInterrupted()) {
                return false;
            }
            try (FileInputStream fis = new FileInputStream(file)) {
                return verifyStreamChecksum(fis, expectedHash);
            } catch (IOException ignored) {
                return false;
            }
        }

        boolean builtinAssetMatchesFast(final String normalizedRelPath, final String expectedHash) {
            if (this.assets == null || normalizedRelPath == null || expectedHash == null || expectedHash.isEmpty()) {
                return false;
            }
            final String assetPath = "public/" + normalizedRelPath;
            final Boolean verdict = DownloadService.builtinHashVerdict(this.assets, assetPath, expectedHash);
            if (Boolean.FALSE.equals(verdict)) {
                return false;
            }
            try (InputStream in = this.assets.open(assetPath)) {
                if (verdict != null) {
                    return verdict;
                }
                return verifyStreamChecksum(in, expectedHash);
            } catch (IOException ignored) {
                return false;
            }
        }

        File resolvePublicFileFast(final String normalizedRelPath) {
            if (this.canonicalPublicDir == null || normalizedRelPath == null) {
                return null;
            }
            final File candidate = new File(this.canonicalPublicDir, normalizedRelPath);
            final int kind = inspectFileNoFollow(candidate, Long.MAX_VALUE);
            if (kind == FILE_KIND_MISSING || kind == FILE_KIND_OTHER) {
                return null;
            }
            if (kind == FILE_KIND_SYMLINK) {
                try {
                    final File resolved = resolveInsideCanonicalBase(this.canonicalPublicDir, normalizedRelPath);
                    return resolved.isFile() ? resolved : null;
                } catch (IOException ignored) {
                    return null;
                }
            }
            final int lastSlash = normalizedRelPath.lastIndexOf('/');
            if (lastSlash < 0) {
                return candidate;
            }
            final String parentRel = normalizedRelPath.substring(0, lastSlash);
            final File canonicalParent = resolveVerifiedPublicParent(parentRel);
            if (canonicalParent == INVALID_CANONICAL_DIR) {
                return null;
            }
            return candidate;
        }

        private File resolveVerifiedPublicParent(final String parentRel) {
            if (this.publicParentCache == null) {
                this.publicParentCache = new HashMap<>();
            }
            final File cached = this.publicParentCache.get(parentRel);
            if (cached != null) {
                return cached;
            }
            File resolved = INVALID_CANONICAL_DIR;
            try {
                final File canonicalParent = new File(this.canonicalPublicDir, parentRel).getCanonicalFile();
                if (canonicalParent.equals(this.canonicalPublicDir) || canonicalParent.getPath().startsWith(this.normalizedPublicRoot)) {
                    resolved = canonicalParent;
                }
            } catch (IOException ignored) {
                resolved = INVALID_CANONICAL_DIR;
            }
            this.publicParentCache.put(parentRel, resolved);
            return resolved;
        }

        File resolveCurrentBundleFileFast(final String normalizedRelPath, final boolean hasDotSegment) {
            if (this.canonicalCurrentBundle == null || normalizedRelPath == null || hasDotSegment) {
                return null;
            }
            final File candidate = new File(this.canonicalCurrentBundle, normalizedRelPath);
            // Current bundle never follows symlinks (neither leaf nor parent directories).
            if (inspectFileNoFollow(candidate, DownloadService.MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES) != FILE_KIND_REGULAR) {
                return null;
            }
            final int lastSlash = normalizedRelPath.lastIndexOf('/');
            if (lastSlash < 0) {
                return candidate;
            }
            final String parentRel = normalizedRelPath.substring(0, lastSlash);
            return isVerifiedCurrentParent(parentRel) ? candidate : null;
        }

        private boolean isVerifiedCurrentParent(final String parentRel) {
            if (this.currentParentCache == null) {
                this.currentParentCache = new HashMap<>();
            }
            final Boolean cached = this.currentParentCache.get(parentRel);
            if (cached != null) {
                return cached;
            }
            boolean safe = false;
            try {
                final File parentDir = new File(this.canonicalCurrentBundle, parentRel);
                final File canonicalParent = parentDir.getCanonicalFile();
                safe = canonicalParent.equals(parentDir) && canonicalParent.getPath().startsWith(this.normalizedCurrentRoot);
            } catch (IOException ignored) {
                safe = false;
            }
            this.currentParentCache.put(parentRel, safe);
            return safe;
        }
    }

    private boolean isManifestEntryAvailableLocally(final JSONObject entry, final String fileHash, final ManifestLookupContext lookup) {
        final String fileName = entry.optString("file_name", "");
        if (fileName.isEmpty() || fileHash == null || fileHash.isEmpty() || lookup.context == null) {
            return false;
        }

        final boolean isBrotli = fileName.endsWith(".br");
        final String fileNameWithoutPath = new File(fileName).getName();
        final String cacheBaseName = isBrotli ? fileNameWithoutPath.substring(0, fileNameWithoutPath.length() - 3) : fileNameWithoutPath;
        if (fileHash.length() == 64 && isSafeCacheHash(fileHash)) {
            // Cache files are named `{hash}_{filename}` and were checksum-verified
            // when written. Re-hashing every hit re-reads the whole bundle and
            // OOMs/janks low-RAM devices during getMissing / delta apply.
            if (lookup.isCacheFileReusable(fileHash + "_" + cacheBaseName, fileHash)) {
                return true;
            }
            if (isBrotli && lookup.isCacheFileReusable(fileHash + "_" + fileNameWithoutPath, fileHash)) {
                return true;
            }
        }

        final String strippedName = isBrotli ? fileName.substring(0, fileName.length() - 3) : fileName;
        final String normalizedRelPath = normalizeManifestRelativePath(strippedName);
        if (normalizedRelPath == null) {
            return false;
        }

        if (lookup.builtinAssetMatchesFast(normalizedRelPath, fileHash)) {
            return true;
        }

        if (lookup.canonicalPublicDir != null) {
            final File builtinFile = lookup.resolvePublicFileFast(normalizedRelPath);
            if (lookup.verifyFileChecksum(builtinFile, fileHash)) {
                return true;
            }
        }

        // Same last local source as the download itself, so the reported size matches what is transferred.
        if (lookup.canonicalCurrentBundle != null) {
            final File currentFile = lookup.resolveCurrentBundleFileFast(normalizedRelPath, containsDotPathSegment(strippedName));
            return lookup.verifyFileChecksum(currentFile, fileHash);
        }
        return false;
    }

    static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    static boolean isSafeCacheHash(final String hash) {
        if (hash == null) {
            return false;
        }
        final int len = hash.length();
        if (len != 64 && len != 8) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            final char c = hash.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return true;
    }

    // SHA-256 hash-named cache files were verified when written. Existence is
    // enough for non-empty files; empty files are reused only for the empty SHA-256.
    // CRC32 (8 hex) is too collision-prone to trust without a re-read.
    static boolean isReusableCacheFile(final File file, final String expectedHash) {
        if (file == null || !isSafeCacheHash(expectedHash) || expectedHash.length() != 64) {
            return false;
        }
        long length;
        try {
            final android.system.StructStat stat = android.system.Os.stat(file.getPath());
            if (!android.system.OsConstants.S_ISREG(stat.st_mode)) {
                return false;
            }
            length = stat.st_size;
        } catch (android.system.ErrnoException missing) {
            return false;
        } catch (Throwable unavailable) {
            if (!file.isFile()) {
                return false;
            }
            length = file.length();
        }
        if (length > DownloadService.MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES) {
            return false;
        }
        if (length > 0) {
            return true;
        }
        return length == 0 && EMPTY_SHA256.equalsIgnoreCase(expectedHash);
    }

    public JSONArray getMissingBundleFiles(final JSONArray manifest, final String sessionKey) throws JSONException {
        final int count = manifest.length();
        final JSONArray missing = new JSONArray();
        if (count == 0) {
            return missing;
        }
        final JSONObject[] entries = new JSONObject[count];
        for (int i = 0; i < count; i++) {
            entries[i] = manifest.getJSONObject(i);
        }
        final Context ctx = this.context();
        if (ctx == null) {
            for (JSONObject entry : entries) {
                missing.put(entry);
            }
            return missing;
        }

        final File currentBundle =
            this.prefs != null ? DownloadService.resolveCurrentBundleRoot(this.documentsDir, this.getCurrentBundlePath()) : null;
        final boolean hasPublicKey = this.publicKey != null && !this.publicKey.isEmpty();
        PublicKey parsedPublicKey = null;
        CryptoCipher.BatchChecksumResult[] decryptedChecksums = null;
        if (hasPublicKey) {
            if (!CryptoCipher.isValidSessionKey(sessionKey)) {
                for (JSONObject entry : entries) {
                    missing.put(entry);
                }
                return missing;
            }
            try {
                parsedPublicKey = this.getOrParsePublicKey();
            } catch (Exception e) {
                logger.error("Checksum decryption failed while checking missing manifest files");
                logger.debug("Error: " + e.getMessage());
            }
            if (parsedPublicKey == null) {
                for (JSONObject entry : entries) {
                    missing.put(entry);
                }
                return missing;
            }
            final String[] rawHashes = new String[count];
            for (int i = 0; i < count; i++) {
                rawHashes[i] = entries[i].optString("file_hash", "");
            }
            decryptedChecksums = CryptoCipher.decryptBundleChecksumsBatch(rawHashes, parsedPublicKey);
        }
        final String[] fileHashes = new String[count];
        for (int i = 0; i < count; i++) {
            if (decryptedChecksums == null) {
                fileHashes[i] = entries[i].optString("file_hash", "");
                continue;
            }
            final CryptoCipher.BatchChecksumResult batchResult = decryptedChecksums[i];
            if (batchResult == null) {
                fileHashes[i] = "";
            } else if (batchResult.error != null) {
                logger.error("Checksum decryption failed while checking missing manifest files");
                logger.debug("File: " + entries[i].optString("file_name", "unknown") + ", Error: " + batchResult.error.getMessage());
                fileHashes[i] = "";
            } else {
                fileHashes[i] = batchResult.checksum.plain;
            }
        }

        final boolean[] available = new boolean[count];
        final int workerCount = count >= MISSING_FILES_PARALLEL_THRESHOLD ? missingFilesWorkerCount() : 1;
        final AtomicBoolean cancelled = workerCount > 1 ? new AtomicBoolean(Thread.currentThread().isInterrupted()) : null;
        final ManifestLookupContext lookup = new ManifestLookupContext(ctx, currentBundle);
        if (workerCount <= 1) {
            for (int i = 0; i < count; i++) {
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                available[i] = isManifestEntryAvailableLocally(entries[i], fileHashes[i], lookup);
            }
        } else {
            final AtomicInteger nextIndex = new AtomicInteger(0);
            final Runnable workerTask = () -> {
                final ManifestLookupContext workerLookup = new ManifestLookupContext(lookup);
                while (!cancelled.get() && !Thread.currentThread().isInterrupted()) {
                    final int idx = nextIndex.getAndIncrement();
                    if (idx >= count) {
                        break;
                    }
                    available[idx] = isManifestEntryAvailableLocally(entries[idx], fileHashes[idx], workerLookup);
                }
            };

            final List<Future<?>> futures = new ArrayList<>(workerCount - 1);
            if (!cancelled.get()) {
                for (int w = 1; w < workerCount; w++) {
                    futures.add(MISSING_FILES_EXECUTOR.submit(workerTask));
                }
                // Caller thread participates so concurrent calls cannot deadlock if the pool is saturated.
                workerTask.run();
            }

            boolean interrupted = Thread.currentThread().isInterrupted();
            if (interrupted) {
                cancelled.set(true);
            }
            for (Future<?> future : futures) {
                if (cancelled.get()) {
                    future.cancel(true);
                }
                try {
                    future.get();
                } catch (InterruptedException e) {
                    interrupted = true;
                    cancelled.set(true);
                    future.cancel(true);
                } catch (CancellationException ignored) {
                    // Cancelled due to caller interruption.
                } catch (ExecutionException e) {
                    cancelled.set(true);
                    logger.debug("Parallel missing-file check worker failed: " + e.getMessage());
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        for (int i = 0; i < count; i++) {
            if (!available[i]) {
                missing.put(entries[i]);
            }
        }
        return missing;
    }

    public JSONObject missingBundleFilesResult(final JSONArray manifest, final String sessionKey) throws JSONException {
        final JSONArray missing = getMissingBundleFiles(manifest, sessionKey);
        final JSONObject ret = new JSONObject();
        ret.put("missing", missing);
        ret.put("total", manifest.length());
        ret.put("missingCount", missing.length());
        ret.put("reusableCount", manifest.length() - missing.length());
        return ret;
    }

    private String manifestSizeUrl(final String updateUrl) {
        HttpUrl parsed = HttpUrl.parse(updateUrl);
        if (parsed == null) {
            return updateUrl;
        }
        return parsed.newBuilder().addPathSegment("manifest_size").query(null).build().toString();
    }

    private static JSONObject copyManifestEntry(final JSONObject source) throws JSONException {
        final JSONObject copy = new JSONObject();
        final Iterator<String> keys = source.keys();
        while (keys.hasNext()) {
            final String key = keys.next();
            final Object value = source.get(key);
            if (!(value instanceof String) && value != JSONObject.NULL) {
                // Preserve deep copies and JSON number normalization for nonstandard entries.
                return new JSONObject(source.toString());
            }
            copy.put(key, value);
        }
        return copy;
    }

    private JSONObject unavailableBundleSizeResult(final JSONArray manifest, final String error) throws JSONException {
        final JSONObject ret = new JSONObject();
        final JSONArray files = new JSONArray();
        for (int i = 0; i < manifest.length(); i++) {
            final JSONObject entry = copyManifestEntry(manifest.getJSONObject(i));
            entry.put("error", error);
            files.put(entry);
        }
        ret.put("totalSize", 0);
        ret.put("knownFiles", 0);
        ret.put("unknownFiles", manifest.length());
        ret.put("files", files);
        return ret;
    }

    public JSONObject getBundleDownloadSize(final String updateUrl, final String version, final JSONArray manifest) throws JSONException {
        if (manifest.length() == 0) {
            final JSONObject ret = new JSONObject();
            ret.put("totalSize", 0);
            ret.put("knownFiles", 0);
            ret.put("unknownFiles", 0);
            ret.put("files", new JSONArray());
            return ret;
        }

        final JSONObject json = this.createInfoObject();
        json.put("version", version != null ? version : "");
        json.put("manifest", manifest);

        final String sizeUrl = manifestSizeUrl(updateUrl);
        final HttpUrl parsedSizeUrl = sizeUrl == null ? null : HttpUrl.parse(sizeUrl);
        if (parsedSizeUrl == null) {
            logger.error("Invalid manifest size URL");
            return unavailableBundleSizeResult(manifest, "invalid_url");
        }

        Request request = new Request.Builder()
            .url(parsedSizeUrl)
            .post(RequestBody.create(json.toString(), MediaType.get("application/json; charset=utf-8")))
            .build();

        try (Response response = DownloadService.sharedClient.newCall(request).execute()) {
            final ResponseBody responseBody = response.body();
            final String responseData = responseBody != null ? responseBody.string() : "";
            if (!response.isSuccessful() || responseData.isEmpty()) {
                return unavailableBundleSizeResult(manifest, "response_error");
            }
            return new JSONObject(responseData);
        } catch (IOException e) {
            logger.error("Error getting bundle download size");
            logger.debug("Error: " + e.getMessage());
            return unavailableBundleSizeResult(manifest, "response_error");
        }
    }

    private void notifyLaunchDownloadReady(
        final boolean awaitedByCaller,
        final boolean success,
        final boolean directInstall,
        final boolean previewSession,
        final boolean setNext,
        final BundleInfo bundle,
        final BackgroundDownloadContext downloadContext
    ) {
        if (!shouldNotifyLaunchDownloadReady(awaitedByCaller, success, directInstall, previewSession)) {
            return;
        }
        final BundleInfo readyBundle = bundle != null ? bundle : this.getCurrentBundle();
        this.backgroundDownloadSettled(readyBundle, launchDownloadReadyStatus(success, setNext), downloadContext);
    }

    // Created on first use: plain JVM unit tests construct CapgoUpdater without a main Looper.
    private Handler mainHandler() {
        Handler handler = this.mainHandler;
        if (handler == null) {
            handler = new Handler(Looper.getMainLooper());
            this.mainHandler = handler;
        }
        return handler;
    }

    private DownloadFinalization registerDownloadFinalization(final String id, final boolean headless) {
        final File bundle;
        try {
            bundle = this.getBundleDirectory(id);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid download bundle id", e);
        }
        deleteLock.lock();
        try {
            final DownloadFinalization finalization = new DownloadFinalization(bundle, headless, downloadTerminalDecisions.get(id));
            final BundleInfo info = this.getBundleInfo(id);
            if (prefs != null) finalization.manifestGeneration = prefs.getLong(RESET_GENERATION, 0);
            if (finalization.terminalDecision instanceof ManualDecision manual) manual.generation = finalization.manifestGeneration;
            finalization.cancelled =
                activeBundleDeletes.contains(bundle) || !this.hasStoredBundleInfo(id) || info.isDeleting() || info.isDeleted();
            if (!finalization.cancelled) {
                synchronized (nextBundleLock) {
                    downloadFinalizations.computeIfAbsent(bundle, (unused) -> new HashSet<>()).add(finalization);
                }
            }
            return finalization;
        } finally {
            deleteLock.unlock();
        }
    }

    private static void retireDownloadFinalization(final DownloadFinalization finalization) {
        deleteLock.lock();
        try {
            synchronized (nextBundleLock) {
                final Set<DownloadFinalization> pending = downloadFinalizations.get(finalization.bundle);
                if (pending != null) {
                    pending.remove(finalization);
                    if (pending.isEmpty()) {
                        downloadFinalizations.remove(finalization.bundle);
                    }
                }
            }
            finalization.running = null;
            finalization.finished.countDown();
        } finally {
            deleteLock.unlock();
        }
    }

    boolean admitBuiltinInstall(final java.util.function.BooleanSupplier admitInstall) {
        final File bundles;
        try {
            bundles = this.documentsDir == null ? null : new File(this.documentsDir, bundleDirectory).getCanonicalFile();
        } catch (IOException e) {
            logger.error("Cannot resolve builtin install storage");
            return false;
        }
        deleteLock.lock();
        try {
            synchronized (nextBundleLock) {
                if (!admitInstall.getAsBoolean()) {
                    return false;
                }
                for (final Map.Entry<File, Set<DownloadFinalization>> entry : downloadFinalizations.entrySet()) {
                    if (entry.getKey().getParentFile().equals(bundles)) {
                        for (final DownloadFinalization finalization : entry.getValue()) {
                            if (finalization.headless) {
                                finalization.automaticInstallAllowed = false;
                            }
                        }
                    }
                }
                return true;
            }
        } finally {
            deleteLock.unlock();
        }
    }

    private void completeContextlessDownload(final DownloadFinalization finalization, final Runnable completion) {
        if (finalization == null || !finalization.headless) {
            completion.run();
            return;
        }
        // Serialize queue publication and headless installation with builtin admission across instances.
        deleteLock.lock();
        try {
            if (!finalization.cancelled && finalization.automaticInstallAllowed) {
                completion.run();
            }
        } finally {
            deleteLock.unlock();
        }
    }

    private void dispatchDownloadFinalization(
        final DownloadFinalization finalization,
        final Runnable retireManifest,
        final Runnable completion,
        final Runnable cancelled
    ) {
        io.execute(() -> {
            final boolean admitted;
            deleteLock.lock();
            try {
                admitted = !finalization.cancelled;
                if (admitted) {
                    finalization.running = Thread.currentThread();
                }
            } finally {
                deleteLock.unlock();
            }
            boolean threw = false;
            try {
                // Retire the exact request even when shutdown won before I/O started.
                retireManifest.run();
                if (admitted) {
                    completion.run();
                }
            } catch (Throwable t) {
                threw = true;
                if (logger != null) {
                    logger.error("Unexpected error during download finalization: " + t.getMessage());
                }
            } finally {
                retireDownloadFinalization(finalization);
                if (finalization.cancelled || threw) {
                    try {
                        cancelled.run();
                    } catch (Throwable t) {
                        if (logger != null) {
                            logger.error("Unexpected error settling cancelled/failed download finalization: " + t.getMessage());
                        }
                    }
                }
            }
        });
    }

    private void settleCancelledDownload(
        final String id,
        final String version,
        final BackgroundDownloadContext downloadContext,
        final CompletableFuture<BundleInfo> future,
        final boolean launchReleased
    ) {
        if (future != null) {
            this.downloadFutures.remove(id, future);
            future.cancel(true);
        }
        this.completeBackgroundDownload(version, downloadContext, () -> {
            if (!launchReleased) {
                this.notifyLaunchDownloadReady(future != null, false, false, false, false, null, downloadContext);
            }
        });
    }

    private void cleanupIncompleteDownload(final String id, final String dest, final boolean manifest) {
        this.cleanupManifestStagingAfterDownloadFailed(id, dest, manifest);
        if (!manifest && this.documentsDir != null) {
            if (dest != null && !dest.isEmpty()) {
                try {
                    final File archive = resolvePathInsideDirectory(this.documentsDir, dest);
                    if (archive.isFile()) {
                        safeDelete(archive);
                    }
                } catch (IOException e) {
                    logger.warn("Ignoring invalid incomplete download destination");
                }
            }
            if (id != null && !id.isEmpty() && !this.isBundleWorkUnfinished(id)) {
                try {
                    final File tempFile = resolvePathInsideDirectory(this.documentsDir, "temp_" + id + ".tmp");
                    if (tempFile.isFile()) {
                        safeDelete(tempFile);
                    }
                } catch (IOException ignored) {}
                try {
                    final File infoFile = resolvePathInsideDirectory(this.documentsDir, "update_" + id + ".dat");
                    if (infoFile.isFile()) {
                        safeDelete(infoFile);
                    }
                } catch (IOException ignored) {}
            }
        }
    }

    @SuppressWarnings("unchecked")
    private DownloadFinalization observeWorkProgress(Context context, String id, String observedVersion, boolean setNext) {
        return this.observeWorkProgress(context, id, observedVersion, setNext, null);
    }

    @SuppressWarnings("unchecked")
    private DownloadFinalization observeWorkProgress(
        Context context,
        String id,
        String observedVersion,
        boolean setNext,
        BackgroundDownloadContext downloadContext
    ) {
        var work = new DownloadWorkerManager.ObservedWork(WorkManager.getInstance(context.getApplicationContext()), id, observedVersion);
        var finalization = prepareDownloadObserver(context, id, observedVersion, setNext, downloadContext, new Object(), null);
        finalization.observe.accept(work);
        return finalization;
    }

    @SuppressWarnings("unchecked")
    private DownloadFinalization prepareDownloadObserver(
        Context context,
        String id,
        String observedVersion,
        boolean setNext,
        BackgroundDownloadContext downloadContext,
        Object registration,
        String attemptDest
    ) {
        // A manual waiter can exit before WorkManager settles; its origin must survive the future entry.
        final CompletableFuture<BundleInfo> observerWaiter = downloadFutures.get(id);
        final boolean awaitedByCaller = observerWaiter != null;
        final AtomicBoolean terminalHandled = new AtomicBoolean(false);
        final AtomicBoolean launchReleasedWhileRetrying = new AtomicBoolean(false);
        final WorkManager manager = WorkManager.getInstance(context.getApplicationContext());
        final AtomicReference<DownloadWorkerManager.ObservedWork> selected = new AtomicReference<>();
        // Prepare LiveData synchronously so registration errors still reject the
        // start. Only subscribe to the queue chosen after cancellation settles.
        String currentName = DownloadWorkerManager.ObservedWork.name(id, observedVersion);
        var current = manager.getWorkInfosForUniqueWorkLiveData(currentName);
        var legacy =
            id.contains("_") || observedVersion.contains("_")
                ? manager.getWorkInfosForUniqueWorkLiveData(DownloadWorkerManager.legacyDownloadName(id, observedVersion))
                : current;
        final AtomicReference<LiveData<List<WorkInfo>>> source = new AtomicReference<>();
        final DownloadFinalization finalization = this.registerDownloadFinalization(
            id,
            setNext && downloadContext == null && !awaitedByCaller
        );
        final AtomicBoolean completionReported = new AtomicBoolean(false);
        final Runnable cancelled = () -> {
            if (completionReported.compareAndSet(false, true)) {
                this.settleCancelledDownload(id, observedVersion, downloadContext, observerWaiter, launchReleasedWhileRetrying.get());
            }
        };
        // observeForever, not observe(activity): a stopped Activity pauses LiveData, so a download
        // that completes while the app is in the background would only be finished once the user
        // opens the app again. The observer removes itself on a terminal state or on shutdown().
        final Observer<List<WorkInfo>>[] observerRef = new Observer[1];
        final AtomicBoolean observerRemoved = new AtomicBoolean(false);
        final Runnable[] teardownRef = new Runnable[1];
        final Runnable removeObserver = () -> {
            if (!observerRemoved.compareAndSet(false, true)) {
                return;
            }
            if (teardownRef[0] != null) {
                activeObserverTeardowns.remove(teardownRef[0]);
            }
            mainHandler().post(() -> {
                if (observerRef[0] != null) {
                    source.get().removeObserver(observerRef[0]);
                }
            });
        };
        finalization.detachObserver = removeObserver;
        finalization.cancelBeforeObservation = (dest, isManifest) -> {
            if (!terminalHandled.compareAndSet(false, true)) return;
            removeObserver.run();
            observedDownloadVersions.remove(registration);
            retireDownloadFinalization(finalization);
            try {
                if (isManifest) {
                    settleCancelledManifest(id, dest, observedVersion);
                } else {
                    deleteLock.lock();
                    try {
                        String key = id + ZIP_DEST_SUFFIX;
                        if (!dest.equals(prefs.getString(key, null)) || hasPendingDownloadFinalizationForBundleId(id)) return;
                        markDownloadErrorUnlessDeleted(id, observedVersion);
                        prefs.edit().remove(key).apply();
                    } finally {
                        deleteLock.unlock();
                    }
                    retireChargedRetryAttempt(observedVersion, id, false);
                }
            } finally {
                cancelled.run();
            }
        };
        final AtomicReference<String> liveCancellationDest = new AtomicReference<>();
        teardownRef[0] = () -> {
            if (terminalHandled.get()) return;
            final String dest = prefs == null ? null : prefs.getString(id + MANIFEST_DEST_SUFFIX, null);
            final DataManager data = DataManager.getInstance();
            final java.util.UUID request;
            final boolean staleManifest;
            java.util.UUID liveOnly = null;
            deleteLock.lock();
            try {
                synchronized (data) {
                    // Once the worker has handed off success, leave the observer in
                    // place to consume the pending WorkManager notification exactly once.
                    var work = selected.get();
                    java.util.UUID pinned = work == null ? null : work.pinnedId();
                    if (data.retainManifestObserver(id, observedVersion, pinned)) return;
                    boolean manifest = isManifestStagingFolderName(dest);
                    if (manifest) liveOnly = data.liveOnlyRequest(id, observedVersion, pinned);
                    if (liveOnly != null) {
                        // Shutdown owns cleanup only if publication has not already been claimed.
                        synchronized (terminalHandled) {
                            if (terminalHandled.get()) {
                                liveOnly = null;
                                return;
                            }
                            liveCancellationDest.set(dest);
                        }
                        return;
                    }
                    if (!terminalHandled.compareAndSet(false, true)) return;
                    staleManifest = manifest && pinned != null && !data.hasManifestRequest(id, pinned);
                    request = manifest ? data.detachManifestObserver(id, observedVersion, pinned) : null;
                }
                finalization.cancelled = true;
                if (finalization.running == null) retireDownloadFinalization(finalization);
            } finally {
                deleteLock.unlock();
                if (liveOnly != null) {
                    // Keep both the bytes and observer until a terminal LiveData notification.
                    try {
                        manager.cancelWorkById(liveOnly);
                    } catch (RuntimeException failure) {
                        logger.warn("Could not cancel live manifest. Keeping its observer.");
                    }
                }
            }
            removeObserver.run();
            observedDownloadVersions.remove(registration);
            if (staleManifest) {
                // The old UUID has already retired. The work name may now belong to a replacement.
                cancelled.run();
                return;
            }
            if (request != null) {
                try {
                    DownloadWorkerManager.cancelDetachedManifest(context, id, request, () ->
                        settleCancelledManifest(id, dest, observedVersion)
                    );
                } catch (RuntimeException failure) {
                    logger.warn("Could not cancel detached manifest. Leaving it available for recovery.");
                } finally {
                    cancelled.run();
                }
                return;
            }
            // Cancel the in-flight WorkManager attempt and mark it recoverable/interrupted so no download
            // can finish without a finalization owner after shutdown() detaches this observer.
            // WorkManager may reject cancellation. Its success listener owns payload retirement.
            try {
                DownloadWorkerManager.cancelBundleDownload(context, id, observedVersion);
            } catch (Exception ignored) {
                // Best-effort cancellation during updater shutdown.
            }
            try {
                CapgoUpdater.this.markDownloadErrorUnlessDeleted(id, observedVersion);
            } catch (Exception ignored) {
                // Best-effort error marking during updater shutdown.
            }
            try {
                CapgoUpdater.this.retireChargedRetryAttempt(observedVersion, id, false);
            } catch (Exception ignored) {
                // Best-effort retry retirement during updater shutdown.
            }
            try {
                CapgoUpdater.this.cleanupManifestStagingAfterDownloadCancelled(id);
            } catch (Exception ignored) {
                // Best-effort manifest staging cleanup during updater shutdown.
            }
            cancelled.run();
        };
        activeObserverTeardowns.add(teardownRef[0]);
        // A rejected enqueue has no WorkInfo. Share the observer's terminal gate
        // and failure handling so shutdown, cancellation and rejection settle once.
        finalization.failDownload = (failedData, failedWork) -> {
            boolean enqueueRejected = failedWork == null;
            // A failed worker already claimed terminal delivery in the observer.
            if (enqueueRejected) {
                if (!terminalHandled.compareAndSet(false, true)) return;
                removeObserver.run();
                observedDownloadVersions.remove(registration);
            }

            String error = failedData.getString(DownloadService.ERROR);
            logger.error("Download failed");
            logger.debug("Error: " + error + ", State: " + WorkInfo.State.FAILED);
            // WorkManager can fail before the worker starts and return Data.EMPTY.
            final String outputVersion = failedData.getString(DownloadService.VERSION);
            final String failedVersion = outputVersion == null || outputVersion.isEmpty() ? observedVersion : outputVersion;
            final String failedDest = failedData.getString(DownloadService.FILEDEST);
            final boolean failedManifest = failedData.getBoolean(DownloadService.IS_MANIFEST, false);
            final boolean failedIncompleteDrain = failedData.getBoolean(DownloadService.INCOMPLETE_DRAIN, false);
            // A confirmed pre-request refusal never transferred: refund that attempt's retry charge once.
            CapgoUpdater.this.retireChargedRetryAttempt(
                observedVersion,
                id,
                failedData.getBoolean(DownloadService.PRE_REQUEST_REFUSAL, false)
            );

            dispatchDownloadFinalization(
                finalization,
                () -> {
                    if (!enqueueRejected) DataManager.getInstance().retireObservedManifest(id, observedVersion, failedWork.getId());
                },
                () -> {
                    final AtomicBoolean failureReported = new AtomicBoolean(false);
                    try {
                        if (enqueueRejected && !failedManifest) {
                            // No worker was created, so no archive can arrive after this rejection.
                            String key = id + ZIP_DEST_SUFFIX;
                            if (prefs != null && failedDest != null && failedDest.equals(prefs.getString(key, null))) prefs
                                .edit()
                                .remove(key)
                                .apply();
                        } else if (!failedIncompleteDrain) {
                            CapgoUpdater.this.cleanupManifestStagingAfterDownloadFailed(id, failedDest, failedManifest);
                        } else {
                            logger.warn("Deferring failed manifest staging cleanup until next sweep because worker drain did not finish");
                        }
                        BundleInfo failedBundle = new BundleInfo(
                            id,
                            failedVersion,
                            BundleStatus.ERROR,
                            new Date(System.currentTimeMillis()),
                            ""
                        );
                        deleteLock.lock();
                        try {
                            CapgoUpdater.this.markInterruptedDownloadBundle(id);
                            saveBundleInfo(id, failedBundle);
                        } finally {
                            deleteLock.unlock();
                        }
                        Map<String, Object> ret = new HashMap<>();
                        ret.put("version", failedVersion);
                        if ("low_mem_fail".equals(error)) {
                            sendStats("low_mem_fail", failedVersion);
                        }
                        ret.put("error", error != null ? error : "download_fail");
                        if (finalization.claimFailureReport()) {
                            if ("insufficient_disk_space".equals(error)) {
                                sendStats("insufficient_disk_space", failedVersion);
                            } else {
                                sendStats("download_fail", failedVersion);
                            }
                            notifyListeners("downloadFailed", ret);
                            failureReported.set(true);
                        }

                        // Complete the future with error status
                        if (observerWaiter != null && downloadFutures.remove(id, observerWaiter)) {
                            observerWaiter.complete(failedBundle);
                        }
                        if (completionReported.compareAndSet(false, true)) {
                            completeBackgroundDownload(observedVersion, downloadContext, () -> {
                                if (!launchReleasedWhileRetrying.get()) {
                                    notifyLaunchDownloadReady(awaitedByCaller, false, false, false, false, null, downloadContext);
                                }
                            });
                        }
                    } catch (Throwable t) {
                        logger.error("Unexpected error finalizing failed download: " + t.getMessage());
                        try {
                            try {
                                CapgoUpdater.this.markDownloadErrorUnlessDeleted(id, failedVersion);
                            } catch (Exception ignored) {
                                // Best-effort error recording before settling waiters.
                            }
                            if (!failedIncompleteDrain) {
                                try {
                                    CapgoUpdater.this.clearManifestStagingDest(id);
                                } catch (Exception ignored) {
                                    // Best-effort staging metadata cleanup before settling waiters.
                                }
                            }
                            try {
                                CapgoUpdater.this.retireChargedRetryAttempt(observedVersion, id, false);
                            } catch (Exception ignored) {
                                // Best-effort retry retirement before settling waiters.
                            }
                        } finally {
                            if (observerWaiter != null && downloadFutures.remove(id, observerWaiter)) {
                                if (!failureReported.get()) {
                                    unreportedDownloadFailures.add(id);
                                }
                                observerWaiter.complete(
                                    new BundleInfo(id, failedVersion, BundleStatus.ERROR, new Date(System.currentTimeMillis()), "")
                                );
                            }
                            if (completionReported.compareAndSet(false, true)) {
                                completeBackgroundDownload(observedVersion, downloadContext, () -> {
                                    if (!launchReleasedWhileRetrying.get()) {
                                        notifyLaunchDownloadReady(awaitedByCaller, false, false, false, false, null, downloadContext);
                                    }
                                });
                            }
                        }
                    }
                },
                () -> {
                    try {
                        if (!failedIncompleteDrain) {
                            try {
                                cleanupIncompleteDownload(id, failedDest, failedManifest);
                            } catch (Exception ignored) {
                                // Best-effort cleanup before settling cancelled download.
                            }
                        }
                    } finally {
                        cancelled.run();
                    }
                }
            );
        };
        final Runnable attachObserver = () -> {
            var observed = selected.get();
            if (observerRemoved.get()) {
                return;
            }
            // Only the terminal observer reports the loss of an unconfirmed manual
            // transfer. A reset, deletion or newer attempt can already own this row.
            Runnable reportLostTransfer = () -> {
                if (
                    finalization.terminalDecision == null ||
                    finalization.terminalDecision.get() != DownloadTerminalDecision.MISSING_WORK ||
                    attemptDest == null ||
                    liveCancellationDest.get() != null
                ) return;
                boolean reportFailure;
                boolean manifest = isManifestStagingFolderName(attemptDest);
                deleteLock.lock();
                try {
                    if (prefs == null || hasPendingDownloadFinalizationForBundleId(id)) return;
                    // A terminal ZIP consumes its attempt even when reset or deletion suppresses reporting.
                    // The charge is keyed by attempt ID, so a different same-version retry keeps its charge.
                    if (!manifest) retireChargedRetryAttempt(observedVersion, id, false);
                    if (isBundleBeingDeleted(id) || !hasStoredBundleInfo(id) || getBundleInfo(id).isDeleting()) {
                        if (manifest && attemptDest.equals(prefs.getString(id + MANIFEST_DEST_SUFFIX, null))) {
                            this.commitPrefs(prefs.edit().remove(id + MANIFEST_DEST_SUFFIX));
                            retireChargedRetryAttempt(observedVersion, id, false);
                            deleteManifestStagingFolder(attemptDest);
                        }
                        return;
                    }
                    BundleInfo row = getBundleInfo(id);
                    String key = id + (manifest ? MANIFEST_DEST_SUFFIX : ZIP_DEST_SUFFIX);
                    if (
                        row.getStatus() != BundleStatus.DOWNLOADING ||
                        !observedVersion.equals(row.getVersionName()) ||
                        !attemptDest.equals(prefs.getString(key, null))
                    ) return;
                    // Reset suppresses notifications, but terminal work still owns its matching files and row.
                    reportFailure =
                        !finalization.cancelled &&
                        finalization.manifestGeneration == prefs.getLong(RESET_GENERATION, 0) &&
                        !prefs.getBoolean(INCOMPLETE_FAIL_REPORTED_PREFIX + id, false) &&
                        finalization.claimFailureReport();
                    markDownloadErrorUnlessDeleted(id, observedVersion);
                    SharedPreferences.Editor edit = prefs.edit();
                    if (reportFailure) edit.putBoolean(INCOMPLETE_FAIL_REPORTED_PREFIX + id, true);
                    if (manifest || removeAbandonedZip(id)) edit.remove(key);
                    this.commitPrefs(edit);
                    if (manifest) retireChargedRetryAttempt(observedVersion, id, false);
                } finally {
                    deleteLock.unlock();
                }
                if (manifest) deleteManifestStagingFolder(attemptDest);
                if (!reportFailure) return;
                Map<String, Object> event = new HashMap<>();
                event.put("version", observedVersion);
                event.put("error", "Download work ended without a result");
                sendStats("download_fail", observedVersion);
                notifyListeners("downloadFailed", event);
            };
            // Shutdown of a live-only request waits for terminal delivery.
            // If WorkManager prunes the row first, use the same destination
            // and successor guards as an explicit cancellation.
            java.util.function.BiConsumer<java.util.UUID, WorkInfo> retireTerminal = (requestId, terminal) ->
                io.execute(() -> {
                    try {
                        try {
                            DataManager data = DataManager.getInstance();
                            if (terminal == null && observed.provisional) data.discardKeepCandidate(id, requestId);
                            else data.retireObservedManifest(id, observedVersion, requestId);
                        } finally {
                            // Retire first so the successor check in reportLostTransfer cannot see this attempt.
                            retireDownloadFinalization(finalization);
                        }
                        String liveDest = liveCancellationDest.get();
                        if (liveDest != null) {
                            // Missing and cancelled work cannot prove that no bytes were requested.
                            boolean refused =
                                terminal != null &&
                                terminal.getState() == WorkInfo.State.FAILED &&
                                terminal.getOutputData().getBoolean(DownloadService.PRE_REQUEST_REFUSAL, false);
                            settleCancelledManifest(id, liveDest, observedVersion, refused);
                        } else reportLostTransfer.run();
                    } finally {
                        cancelled.run();
                    }
                });
            // A stale name query can end a manual wait, but only the exact UUID
            // may finish publication or prove that its payload can be retired.
            final AtomicBoolean exact = new AtomicBoolean();
            Runnable releaseMissing = new Runnable() {
                private boolean retried;

                @Override
                public void run() {
                    if (observerRemoved.get() || terminalHandled.get() || exact.get()) return;
                    if (observerWaiter != null) {
                        if (finalization.terminalDecision != null) {
                            finalization.terminalDecision.compareAndSet(
                                DownloadTerminalDecision.IN_PROGRESS,
                                DownloadTerminalDecision.MISSING_WORK
                            );
                        }
                        cancelled.run();
                    }
                    var queue = source.get();
                    try {
                        LiveData<List<WorkInfo>> pinned = androidx.lifecycle.Transformations.map(
                            manager.getWorkInfoByIdLiveData(observed.pinnedId()),
                            (row) -> row == null ? java.util.Collections.emptyList() : java.util.Collections.singletonList(row)
                        );
                        exact.set(true);
                        source.set(pinned);
                        pinned.observeForever(observerRef[0]);
                        queue.removeObserver(observerRef[0]);
                    } catch (RuntimeException unavailable) {
                        if (source.get() != queue) source.get().removeObserver(observerRef[0]);
                        source.set(queue);
                        exact.set(false);
                        logger.warn("Keeping queue observer because exact work observation is unavailable");
                        if (!retried) {
                            retried = true;
                            mainHandler().postDelayed(this, 1000);
                        }
                    }
                }
            };
            // Allow a transient empty emission to be superseded. Repeated empty
            // lists must not restart the deadline and strand the registration.
            final AtomicBoolean emptyPending = new AtomicBoolean();
            final Handler handler = mainHandler();
            Runnable releaseEmpty = () -> {
                if (emptyPending.compareAndSet(true, false)) releaseMissing.run();
            };
            observerRef[0] = (workInfos) -> {
                if (workInfos == null) return;

                WorkInfo workInfo = observed.select(workInfos);
                if (workInfo == null && exact.get()) {
                    if (!workInfos.isEmpty() || !terminalHandled.compareAndSet(false, true)) return;
                    removeObserver.run();
                    observedDownloadVersions.remove(registration);
                    retireTerminal.accept(observed.pinnedId(), null);
                    return;
                }
                if (workInfo == null && workInfos.isEmpty()) {
                    if ((observed.provisional || observed.confirmedActive) && emptyPending.compareAndSet(false, true)) {
                        if (!handler.postDelayed(releaseEmpty, 1000)) releaseEmpty.run();
                    }
                    return;
                }
                if (emptyPending.getAndSet(false)) handler.removeCallbacks(releaseEmpty);
                if (workInfo == null) {
                    if (observed.confirmedActive || observed.provisional) releaseMissing.run();
                    return;
                }
                WorkInfo.State state = workInfo.getState();
                if (state.isFinished()) {
                    // Serialize every terminal state with shutdown's cleanup-only claim.
                    synchronized (terminalHandled) {
                        if (!terminalHandled.compareAndSet(false, true)) return;
                    }
                    removeObserver.run();
                    observedDownloadVersions.remove(registration);
                    if (liveCancellationDest.get() != null) {
                        retireTerminal.accept(workInfo.getId(), workInfo);
                        return;
                    }
                }
                Data progress = workInfo.getProgress();

                switch (state) {
                    case ENQUEUED:
                        // A run attempt already happened, so WorkManager scheduled a retry (network lost midway,
                        // 5xx, ...). Retries back off without limit, so a direct install must not keep the launch
                        // (and its splashscreen) blocked until the network comes back.
                        if (
                            workInfo.getRunAttemptCount() > 0 &&
                            shouldReleaseLaunchWhileRetrying(
                                awaitedByCaller,
                                setNext,
                                downloadContext != null
                                    ? downloadContext.directUpdate
                                    : Boolean.TRUE.equals(CapgoUpdater.this.directUpdate),
                                CapgoUpdater.this.previewSession
                            ) &&
                            launchReleasedWhileRetrying.compareAndSet(false, true)
                        ) {
                            logger.warn("Direct update download is retrying, continuing launch on the current bundle");
                            // Same fallback as the autoSplashscreen timeout: a later success installs on next background.
                            if (downloadContext != null) {
                                downloadContext.deferredForRetry = true;
                            } else {
                                CapgoUpdater.this.directUpdate = false;
                            }
                            io.execute(() ->
                                backgroundDownloadSettled(getCurrentBundle(), launchDownloadReadyStatus(false, false), downloadContext)
                            );
                        }
                        break;
                    case RUNNING:
                        int percent = progress.getInt(DownloadService.PERCENT, 0);
                        notifyDownload(id, percent);
                        break;
                    case SUCCEEDED:
                        logger.info("Download succeeded: " + workInfo.getState());
                        Data outputData = workInfo.getOutputData();
                        String dest = outputData.getString(DownloadService.FILEDEST);
                        String version = outputData.getString(DownloadService.VERSION);
                        String sessionKey = outputData.getString(DownloadService.SESSIONKEY);
                        String checksum = outputData.getString(DownloadService.CHECKSUM);
                        String streamedSha256 = outputData.getString(DownloadService.STREAMED_SHA256);
                        boolean isManifest = outputData.getBoolean(DownloadService.IS_MANIFEST, false);

                        dispatchDownloadFinalization(
                            finalization,
                            () -> {
                                DataManager.getInstance().retireObservedManifest(id, observedVersion, workInfo.getId());
                            },
                            () -> {
                                final AtomicBoolean failureReported = new AtomicBoolean(false);
                                try {
                                    // Context-backed completions report readiness from their owning plugin attempt.
                                    final boolean directInstall =
                                        setNext &&
                                        (downloadContext != null || Boolean.TRUE.equals(CapgoUpdater.this.directUpdate)) &&
                                        !CapgoUpdater.this.previewSession;
                                    final boolean previewSession = CapgoUpdater.this.previewSession;
                                    boolean success = finishDownload(
                                        id,
                                        dest,
                                        version,
                                        sessionKey,
                                        checksum,
                                        setNext,
                                        isManifest,
                                        downloadContext,
                                        finalization,
                                        streamedSha256
                                    );
                                    if (finalization.cancelled) {
                                        return;
                                    }
                                    if (!success && finalization.isTimedOut()) {
                                        cleanupIncompleteDownload(id, dest, isManifest);
                                        CapgoUpdater.this.clearManifestStagingDest(id);
                                        CapgoUpdater.this.retireChargedRetryAttempt(version != null ? version : observedVersion, id, false);
                                        return;
                                    }
                                    BundleInfo resultBundle;
                                    if (!success) {
                                        // Reset refuses publication under deleteLock. Report it here after releasing
                                        // the lock and recording ERROR. Other installation errors report in finishDownload.
                                        failureReported.set(!finalization.supersededByReset);
                                        cleanupIncompleteDownload(id, dest, isManifest);
                                        logger.error("Finish download failed");
                                        logger.debug("Version: " + version);
                                        resultBundle = new BundleInfo(
                                            id,
                                            version,
                                            BundleStatus.ERROR,
                                            new Date(System.currentTimeMillis()),
                                            ""
                                        );
                                        markDownloadErrorUnlessDeleted(id, version, !finalization.isFinalized());
                                        if (finalization.supersededByReset && finalization.claimFailureReport()) {
                                            Map<String, Object> event = new HashMap<>();
                                            event.put("version", version);
                                            event.put("error", "Manifest superseded by reset");
                                            sendStats("download_fail", version);
                                            notifyListeners("downloadFailed", event);
                                            failureReported.set(true);
                                        }
                                        sendStats("finish_download_fail", version);
                                    } else {
                                        resultBundle = getBundleInfo(id);
                                    }

                                    CapgoUpdater.this.clearManifestStagingDest(id);
                                    CapgoUpdater.this.retireChargedRetryAttempt(version, id, false);

                                    // Complete the future if it exists. download() waits on it.
                                    // downloadBackground does not, so the launch check must emit appReady here.
                                    if (observerWaiter != null && downloadFutures.remove(id, observerWaiter)) {
                                        observerWaiter.complete(resultBundle);
                                    }
                                    final boolean installStarted = success && directInstall && !finalization.installDispatchFailed;
                                    final BundleInfo readyBundle =
                                        success && setNext && !finalization.installDispatchFailed ? resultBundle : null;
                                    if (completionReported.compareAndSet(false, true)) {
                                        completeBackgroundDownload(observedVersion, downloadContext, () -> {
                                            if (!launchReleasedWhileRetrying.get()) {
                                                notifyLaunchDownloadReady(
                                                    awaitedByCaller,
                                                    success && !finalization.installDispatchFailed,
                                                    installStarted,
                                                    previewSession,
                                                    setNext,
                                                    readyBundle,
                                                    downloadContext
                                                );
                                            }
                                        });
                                    }
                                } catch (Throwable t) {
                                    logger.error("Unexpected error finalizing succeeded download: " + t.getMessage());
                                    try {
                                        if (!finalization.isFinalized() && !finalization.isTimedOut()) {
                                            try {
                                                CapgoUpdater.this.markDownloadErrorUnlessDeleted(
                                                    id,
                                                    version != null ? version : observedVersion,
                                                    true
                                                );
                                            } catch (Exception ignored) {
                                                // Best-effort error recording before settling waiters.
                                            }
                                        }
                                        try {
                                            cleanupIncompleteDownload(id, dest, isManifest);
                                        } catch (Exception ignored) {
                                            // Best-effort cleanup before settling waiters.
                                        }
                                        try {
                                            CapgoUpdater.this.clearManifestStagingDest(id);
                                        } catch (Exception ignored) {
                                            // Best-effort staging metadata cleanup before settling waiters.
                                        }
                                        try {
                                            CapgoUpdater.this.retireChargedRetryAttempt(
                                                version != null ? version : observedVersion,
                                                id,
                                                false
                                            );
                                        } catch (Exception ignored) {
                                            // Best-effort retry retirement before settling waiters.
                                        }
                                    } finally {
                                        if (observerWaiter != null && downloadFutures.remove(id, observerWaiter)) {
                                            final BundleInfo committed = finalization.isFinalized()
                                                ? CapgoUpdater.this.readCommittedBundleInfo(id)
                                                : null;
                                            if (committed != null) {
                                                observerWaiter.complete(committed);
                                            } else {
                                                if (!failureReported.get()) {
                                                    unreportedDownloadFailures.add(id);
                                                }
                                                observerWaiter.complete(
                                                    new BundleInfo(
                                                        id,
                                                        version != null ? version : observedVersion,
                                                        BundleStatus.ERROR,
                                                        new Date(System.currentTimeMillis()),
                                                        ""
                                                    )
                                                );
                                            }
                                        }
                                        if (completionReported.compareAndSet(false, true)) {
                                            completeBackgroundDownload(observedVersion, downloadContext, () -> {
                                                if (!launchReleasedWhileRetrying.get()) {
                                                    notifyLaunchDownloadReady(
                                                        awaitedByCaller,
                                                        false,
                                                        false,
                                                        false,
                                                        false,
                                                        null,
                                                        downloadContext
                                                    );
                                                }
                                            });
                                        }
                                    }
                                }
                            },
                            () -> {
                                try {
                                    try {
                                        cleanupIncompleteDownload(id, dest, isManifest);
                                    } catch (Exception ignored) {
                                        // Best-effort cleanup before settling cancelled download.
                                    }
                                    try {
                                        CapgoUpdater.this.retireChargedRetryAttempt(observedVersion, id, false);
                                    } catch (Exception ignored) {
                                        // Best-effort retry retirement before settling cancelled download.
                                    }
                                } finally {
                                    cancelled.run();
                                }
                            }
                        );
                        break;
                    case FAILED:
                        finalization.failDownload.accept(workInfo.getOutputData(), workInfo);
                        break;
                    case CANCELLED:
                        boolean released =
                            finalization.terminalDecision != null &&
                            finalization.terminalDecision.get() == DownloadTerminalDecision.MISSING_WORK;
                        boolean releasedManifest = released && isManifestStagingFolderName(attemptDest);
                        retireDownloadFinalization(finalization);
                        io.execute(() -> {
                            DataManager.getInstance().retireObservedManifest(id, observedVersion, workInfo.getId());
                            if (released) {
                                try {
                                    reportLostTransfer.run();
                                } finally {
                                    if (releasedManifest) settleCancelledManifest(id, attemptDest, observedVersion);
                                }
                            } else this.cleanupManifestStagingAfterDownloadCancelled(id);
                        });
                        // Released waits settle their charge in reportLostTransfer.
                        if (!released) this.retireChargedRetryAttempt(observedVersion, id, false);
                        cancelled.run();
                        break;
                }
            };
            var workInfosLiveData = currentName.equals(observed.name) ? current : legacy;
            source.set(workInfosLiveData);
            workInfosLiveData.observeForever(observerRef[0]);
        };
        finalization.observe = (observed) -> {
            selected.set(observed);
            try {
                if (!mainHandler().post(attachObserver)) {
                    throw new IllegalStateException("Could not register download observer");
                }
            } catch (RuntimeException e) {
                logger.error("Could not register download observer: " + e.getMessage());
                io.execute(teardownRef[0]);
            }
        };
        return finalization;
    }

    private void download(
        final String id,
        final String url,
        final String dest,
        final String version,
        final String sessionKey,
        final String checksum,
        final JSONArray manifest,
        final boolean setNext,
        final BackgroundDownloadContext downloadContext
    ) {
        this.download(id, url, dest, version, sessionKey, checksum, manifest, setNext, downloadContext, previewSession);
    }

    private void download(
        final String id,
        final String url,
        final String dest,
        final String version,
        final String sessionKey,
        final String checksum,
        final JSONArray manifest,
        final boolean setNext,
        final BackgroundDownloadContext downloadContext,
        final boolean previewDownload
    ) {
        final Context context = this.context();
        if (context == null) {
            logger.error("No context, cannot observe work progress");
            return;
        }
        Object registration = new Object();
        observedDownloadVersions.put(registration, version);
        if (downloadContext != null) {
            this.backgroundDownloadContexts.put(version, downloadContext);
        }
        DownloadFinalization finalization = null;
        try {
            finalization = prepareDownloadObserver(context, id, version, setNext, downloadContext, registration, dest);

            if (manifest != null) DataManager.getInstance().setManifest(id, manifest);
            saveDownloadDestination(id, dest, manifest != null, finalization.manifestGeneration);

            final DownloadFinalization owner = finalization;
            DownloadWorkerManager.enqueueDownload(
                context,
                url,
                id,
                this.documentsDir.getAbsolutePath(),
                dest,
                version,
                sessionKey,
                checksum,
                this.publicKey,
                manifest != null,
                this.isEmulator(),
                this.appId,
                this.pluginVersion,
                this.isProd(),
                this.getInstallSource(),
                this.statsUrl,
                this.deviceID,
                this.versionBuild,
                this.versionCode,
                this.versionOs,
                this.customId,
                this.defaultChannel,
                previewDownload,
                owner.manifestGeneration,
                owner.observe,
                () -> owner.cancelBeforeObservation.accept(dest, manifest != null),
                (failure) -> {
                    DataManager.getInstance().discardStagedManifest(id, manifest);
                    owner.failDownload.accept(
                        new Data.Builder()
                            .putString(DownloadService.VERSION, version)
                            .putString(DownloadService.FILEDEST, dest)
                            .putString(DownloadService.ERROR, "enqueue_failed")
                            .putBoolean(DownloadService.IS_MANIFEST, manifest != null)
                            .putBoolean(DownloadService.PRE_REQUEST_REFUSAL, true)
                            .build(),
                        null
                    );
                },
                // Already includes this attempt when it is a charged retry.
                this.incompleteDownloadRetryCount(version) < MAX_INCOMPLETE_DOWNLOAD_RETRIES
            );
            if (finalization.cancelled) {
                DownloadWorkerManager.cancelBundleDownload(context, id, version);
            }
        } catch (final RuntimeException e) {
            DataManager.getInstance().discardStagedManifest(id, manifest);
            if (finalization != null) {
                finalization.detachObserver.run();
                deleteLock.lock();
                try {
                    finalization.cancelled = true;
                    if (finalization.running == null) {
                        retireDownloadFinalization(finalization);
                    }
                } finally {
                    deleteLock.unlock();
                }
            }
            observedDownloadVersions.remove(registration);
            // No worker will retire this staging record. Avoid a blocking commit on manual waiters.
            if (manifest != null) {
                final SharedPreferences.Editor cleanup = this.editPrefs();
                if (cleanup != null) cleanup.remove(id + MANIFEST_DEST_SUFFIX).apply();
            }
            // Manual callers already handle the error write within their deadline.
            if (!downloadFutures.containsKey(id)) this.markDownloadErrorUnlessDeleted(id, version);
            completeBackgroundDownload(version, downloadContext, () -> {});
            throw e;
        }
    }

    // Called with deleteLock held. A late worker must not settle a new, deleted or published attempt.
    private boolean matchesRecoveryRow(String id, String dest, String version) {
        return !DownloadWorkerManager.isCancelling(id) && matchesDownloadingRow(id, dest, version);
    }

    private boolean matchesDownloadingRow(String id, String dest, String version) {
        return matchesStagingRow(id, dest, version, BundleStatus.DOWNLOADING);
    }

    private boolean matchesStagingRow(String id, String dest, String version, BundleStatus status) {
        if (id == null || version == null || !isManifestStagingFolderName(dest)) return false;
        BundleInfo row = getBundleInfo(id);
        return (
            dest.equals(prefs.getString(id + MANIFEST_DEST_SUFFIX, null)) &&
            id.equals(row.getId()) &&
            version.equals(row.getVersionName()) &&
            row.getStatus() == status &&
            !id.equals(getCurrentBundleId()) &&
            !id.equals(prefs.getString(NEXT_VERSION, null)) &&
            !id.equals(prefs.getString(FALLBACK_VERSION, null)) &&
            !id.equals(prefs.getString(PREVIEW_FALLBACK_VERSION, null))
        );
    }

    static final String RESET_GENERATION = "capgo_manifest_reset_generation";
    static final String RESET_STAGING_PROCESS = "capgo_reset_staging_process";
    static final String PROCESS_ID = java.util.UUID.randomUUID().toString();

    // Public submissions and live workers must not see a failed staging
    // commit between its in-memory update and rollback.
    static long manifestGeneration(Context context) {
        deleteLock.lock();
        try {
            return context
                .getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(RESET_GENERATION, 0);
        } finally {
            deleteLock.unlock();
        }
    }

    String recoveryProcess;
    long recoveryGeneration;
    java.util.UUID recoveryRequestId;

    // A process exit can strand the staging generation before the second marker write.
    // Reject that process's work only. New requests after restart use a fresh process ID.
    private boolean interruptedResetOwnsRequest() {
        String staging = prefs.getString(RESET_STAGING_PROCESS, null);
        return staging != null && !PROCESS_ID.equals(staging) && staging.equals(recoveryProcess);
    }

    private void cleanupRecoveredManifest(String id) {
        // A cold worker has no local UUID map. Its own WorkInfo is still RUNNING.
        DataManager data = DataManager.getInstance();
        Runnable cleanup = data.captureIdleCleanup(context(), id);
        if (cleanup != null && !DownloadWorkerManager.isBundleWorkUnfinished(context(), id, recoveryRequestId)) {
            cleanup.run();
        }
    }

    // Only this WorkRequest can resume a rejected terminal write. SharedPreferences
    // may already expose ERROR in memory despite returning false from commit().
    boolean hasPendingFailureSettlement(String id, String dest) {
        return recoveryRequestId != null && (recoveryRequestId + ":" + dest).equals(prefs.getString(id + FAILURE_SETTLEMENT_SUFFIX, null));
    }

    // WorkManager also counts waits for an old executor and transfer retries.
    // Charge only exhausted ERROR transactions against the settlement budget.
    int failedSettlements;
    // Scoped to the cold worker's recoveryRequestId. Either a file summary JSON or a disk refusal.
    String recoveryFailureDetail;

    boolean failRecoveredManifest(String id, String dest, String version, boolean refund, boolean incompleteDrain) {
        retireChargedRetryAttempt(version, id, refund);
        deleteLock.lock();
        try {
            boolean retry = hasPendingFailureSettlement(id, dest);
            if (
                !matchesRecoveryRow(id, dest, version) &&
                !(retry && !DownloadWorkerManager.isCancelling(id) && matchesStagingRow(id, dest, version, BundleStatus.ERROR))
            ) return true;
            if (hasPendingDownloadFinalizationForBundleId(id)) return true;
            if (isBundleBeingDeleted(id)) return true;
            if (retry) recoveryFailureDetail = prefs.getString(id + FAILURE_DETAIL_SUFFIX, null);
            failedSettlements = retry ? prefs.getInt(id + FAILURE_COUNT_SUFFIX, 0) : 0;
            BundleInfo failed = new BundleInfo(id, version, BundleStatus.ERROR, new Date(), "");
            // Retry only the terminal transaction. A failed commit can already have
            // changed the in-memory preferences, so retain ownership under deleteLock.
            boolean committed = false;
            for (int attempt = 0; attempt < 3 && !committed; attempt++) {
                committed = saveBundleInfo(id, failed, null, true);
            }
            if (!committed) {
                failedSettlements++;
                if (recoveryRequestId != null) this.commitPrefs(
                    prefs
                        .edit()
                        .putString(id + FAILURE_SETTLEMENT_SUFFIX, recoveryRequestId + ":" + dest)
                        .putInt(id + FAILURE_COUNT_SUFFIX, failedSettlements)
                        .putString(id + FAILURE_DETAIL_SUFFIX, recoveryFailureDetail)
                );
                logger.error("Could not persist recovered manifest failure; retaining recovery inputs");
                return false;
            }
            if (!incompleteDrain) this.commitPrefs(prefs.edit().remove(id + MANIFEST_DEST_SUFFIX));
        } finally {
            deleteLock.unlock();
        }
        cleanupRecoveredManifest(id);
        return true;
    }

    private boolean hasRecoveredEntryPoint(String id) {
        File root = new File(documentsDir, bundleDirectory);
        File bundle = new File(root, id);
        return (
            id.matches("[A-Za-z0-9]{10}") &&
            !isSymbolicLinkEntry(root) &&
            !isSymbolicLinkEntry(bundle) &&
            isRegularFileEntry(new File(bundle, "index.html"))
        );
    }

    // WorkManager can replay a UUID after publication but before it persisted Result.success().
    // Acknowledge only that publication. Never move files or change the bundle status on replay.
    boolean acknowledgeManifestPublication(String id, String dest, String version, String receipt) {
        if (id == null || version == null || !isManifestStagingFolderName(dest)) return false;
        deleteLock.lock();
        try {
            if (!receipt.equals(prefs.getString(id + RECOVERY_RECEIPT_SUFFIX, null))) return false;
            BundleInfo row = getBundleInfo(id);
            if (
                !id.equals(row.getId()) ||
                !version.equals(row.getVersionName()) ||
                (row.getStatus() != BundleStatus.PENDING && row.getStatus() != BundleStatus.SUCCESS) ||
                !dest.equals(prefs.getString(id + MANIFEST_DEST_SUFFIX, dest)) ||
                !bundleExists(id) ||
                !hasRecoveredEntryPoint(id)
            ) return false;
            if (prefs.contains(id + MANIFEST_DEST_SUFFIX)) this.commitPrefs(prefs.edit().remove(id + MANIFEST_DEST_SUFFIX));
        } finally {
            deleteLock.unlock();
        }
        cleanupRecoveredManifest(id);
        retireChargedRetryAttempt(version, id, false);
        return true;
    }

    // A cold WorkManager retry has no surviving observer. Claim only its original row and
    // publish verified files as PENDING. A later eligible check owns any activation decision.
    void recoverManifestDownload(
        String id,
        String dest,
        String version,
        String sessionKey,
        String receipt,
        Runnable transfer,
        java.util.function.BooleanSupplier stopped
    ) throws IOException {
        final DownloadFinalization owner;
        deleteLock.lock();
        try {
            if (
                recoveryGeneration != prefs.getLong(RESET_GENERATION, 0) ||
                interruptedResetOwnsRequest() ||
                stopped.getAsBoolean() ||
                !matchesRecoveryRow(id, dest, version) ||
                hasPendingDownloadFinalizationForBundleId(id)
            ) {
                throw new IOException("Manifest attempt is no longer eligible");
            }
            owner = registerDownloadFinalization(id, false);
            if (owner.cancelled) throw new IOException("Manifest attempt cancelled");
            owner.recoveryReceipt = receipt;
            owner.recoveryStopped = stopped;
            owner.running = Thread.currentThread();
        } finally {
            deleteLock.unlock();
        }
        try {
            // Reconstruct from verified cache entries and private partials, never publish leftover staging files.
            File staging = new File(documentsDir, dest);
            if (staging.exists()) deleteManifestStagingTree(staging);
            // Activation may have won before the claim. Detach only our unpublished files
            // under the activation lock, then perform recursive cleanup outside it.
            deleteLock.lock();
            try {
                if (owner.cancelled || stopped.getAsBoolean() || !matchesRecoveryRow(id, dest, version)) {
                    throw new IOException("Manifest attempt is no longer eligible");
                }
                File root = new File(documentsDir, bundleDirectory);
                File unpublished = new File(root, id);
                if (!id.matches("[A-Za-z0-9]{10}") || isSymbolicLinkEntry(root) || isSymbolicLinkEntry(unpublished)) {
                    throw new IOException("Invalid recovery bundle path");
                }
                if (unpublished.exists()) Files.move(unpublished.toPath(), staging.toPath());
            } finally {
                deleteLock.unlock();
            }
            if (staging.exists()) deleteManifestStagingTree(staging);
            transfer.run();
            if (stopped.getAsBoolean() || owner.cancelled || !finishDownload(id, dest, version, sessionKey, "", false, true, null, owner)) {
                throw new IOException("Cannot publish recovered manifest");
            }
            this.commitPrefs(prefs.edit().remove(id + MANIFEST_DEST_SUFFIX));
            retireChargedRetryAttempt(version, id, false);
            cleanupRecoveredManifest(id);
        } finally {
            retireDownloadFinalization(owner);
        }
    }

    public Boolean finishDownload(
        String id,
        String dest,
        String version,
        String sessionKey,
        String checksumRes,
        Boolean setNext,
        Boolean isManifest
    ) {
        return this.finishDownload(id, dest, version, sessionKey, checksumRes, setNext, isManifest, null, null);
    }

    private Boolean finishDownload(
        String id,
        String dest,
        String version,
        String sessionKey,
        String checksumRes,
        Boolean setNext,
        Boolean isManifest,
        BackgroundDownloadContext downloadContext,
        DownloadFinalization finalization
    ) {
        return this.finishDownload(id, dest, version, sessionKey, checksumRes, setNext, isManifest, downloadContext, finalization, null);
    }

    private Boolean finishDownload(
        String id,
        String dest,
        String version,
        String sessionKey,
        String checksumRes,
        Boolean setNext,
        Boolean isManifest,
        BackgroundDownloadContext downloadContext,
        DownloadFinalization finalization,
        String streamedSha256
    ) {
        File downloaded = null;
        File extractedDir = null;
        String checksum = "";
        final String validStreamedSha256 = CryptoCipher.isSha256Hex(streamedSha256) ? streamedSha256 : null;

        try {
            this.requireSessionKeyForEncryptedUpdate(sessionKey);
            this.notifyDownload(id, 71);
            downloaded = resolvePathInsideDirectory(this.documentsDir, dest);

            if (!isManifest) {
                String expectedChecksum = Objects.requireNonNullElse(checksumRes, "");
                this.requireBundleChecksum(expectedChecksum);

                if (CryptoCipher.isValidSessionKey(sessionKey)) {
                    try {
                        final CryptoCipher.BundleChecksum signed = CryptoCipher.decryptBundleChecksum(checksumRes, publicKey);
                        CryptoCipher.DecryptionSession session = new CryptoCipher.DecryptionSession(publicKey, sessionKey);
                        if (session.isEncrypted()) {
                            java.security.MessageDigest plaintext = CryptoCipher.acquireSha256();
                            session.decryptFile(downloaded, downloaded, signed.ciphertext, false, null, plaintext, validStreamedSha256);
                            checksum = CryptoCipher.digestToHex(plaintext);
                        }
                        expectedChecksum = signed.plain;
                    } catch (final Exception decryptError) {
                        // Record the integrity failure before cleanup drops the row, so the next check charges a retry.
                        if (CryptoCipher.CIPHERTEXT_CHECKSUM_MISMATCH.equals(decryptError.getMessage())) {
                            this.sendStats("checksum_fail", version);
                        }
                        this.markIntegrityBlockedVersion(version);
                        throw decryptError;
                    }
                }
                if (checksum.isEmpty()) {
                    checksum = validStreamedSha256 != null ? validStreamedSha256 : CryptoCipher.calcChecksum(downloaded);
                }
                CryptoCipher.logChecksumInfo("Calculated checksum", checksum);
                CryptoCipher.logChecksumInfo("Expected checksum", expectedChecksum);
                if (!expectedChecksum.equalsIgnoreCase(checksum)) {
                    logger.error("Checksum mismatch");
                    logger.debug("Expected: " + expectedChecksum + ", Got: " + checksum);
                    this.sendStats("checksum_fail", version);
                    this.markIntegrityBlockedVersion(version);
                    throw new IOException("Checksum failed: " + id);
                }
            }
            // Remove the decryption for manifest downloads
        } catch (Exception | OutOfMemoryError e) {
            safeDelete(downloaded);
            if (finalization != null && finalization.isTimedOut()) {
                return false;
            }
            final Boolean res = this.delete(id);
            if (!res) {
                logger.info("Failed to cleanup after error");
                logger.debug("Version: " + version);
            }

            final Map<String, Object> ret = new HashMap<>();
            ret.put("version", version);

            CapgoUpdater.this.notifyListeners("downloadFailed", ret);
            CapgoUpdater.this.sendStats("download_fail");
            return false;
        }

        File bundleDir = null;
        boolean movedToBundleDir = false;
        final BundleInfo next;
        try {
            if (finalization != null && (finalization.cancelled || finalization.isTimedOut())) {
                safeDelete(downloaded);
                return false;
            }
            bundleDir = this.getBundleDirectory(id);
            if (!isManifest) {
                extractedDir = this.unzip(
                    id,
                    downloaded,
                    TEMP_UNZIP_PREFIX + this.randomString(),
                    CryptoCipher.ioBufferBytes(),
                    () -> finalization != null && (finalization.cancelled || finalization.isTimedOut())
                );
                if (finalization != null && (finalization.cancelled || finalization.isTimedOut())) {
                    safeDelete(extractedDir);
                    safeDelete(downloaded);
                    return false;
                }
                this.notifyDownload(id, 91);
                this.flattenAssets(extractedDir, bundleDir);
                movedToBundleDir = true;
                this.cacheBundleFilesAsync(id);
            } else {
                this.notifyDownload(id, 91);
                this.flattenAssets(downloaded, bundleDir);
                movedToBundleDir = true;
                downloaded.delete();
            }
            next = new BundleInfo(id, version, BundleStatus.PENDING, new Date(System.currentTimeMillis()), checksum);
            deleteLock.lock();
            try {
                if (finalization != null && isManifest && prefs != null) {
                    finalization.supersededByReset = finalization.manifestGeneration != prefs.getLong(RESET_GENERATION, 0);
                }
                if (
                    finalization != null &&
                    (finalization.cancelled ||
                        // A deferred timeout can retire the row while a cold transfer is running.
                        (finalization.recoveryStopped != null &&
                            (finalization.recoveryStopped.getAsBoolean() || !matchesDownloadingRow(id, dest, version))) ||
                        finalization.supersededByReset ||
                        !finalization.tryBeginPublishing())
                ) {
                    if (movedToBundleDir && !activeBundleDeletes.contains(bundleDir)) {
                        safeDelete(bundleDir);
                    }
                    safeDelete(extractedDir);
                    safeDelete(downloaded);
                    return false;
                }
                final BundleInfo storedInfo = this.hasStoredBundleInfo(id) ? this.getBundleInfo(id) : null;
                if (this.isBundleBeingDeleted(id) || (storedInfo != null && (storedInfo.isDeleting() || storedInfo.isDeleted()))) {
                    if (finalization != null) {
                        finalization.abortPublishing();
                    }
                    if (movedToBundleDir && !activeBundleDeletes.contains(bundleDir)) {
                        safeDelete(bundleDir);
                    }
                    safeDelete(extractedDir);
                    safeDelete(downloaded);
                    return false;
                }
                // Replace the bundle metadata in a single checked commit before claiming FINALIZED.
                final String receipt = finalization == null ? null : finalization.recoveryReceipt;
                // Check the final layout after flattening, before committing either PENDING or its receipt.
                if (receipt != null && !hasRecoveredEntryPoint(id)) {
                    finalization.abortPublishing();
                    throw new IOException("Recovered manifest has no regular root index.html");
                }
                final boolean saved = receipt == null ? this.saveBundleInfo(id, next) : this.saveBundleInfo(id, next, receipt, false);
                if (!saved) {
                    if (finalization != null) {
                        finalization.abortPublishing();
                    }
                    if (receipt != null) {
                        // Undo the in-memory PENDING write. The worker will use failRecoveredManifest
                        // after retiring this owner, with its checked ERROR + report transaction.
                        prefs
                            .edit()
                            .remove(id + RECOVERY_RECEIPT_SUFFIX)
                            .putString(id + INFO_SUFFIX, storedInfo.toString())
                            .putLong(id + DOWNLOAD_GENERATION_SUFFIX, recoveryGeneration)
                            .apply();
                        throw new IOException("Failed to persist recovered bundle metadata");
                    }
                    // AOSP SharedPreferencesImpl updates in-memory reads before commit() returns false;
                    // replace or clear the uncommitted PENDING row before deleting bundleDir so
                    // in-memory reads never observe PENDING without files.
                    if (storedInfo != null) {
                        this.markInterruptedDownloadBundle(id);
                        this.saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.ERROR, new Date(System.currentTimeMillis()), ""));
                    } else {
                        this.saveBundleInfo(id, null);
                    }
                    throw new IOException("Failed to persist bundle metadata: " + id);
                }
                if (finalization != null) {
                    synchronized (nextBundleLock) {
                        if (!finalization.tryMarkFinalized()) {
                            // The manual waiter timed out or was interrupted while commit() was in flight and already
                            // reported failure to the caller: roll back the committed PENDING metadata and files under
                            // deleteLock -> nextBundleLock so setNextBundle() can never observe or admit this bundle.
                            if (storedInfo != null) {
                                this.markInterruptedDownloadBundle(id);
                                this.saveBundleInfo(
                                    id,
                                    new BundleInfo(id, version, BundleStatus.ERROR, new Date(System.currentTimeMillis()), "")
                                );
                            } else {
                                this.saveBundleInfo(id, null);
                            }
                            if (movedToBundleDir && !activeBundleDeletes.contains(bundleDir)) {
                                safeDelete(bundleDir);
                            }
                            safeDelete(extractedDir);
                            safeDelete(downloaded);
                            return false;
                        }
                    }
                }
            } finally {
                deleteLock.unlock();
            }
        } catch (Exception | OutOfMemoryError e) {
            safeDelete(extractedDir);
            safeDelete(downloaded);
            if (movedToBundleDir && bundleDir != null) {
                deleteLock.lock();
                try {
                    if (!activeBundleDeletes.contains(bundleDir)) {
                        safeDelete(bundleDir);
                    }
                } finally {
                    deleteLock.unlock();
                }
            }
            if (finalization != null && (finalization.cancelled || finalization.isTimedOut())) {
                return false;
            }
            logger.error("Failed to finish download: " + e.getMessage());
            if (finalization != null && finalization.recoveryReceipt != null) return false;
            final Map<String, Object> ret = new HashMap<>();
            ret.put("version", version);
            CapgoUpdater.this.notifyListeners("downloadFailed", ret);
            CapgoUpdater.this.sendStats("download_fail");
            return false;
        }
        if (!isManifest) {
            try {
                safeDelete(extractedDir);
                safeDelete(downloaded);
            } catch (Exception | OutOfMemoryError e) {
                logger.error("Failed to clean temporary download files after publication: " + e.getMessage());
            }
        }
        // Post-publication notifications and scheduling: bundleDir and PENDING status are already committed,
        // so notification failures must never delete bundleDir, roll back publication, or skip install settlement.
        try {
            this.notifyDownload(id, 100);
        } catch (Exception | OutOfMemoryError e) {
            logger.error("Failed to notify download completion: " + e.getMessage());
        }
        try {
            final Map<String, Object> ret = new HashMap<>();
            ret.put("bundle", InternalUtils.mapToJSObject(next.toJSONMap()));
            logger.info("updateAvailable: " + ret);
            CapgoUpdater.this.notifyListeners("updateAvailable", ret);
        } catch (Exception | OutOfMemoryError e) {
            logger.error("Failed to emit updateAvailable notification: " + e.getMessage());
        }
        logger.info("setNext: " + setNext);
        if (setNext) {
            if (finalization != null && finalization.cancelled) {
                return false;
            }
            try {
                if (downloadContext != null) {
                    this.completeBackgroundDownload(version, downloadContext, () -> this.directUpdateFinish(next, downloadContext));
                } else {
                    this.completeContextlessDownload(finalization, () -> {
                        if (this.previewSession) {
                            logger.info("Preview session is active, skipping automatic install of downloaded bundle");
                            this.directUpdate = false;
                        } else if (this.directUpdate) {
                            logger.info("directUpdate: " + this.directUpdate);
                            CapgoUpdater.this.directUpdateFinish(next);
                            this.directUpdate = false;
                        } else {
                            logger.info("directUpdate: " + this.directUpdate);
                            if (this.setNextBundle(next.getId())) {
                                this.nextBundleReady(next);
                            } else {
                                throw new IllegalStateException("Failed to persist next bundle: " + next.getId());
                            }
                        }
                    });
                }
            } catch (Exception | OutOfMemoryError e) {
                logger.error("Failed during post-publication install settlement: " + e.getMessage());
                if (finalization != null) {
                    finalization.installDispatchFailed = true;
                }
                if (downloadContext == null && Boolean.TRUE.equals(this.directUpdate)) {
                    this.directUpdate = false;
                }
                this.sendStats("install_dispatch_fail", version);
            }
        }
        return true;
    }

    void deleteDirectory(final File file) throws IOException {
        renameAsideAndDeleteAsync(file, null);
    }

    private File resolveTrashParent(final File target) {
        if (target == null) {
            return null;
        }
        final File parent = target.getParentFile();
        if (parent == null) {
            return null;
        }
        if (this.documentsDir != null) {
            final File bundleRoot = new File(this.documentsDir, bundleDirectory);
            if (sameDirectoryPath(parent, bundleRoot)) {
                return this.documentsDir;
            }
        }
        return parent;
    }

    private static boolean sameDirectoryPath(final File first, final File second) {
        try {
            return first.getCanonicalFile().equals(second.getCanonicalFile());
        } catch (IOException ignored) {
            return first.getAbsoluteFile().equals(second.getAbsoluteFile());
        }
    }

    private boolean renameForAsyncDelete(final File source, final File destination) {
        final java.util.function.BiPredicate<File, File> override = asyncDeleteRenameOverrideForTesting;
        if (override != null) {
            return override.test(source, destination);
        }
        return source.renameTo(destination);
    }

    /**
     * Atomically renames a directory aside into {@code <trashParent>/capgo_trash/<UUID>} (updater-owned, same volume)
     * and unlinks it on a dedicated low-priority background daemon thread. Falls back to synchronous
     * recursive deletion if rename fails or if {@code file} is not a real directory.
     */
    private void renameAsideAndDeleteAsync(final File file, final Thread threadToCheck) throws IOException {
        if (threadToCheck != null && threadToCheck.isInterrupted()) {
            throw new IOException("Operation cancelled");
        }
        if (isSymbolicLinkEntry(file)) {
            if (!file.delete()) {
                throw new IOException("Failed to delete symlink: " + file);
            }
            return;
        }
        if (!file.isDirectory()) {
            if (!file.delete()) {
                throw new IOException("Failed to delete: " + file);
            }
            return;
        }

        final File trashParent = resolveTrashParent(file);
        if (trashParent == null || !trashParent.isDirectory()) {
            deleteDirectorySynchronously(file, threadToCheck);
            return;
        }

        final File trashRoot = ownedTrashRoot(trashParent, true);
        if (trashRoot == null) {
            // Never rename into (or later sweep) a directory the updater does not own.
            deleteDirectorySynchronously(file, threadToCheck);
            return;
        }
        final String trashName = java.util.UUID.randomUUID().toString();
        final File trashDir = new File(trashRoot, trashName);
        final String trashKey = canonicalTrashKey(trashRoot, trashName);

        // Register before rename so a concurrent orphan sweep skips this actively deleting folder, and reserve the
        // drain slot before rename so a concurrent low-space check never misses blocks held by the moved tree.
        inFlightTrashPaths.add(trashKey);
        synchronized (asyncDeleteWaitLock) {
            pendingAsyncDeleteCount++;
        }
        final boolean renamed = renameForAsyncDelete(file, trashDir);
        if (!renamed) {
            inFlightTrashPaths.remove(trashKey);
            synchronized (asyncDeleteWaitLock) {
                pendingAsyncDeleteCount = Math.max(0, pendingAsyncDeleteCount - 1);
                if (pendingAsyncDeleteCount == 0) {
                    asyncDeleteWaitLock.notifyAll();
                }
            }
            if (!file.exists()) {
                return;
            }
            if (logger != null) {
                logger.debug("Atomic rename-aside failed, falling back to synchronous delete for " + file.getName());
            }
            deleteDirectorySynchronously(file, threadToCheck);
            return;
        }

        try {
            asyncDeleteExecutor.execute(() -> {
                ON_ASYNC_DELETE_THREAD.set(Boolean.TRUE);
                try {
                    final java.util.function.Consumer<File> hook = asyncDeleteBeforeUnlinkHookForTesting;
                    if (hook != null) {
                        hook.accept(trashDir);
                    }
                    if (trashDir.exists()) {
                        deleteDirectoryTreeQuietly(trashDir);
                    }
                } catch (Throwable t) {
                    if (logger != null) {
                        logger.debug("Async trash cleanup error for " + trashName + ": " + t.getMessage());
                    }
                } finally {
                    ON_ASYNC_DELETE_THREAD.remove();
                    inFlightTrashPaths.remove(trashKey);
                    synchronized (asyncDeleteWaitLock) {
                        pendingAsyncDeleteCount = Math.max(0, pendingAsyncDeleteCount - 1);
                        if (pendingAsyncDeleteCount == 0) {
                            asyncDeleteWaitLock.notifyAll();
                        }
                    }
                }
            });
        } catch (Throwable submitError) {
            // Keep the tree tracked (in-flight + pending) until the synchronous fallback settles, so a concurrent
            // startup sweep cannot race this deletion and low-space checks keep counting its blocks.
            try {
                if (trashDir.exists()) {
                    deleteDirectorySynchronously(trashDir, threadToCheck);
                }
            } finally {
                inFlightTrashPaths.remove(trashKey);
                synchronized (asyncDeleteWaitLock) {
                    pendingAsyncDeleteCount = Math.max(0, pendingAsyncDeleteCount - 1);
                    if (pendingAsyncDeleteCount == 0) {
                        asyncDeleteWaitLock.notifyAll();
                    }
                }
            }
        }
    }

    private void deleteDirectoryTreeQuietly(final File file) {
        if (file == null) {
            return;
        }
        if (isSymbolicLinkEntry(file)) {
            if (!file.delete() && logger != null) {
                logger.debug("Async trash failed to delete symlink: " + file.getName());
            }
            return;
        }
        if (file.isDirectory()) {
            final File[] entries = file.listFiles();
            if (entries != null) {
                for (final File entry : entries) {
                    deleteDirectoryTreeQuietly(entry);
                }
            }
        }
        if (file.exists() && !file.delete() && logger != null) {
            logger.debug("Async trash failed to delete: " + file.getName());
        }
    }

    private void deleteDirectorySynchronously(final File file, final Thread threadToCheck) throws IOException {
        // Check if thread was interrupted (cancelled)
        if (threadToCheck != null && threadToCheck.isInterrupted()) {
            throw new IOException("Operation cancelled");
        }

        if (isSymbolicLinkEntry(file)) {
            if (!file.delete()) {
                throw new IOException("Failed to delete symlink: " + file);
            }
            return;
        }

        if (file.isDirectory()) {
            final File[] entries = file.listFiles();
            if (entries != null) {
                for (final File entry : entries) {
                    this.deleteDirectorySynchronously(entry, threadToCheck);
                }
            }
        }
        if (!file.delete()) {
            throw new IOException("Failed to delete: " + file);
        }
    }

    public void cleanupDeltaCache() {
        cleanupDeltaCache(null);
    }

    public void cleanupDeltaCache(final Thread threadToCheck) {
        if (this.context() == null) {
            logger.warn("Activity is null, skipping delta cache cleanup");
            return;
        }
        final File cacheFolder = new File(this.context().getCacheDir(), "capgo_downloads");
        if (!cacheFolder.exists()) {
            return;
        }
        try {
            this.renameAsideAndDeleteAsync(cacheFolder, threadToCheck);
            logger.info("Cleaned up delta cache folder");
        } catch (IOException e) {
            logger.error("Failed to cleanup delta cache");
            logger.debug("Error: " + e.getMessage());
        }
    }

    public void cleanupDownloadDirectories(final Set<String> allowedIds) {
        cleanupDownloadDirectories(allowedIds, null);
    }

    public void cleanupDownloadDirectories(final Set<String> allowedIds, final Thread threadToCheck) {
        if (this.documentsDir == null) {
            logger.warn("Documents directory is null, skipping download cleanup");
            return;
        }

        final File bundleRoot = new File(this.documentsDir, bundleDirectory);
        if (!bundleRoot.exists() || !bundleRoot.isDirectory()) {
            return;
        }

        final File[] entries = bundleRoot.listFiles();
        if (entries != null) {
            for (final File entry : entries) {
                // Check if thread was interrupted (cancelled)
                if (threadToCheck != null && threadToCheck.isInterrupted()) {
                    logger.warn("cleanupDownloadDirectories was cancelled");
                    return;
                }

                if (!entry.isDirectory()) {
                    continue;
                }

                final String id = entry.getName();

                if (allowedIds != null && allowedIds.contains(id)) {
                    continue;
                }

                try {
                    this.renameAsideAndDeleteAsync(entry, threadToCheck);
                    if (entry.exists()) {
                        logger.error("Orphan bundle directory still present after delete");
                        logger.debug("Bundle ID: " + id);
                        continue;
                    }
                    this.removeBundleInfo(id);
                    logger.info("Deleted orphan bundle directory");
                    logger.debug("Bundle ID: " + id);
                } catch (IOException e) {
                    logger.error("Failed to delete orphan bundle directory");
                    logger.debug("Bundle ID: " + id + ", Error: " + e.getMessage());
                }
            }
        }
    }

    public Set<String> allowedBundleIdsForCleanup() {
        final Set<String> allowedIds = new HashSet<>();
        for (final BundleInfo info : this.list(true)) {
            if (info == null || info.getId() == null || info.getId().isEmpty()) {
                continue;
            }
            // DELETED tombstones must not protect leftover folders.
            // DELETING stays protected so drainPendingDeletes owns the removal.
            if (info.isDeleted()) {
                continue;
            }
            allowedIds.add(info.getId());
        }
        final String currentId = this.getCurrentBundleId();
        if (currentId != null && !currentId.isEmpty()) {
            allowedIds.add(currentId);
        }
        final BundleInfo fallback = this.getFallbackBundle();
        if (fallback != null && fallback.getId() != null && !fallback.getId().isEmpty() && !fallback.isDeleting()) {
            allowedIds.add(fallback.getId());
        }
        final BundleInfo next = this.getNextBundle();
        if (next != null && next.getId() != null && !next.getId().isEmpty() && !next.isDeleting()) {
            allowedIds.add(next.getId());
        }
        final BundleInfo previewFallback = this.getPreviewFallbackBundle();
        if (
            previewFallback != null &&
            previewFallback.getId() != null &&
            !previewFallback.getId().isEmpty() &&
            !previewFallback.isDeleting()
        ) {
            allowedIds.add(previewFallback.getId());
        }
        return allowedIds;
    }

    public void cleanupOrphanedTempFolders(final Thread threadToCheck) {
        if (this.documentsDir == null) {
            logger.warn("Documents directory is null, skipping temp folder cleanup");
            return;
        }

        this.sweepOrphanedFoldersInDirectory(this.documentsDir, true, false, threadToCheck);
        removeStaleTrashStaging(this.documentsDir);
        this.sweepTrashDirectory(ownedTrashRoot(this.documentsDir, false), threadToCheck);

        final Context currentContext = this.context();
        if (currentContext != null) {
            final File cacheDir = currentContext.getCacheDir();
            if (cacheDir != null && !sameDirectoryPath(cacheDir, this.documentsDir)) {
                removeStaleTrashStaging(cacheDir);
                this.sweepTrashDirectory(ownedTrashRoot(cacheDir, false), threadToCheck);
            }
        }
    }

    private void sweepTrashDirectory(final File trashRoot, final Thread threadToCheck) {
        if (trashRoot == null || !trashRoot.isDirectory() || isSymbolicLinkEntry(trashRoot)) {
            return;
        }
        this.sweepOrphanedFoldersInDirectory(trashRoot, false, true, threadToCheck);
    }

    private void sweepOrphanedFoldersInDirectory(
        final File directory,
        final boolean includeTempUnzip,
        final boolean includeTrash,
        final Thread threadToCheck
    ) {
        final String[] entries = directory.list();
        if (entries == null) {
            return;
        }

        for (final String folderName : entries) {
            // Check if thread was interrupted (cancelled)
            if (threadToCheck != null && threadToCheck.isInterrupted()) {
                logger.warn("cleanupOrphanedTempFolders was cancelled");
                return;
            }

            final boolean isTempUnzip = includeTempUnzip && folderName.startsWith(TEMP_UNZIP_PREFIX);
            final boolean isTrash = includeTrash && isUpdaterTrashFolderName(folderName);

            if (!isTempUnzip && !isTrash) {
                continue;
            }

            final File entry = new File(directory, folderName);
            if (!entry.isDirectory() || isSymbolicLinkEntry(entry)) {
                continue;
            }

            if (isTrash && isTrashPathInFlight(entry)) {
                continue;
            }

            try {
                this.deleteDirectorySynchronously(entry, threadToCheck);
                logger.info(isTrash ? "Deleted orphaned async trash folder" : "Deleted orphaned temp unzip folder");
                logger.debug("Folder: " + folderName);
            } catch (IOException e) {
                logger.error("Failed to delete orphaned temp folder");
                logger.debug("Folder: " + folderName + ", Error: " + e.getMessage());
            }
        }
    }

    private void assertPathInsideDocumentsDir(final File target) throws IOException {
        if (this.documentsDir == null) {
            throw new IOException("Documents directory unavailable");
        }
        final File canonicalBase = this.documentsDir.getCanonicalFile();
        final File canonicalTarget = target.getCanonicalFile();
        final String basePath = canonicalBase.getPath();
        final String normalizedBasePath = basePath.endsWith(File.separator) ? basePath : basePath + File.separator;
        final String targetPath = canonicalTarget.getPath();
        if (!targetPath.startsWith(normalizedBasePath)) {
            throw new IOException("Path escapes updater storage: " + target.getPath());
        }
    }

    private void assertPathInsideBundleRoot(final File target) throws IOException {
        final File bundleRoot = new File(this.documentsDir, bundleDirectory).getCanonicalFile();
        final File canonicalTarget = target.getCanonicalFile();
        final String basePath = bundleRoot.getPath();
        final String normalizedBasePath = basePath.endsWith(File.separator) ? basePath : basePath + File.separator;
        final String targetPath = canonicalTarget.getPath();
        if (!targetPath.startsWith(normalizedBasePath)) {
            throw new IOException("Path escapes bundle storage: " + target.getPath());
        }
    }

    private void safeDelete(final File target) {
        if (target == null || !target.exists()) {
            return;
        }
        try {
            this.assertPathInsideDocumentsDir(target);
            if (target.isDirectory()) {
                this.deleteDirectory(target);
            } else if (!target.delete()) {
                logger.warn("Failed to delete file: " + target.getAbsolutePath());
            }
        } catch (IOException cleanupError) {
            logger.warn("Refusing unsafe delete for " + target.getAbsolutePath() + ": " + cleanupError.getMessage());
        }
    }

    private void setCurrentBundle(final File bundle) {
        setCurrentBundle(bundle, BundleSwitch.NORMAL);
    }

    private enum BundleSwitch {
        NORMAL,
        NATIVE_RESET,
        RESET_BEFORE_RELOAD
    }

    private boolean setCurrentBundle(final File bundle, BundleSwitch mode) {
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (mode == BundleSwitch.RESET_BEFORE_RELOAD && (prefsEditor == null || prefs == null)) return false;
        if (mode != BundleSwitch.RESET_BEFORE_RELOAD) this.resetBackgroundRunnerWorkForBundleSwitch(bundle);
        if (prefsEditor != null) {
            prefsEditor.putString(this.CAP_SERVER_PATH, bundle.getPath());
            if (mode != BundleSwitch.NORMAL && prefs != null) {
                // A restart during reload must never see the new path with the old generation.
                deleteLock.lock();
                try {
                    String previousPath = prefs.getString(CAP_SERVER_PATH, "public");
                    long previousGeneration = prefs.getLong(RESET_GENERATION, 0);
                    String previousStaging = prefs.getString(RESET_STAGING_PROCESS, null);
                    prefsEditor.putString(RESET_STAGING_PROCESS, PROCESS_ID);
                    if (!commitResetMarker(prefsEditor) && mode == BundleSwitch.RESET_BEFORE_RELOAD) {
                        // A failed commit can still change memory. No generation reader
                        // can observe this aborted stage while we hold deleteLock.
                        SharedPreferences.Editor rollback = prefs.edit();
                        rollback.putString(CAP_SERVER_PATH, previousPath);
                        rollback.putString(RESET_STAGING_PROCESS, previousStaging);
                        rollback.putLong(RESET_GENERATION, previousGeneration);
                        if (!this.commitPrefs(rollback)) logger.warn("Could not persist reset staging rollback");
                        return false;
                    }
                } finally {
                    deleteLock.unlock();
                }
            } else {
                this.commitPrefs(prefsEditor);
            }
        }
        // Keep the old runner if staging rolls back. The new script must still be ready before reload.
        if (mode == BundleSwitch.RESET_BEFORE_RELOAD) this.resetBackgroundRunnerWorkForBundleSwitch(bundle);
        logger.info("Current bundle set to: " + bundle);
        return true;
    }

    static boolean shouldResetForForeignBundle(final String bundlePath, final boolean isBuiltin, final boolean hasStoredBundleInfo) {
        return bundlePath != null && !bundlePath.trim().isEmpty() && !isBuiltin && !hasStoredBundleInfo;
    }

    static final class BackgroundRunnerWorkConfig {

        final String label;
        final String src;
        final String event;
        final boolean autoStart;
        final boolean repeat;
        final int interval;

        BackgroundRunnerWorkConfig(
            final String label,
            final String src,
            final String event,
            final boolean autoStart,
            final boolean repeat,
            final int interval
        ) {
            this.label = label;
            this.src = src;
            this.event = event;
            this.autoStart = autoStart;
            this.repeat = repeat;
            this.interval = interval;
        }
    }

    static BackgroundRunnerWorkConfig getBackgroundRunnerWorkConfigFromConfig(final String configJson) {
        if (configJson == null || configJson.trim().isEmpty()) {
            return null;
        }

        try {
            final JSONObject config = new JSONObject(configJson);
            final JSONObject plugins = config.optJSONObject("plugins");
            if (plugins == null) {
                return null;
            }

            final JSONObject backgroundRunner = plugins.optJSONObject(BACKGROUND_RUNNER_CONFIG_KEY);
            if (backgroundRunner == null) {
                return null;
            }

            final String label = backgroundRunner.optString("label", "").trim();
            if (label.isEmpty()) {
                return null;
            }

            final String src = backgroundRunner.optString("src", "").trim();
            final String event = backgroundRunner.optString("event", "").trim();
            return new BackgroundRunnerWorkConfig(
                label,
                src,
                event,
                backgroundRunner.optBoolean("autoStart", false),
                backgroundRunner.optBoolean("repeat", false),
                backgroundRunner.optInt("interval", 0)
            );
        } catch (JSONException ignored) {
            return null;
        }
    }

    static String getBackgroundRunnerLabelFromConfig(final String configJson) {
        final BackgroundRunnerWorkConfig config = getBackgroundRunnerWorkConfigFromConfig(configJson);
        return config == null ? null : config.label;
    }

    private void copyFileAtomically(final File source, final File dest) throws IOException {
        final File parent = dest.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Failed to create parent directory: " + parent.getAbsolutePath());
        }

        final File tempFile = File.createTempFile("capgo-", ".tmp", parent);
        try {
            try (
                final FileInputStream input = new FileInputStream(source);
                final FileOutputStream output = new FileOutputStream(tempFile)
            ) {
                final byte[] buffer = new byte[CryptoCipher.copyBufferBytes()];
                int length;
                while ((length = input.read(buffer)) != -1) {
                    output.write(buffer, 0, length);
                }
            }
            CryptoCipher.replaceFile(tempFile, dest);
        } finally {
            if (tempFile.exists()) {
                tempFile.delete();
            }
        }
    }

    private void syncBackgroundRunnerScriptFromBundle(final File bundle, final BackgroundRunnerWorkConfig config) {
        if (this.context() == null || bundle == null || config == null || config.src == null || config.src.isEmpty()) {
            return;
        }

        if (bundle.getPath().endsWith("/public") || "public".equals(bundle.getName())) {
            return;
        }

        try {
            final File source = resolvePathInsideDirectory(bundle, config.src);
            if (!source.isFile()) {
                return;
            }

            final File publicDir = new File(this.context().getFilesDir(), "public");
            final File dest = resolvePathInsideDirectory(publicDir, config.src);
            this.copyFileAtomically(source, dest);
            logger.info("Synced Background Runner script into native public storage before bundle switch.");
            logger.debug("Background Runner script path: " + dest.getAbsolutePath());
        } catch (Exception e) {
            logger.debug("Background Runner script sync skipped: " + e.getMessage());
        }
    }

    private void resetBackgroundRunnerWorkForBundleSwitch(final File bundle) {
        if (this.context() == null) {
            return;
        }

        final BackgroundRunnerWorkConfig config;
        try {
            config = getBackgroundRunnerWorkConfigFromConfig(
                InternalUtils.readAssetAsString(this.context(), InternalUtils.CAPACITOR_CONFIG_ASSET)
            );
        } catch (IOException ignored) {
            return;
        }

        if (config == null) {
            return;
        }

        try {
            final WorkManager workManager = WorkManager.getInstance(this.context().getApplicationContext());
            workManager.cancelUniqueWork(config.label);
            workManager.cancelAllWorkByTag(config.label);
            logger.info("Cancelled Background Runner work before bundle switch.");
            logger.debug("Background Runner label: " + config.label);
        } catch (Exception e) {
            logger.warn("Failed to cancel Background Runner work before bundle switch.");
            logger.debug("Background Runner cancellation error: " + e.getMessage());
        }

        this.syncBackgroundRunnerScriptFromBundle(bundle, config);
        this.rescheduleBackgroundRunnerWork(config);
    }

    private void rescheduleBackgroundRunnerWork(final BackgroundRunnerWorkConfig config) {
        if (!config.autoStart || config.interval <= 0 || config.src.isEmpty()) {
            return;
        }

        try {
            @SuppressWarnings("unchecked")
            final Class<? extends ListenableWorker> workerClass = (Class<? extends ListenableWorker>) Class.forName(
                BACKGROUND_RUNNER_WORKER_CLASS
            );
            final Data data = new Data.Builder()
                .putString("label", config.label)
                .putString("src", config.src)
                .putString("event", config.event)
                .build();
            final Constraints constraints = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
            final WorkManager workManager = WorkManager.getInstance(this.context().getApplicationContext());

            if (!config.repeat) {
                final OneTimeWorkRequest work = new OneTimeWorkRequest.Builder(workerClass)
                    .setInitialDelay(config.interval, TimeUnit.MINUTES)
                    .setInputData(data)
                    .addTag(config.label)
                    .setConstraints(constraints)
                    .build();
                workManager.enqueueUniqueWork(config.label, ExistingWorkPolicy.REPLACE, work);
            } else {
                final PeriodicWorkRequest work = new PeriodicWorkRequest.Builder(workerClass, config.interval, TimeUnit.MINUTES)
                    .setInitialDelay(config.interval, TimeUnit.MINUTES)
                    .setInputData(data)
                    .addTag(config.label)
                    .setConstraints(constraints)
                    .build();
                workManager.enqueueUniquePeriodicWork(config.label, ExistingPeriodicWorkPolicy.UPDATE, work);
            }

            logger.info("Rescheduled Background Runner work after bundle switch.");
        } catch (ClassNotFoundException ignored) {
            logger.debug("Background Runner plugin not installed, skipping reschedule.");
        } catch (Exception e) {
            logger.warn("Failed to reschedule Background Runner work after bundle switch.");
            logger.debug("Background Runner reschedule error: " + e.getMessage());
        }
    }

    boolean hasStoredBundleInfoForRetry(final String id) {
        return this.hasStoredBundleInfo(id);
    }

    private boolean hasStoredBundleInfo(final String id) {
        return (
            id != null &&
            !id.isEmpty() &&
            !BundleInfo.ID_BUILTIN.equals(id) &&
            !BundleInfo.VERSION_UNKNOWN.equals(id) &&
            this.prefs.contains(id + INFO_SUFFIX)
        );
    }

    private void runDownloadGate() throws IOException {
        if (this.downloadGate == null) {
            return;
        }
        try {
            this.downloadGate.run();
        } catch (final RuntimeException e) {
            throw new IOException(e.getMessage() == null ? "Download gate failed" : e.getMessage(), e);
        }
    }

    private boolean runDownloadGateQuiet() {
        try {
            this.runDownloadGate();
            return true;
        } catch (final IOException e) {
            logger.error("Download blocked by cleanup gate: " + e.getMessage());
            return false;
        }
    }

    public void downloadBackground(
        final String url,
        final String version,
        final String sessionKey,
        final String checksum,
        final JSONArray manifest
    ) {
        downloadBackground(url, version, sessionKey, checksum, manifest, true);
    }

    public String downloadBackground(
        final String url,
        final String version,
        final String sessionKey,
        final String checksum,
        final JSONArray manifest,
        final boolean setNext
    ) {
        return this.downloadBackground(url, version, sessionKey, checksum, manifest, setNext, null).bundleId;
    }

    BackgroundDownloadResult downloadBackground(
        final String url,
        final String version,
        final String sessionKey,
        final String checksum,
        final JSONArray manifest,
        final boolean setNext,
        final BackgroundDownloadContext downloadContext
    ) {
        try {
            this.requireSessionKeyForEncryptedUpdate(sessionKey);
            if (manifest == null) {
                this.requireBundleChecksum(checksum);
            }
            this.runPreDownloadSecurityGates(url, version, manifest);
        } catch (final IOException e) {
            logger.error("Download blocked: " + e.getMessage());
            return BackgroundDownloadResult.NOT_STARTED;
        }
        if (!this.runDownloadGateQuiet()) {
            return BackgroundDownloadResult.NOT_STARTED;
        }
        // A later check can miss reuse before the earlier worker registers. Recheck and register
        // together so simultaneous starts cannot overwrite the context attached to the observer.
        synchronized (this.backgroundDownloadRegistrationLock) {
            return this.startBackgroundDownload(url, version, sessionKey, checksum, manifest, setNext, downloadContext);
        }
    }

    private BackgroundDownloadResult startBackgroundDownload(
        final String url,
        final String version,
        final String sessionKey,
        final String checksum,
        final JSONArray manifest,
        final boolean setNext,
        final BackgroundDownloadContext downloadContext
    ) {
        if (downloadContext != null && this.reuseBackgroundDownload(version, downloadContext)) {
            logger.info("Reusing automatic download at registration for version: " + version);
            return BackgroundDownloadResult.REUSED;
        }
        final String id = this.randomString();

        // Check if version is already downloading, but allow retry if previous download failed
        if (this.context() != null) {
            DownloadWorkerManager.ActiveDownloadState downloadState = DownloadWorkerManager.getVersionDownloadState(
                this.context(),
                version
            );
            if (downloadState == null) {
                // Backward compatibility for tests that mock only the legacy boolean helper.
                downloadState = DownloadWorkerManager.isVersionDownloading(this.context(), version)
                    ? DownloadWorkerManager.ActiveDownloadState.ACTIVE
                    : DownloadWorkerManager.ActiveDownloadState.INACTIVE;
            }
            if (downloadState == DownloadWorkerManager.ActiveDownloadState.UNKNOWN) {
                logger.warn("Unable to confirm download status for version " + version + "; deferring background download");
                return BackgroundDownloadResult.NOT_STARTED;
            }
            if (downloadState == DownloadWorkerManager.ActiveDownloadState.ACTIVE) {
                // An error row can belong to a different attempt. Never cancel a live peer to retry it.
                if (!shouldRestartOrphanedDownload(this.isVersionDownloadObservedInThisProcess(version))) {
                    logger.info("Version already downloading: " + version);
                    return BackgroundDownloadResult.NOT_STARTED;
                }
                boolean recovered = DownloadWorkerManager.cancelOrphanedDownloads(
                    this.context(),
                    version,
                    (bundleId) ->
                        this.isVersionDownloadObservedInThisProcess(version) ||
                        this.hasPendingDownloadFinalizationForBundleId(bundleId) ||
                        this.hasDurableManifest(bundleId),
                    (orphanId) -> {
                        BundleInfo orphan = this.getBundleInfo(orphanId);
                        if (orphan != null && orphan.getStatus() == BundleStatus.DOWNLOADING && version.equals(orphan.getVersionName())) {
                            this.cleanupManifestStagingAfterDownloadCancelled(orphanId);
                            this.markInterruptedDownloadBundle(orphanId);
                            this.markDownloadErrorUnlessDeleted(orphanId, version);
                        }
                    }
                );
                if (!recovered) return BackgroundDownloadResult.NOT_STARTED;
                if (this.isVersionDownloadObservedInThisProcess(version)) return BackgroundDownloadResult.NOT_STARTED;
            }
        }

        saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(System.currentTimeMillis()), ""));
        this.notifyDownload(id, 0);
        this.notifyDownload(id, 5);

        final String dest = manifest != null ? this.manifestStagingDest() : this.randomString();
        this.bindChargedRetryAttempt(version, id);
        if (downloadContext == null) {
            this.download(id, url, dest, version, sessionKey, checksum, manifest, setNext, null);
        } else {
            // Terminal delivery and same-version reuse cannot overtake successful registration.
            synchronized (downloadContext) {
                this.download(id, url, dest, version, sessionKey, checksum, manifest, setNext, downloadContext);
                this.backgroundDownloadStarted(downloadContext);
            }
        }
        return BackgroundDownloadResult.started(id);
    }

    public BundleInfo download(final String url, final String version, final String sessionKey, final String checksum) throws IOException {
        this.requireSessionKeyForEncryptedUpdate(sessionKey);
        this.requireBundleChecksum(checksum);
        this.runPreDownloadSecurityGates(url, version, null);
        this.runDownloadGate();
        if (this.context() == null) {
            throw new IOException("No context, cannot download");
        }
        // Check for existing bundle with same version and clean up if in error state
        BundleInfo existingBundle = this.getBundleInfoByName(version);
        if (existingBundle != null && (existingBundle.isErrorStatus() || existingBundle.isDeleted() || existingBundle.isDeleting())) {
            logger.info("Found existing failed bundle for version " + version + ", deleting before retry");
            if (!Boolean.TRUE.equals(this.delete(existingBundle.getId(), true))) {
                throw new IOException("Failed to delete existing bundle before retry");
            }
        }

        final String id = this.randomString();
        saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(System.currentTimeMillis()), ""));
        this.notifyDownload(id, 0);
        this.notifyDownload(id, 5);
        final String dest = this.randomString();

        return this.awaitManualDownload(id, url, dest, version, sessionKey, checksum, null);
    }

    public BundleInfo downloadManifest(
        final String url,
        final String version,
        final String sessionKey,
        final String checksum,
        final JSONArray manifest
    ) throws IOException {
        return downloadManifest(url, version, sessionKey, checksum, manifest, previewSession);
    }

    BundleInfo downloadManifest(
        final String url,
        final String version,
        final String sessionKey,
        final String checksum,
        final JSONArray manifest,
        final boolean previewDownload
    ) throws IOException {
        this.requireSessionKeyForEncryptedUpdate(sessionKey);
        this.runDownloadGate();
        if (manifest == null) {
            return download(url, version, sessionKey, checksum);
        }
        this.runPreDownloadSecurityGates(url, version, manifest);
        if (this.context() == null) {
            throw new IOException("No context, cannot download manifest");
        }

        // Check for existing bundle with same version and clean up if in error state
        BundleInfo existingBundle = this.getBundleInfoByName(version);
        if (existingBundle != null && (existingBundle.isErrorStatus() || existingBundle.isDeleted() || existingBundle.isDeleting())) {
            logger.info("Found existing failed bundle for version " + version + ", deleting before retry");
            if (!Boolean.TRUE.equals(this.delete(existingBundle.getId(), true))) {
                throw new IOException("Failed to delete existing bundle before retry");
            }
        }

        final String id = this.randomString();
        saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.DOWNLOADING, new Date(System.currentTimeMillis()), ""));
        this.notifyDownload(id, 0);
        this.notifyDownload(id, 5);
        final String dest = this.manifestStagingDest();

        return this.awaitManualDownload(id, url, dest, version, sessionKey, checksum, manifest, previewDownload);
    }

    CompletableFuture<BundleInfo> newDownloadFuture() {
        return new CompletableFuture<>();
    }

    private BundleInfo awaitManualDownload(
        final String id,
        final String url,
        final String dest,
        final String version,
        final String sessionKey,
        final String checksum,
        final JSONArray manifest
    ) throws IOException {
        return awaitManualDownload(id, url, dest, version, sessionKey, checksum, manifest, previewSession);
    }

    private BundleInfo awaitManualDownload(
        final String id,
        final String url,
        final String dest,
        final String version,
        final String sessionKey,
        final String checksum,
        final JSONArray manifest,
        final boolean previewDownload
    ) throws IOException {
        // This gate prevents late publication in this process. Cancellation and the ERROR write
        // are asynchronous, so a cold worker may still recover a non-preview manifest after
        // timeout or interruption. Do not report a definitive failure to the bridge in that window.
        final CompletableFuture<BundleInfo> downloadFuture = this.newDownloadFuture();
        final ManualDecision terminalDecision = new ManualDecision(manifest != null && !previewDownload);
        downloadFutures.put(id, downloadFuture);
        downloadTerminalDecisions.put(id, terminalDecision);

        // Single bounded deadline for the entire manual download wait (AGENTS.md: <= 10 min).
        final long timeoutMs = Math.min(this.downloadFutureTimeoutMs, TimeUnit.MINUTES.toMillis(DOWNLOAD_FUTURE_TIMEOUT_MINUTES));
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        try {
            this.download(id, url, dest, version, sessionKey, checksum, manifest, false, null, previewDownload);
            final long remainingNanos = Math.max(0L, deadlineNanos - System.nanoTime());
            BundleInfo result = downloadFuture.get(remainingNanos, TimeUnit.NANOSECONDS);
            if (result.isErrorStatus()) {
                if (unreportedDownloadFailures.remove(id)) {
                    throw new IOException("Download failed with status: " + result.getStatus());
                }
                // The download observer already emitted downloadFailed and its stats.
                throw new ReportedDownloadFailureException("Download failed with status: " + result.getStatus());
            }
            return result;
        } catch (TimeoutException e) {
            if (terminalDecision.compareAndSet(DownloadTerminalDecision.IN_PROGRESS, DownloadTerminalDecision.TIMED_OUT)) {
                downloadFutures.remove(id, downloadFuture);
                cancelManualWait(id, version, manifest != null && !previewDownload, e);
                logger.error(manifest != null ? "Timed out waiting for manifest download" : "Timed out waiting for download");
                if (manifest != null && !previewDownload) {
                    deferManifestWaitFailure(id, version, dest, terminalDecision.generation);
                    throw new UnconfirmedDownloadException(e);
                }
                this.markDownloadErrorUnlessDeleted(id, version, deadlineNanos, false);
                throw new IOException("Timed out waiting for download after " + DOWNLOAD_FUTURE_TIMEOUT_MINUTES + " minutes", e);
            }
            if (terminalDecision.get() == DownloadTerminalDecision.MISSING_WORK) {
                downloadFutures.remove(id, downloadFuture);
                throw new UnconfirmedDownloadException();
            }
            if (terminalDecision.get() == DownloadTerminalDecision.REPORTING_FAILURE) {
                downloadFutures.remove(id, downloadFuture);
                throw new ReportedDownloadFailureException("Download failed");
            }
            try {
                return this.resolveFinalizedBundleWithinDeadline(id, downloadFuture, deadlineNanos, terminalDecision, e);
            } catch (IOException failure) {
                if (!terminalDecision.recoverable || terminalDecision.get() != DownloadTerminalDecision.TIMED_OUT) throw failure;
                deferManifestWaitFailure(id, version, dest, terminalDecision.generation);
                throw new UnconfirmedDownloadException(e);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (terminalDecision.compareAndSet(DownloadTerminalDecision.IN_PROGRESS, DownloadTerminalDecision.TIMED_OUT)) {
                downloadFutures.remove(id, downloadFuture);
                cancelManualWait(id, version, manifest != null && !previewDownload, e);
                logger.error(manifest != null ? "Interrupted waiting for manifest download" : "Interrupted waiting for download");
                if (manifest != null && !previewDownload) {
                    deferManifestWaitFailure(id, version, dest, terminalDecision.generation);
                    throw new UnconfirmedDownloadException(e);
                }
                this.markDownloadErrorUnlessDeleted(id, version, null, true);
                throw new IOException("Interrupted waiting for download: " + e.getMessage(), e);
            }
            if (terminalDecision.get() == DownloadTerminalDecision.MISSING_WORK) {
                downloadFutures.remove(id, downloadFuture);
                throw new UnconfirmedDownloadException();
            }
            if (terminalDecision.get() == DownloadTerminalDecision.REPORTING_FAILURE) {
                downloadFutures.remove(id, downloadFuture);
                throw new ReportedDownloadFailureException("Download failed");
            }
            try {
                return this.resolveFinalizedBundleOnInterrupt(id, downloadFuture, terminalDecision, e);
            } catch (IOException failure) {
                if (!terminalDecision.recoverable || terminalDecision.get() != DownloadTerminalDecision.TIMED_OUT) throw failure;
                deferManifestWaitFailure(id, version, dest, terminalDecision.generation);
                throw new UnconfirmedDownloadException(e);
            }
        } catch (Exception e) {
            // Clean up on failure
            downloadFutures.remove(id, downloadFuture);
            if (terminalDecision.get() == DownloadTerminalDecision.MISSING_WORK) throw new UnconfirmedDownloadException();
            logger.error("Error waiting for download");
            logger.debug("Error: " + e.getMessage());
            if (terminalDecision.compareAndSet(DownloadTerminalDecision.IN_PROGRESS, DownloadTerminalDecision.TIMED_OUT)) {
                this.markDownloadErrorUnlessDeleted(id, version, deadlineNanos, false);
            }
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw new IOException("Error waiting for download: " + e.getMessage(), e);
        } finally {
            downloadTerminalDecisions.remove(id, terminalDecision);
            unreportedDownloadFailures.remove(id);
        }
    }

    private void cancelManualWait(String id, String version, boolean recoverable, Exception waitFailure) {
        final Context ctx = this.context();
        if (ctx == null) return;
        try {
            DownloadWorkerManager.cancelBundleDownload(ctx, id, version);
        } catch (RuntimeException failure) {
            if (!recoverable) throw failure;
            waitFailure.addSuppressed(failure);
            logger.warn("Could not submit manifest cancellation after manual wait");
        }
    }

    // TIMED_OUT owns failure reporting. Keep disk work off the bounded waiter and only
    // announce failure after ERROR is durable, when cold recovery can no longer publish.
    private void deferManifestWaitFailure(String id, String version, String dest, long attemptGeneration) {
        try {
            io.execute(() -> {
                deleteLock.lock();
                try {
                    BundleInfo row = getBundleInfo(id);
                    if (
                        !version.equals(row.getVersionName()) ||
                        isBundleBeingDeleted(id) ||
                        (row.getStatus() != BundleStatus.DOWNLOADING && row.getStatus() != BundleStatus.ERROR)
                    ) return;
                    // An earlier build may have queued recovery telemetry without the durable claim.
                    if (
                        row.getStatus() == BundleStatus.ERROR &&
                        (prefs.contains(RECOVERED_FAILURE_PREFIX + id) || prefs.getBoolean(INCOMPLETE_FAIL_REPORTED_PREFIX + id, false))
                    ) return;
                    // Cancellation may already have cleared the original destination.
                    String current = prefs.getString(id + MANIFEST_DEST_SUFFIX, null);
                    if (current != null && !dest.equals(current)) return;
                    long generation = prefs.getLong(RESET_GENERATION, 0);
                    boolean reset = attemptGeneration != generation;
                    markInterruptedDownloadBundle(id);
                    if (
                        !saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.ERROR, new Date(), "")) ||
                        reset ||
                        prefs.getBoolean(INCOMPLETE_FAIL_REPORTED_PREFIX + id, false)
                    ) return;
                    SharedPreferences.Editor reported = prefs.edit();
                    reported.putBoolean(INCOMPLETE_FAIL_REPORTED_PREFIX + id, true);
                    reported.apply();
                } finally {
                    deleteLock.unlock();
                }
                Map<String, Object> event = new HashMap<>();
                event.put("version", version);
                event.put("error", "Manifest download wait ended before completion");
                sendStats("download_fail", version);
                notifyListeners("downloadFailed", event);
            });
        } catch (RejectedExecutionException ignored) {
            // Shutdown left the outcome unconfirmed. Recovery owns the persisted row.
        }
    }

    BundleInfo resolveFinalizedBundleWithinDeadline(
        final String id,
        final CompletableFuture<BundleInfo> downloadFuture,
        final long deadlineNanos,
        final AtomicReference<DownloadTerminalDecision> terminalDecision,
        final TimeoutException originalTimeout
    ) throws IOException {
        // Stay strictly within the single deadlineNanos budget (never extend past 10 minutes).
        final long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos > 0L) {
            try {
                final BundleInfo result = downloadFuture.get(remainingNanos, TimeUnit.NANOSECONDS);
                downloadFutures.remove(id, downloadFuture);
                if (result != null && result.isErrorStatus()) {
                    if (unreportedDownloadFailures.remove(id)) {
                        throw new IOException("Download failed with status: " + result.getStatus());
                    }
                    throw new ReportedDownloadFailureException("Download failed with status: " + result.getStatus());
                }
            } catch (final InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (final ExecutionException | TimeoutException | CancellationException ignored) {
                // Fall back to reading the committed bundle metadata below.
            }
        }
        downloadFutures.remove(id, downloadFuture);
        final BundleInfo ready = getFutureResultNonBlocking(downloadFuture);
        if (ready != null && ready.isErrorStatus()) {
            if (unreportedDownloadFailures.remove(id)) {
                throw new IOException("Download failed with status: " + ready.getStatus());
            }
            throw new ReportedDownloadFailureException("Download failed with status: " + ready.getStatus());
        }
        final BundleInfo committed = this.readCommittedBundleInfo(id, terminalDecision, deadlineNanos, false);
        if (committed != null) {
            return committed;
        }
        if (terminalDecision != null) {
            // Claim TIMED_OUT if finishDownload is still in PUBLISHING (or rolled back to IN_PROGRESS) so it
            // rolls back instead of emitting updateAvailable after this waiter reports failure. If it flipped
            // to FINALIZED right before our CAS, return the committed bundle instead of failing.
            if (
                !terminalDecision.compareAndSet(DownloadTerminalDecision.PUBLISHING, DownloadTerminalDecision.TIMED_OUT) &&
                !terminalDecision.compareAndSet(DownloadTerminalDecision.IN_PROGRESS, DownloadTerminalDecision.TIMED_OUT) &&
                terminalDecision.get() == DownloadTerminalDecision.FINALIZED
            ) {
                final BundleInfo justCommitted = this.readCommittedBundleInfo(id, terminalDecision, deadlineNanos, true);
                if (justCommitted != null) {
                    return justCommitted;
                }
                if (terminalDecision instanceof ManualDecision manual && manual.recoverable) throw new UnconfirmedDownloadException(
                    originalTimeout
                );
            }
        }
        throw new IOException("Timed out waiting for download after " + DOWNLOAD_FUTURE_TIMEOUT_MINUTES + " minutes", originalTimeout);
    }

    BundleInfo resolveFinalizedBundleOnInterrupt(
        final String id,
        final CompletableFuture<BundleInfo> downloadFuture,
        final AtomicReference<DownloadTerminalDecision> terminalDecision,
        final InterruptedException originalInterrupt
    ) throws IOException {
        downloadFutures.remove(id, downloadFuture);
        final BundleInfo ready = getFutureResultNonBlocking(downloadFuture);
        if (ready != null && ready.isErrorStatus()) {
            if (unreportedDownloadFailures.remove(id)) {
                throw new IOException("Download failed with status: " + ready.getStatus());
            }
            throw new ReportedDownloadFailureException("Download failed with status: " + ready.getStatus());
        }
        final BundleInfo committed = this.readCommittedBundleInfo(id, terminalDecision, null, true);
        if (committed != null) {
            return committed;
        }
        if (terminalDecision != null) {
            if (
                !terminalDecision.compareAndSet(DownloadTerminalDecision.PUBLISHING, DownloadTerminalDecision.TIMED_OUT) &&
                !terminalDecision.compareAndSet(DownloadTerminalDecision.IN_PROGRESS, DownloadTerminalDecision.TIMED_OUT) &&
                terminalDecision.get() == DownloadTerminalDecision.FINALIZED
            ) {
                final BundleInfo justCommitted = this.readCommittedBundleInfo(id, terminalDecision, null, true);
                if (justCommitted != null) {
                    return justCommitted;
                }
                if (terminalDecision instanceof ManualDecision manual && manual.recoverable) throw new UnconfirmedDownloadException(
                    originalInterrupt
                );
            }
        }
        throw new IOException("Interrupted waiting for download: " + originalInterrupt.getMessage(), originalInterrupt);
    }

    private static BundleInfo getFutureResultNonBlocking(final CompletableFuture<BundleInfo> future) {
        if (!future.isDone() || future.isCancelled() || future.isCompletedExceptionally()) {
            return null;
        }
        try {
            return future.getNow(null);
        } catch (final RuntimeException ignored) {
            return null;
        }
    }

    BundleInfo readCommittedBundleInfo(final String id) {
        return this.readCommittedBundleInfo(id, null, null, false);
    }

    BundleInfo readCommittedBundleInfo(
        final String id,
        final AtomicReference<DownloadTerminalDecision> terminalDecision,
        final Long deadlineNanos,
        final boolean nonBlockingOnly
    ) {
        if (terminalDecision != null && terminalDecision.get() != DownloadTerminalDecision.FINALIZED) {
            return null;
        }
        final boolean acquired;
        if (nonBlockingOnly) {
            acquired = deleteLock.tryLock();
        } else if (deadlineNanos != null) {
            final long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                acquired = deleteLock.tryLock();
            } else {
                try {
                    acquired = deleteLock.tryLock(remainingNanos, TimeUnit.NANOSECONDS);
                } catch (final InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        } else {
            deleteLock.lock();
            acquired = true;
        }
        if (!acquired) {
            return null;
        }
        final BundleInfo committed;
        try {
            if (!this.hasStoredBundleInfo(id)) {
                return null;
            }
            committed = this.getBundleInfo(id);
        } finally {
            deleteLock.unlock();
        }
        if (
            committed != null &&
            !committed.isUnknown() &&
            (BundleStatus.PENDING == committed.getStatus() || BundleStatus.SUCCESS == committed.getStatus())
        ) {
            return committed;
        }
        return null;
    }

    private void markDownloadErrorUnlessDeleted(final String id, final String version) {
        this.markDownloadErrorUnlessDeleted(id, version, null, false, false);
    }

    void markDownloadErrorUnlessDeleted(final String id, final String version, final boolean allowOverwriteUnpublishedPending) {
        this.markDownloadErrorUnlessDeleted(id, version, null, false, allowOverwriteUnpublishedPending);
    }

    void markDownloadErrorUnlessDeleted(final String id, final String version, final Long deadlineNanos, final boolean nonBlockingOnly) {
        this.markDownloadErrorUnlessDeleted(id, version, deadlineNanos, nonBlockingOnly, false);
    }

    private void markDownloadErrorUnlessDeleted(
        final String id,
        final String version,
        final Long deadlineNanos,
        final boolean nonBlockingOnly,
        final boolean allowOverwriteUnpublishedPending
    ) {
        if (nonBlockingOnly || deadlineNanos != null) {
            // Defer lock acquisition and synchronous SharedPreferences.commit() off deadline-bound /
            // interrupted waiter threads so stalled disk I/O or lock contention can never hold the caller past its deadline.
            try {
                this.io.execute(() -> this.markDownloadErrorUnlessDeleted(id, version, null, false, allowOverwriteUnpublishedPending));
            } catch (final RejectedExecutionException ignored) {
                // Updater is shutting down; skip deferred error write.
            }
            return;
        }
        deleteLock.lock();
        try {
            final BundleInfo info = this.getBundleInfo(id);
            if (
                this.hasStoredBundleInfo(id) &&
                !this.isBundleBeingDeleted(id) &&
                !info.isDeleting() &&
                !info.isDeleted() &&
                BundleStatus.SUCCESS != info.getStatus() &&
                (allowOverwriteUnpublishedPending || BundleStatus.PENDING != info.getStatus())
            ) {
                this.markInterruptedDownloadBundle(id);
                this.saveBundleInfo(id, new BundleInfo(id, version, BundleStatus.ERROR, new Date(System.currentTimeMillis()), ""));
            }
        } finally {
            deleteLock.unlock();
        }
    }

    static final class LaunchPrefsSnapshot {

        final List<BundleInfo> bundles;
        final List<String> zipDestKeys;

        LaunchPrefsSnapshot(final List<BundleInfo> bundles, final List<String> zipDestKeys) {
            this.bundles = bundles;
            this.zipDestKeys = zipDestKeys;
        }
    }

    private BundleInfo parseBundleInfoEntry(final String id, final Object rawValue) {
        if (rawValue instanceof String) {
            final String stored = (String) rawValue;
            if (!stored.isEmpty()) {
                final CachedBundleInfo cached = this.bundleInfoCache.get(id);
                if (cached != null && (cached.rawJson == stored || cached.rawJson.equals(stored))) {
                    return cached.bundleInfo;
                }
                try {
                    final BundleInfo parsed = BundleInfo.fromJSON(stored);
                    this.cacheBundleInfo(id, stored, parsed);
                    return parsed;
                } catch (final JSONException ignored) {
                    // Fall back to getBundleInfo(id) so corrupted-row cleanup under bundleInfoLockFor(id) runs.
                }
            }
        }
        return this.getBundleInfo(id);
    }

    /**
     * Captures bundle metadata and abandoned-zip keys in ONE {@code prefs.getAll()} pass
     * with zero regex compilation. Mutating launch phases still re-validate live state under locks.
     */
    LaunchPrefsSnapshot captureLaunchPrefsSnapshot() {
        final List<BundleInfo> bundles = new ArrayList<>();
        final List<String> zipDestKeys = new ArrayList<>();
        if (this.prefs == null) {
            return new LaunchPrefsSnapshot(bundles, zipDestKeys);
        }
        final Map<String, ?> all = this.prefs.getAll();
        if (all == null || all.isEmpty()) {
            return new LaunchPrefsSnapshot(bundles, zipDestKeys);
        }
        for (final Map.Entry<String, ?> entry : all.entrySet()) {
            final String key = entry.getKey();
            if (key == null) {
                continue;
            }
            if (isBundleInfoKey(key)) {
                bundles.add(this.parseBundleInfoEntry(key.substring(0, 10), entry.getValue()));
            } else if (isZipDestKey(key)) {
                zipDestKeys.add(key);
            }
        }
        return new LaunchPrefsSnapshot(bundles, zipDestKeys);
    }

    public List<BundleInfo> list(boolean rawList) {
        if (!rawList) {
            final List<BundleInfo> res = new ArrayList<>();
            final File destHot = new File(this.documentsDir, bundleDirectory);
            logger.debug("list File : " + destHot.getPath());
            if (destHot.exists()) {
                final File[] files = destHot.listFiles();
                if (files != null) {
                    for (final File i : files) {
                        final String id = i.getName();
                        res.add(this.getBundleInfo(id));
                    }
                }
            } else {
                logger.info("No versions available to list" + destHot);
            }
            return res;
        } else {
            final List<BundleInfo> res = new ArrayList<>();
            if (this.prefs == null) {
                return res;
            }
            final Map<String, ?> all = this.prefs.getAll();
            if (all == null || all.isEmpty()) {
                return res;
            }
            for (final Map.Entry<String, ?> entry : all.entrySet()) {
                final String key = entry.getKey();
                if (!isBundleInfoKey(key)) {
                    continue;
                }
                res.add(this.parseBundleInfoEntry(key.substring(0, 10), entry.getValue()));
            }
            return res;
        }
    }

    public Boolean delete(final String id, final Boolean removeInfo) throws IOException {
        return this.delete(id, removeInfo, true);
    }

    boolean deleteDeletedBundle(final String id) throws IOException {
        // Admit only this tombstone; version-wide cancellation could stop a newer download.
        return this.deleteBundle(id, true, DeletionDownloadPolicy.KEEP, true);
    }

    public Boolean delete(final String id, final Boolean removeInfo, final boolean cancelActiveDownload) throws IOException {
        return this.deleteBundle(id, removeInfo, cancelActiveDownload ? DeletionDownloadPolicy.CANCEL : DeletionDownloadPolicy.KEEP, false);
    }

    private boolean deleteBundle(
        final String id,
        final Boolean removeInfo,
        final DeletionDownloadPolicy downloadPolicy,
        final boolean requireDeleted
    ) throws IOException {
        final File bundle;
        final BundleInfo deleted;
        final boolean shouldCancelDownload;
        final List<DownloadFinalization> runningFinalizations = new ArrayList<>();
        deleteLock.lock();
        try {
            try {
                bundle = this.getBundleDirectory(id);
            } catch (IOException e) {
                logger.error("Cannot delete bundle with invalid id");
                logger.debug("Bundle ID: " + id + ", Error: " + e.getMessage());
                return false;
            }
            deleted = this.getBundleInfo(id);
            if (this.isBundleBeingDeleted(id) || (requireDeleted && !deleted.isDeleted())) {
                return false;
            }
            if (deleted.isBuiltin() || this.getCurrentBundleId().equals(id)) {
                logger.error("Cannot delete current or builtin bundle");
                logger.debug("Bundle ID: " + id);
                return false;
            }
            final String protectedPreviewId = protectedBundleId(this.getPreviewFallbackBundle());
            if (protectedPreviewId != null && protectedPreviewId.equals(id)) {
                logger.error("Cannot delete the preview fallback bundle");
                logger.debug("Bundle ID: " + id);
                return false;
            }
            // Keep the existing activation-to-queue lock order. Queue validation and deletion
            // admission must finish together; neither lock is held during cancellation or disk removal.
            synchronized (nextBundleLock) {
                final String protectedNextId = protectedBundleId(this.getNextBundle());
                if (protectedNextId != null && protectedNextId.equals(id)) {
                    logger.error("Cannot delete the next bundle");
                    logger.debug("Bundle ID: " + id);
                    return false;
                }

                final boolean hadRegistry = this.hasStoredBundleInfo(id);
                final boolean hadFolder = bundle.exists();
                if (!hadRegistry && !hadFolder) {
                    if (this.getPendingDeleteIds().contains(id)) {
                        // Disk and registry cleanup survived, but retiring its retry record did not.
                        return this.dequeuePendingDelete(id);
                    }
                    logger.error("Cannot delete unknown bundle");
                    logger.debug("Bundle ID: " + id);
                    return false;
                }

                // Persist the ID and cancellation policy before a marker can make this deletion recoverable.
                // Download callbacks can overwrite DELETING while cancellation or disk removal is in progress.
                if (!this.enqueuePendingDelete(id, downloadPolicy)) {
                    logger.error("Failed to persist pending deletion, aborting disk delete");
                    return false;
                }
                shouldCancelDownload = !this.getPendingDeleteIds(PENDING_DELETE_NO_CANCEL_IDS).contains(id);
                if (!deleted.isDeleting()) {
                    if (!this.saveBundleInfo(id, deleted.setStatus(BundleStatus.DELETING))) {
                        logger.error("Failed to persist DELETING marker, aborting disk delete");
                        logger.debug("Bundle ID: " + id);
                        return false;
                    }
                }

                this.registerActiveDeleteAndCancelFinalizationsLocked(bundle, runningFinalizations);
            }
        } finally {
            deleteLock.unlock();
        }

        boolean completed = false;
        try {
            if (!this.cancelAndRemoveBundleDirectory(id, bundle, deleted, shouldCancelDownload, runningFinalizations)) {
                return false;
            }

            deleteLock.lock();
            try {
                final boolean finalized;
                if (Boolean.FALSE.equals(removeInfo)) {
                    finalized = this.saveBundleInfo(id, deleted.setStatus(BundleStatus.DELETED));
                } else {
                    finalized = this.saveBundleInfo(id, null);
                }
                if (!finalized) {
                    logger.error("Failed to finalize delete registry update, will retry later");
                    logger.debug("Bundle ID: " + id);
                    return false;
                }
                // Do not recreate registry metadata if only pending-record retirement needs retrying.
                completed = true;
                if (!this.dequeuePendingDelete(id)) {
                    logger.error("Failed to retire pending deletion, will retry later");
                    return false;
                }
            } finally {
                deleteLock.unlock();
            }
            this.sendStats("delete", deleted.getVersionName());
            logger.info("Bundle deleted and confirmed gone");
            logger.debug("Bundle ID: " + id);
            return true;
        } finally {
            deleteLock.lock();
            try {
                try {
                    if (!completed && !this.getBundleInfo(id).isDeleting()) {
                        // A download callback may have updated its registry while cancellation waited.
                        this.saveBundleInfo(id, deleted.setStatus(BundleStatus.DELETING));
                    }
                } finally {
                    activeBundleDeletes.remove(bundle);
                }
            } finally {
                deleteLock.unlock();
            }
        }
    }

    public Boolean delete(final String id) {
        try {
            return this.delete(id, true);
        } catch (IOException e) {
            e.printStackTrace();
            logger.info("Failed to delete bundle (" + id + ")" + "\nError:\n" + e.toString());
            return false;
        }
    }

    private static String protectedBundleId(final BundleInfo bundle) {
        return bundle != null && !bundle.isDeleted() && !bundle.isErrorStatus() && !bundle.isDeleting() ? bundle.getId() : null;
    }

    private void registerActiveDeleteAndCancelFinalizationsLocked(
        final File bundle,
        final List<DownloadFinalization> runningFinalizations
    ) {
        activeBundleDeletes.add(bundle);
        final Set<DownloadFinalization> pending = downloadFinalizations.get(bundle);
        if (pending == null) {
            return;
        }
        final Iterator<DownloadFinalization> iterator = pending.iterator();
        while (iterator.hasNext()) {
            final DownloadFinalization finalization = iterator.next();
            if (finalization.running == Thread.currentThread()) {
                // Failed verification cleans up its own bundle before reporting the failure.
                continue;
            }
            finalization.cancelled = true;
            if (finalization.running == null) {
                iterator.remove();
            } else {
                runningFinalizations.add(finalization);
            }
        }
        if (pending.isEmpty()) {
            downloadFinalizations.remove(bundle);
        }
    }

    private boolean cancelAndRemoveBundleDirectory(
        final String id,
        final File bundle,
        final BundleInfo deleted,
        final boolean shouldCancelDownload,
        final List<DownloadFinalization> runningFinalizations
    ) {
        // Cancel only the selected bundle attempt
        if (shouldCancelDownload && this.context() != null) {
            if (!DownloadWorkerManager.cancelBundleDownloadAndAwait(this.context(), id, deleted.getVersionName())) {
                logger.error("Failed to cancel active download before delete");
                return false;
            }
        }

        // WorkManager reaching a terminal state does not settle observers' queued disk work.
        // Wait outside the admission lock so unrelated activation and lifecycle calls can proceed.
        if (!runningFinalizations.isEmpty()) {
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            for (final DownloadFinalization finalization : runningFinalizations) {
                try {
                    if (!finalization.finished.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                        logger.warn("Download finalization is still running; retaining pending deletion");
                        return false;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }

        if (bundle.exists()) {
            try {
                this.deleteDirectory(bundle);
            } catch (final IOException e) {
                logger.error("Failed to delete bundle folder, will retry later");
                logger.debug("Bundle ID: " + id + ", Error: " + e.getMessage());
                return false;
            }
        }

        // Only drop registry after the folder is confirmed gone.
        if (bundle.exists()) {
            logger.error("Bundle folder still present after delete, will retry later");
            logger.debug("Bundle ID: " + id);
            return false;
        }
        return true;
    }

    private static final class AdmittedBatchDelete {

        final String id;
        final File bundle;
        final BundleInfo deleted;
        final boolean shouldCancelDownload;
        final List<DownloadFinalization> runningFinalizations;

        AdmittedBatchDelete(
            final String id,
            final File bundle,
            final BundleInfo deleted,
            final boolean shouldCancelDownload,
            final List<DownloadFinalization> runningFinalizations
        ) {
            this.id = id;
            this.bundle = bundle;
            this.deleted = deleted;
            this.shouldCancelDownload = shouldCancelDownload;
            this.runningFinalizations = runningFinalizations;
        }
    }

    private void withBundleInfoLocks(final Collection<String> ids, final Runnable action) {
        int mask = 0;
        for (final String id : ids) {
            if (id != null) {
                mask |= 1 << ((id.hashCode() & Integer.MAX_VALUE) % bundleInfoLocks.length);
            }
        }
        this.runWithBundleInfoLockMask(mask, 0, action);
    }

    private void runWithBundleInfoLockMask(final int mask, final int index, final Runnable action) {
        int next = index;
        while (next < bundleInfoLocks.length && (mask & (1 << next)) == 0) {
            next++;
        }
        if (next >= bundleInfoLocks.length) {
            action.run();
            return;
        }
        synchronized (bundleInfoLocks[next]) {
            this.runWithBundleInfoLockMask(mask, next + 1, action);
        }
    }

    private static void stageBundleInfoDeletionUpdate(final SharedPreferences.Editor prefsEditor, final String id, final BundleInfo info) {
        prefsEditor.remove(id + DOWNLOAD_GENERATION_SUFFIX);
        if (info == null || info.isDeleted()) {
            prefsEditor.remove(id + FAILURE_SETTLEMENT_SUFFIX);
            prefsEditor.remove(id + FAILURE_COUNT_SUFFIX);
            prefsEditor.remove(id + FAILURE_DETAIL_SUFFIX);
            prefsEditor.remove(id + RECOVERY_RECEIPT_SUFFIX);
        }
        if (info == null) {
            prefsEditor.remove(id + INFO_SUFFIX);
        } else {
            prefsEditor.putString(id + INFO_SUFFIX, info.setId(id).toString());
        }
    }

    /**
     * Crash-safe bulk deletion for obsolete-bundle cleanup: persists DELETING + pendingDeleteIds for all
     * eligible bundles in 1 commit(), deletes directories outside locks, then clears metadata + pendingDeleteIds
     * for confirmed removals in 1 commit(). Failed removals remain durably marked DELETING + pending.
     */
    Set<String> deleteObsoleteBundles(final Collection<String> ids) {
        return this.deleteBundlesBatch(ids, true, DeletionDownloadPolicy.CANCEL);
    }

    Set<String> deleteBundlesBatch(
        final Collection<String> candidateIds,
        final boolean removeInfo,
        final DeletionDownloadPolicy downloadPolicy
    ) {
        if (candidateIds == null || candidateIds.isEmpty() || Thread.currentThread().isInterrupted()) {
            return Collections.emptySet();
        }
        final LinkedHashSet<String> uniqueIds = new LinkedHashSet<>();
        for (final String id : candidateIds) {
            if (id != null && !id.isEmpty()) {
                uniqueIds.add(id);
            }
        }
        if (uniqueIds.isEmpty()) {
            return Collections.emptySet();
        }

        final List<AdmittedBatchDelete> admitted = new ArrayList<>();
        final Set<String> retiredAlreadyGone = new LinkedHashSet<>();

        // Phase 1: Validate guards and durably persist pendingDeleteIds + DELETING markers in ONE commit().
        deleteLock.lock();
        try {
            if (Thread.currentThread().isInterrupted()) {
                return Collections.emptySet();
            }
            final String currentId = this.getCurrentBundleId();
            final String protectedPreviewId = protectedBundleId(this.getPreviewFallbackBundle());

            synchronized (nextBundleLock) {
                final String protectedNextId = protectedBundleId(this.getNextBundle());

                final List<AdmittedBatchDelete> staged = new ArrayList<>();
                final List<String> stagedIds = new ArrayList<>();
                final List<String> alreadyGonePending = new ArrayList<>();
                final Set<String> currentPendingSnapshot = this.getPendingDeleteIds();

                for (final String id : uniqueIds) {
                    if (Thread.currentThread().isInterrupted()) {
                        return Collections.emptySet();
                    }
                    final File bundle;
                    try {
                        bundle = this.getBundleDirectory(id);
                    } catch (IOException e) {
                        logger.error("Cannot delete bundle with invalid id");
                        logger.debug("Bundle ID: " + id + ", Error: " + e.getMessage());
                        continue;
                    }
                    final BundleInfo deleted = this.getBundleInfo(id);
                    if (this.isBundleBeingDeleted(id)) {
                        continue;
                    }
                    if (deleted.isBuiltin() || deleted.isUnknown() || currentId.equals(id)) {
                        logger.error("Cannot delete current or builtin bundle");
                        logger.debug("Bundle ID: " + id);
                        continue;
                    }
                    if (protectedPreviewId != null && protectedPreviewId.equals(id)) {
                        logger.error("Cannot delete the preview fallback bundle");
                        logger.debug("Bundle ID: " + id);
                        continue;
                    }
                    if (protectedNextId != null && protectedNextId.equals(id)) {
                        logger.error("Cannot delete the next bundle");
                        logger.debug("Bundle ID: " + id);
                        continue;
                    }
                    final boolean hadRegistry = this.hasStoredBundleInfo(id);
                    final boolean hadFolder = bundle.exists();
                    if (!hadRegistry && !hadFolder) {
                        if (currentPendingSnapshot.contains(id)) {
                            alreadyGonePending.add(id);
                        } else {
                            logger.error("Cannot delete unknown bundle");
                            logger.debug("Bundle ID: " + id);
                        }
                        continue;
                    }
                    staged.add(new AdmittedBatchDelete(id, bundle, deleted, false, new ArrayList<>()));
                    stagedIds.add(id);
                }

                if (staged.isEmpty() && alreadyGonePending.isEmpty()) {
                    return Collections.emptySet();
                }

                final boolean[] admittedCommitted = new boolean[] { false };
                this.withBundleInfoLocks(stagedIds, () -> {
                    synchronized (pendingDeleteLock) {
                        final SharedPreferences.Editor admissionEditor = this.editPrefs();
                        if (admissionEditor == null || this.prefs == null) {
                            return;
                        }
                        final Set<String> pendingIds = this.getPendingDeleteIds();
                        final Set<String> noCancelIds = this.getPendingDeleteIds(PENDING_DELETE_NO_CANCEL_IDS);

                        for (final String goneId : alreadyGonePending) {
                            pendingIds.remove(goneId);
                            noCancelIds.remove(goneId);
                        }

                        final List<AdmittedBatchDelete> resolved = new ArrayList<>(staged.size());
                        for (final AdmittedBatchDelete candidate : staged) {
                            pendingIds.add(candidate.id);
                            if (downloadPolicy == DeletionDownloadPolicy.CANCEL) {
                                noCancelIds.remove(candidate.id);
                            } else if (downloadPolicy == DeletionDownloadPolicy.KEEP) {
                                noCancelIds.add(candidate.id);
                            }
                            final boolean shouldCancel = !noCancelIds.contains(candidate.id);
                            if (!candidate.deleted.isDeleting()) {
                                stageBundleInfoDeletionUpdate(
                                    admissionEditor,
                                    candidate.id,
                                    candidate.deleted.setStatus(BundleStatus.DELETING)
                                );
                            }
                            resolved.add(
                                new AdmittedBatchDelete(
                                    candidate.id,
                                    candidate.bundle,
                                    candidate.deleted,
                                    shouldCancel,
                                    candidate.runningFinalizations
                                )
                            );
                        }

                        this.writePendingDeleteIds(admissionEditor, PENDING_DELETE_IDS, pendingIds);
                        this.writePendingDeleteIds(admissionEditor, PENDING_DELETE_NO_CANCEL_IDS, noCancelIds);
                        if (!this.commitPrefs(admissionEditor)) {
                            logger.error("Failed to persist batch pending deletion markers, aborting disk delete");
                            return;
                        }
                        admittedCommitted[0] = true;
                        admitted.addAll(resolved);
                        retiredAlreadyGone.addAll(alreadyGonePending);
                    }
                });

                if (!admittedCommitted[0]) {
                    return Collections.emptySet();
                }

                for (final AdmittedBatchDelete item : admitted) {
                    this.registerActiveDeleteAndCancelFinalizationsLocked(item.bundle, item.runningFinalizations);
                }
            }
        } finally {
            deleteLock.unlock();
        }

        if (admitted.isEmpty()) {
            return retiredAlreadyGone;
        }

        // Phase 2: Cancel active downloads and remove directories outside locks.
        final List<AdmittedBatchDelete> confirmedDeleted = new ArrayList<>();
        final Set<String> confirmedIds = new LinkedHashSet<>(retiredAlreadyGone);
        final Set<String> finalizedOnDiskIds = new HashSet<>();
        boolean finalizedCommitted = false;

        try {
            for (final AdmittedBatchDelete item : admitted) {
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                final boolean removed;
                try {
                    removed = this.cancelAndRemoveBundleDirectory(
                        item.id,
                        item.bundle,
                        item.deleted,
                        item.shouldCancelDownload,
                        item.runningFinalizations
                    );
                } catch (final RuntimeException e) {
                    logger.error("Unexpected error deleting bundle, will retry later");
                    logger.debug("Bundle ID: " + item.id + ", Error: " + e.getMessage());
                    continue;
                }
                if (!removed) {
                    continue;
                }

                confirmedDeleted.add(item);
                finalizedOnDiskIds.add(item.id);
            }
        } finally {
            // SharedPreferences.commit() clears a pending interrupt. Preserve it across phase 3.
            final boolean interrupted = Thread.interrupted();
            // Phase 3: Clear registry + pendingDeleteIds for confirmed removals in ONE commit(),
            // repair any overwritten DELETING markers on failed items, and release activeBundleDeletes.
            deleteLock.lock();
            try {
                try {
                    if (!confirmedDeleted.isEmpty()) {
                        final List<String> confirmedIdList = new ArrayList<>(confirmedDeleted.size());
                        for (final AdmittedBatchDelete item : confirmedDeleted) {
                            confirmedIdList.add(item.id);
                        }
                        final boolean[] ok = new boolean[] { false };
                        this.withBundleInfoLocks(confirmedIdList, () -> {
                            synchronized (pendingDeleteLock) {
                                final SharedPreferences.Editor finalizeEditor = this.editPrefs();
                                if (finalizeEditor == null || this.prefs == null) {
                                    return;
                                }
                                final Set<String> pendingIds = this.getPendingDeleteIds();
                                final Set<String> noCancelIds = this.getPendingDeleteIds(PENDING_DELETE_NO_CANCEL_IDS);
                                for (final AdmittedBatchDelete item : confirmedDeleted) {
                                    if (!removeInfo) {
                                        stageBundleInfoDeletionUpdate(
                                            finalizeEditor,
                                            item.id,
                                            item.deleted.setStatus(BundleStatus.DELETED)
                                        );
                                    } else {
                                        stageBundleInfoDeletionUpdate(finalizeEditor, item.id, null);
                                    }
                                    pendingIds.remove(item.id);
                                    noCancelIds.remove(item.id);
                                }
                                this.writePendingDeleteIds(finalizeEditor, PENDING_DELETE_IDS, pendingIds);
                                this.writePendingDeleteIds(finalizeEditor, PENDING_DELETE_NO_CANCEL_IDS, noCancelIds);
                                ok[0] = this.commitPrefs(finalizeEditor);
                            }
                        });
                        finalizedCommitted = ok[0];
                        if (!finalizedCommitted) {
                            logger.error("Failed to finalize batch delete registry update, will retry later");
                        }
                    }

                    final List<AdmittedBatchDelete> needMarkerRepair = new ArrayList<>();
                    final List<String> repairIds = new ArrayList<>();
                    for (final AdmittedBatchDelete item : admitted) {
                        if (!finalizedOnDiskIds.contains(item.id) && !this.getBundleInfo(item.id).isDeleting()) {
                            needMarkerRepair.add(item);
                            repairIds.add(item.id);
                        }
                    }
                    if (!needMarkerRepair.isEmpty()) {
                        this.withBundleInfoLocks(repairIds, () -> {
                            final SharedPreferences.Editor repairEditor = this.editPrefs();
                            if (repairEditor == null) {
                                return;
                            }
                            for (final AdmittedBatchDelete item : needMarkerRepair) {
                                stageBundleInfoDeletionUpdate(repairEditor, item.id, item.deleted.setStatus(BundleStatus.DELETING));
                            }
                            this.commitPrefs(repairEditor);
                        });
                    }
                } finally {
                    for (final AdmittedBatchDelete item : admitted) {
                        activeBundleDeletes.remove(item.bundle);
                    }
                }
            } finally {
                deleteLock.unlock();
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        if (finalizedCommitted) {
            for (final AdmittedBatchDelete item : confirmedDeleted) {
                confirmedIds.add(item.id);
                this.sendStats("delete", item.deleted.getVersionName());
                logger.info("Bundle deleted and confirmed gone");
                logger.debug("Bundle ID: " + item.id);
            }
        }
        return confirmedIds;
    }

    /**
     * Resume incomplete deletes. Safe across app kill / OOM because
     * batch deletion marks DELETING + pendingDeleteIds before disk work and only clears registry after confirm.
     */
    public void drainPendingDeletes() {
        this.drainPendingDeletes(null);
    }

    Set<String> drainPendingDeletes(final LaunchPrefsSnapshot snapshot) {
        if (Thread.currentThread().isInterrupted()) {
            return Collections.emptySet();
        }
        final LinkedHashSet<String> pendingIds = new LinkedHashSet<>();
        final List<BundleInfo> bundles = snapshot != null ? snapshot.bundles : this.list(true);
        for (final BundleInfo info : bundles) {
            if (info != null && info.isDeleting() && info.getId() != null && !info.getId().isEmpty()) {
                pendingIds.add(info.getId());
            }
        }
        pendingIds.addAll(this.getPendingDeleteIds());
        if (pendingIds.isEmpty()) {
            return Collections.emptySet();
        }
        logger.info("Resuming pending deletes for " + pendingIds.size() + " bundle(s)");
        return this.deleteBundlesBatch(pendingIds, true, DeletionDownloadPolicy.RESUME);
    }

    private Set<String> getPendingDeleteIds() {
        return this.getPendingDeleteIds(PENDING_DELETE_IDS);
    }

    private Set<String> getPendingDeleteIds(final String key) {
        synchronized (pendingDeleteLock) {
            final Set<String> ids = new LinkedHashSet<>();
            if (this.prefs == null) {
                return ids;
            }
            final String raw = this.prefs.getString(key, "");
            if (raw == null || raw.isEmpty()) {
                return ids;
            }
            for (final String part : raw.split(",")) {
                if (!part.isEmpty()) {
                    ids.add(part);
                }
            }
            return ids;
        }
    }

    private boolean enqueuePendingDelete(final String id) {
        return this.enqueuePendingDelete(id, DeletionDownloadPolicy.RESUME);
    }

    private boolean enqueuePendingDelete(final String id, final DeletionDownloadPolicy downloadPolicy) {
        final SharedPreferences.Editor pendingEditor = this.editPrefs();
        if (id == null || id.isEmpty() || pendingEditor == null || this.prefs == null) {
            return false;
        }
        synchronized (pendingDeleteLock) {
            final Set<String> ids = this.getPendingDeleteIds();
            final Set<String> noCancelIds = this.getPendingDeleteIds(PENDING_DELETE_NO_CANCEL_IDS);
            ids.add(id);
            if (downloadPolicy == DeletionDownloadPolicy.CANCEL) {
                noCancelIds.remove(id);
            } else if (downloadPolicy == DeletionDownloadPolicy.KEEP) {
                noCancelIds.add(id);
            }
            // Recovery retains the recorded policy; a new request replaces it before disk work.
            this.writePendingDeleteIds(pendingEditor, PENDING_DELETE_IDS, ids);
            this.writePendingDeleteIds(pendingEditor, PENDING_DELETE_NO_CANCEL_IDS, noCancelIds);
            return this.commitPrefs(pendingEditor);
        }
    }

    private boolean dequeuePendingDelete(final String id) {
        final SharedPreferences.Editor pendingEditor = this.editPrefs();
        if (id == null || id.isEmpty() || pendingEditor == null || this.prefs == null) {
            return false;
        }
        synchronized (pendingDeleteLock) {
            final Set<String> ids = this.getPendingDeleteIds();
            final Set<String> noCancelIds = this.getPendingDeleteIds(PENDING_DELETE_NO_CANCEL_IDS);
            ids.remove(id);
            noCancelIds.remove(id);
            this.writePendingDeleteIds(pendingEditor, PENDING_DELETE_IDS, ids);
            this.writePendingDeleteIds(pendingEditor, PENDING_DELETE_NO_CANCEL_IDS, noCancelIds);
            return this.commitPrefs(pendingEditor);
        }
    }

    private void writePendingDeleteIds(final SharedPreferences.Editor pendingEditor, final String key, final Set<String> ids) {
        if (ids.isEmpty()) {
            pendingEditor.remove(key);
        } else {
            pendingEditor.putString(key, String.join(",", ids));
        }
    }

    private File getBundleDirectory(final String id) throws IOException {
        return resolveBundleDirectory(this.documentsDir, id);
    }

    private boolean isBundleBeingDeleted(final String id) {
        if (activeBundleDeletes.isEmpty()) {
            return false;
        }
        try {
            return activeBundleDeletes.contains(this.getBundleDirectory(id));
        } catch (IOException e) {
            return false;
        }
    }

    boolean hasListedBundleEntry(final String id) {
        if (id == null || id.isEmpty()) {
            return false;
        }
        if (id.indexOf('/') >= 0 || id.indexOf('\\') >= 0 || ".".equals(id) || "..".equals(id)) {
            return false;
        }
        if (this.documentsDir == null) {
            return this.bundleExists(id);
        }
        final File destHot = new File(this.documentsDir, bundleDirectory);
        if (!destHot.exists()) {
            return false;
        }
        final File entry = new File(destHot, id);
        if (!entry.exists()) {
            return false;
        }
        try {
            resolveBundleDirectory(this.documentsDir, id);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    boolean bundleExists(final String id) {
        if (id != null && this.isBundleBeingDeleted(id)) {
            return false;
        }
        final File bundle;
        try {
            bundle = this.getBundleDirectory(id);
        } catch (IOException e) {
            return false;
        }
        final BundleInfo bundleInfo = this.getBundleInfo(id);
        return (
            bundle.isDirectory() &&
            bundle.exists() &&
            new File(bundle.getPath(), "/index.html").exists() &&
            !bundleInfo.isDeleted() &&
            !bundleInfo.isDeleting()
        );
    }

    static final class ResetState {

        final String currentBundlePath;
        final String fallbackBundleId;
        final String nextBundleId;

        ResetState(final String currentBundlePath, final String fallbackBundleId, final String nextBundleId) {
            this.currentBundlePath = currentBundlePath;
            this.fallbackBundleId = fallbackBundleId;
            this.nextBundleId = nextBundleId;
        }
    }

    ResetState captureResetState() {
        return new ResetState(
            this.getCurrentBundlePath(),
            this.prefs.getString(FALLBACK_VERSION, BundleInfo.ID_BUILTIN),
            this.prefs.getString(NEXT_VERSION, null)
        );
    }

    void restoreResetState(final ResetState state) {
        final String currentBundlePath =
            state.currentBundlePath == null || state.currentBundlePath.trim().isEmpty() ? "public" : state.currentBundlePath;
        final String fallbackBundleId =
            state.fallbackBundleId == null || state.fallbackBundleId.isEmpty() ? BundleInfo.ID_BUILTIN : state.fallbackBundleId;

        deleteLock.lock();
        try {
            synchronized (nextBundleLock) {
                final SharedPreferences.Editor prefsEditor = this.editPrefs();
                if (prefsEditor == null) {
                    return;
                }
                final String targetNext = state.nextBundleId == null || state.nextBundleId.isEmpty() ? null : state.nextBundleId;
                prefsEditor.putString(this.CAP_SERVER_PATH, currentBundlePath);
                prefsEditor.putString(FALLBACK_VERSION, fallbackBundleId);
                if (targetNext == null) {
                    prefsEditor.remove(NEXT_VERSION);
                } else {
                    prefsEditor.putString(NEXT_VERSION, targetNext);
                }
                if (prefs != null && PROCESS_ID.equals(prefs.getString(RESET_STAGING_PROCESS, null))) {
                    // Restore selection, never publication authority. Pre-reset workers may already
                    // have observed the durable cutoff and stopped. A fresh generation also excludes
                    // work admitted during reload, even across another reset or a process restart.
                    prefsEditor.remove(RESET_STAGING_PROCESS);
                    if (!commitResetMarker(prefsEditor)) logger.warn("Could not persist reset rollback and manifest cutoff");
                } else {
                    this.commitPrefs(prefsEditor);
                }
            }
        } finally {
            deleteLock.unlock();
        }
    }

    void restoreResetStatePreservingNextBundle(final ResetState state) {
        this.restoreResetStatePreservingNextBundle(state, null);
    }

    /**
     * Restores the live bundle path and fallback from {@code state} after verifying the target bundle still exists under
     * {@code deleteLock}. Preserves any currently queued {@code next} bundle atomically under {@code nextBundleLock}; if the
     * queue is still empty and {@code fallbackNextBundleId} is non-empty and available, restores that queued bundle.
     */
    void restoreResetStatePreservingNextBundle(final ResetState state, final String fallbackNextBundleId) {
        deleteLock.lock();
        try {
            final String previousPath = state.currentBundlePath;
            final boolean builtin = previousPath == null || previousPath.trim().isEmpty() || previousPath.equals("public");
            final String previousBundleId = builtin ? null : previousPath.substring(previousPath.lastIndexOf('/') + 1);
            final BundleInfo previousBundleInfo;
            final boolean targetAvailable;
            if (builtin) {
                previousBundleInfo = null;
                targetAvailable = true;
            } else {
                // Capture metadata before bundleExists() so a malformed row removed as ERROR on this first read is
                // preserved if fallbackNextBundleId refers to the same bundle.
                synchronized (bundleInfoLockFor(previousBundleId)) {
                    previousBundleInfo = this.getBundleInfo(previousBundleId);
                    targetAvailable = this.bundleExists(previousBundleId);
                }
            }
            final ResetState target = targetAvailable ? state : new ResetState("public", BundleInfo.ID_BUILTIN, state.nextBundleId);
            synchronized (nextBundleLock) {
                final String rawRejected = this.prefs != null ? this.prefs.getString(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID, null) : null;
                final String rejectedNextId = rawRejected == null || rawRejected.isEmpty() ? null : rawRejected;
                final BundleInfo next = this.getNextBundle();
                if (next != null) {
                    final String resolvedNextBundleId = next.getId();
                    final ResetState resolvedState =
                        target == state && Objects.equals(state.nextBundleId, resolvedNextBundleId)
                            ? state
                            : new ResetState(target.currentBundlePath, target.fallbackBundleId, resolvedNextBundleId);
                    this.restoreResetState(resolvedState);
                } else if (
                    fallbackNextBundleId != null && !fallbackNextBundleId.isEmpty() && !fallbackNextBundleId.equals(rejectedNextId)
                ) {
                    if (BundleInfo.ID_BUILTIN.equals(fallbackNextBundleId)) {
                        final ResetState resolvedState =
                            target == state && Objects.equals(state.nextBundleId, fallbackNextBundleId)
                                ? state
                                : new ResetState(target.currentBundlePath, target.fallbackBundleId, fallbackNextBundleId);
                        this.restoreResetState(resolvedState);
                    } else {
                        // Hold bundleInfoLockFor(fallbackNextBundleId) from metadata validation through the queue commit
                        // (deleteLock -> nextBundleLock -> bundleInfoLockFor(id)) so concurrent setBundleError cannot
                        // race the eligibility check. Require a stored metadata row (so a malformed row already removed
                        // by an earlier read such as list() is never requeued as synthetic PENDING) and preserve any
                        // malformed-metadata ERROR observed above when previousBundleId matches fallbackNextBundleId.
                        synchronized (bundleInfoLockFor(fallbackNextBundleId)) {
                            final boolean hasStoredInfo = this.hasStoredBundleInfo(fallbackNextBundleId);
                            final BundleInfo fallbackInfo =
                                previousBundleInfo != null &&
                                previousBundleInfo.isErrorStatus() &&
                                fallbackNextBundleId.equals(previousBundleId)
                                    ? previousBundleInfo
                                    : this.getBundleInfo(fallbackNextBundleId);
                            final boolean eligible =
                                hasStoredInfo &&
                                !this.isBundleBeingDeleted(fallbackNextBundleId) &&
                                !fallbackInfo.isErrorStatus() &&
                                !fallbackInfo.isDeleted() &&
                                !fallbackInfo.isDeleting() &&
                                !this.isVersionBelowBuiltin(fallbackInfo.getVersionName()) &&
                                this.bundleExists(fallbackNextBundleId);
                            final String resolvedNextBundleId = eligible ? fallbackNextBundleId : null;
                            final ResetState resolvedState =
                                target == state && Objects.equals(state.nextBundleId, resolvedNextBundleId)
                                    ? state
                                    : new ResetState(target.currentBundlePath, target.fallbackBundleId, resolvedNextBundleId);
                            this.restoreResetState(resolvedState);
                        }
                    }
                } else {
                    final ResetState resolvedState =
                        target == state && state.nextBundleId == null
                            ? state
                            : new ResetState(target.currentBundlePath, target.fallbackBundleId, null);
                    this.restoreResetState(resolvedState);
                }
            }
        } finally {
            deleteLock.unlock();
        }
    }

    void restoreResetStateRollbackTargets(final ResetState state) {
        final String fallbackBundleId =
            state.fallbackBundleId == null || state.fallbackBundleId.isEmpty() ? BundleInfo.ID_BUILTIN : state.fallbackBundleId;

        synchronized (nextBundleLock) {
            final SharedPreferences.Editor prefsEditor = this.editPrefs();
            if (prefsEditor == null) {
                return;
            }
            final String targetNext = state.nextBundleId == null || state.nextBundleId.isEmpty() ? null : state.nextBundleId;
            prefsEditor.putString(FALLBACK_VERSION, fallbackBundleId);
            if (targetNext == null) {
                prefsEditor.remove(NEXT_VERSION);
            } else {
                prefsEditor.putString(NEXT_VERSION, targetNext);
            }
            this.commitPrefs(prefsEditor);
        }
    }

    void preserveFallbackForWatchdog(final ResetState state) {
        final String fallbackBundleId =
            state.fallbackBundleId == null || state.fallbackBundleId.isEmpty() ? BundleInfo.ID_BUILTIN : state.fallbackBundleId;
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor != null) {
            prefsEditor.putString(FALLBACK_VERSION, fallbackBundleId);
            this.commitPrefs(prefsEditor);
        }
    }

    boolean prepareResetStateForTransition() {
        return prepareResetState(BundleSwitch.RESET_BEFORE_RELOAD);
    }

    private boolean prepareResetState(BundleSwitch mode) {
        if (!this.setCurrentBundle(new File("public"), mode)) {
            logger.warn("Reset staging failed to persist the manifest cutoff");
            return false;
        }
        this.setFallbackBundle(null);
        this.setNextBundle(null);
        return true;
    }

    void prepareBuiltinTransition() {
        this.setCurrentBundle(new File("public"));
        this.setFallbackBundle(null);
    }

    static final String RESET_MARKER_WARNING =
        "Reset applied, but the reset marker could not be saved. Older manifest downloads may resume after restart.";

    // Advance twice under deleteLock, which also guards publication of PENDING. Staging protects
    // against process death, then finalization or rollback covers work queued during reload.
    // Reusing a generation could authorize an older request on a later reset.
    private boolean commitResetMarker(SharedPreferences.Editor reset) {
        reset.putLong(RESET_GENERATION, prefs.getLong(RESET_GENERATION, 0) + 1);
        return this.commitPrefs(reset);
    }

    boolean finalizeResetTransition(final String previousBundleName, final boolean internal) {
        boolean markerSaved = false;
        // Revoke active cold publishers under the same lock as the PENDING commit.
        // WorkManager cancellation alone may arrive after the final stop check.
        File root = documentsDir == null ? null : new File(documentsDir, bundleDirectory);
        if (root != null) {
            try {
                root = root.getCanonicalFile();
            } catch (IOException error) {
                logger.warn("Cannot resolve reset directory: " + error.getMessage());
            }
        }
        deleteLock.lock();
        try {
            // Also revoke requests queued during reload and confirm persistence for the caller.
            if (prefs != null) {
                SharedPreferences.Editor reset = prefs.edit();
                reset.remove(RESET_STAGING_PROCESS);
                markerSaved = commitResetMarker(reset);
            }
            if (root != null) {
                for (var entry : downloadFinalizations.entrySet()) {
                    if (!root.equals(entry.getKey().getParentFile())) continue;
                    for (DownloadFinalization owner : entry.getValue()) {
                        if (owner.recoveryStopped != null && !owner.published) owner.cancelled = true;
                    }
                }
            }
        } finally {
            deleteLock.unlock();
        }
        if (this.context() != null) {
            DownloadWorkerManager.cancelAllDownloads(this.context());
        }
        if (!markerSaved && logger != null) logger.warn(RESET_MARKER_WARNING);
        if (!internal) {
            this.finalizeBuiltinUpdate(previousBundleName);
        }
        return markerSaved;
    }

    void finalizeBuiltinUpdate(final String previousBundleName) {
        // Automatic builtin updates may overlap newer downloads; only an explicit reset cancels all work.
        this.sendStats("reset", this.getCurrentBundle().getVersionName(), previousBundleName);
    }

    boolean canSet(final BundleInfo bundle) {
        return bundle != null && !bundle.isErrorStatus() && (bundle.isBuiltin() || this.bundleExists(bundle.getId()));
    }

    /** Activates a stored bundle through the same version-floor checks as activation by id. */
    public Boolean set(final BundleInfo bundle) {
        return this.set(bundle.getId());
    }

    boolean setQueuedBundle(final BundleInfo bundle) {
        if (!bundle.isBuiltin()) {
            return this.set(bundle);
        }
        this.prepareBuiltinTransition();
        // The installing worker finalizes statistics and its own queue entry after reload succeeds.
        return true;
    }

    /** Activates a stored bundle only when its version satisfies builtinMinimum; builtin reset remains available. */
    public Boolean set(final String id) {
        deleteLock.lock();
        try {
            final BundleInfo newBundle = this.getBundleInfo(id);
            if ((id != null && this.isBundleBeingDeleted(id)) || newBundle.isDeleting() || hasUnpublishedDownloadFinalizationLocked(id)) {
                return false;
            }
            if (newBundle.isBuiltin()) {
                this.reset();
                return true;
            }
            final File bundle;
            try {
                bundle = this.getBundleDirectory(id);
            } catch (IOException e) {
                logger.error("Invalid bundle id");
                logger.debug("Bundle ID: " + id + ", Error: " + e.getMessage());
                this.setBundleStatus(id, BundleStatus.ERROR);
                this.sendStats("set_fail", newBundle.getVersionName());
                return false;
            }
            logger.info("Setting next active bundle: " + id);
            if (this.bundleExists(id)) {
                try {
                    this.requireVersionNotBelowBuiltin(newBundle.getVersionName());
                } catch (IOException e) {
                    return false;
                }
                var currentBundleName = this.getCurrentBundle().getVersionName();
                this.setCurrentBundle(bundle);
                this.setBundleStatus(id, BundleStatus.PENDING);
                this.sendStats("set", newBundle.getVersionName(), currentBundleName);
                return true;
            }
            this.setBundleStatus(id, BundleStatus.ERROR);
            this.sendStats("set_fail", newBundle.getVersionName());
            return false;
        } finally {
            deleteLock.unlock();
        }
    }

    /** Stages an installable pending bundle without mutating state when the native version floor rejects it. */
    boolean stagePendingReload(final BundleInfo bundle) {
        deleteLock.lock();
        try {
            if (
                bundle == null ||
                bundle.isBuiltin() ||
                hasUnpublishedDownloadFinalizationLocked(bundle.getId()) ||
                !this.bundleExists(bundle.getId())
            ) {
                return false;
            }
            try {
                this.requireVersionNotBelowBuiltin(bundle.getVersionName());
                this.setCurrentBundle(this.getBundleDirectory(bundle.getId()));
                return true;
            } catch (IOException e) {
                return false;
            }
        } finally {
            deleteLock.unlock();
        }
    }

    boolean stagePreviewFallbackReload(final BundleInfo bundle) {
        return this.stagePreviewFallbackReloadPath(bundle) != null;
    }

    /**
     * Stages {@code bundle} as the preview fallback to reload, and returns the bundle path it stored:
     * what a page that loaded that fallback shows, whatever the current bundle preference reads later.
     * Null when nothing was staged. The path is captured with the staging, so a preview exit compares a
     * newer load against exactly what it staged.
     */
    String stagePreviewFallbackReloadPath(final BundleInfo bundle) {
        deleteLock.lock();
        try {
            if (bundle == null || bundle.isErrorStatus()) {
                return null;
            }
            final File staged;
            if (bundle.isBuiltin()) {
                staged = new File("public");
            } else {
                if (hasUnpublishedDownloadFinalizationLocked(bundle.getId()) || !this.bundleExists(bundle.getId())) {
                    return null;
                }
                try {
                    staged = this.getBundleDirectory(bundle.getId());
                } catch (IOException e) {
                    return null;
                }
            }
            this.setCurrentBundle(staged);
            return staged.getPath();
        } finally {
            deleteLock.unlock();
        }
    }

    void finalizePendingReload(final BundleInfo bundle, final String previousBundleName) {
        if (bundle == null || bundle.isBuiltin()) {
            return;
        }
        this.sendStats("set", bundle.getVersionName(), previousBundleName);
    }

    public void autoReset(final String currentNativeBuildVersion) {
        this.autoReset(currentNativeBuildVersion, true);
    }

    /** Enforces the floor on the final restored startup bundle without deleting retained bundle files or metadata. */
    void enforceStartupVersionFloor() {
        // Same lock as set(): a headless worker that installs a compatible bundle waits for this check and fallback,
        // so the fallback can never overwrite a bundle that became current after the read below.
        deleteLock.lock();
        try {
            final BundleInfo currentBundle = this.getCurrentBundle();
            if (currentBundle.isBuiltin()) {
                return;
            }
            try {
                this.requireVersionNotBelowBuiltin(currentBundle.getVersionName());
            } catch (IOException e) {
                logger.info("Stored startup bundle is below the native version. Falling back to builtin.");
                // Like reset(), but a distinct queued update stays pending (its activation runs its own floor check) and
                // downloads keep running: only an explicit reset cancels unrelated work. The reset stat is still sent.
                this.clearNextBundleIfMatches(currentBundle.getId());
                this.prepareBuiltinTransition();
                this.finalizeBuiltinUpdate(currentBundle.getVersionName());
            }
        } finally {
            deleteLock.unlock();
        }
    }

    public void autoReset(final String currentNativeBuildVersion, final boolean resetWhenNativeVersionChanged) {
        final BundleInfo currentBundle = this.getCurrentBundle();
        if (!currentBundle.isBuiltin() && !this.bundleExists(currentBundle.getId())) {
            logger.info("Folder at bundle path does not exist. Triggering reset.");
            this.reset();
            return;
        }
        String bundlePath = this.prefs.getString(this.CAP_SERVER_PATH, null);
        if (shouldResetForForeignBundle(bundlePath, currentBundle.isBuiltin(), this.hasStoredBundleInfo(currentBundle.getId()))) {
            logger.info("Current bundle id is not one of the bundle ids stored by this plugin. Triggering reset.");
            this.reset();
            return;
        }
        final String previousNativeBuildVersion = this.getStoredNativeBuildVersion();
        if (
            resetWhenNativeVersionChanged &&
            !previousNativeBuildVersion.isEmpty() &&
            currentNativeBuildVersion != null &&
            !currentNativeBuildVersion.isEmpty() &&
            !Objects.equals(previousNativeBuildVersion, currentNativeBuildVersion)
        ) {
            logger.info(
                "Stored native build version " +
                    previousNativeBuildVersion +
                    " does not match current native build version " +
                    currentNativeBuildVersion +
                    ". Triggering reset."
            );
            this.reset();
        }
    }

    private String getStoredNativeBuildVersion() {
        if (this.prefs == null) {
            return "";
        }
        String previousNativeBuildVersion = this.prefs.getString("LatestNativeBuildVersion", "");
        if (previousNativeBuildVersion == null || previousNativeBuildVersion.isEmpty()) {
            previousNativeBuildVersion = this.prefs.getString("LatestVersionNative", "");
        }
        return previousNativeBuildVersion == null ? "" : previousNativeBuildVersion;
    }

    public void reset() {
        this.reset(false);
    }

    public void setSuccess(final BundleInfo bundle, Boolean autoDeletePrevious) {
        final String bundleId = bundle.getId();
        final String versionName = bundle.getVersionName();
        final boolean persistBundleInfo = bundleId != null && !bundle.isBuiltin() && !bundle.isUnknown();

        final BundleInfo fallback = this.getFallbackBundle();
        final BundleInfo previewFallback = this.getPreviewFallbackBundle();
        final boolean fallbackIsPreviewFallback = previewFallback != null && previewFallback.getId().equals(fallback.getId());
        logger.debug("Fallback bundle is: " + fallback);
        logger.info("Version successfully loaded: " + versionName);
        // Only attempt to delete when the fallback is a different bundle than the
        // currently loaded one. Otherwise we spam logs with "Cannot delete <id>"
        // because delete() protects the current bundle from removal.
        final String previousFallbackId = fallback.getId();
        final String previousFallbackVersion = fallback.getVersionName();
        final BundleInfo nextBundle = this.getNextBundle();
        final boolean previousIsNext =
            nextBundle != null &&
            previousFallbackId != null &&
            previousFallbackId.equals(nextBundle.getId()) &&
            !nextBundle.isDeleted() &&
            !nextBundle.isErrorStatus() &&
            !nextBundle.isDeleting();
        final boolean shouldDeletePrevious =
            Boolean.TRUE.equals(autoDeletePrevious) &&
            !fallback.isBuiltin() &&
            previousFallbackId != null &&
            !previousFallbackId.equals(bundleId) &&
            !fallbackIsPreviewFallback &&
            !previousIsNext;
        if (shouldDeletePrevious) {
            // A restart after DELETING must already see SUCCESS for the replacement.
            if (persistBundleInfo) {
                this.setBundleStatus(bundleId, BundleStatus.SUCCESS);
            }
            // Persist DELETING (or durable retry queue) BEFORE switching fallback so a crash never orphans previousFallbackId.
            if (!this.saveBundleInfo(previousFallbackId, fallback.setStatus(BundleStatus.DELETING))) {
                logger.error("Failed to persist DELETING for previous bundle; queueing durable retry");
                logger.debug("Bundle ID: " + previousFallbackId);
                this.enqueuePendingDelete(previousFallbackId);
            }
        }
        if (persistBundleInfo) {
            synchronized (bundleInfoLockFor(bundleId)) {
                this.commitSuccessStateLocked(bundleId, versionName, true);
            }
        } else {
            this.commitSuccessStateLocked(bundleId, versionName, false);
        }
        if (shouldDeletePrevious) {
            final String asyncPreviousFallbackId = previousFallbackId;
            final String asyncPreviousFallbackVersion = previousFallbackVersion;
            io.execute(() -> {
                if (this.context() != null) {
                    if (
                        !DownloadWorkerManager.cancelBundleDownloadAndAwait(
                            this.context(),
                            asyncPreviousFallbackId,
                            asyncPreviousFallbackVersion
                        )
                    ) {
                        logger.error("Failed to cancel previous version download before delete");
                        return;
                    }
                }
                try {
                    final Boolean res = this.delete(asyncPreviousFallbackId, true, false);
                    if (Boolean.TRUE.equals(res)) {
                        logger.info("Deleted previous bundle: " + asyncPreviousFallbackVersion);
                    } else {
                        logger.debug("Previous bundle delete incomplete, will retry: " + asyncPreviousFallbackId);
                    }
                } catch (final IOException e) {
                    logger.error("Failed to delete previous bundle: " + asyncPreviousFallbackId + " " + e.getMessage());
                }
            });
        }
    }

    private void commitSuccessStateLocked(final String bundleId, final String versionName, final boolean persistBundleInfo) {
        final boolean repairDisk = this.needsPrefsCommitRepair();
        BundleInfo updatedBundleInfo = null;
        boolean clearDownloadGeneration = false;
        if (persistBundleInfo) {
            logger.debug("Setting status for bundle [" + bundleId + "] to " + BundleStatus.SUCCESS);
            final String downloadGenKey = bundleId + DOWNLOAD_GENERATION_SUFFIX;
            clearDownloadGeneration = this.prefs == null || this.prefs.contains(downloadGenKey);
            final String storedJson = this.prefs != null ? this.prefs.getString(bundleId + INFO_SUFFIX, null) : null;
            BundleInfo parsedExisting = null;
            if (storedJson != null && !storedJson.isEmpty()) {
                try {
                    parsedExisting = BundleInfo.fromJSON(storedJson);
                } catch (JSONException ignored) {
                    // Fall through to getBundleInfo() which logs and clears corrupted JSON.
                }
            }
            if (
                repairDisk ||
                parsedExisting == null ||
                parsedExisting.getStatus() != BundleStatus.SUCCESS ||
                !bundleId.equals(parsedExisting.getId())
            ) {
                final BundleInfo currentInfo = parsedExisting != null ? parsedExisting : this.getBundleInfo(bundleId);
                updatedBundleInfo = currentInfo.setStatus(BundleStatus.SUCCESS).setId(bundleId);
            }
        }

        final boolean retryDirty = versionName != null && !versionName.isEmpty() && this.hasIncompleteDownloadRetryState(versionName);
        final boolean interruptedDirty = this.hasInterruptedDownloadBundleKey(bundleId);
        final boolean fallbackDirty = repairDisk || this.isFallbackBundleDirty(bundleId);

        if (!repairDisk && updatedBundleInfo == null && !clearDownloadGeneration && !retryDirty && !interruptedDirty && !fallbackDirty) {
            return;
        }

        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null) {
            return;
        }
        if (clearDownloadGeneration) {
            prefsEditor.remove(bundleId + DOWNLOAD_GENERATION_SUFFIX);
        }
        if (updatedBundleInfo != null) {
            final String jsonString = updatedBundleInfo.toString();
            logger.debug("Storing info for bundle [" + bundleId + "] " + updatedBundleInfo.getClass().getName() + " -> " + jsonString);
            prefsEditor.putString(bundleId + INFO_SUFFIX, jsonString);
        }
        if (retryDirty) {
            this.stageResetIncompleteDownloadRetryCount(prefsEditor, versionName);
        }
        if (interruptedDirty) {
            this.stageClearInterruptedDownloadBundle(prefsEditor, bundleId);
        }
        if (fallbackDirty) {
            prefsEditor.putString(FALLBACK_VERSION, bundleId);
        }
        this.commitPrefs(prefsEditor);
    }

    public void setError(final BundleInfo bundle) {
        this.setBundleStatus(bundle.getId(), BundleStatus.ERROR);
    }

    public void reset(final boolean internal) {
        logger.debug("reset: " + internal);
        final String currentBundleName = this.getCurrentBundle().getVersionName();
        this.prepareResetState(BundleSwitch.NATIVE_RESET);
        // Native callers must finish applying the builtin path even if revocation
        // could not be persisted. The JS reset path checks the result directly.
        this.finalizeResetTransition(currentBundleName, internal);
    }

    private JSONObject createInfoObject() throws JSONException {
        return this.createInfoObject(null);
    }

    private JSONObject createInfoObject(final String appIdOverride) throws JSONException {
        JSONObject json = new JSONObject();
        json.put("platform", "android");
        json.put("device_id", this.deviceID);
        json.put("app_id", appIdOverride == null || appIdOverride.trim().isEmpty() ? this.appId : appIdOverride);
        json.put("custom_id", this.customId);
        json.put("version_build", this.versionBuild);
        json.put("version_code", this.versionCode);
        json.put("version_os", this.versionOs);
        json.put("version_name", this.getCurrentBundle().getVersionName());
        json.put("plugin_version", this.pluginVersion);
        json.put("is_emulator", this.isEmulator());
        json.put("is_prod", this.isProd());
        json.put("install_source", this.getInstallSource());
        json.put("defaultChannel", this.defaultChannel);

        // Add encryption key ID if encryption is enabled (use cached value)
        if (!this.cachedKeyId.isEmpty()) {
            json.put("key_id", this.cachedKeyId);
        }

        return json;
    }

    private static final class RemoteBlockResult {

        final boolean blocked;
        final String error;
        final String message;

        RemoteBlockResult(final boolean blocked, final String error, final String message) {
            this.blocked = blocked;
            this.error = error;
            this.message = message;
        }
    }

    /**
     * Handle HTTP 429 responses by honouring Retry-After / rateLimitResetAt.
     * All 429s use the same temporary client block — no sticky latch until restart.
     */
    private RemoteBlockResult checkAndHandleRateLimitResponse(Response response, String responseData) {
        if (response == null || response.code() != 429) {
            return new RemoteBlockResult(false, "", "");
        }

        final String parsedError = parseRemoteError(responseData);
        final String parsedMessage = parseRemoteMessage(responseData);
        final String errorCode = parsedError.isEmpty() ? "too_many_requests" : parsedError;
        final String message = parsedMessage.isEmpty() ? "Too many requests" : parsedMessage;

        final long retryUntilMs = resolveRateLimitBlockedUntilMs(response, responseData);
        synchronized (rateLimitStateLock) {
            if (retryUntilMs > rateLimitBlockedUntilMs) {
                rateLimitBlockedUntilMs = retryUntilMs;
                rateLimitBlockedError = errorCode;
                rateLimitBlockedMessage = message;
            } else if (rateLimitBlockedUntilMs <= 0L) {
                rateLimitBlockedError = errorCode;
                rateLimitBlockedMessage = message;
            }
        }

        // Claim last, and only when there is somewhere to send it, so a 429 burst with no
        // stats URL does not claim and release the latch once per response.
        if ("too_many_requests".equals(errorCode) && !this.previewSession && this.hasStatsUrl() && claimRateLimitStatistic()) {
            sendRateLimitStatistic();
        }

        final long nowMs = System.currentTimeMillis();
        final long retryAfter = Math.max(0L, (Math.max(retryUntilMs, nowMs) - nowMs + 999L) / 1000L);
        logger.warn("Received 429 (" + errorCode + "). Honouring Retry-After: " + retryAfter + "s.");
        return new RemoteBlockResult(true, errorCode, message);
    }

    private String parseRemoteError(final String responseData) {
        if (responseData == null || responseData.isEmpty()) {
            return "";
        }
        try {
            final JSONObject json = new JSONObject(responseData);
            return json.optString("error", "");
        } catch (JSONException ignored) {
            return "";
        }
    }

    private String parseRemoteMessage(final String responseData) {
        if (responseData == null || responseData.isEmpty()) {
            return "";
        }
        try {
            final JSONObject json = new JSONObject(responseData);
            return json.optString("message", "");
        } catch (JSONException ignored) {
            return "";
        }
    }

    private long resolveRateLimitBlockedUntilMs(final Response response, final String responseData) {
        final long nowMs = System.currentTimeMillis();
        final double candidate = rawRateLimitDeadlineMs(response, responseData, nowMs);
        // NaN and past deadlines mean "no client-side block"; anything further out is capped.
        if (!(candidate > nowMs)) {
            return 0L;
        }
        return (long) Math.min(candidate, (double) nowMs + MAX_RATE_LIMIT_WINDOW_MS);
    }

    private double rawRateLimitDeadlineMs(final Response response, final String responseData, final long nowMs) {
        final String header = response.header("Retry-After");
        if (header != null) {
            try {
                final double seconds = Double.parseDouble(header.trim());
                if (seconds >= 0) {
                    return nowMs + seconds * 1000d;
                }
            } catch (NumberFormatException ignored) {
                // Fall through to body fields
            }
        }

        if (responseData != null && !responseData.isEmpty()) {
            try {
                final JSONObject json = new JSONObject(responseData);
                final JSONObject moreInfo = json.optJSONObject("moreInfo");
                if (moreInfo != null && moreInfo.has("retryAfterSeconds")) {
                    final double retryAfter = moreInfo.getDouble("retryAfterSeconds");
                    if (retryAfter >= 0) {
                        return nowMs + retryAfter * 1000d;
                    }
                } else if (json.has("retryAfterSeconds")) {
                    final double retryAfter = json.getDouble("retryAfterSeconds");
                    if (retryAfter >= 0) {
                        return nowMs + retryAfter * 1000d;
                    }
                }
                if (moreInfo != null && moreInfo.has("rateLimitResetAt")) {
                    return moreInfo.getDouble("rateLimitResetAt");
                } else if (json.has("rateLimitResetAt")) {
                    return json.getDouble("rateLimitResetAt");
                }
            } catch (JSONException ignored) {
                // No retry hint
            }
        }

        // No retry hint — do not hold a client-side block; allow immediate retry to the worker
        return 0d;
    }

    private static boolean claimRateLimitStatistic() {
        synchronized (rateLimitStateLock) {
            if (rateLimitStatisticSent) {
                return false;
            }
            rateLimitStatisticSent = true;
            return true;
        }
    }

    /**
     * Give the claim back when the statistic never made it out, so a later 429 can retry it.
     */
    private static void releaseRateLimitStatisticClaim() {
        synchronized (rateLimitStateLock) {
            rateLimitStatisticSent = false;
        }
    }

    /** Whether sendStats would queue an event right now (not stopped, not previewing, stats URL set). */
    boolean canQueueStats() {
        return !this.statsStopped.get() && !this.previewSession && this.hasStatsUrl();
    }

    private boolean hasStatsUrl() {
        final String url = this.statsUrl;
        return url != null && !url.isEmpty();
    }

    private boolean isRemoteBlocked() {
        synchronized (rateLimitStateLock) {
            if (rateLimitBlockedUntilMs <= 0L) {
                return false;
            }
            if (System.currentTimeMillis() >= rateLimitBlockedUntilMs) {
                rateLimitBlockedUntilMs = 0L;
                return false;
            }
            return true;
        }
    }

    private RemoteBlockResult remoteBlockedClientError() {
        synchronized (rateLimitStateLock) {
            return new RemoteBlockResult(true, rateLimitBlockedError, rateLimitBlockedMessage);
        }
    }

    /**
     * Send a statistic about rate limiting.
     * Dispatched through OkHttp so no caller thread waits on the request.
     */
    private void sendRateLimitStatistic() {
        String statsUrl = this.statsUrl;
        if (statsUrl == null || statsUrl.isEmpty()) {
            // The URL was cleared after the claim was taken; nothing went out, so hand it back.
            releaseRateLimitStatisticClaim();
            return;
        }

        try {
            BundleInfo current = this.getCurrentBundle();
            JSONObject json = this.createInfoObject();
            json.put("version_name", current.getVersionName());
            json.put("old_version_name", "");
            json.put("action", "rate_limit_reached");

            Request request = new Request.Builder()
                .url(statsUrl)
                .post(RequestBody.create(json.toString(), MediaType.get("application/json")))
                .build();

            // User-Agent header is automatically added by DownloadService.sharedClient interceptor
            DownloadService.sharedClient.newCall(request).enqueue(
                new okhttp3.Callback() {
                    @Override
                    public void onFailure(@NonNull Call call, @NonNull IOException e) {
                        releaseRateLimitStatisticClaim();
                        logger.error("Failed to send rate limit statistic");
                        logger.debug("Error: " + e.getMessage());
                    }

                    @Override
                    public void onResponse(@NonNull Call call, @NonNull Response response) {
                        // The body is unused here; closing the Response closes it.
                        try (response) {
                            if (response.isSuccessful()) {
                                logger.info("Rate limit statistic sent");
                            } else {
                                releaseRateLimitStatisticClaim();
                                logger.error("Error sending rate limit statistic");
                                logger.debug("Response code: " + response.code());
                            }
                        }
                    }
                }
            );
        } catch (final Exception e) {
            releaseRateLimitStatisticClaim();
            logger.error("Failed to send rate limit statistic");
            logger.debug("Error: " + e.getMessage());
        }
    }

    private void makeJsonRequest(String url, JSONObject jsonBody, Callback callback) {
        final HttpUrl parsedUrl = url == null ? null : HttpUrl.parse(url);
        if (parsedUrl == null) {
            logger.error("Invalid request URL");
            Map<String, Object> retError = new HashMap<>();
            retError.put("message", "Invalid URL");
            retError.put("error", "invalid_url");
            retError.put("kind", "failed");
            callback.callback(retError);
            return;
        }
        MediaType JSON = MediaType.get("application/json; charset=utf-8");
        RequestBody body = RequestBody.create(jsonBody.toString(), JSON);

        Request request = new Request.Builder().url(parsedUrl).post(body).build();

        DownloadService.sharedClient.newCall(request).enqueue(
            new okhttp3.Callback() {
                @Override
                public void onFailure(@NonNull Call call, @NonNull IOException e) {
                    Map<String, Object> retError = new HashMap<>();
                    retError.put("message", "Request failed: " + e.getMessage());
                    retError.put("error", "network_error");
                    retError.put("kind", "failed");
                    callback.callback(retError);
                }

                @Override
                public void onResponse(@NonNull Call call, @NonNull Response response) throws IOException {
                    try (ResponseBody responseBody = response.body()) {
                        final int statusCode = response.code();
                        final String responseData = responseBody != null ? responseBody.string() : "";
                        JSONObject jsonResponse = null;
                        if (!responseData.isEmpty()) {
                            try {
                                jsonResponse = new JSONObject(responseData);
                            } catch (JSONException ignored) {
                                // Non-JSON responses are handled as response or parse errors below.
                            }
                        }

                        if (jsonResponse != null && (jsonResponse.has("error") || jsonResponse.has("kind"))) {
                            if (statusCode == 429) {
                                final RemoteBlockResult rateLimit = checkAndHandleRateLimitResponse(response, responseData);
                                Map<String, Object> retError = new HashMap<>();
                                retError.put(
                                    "error",
                                    rateLimit.error.isEmpty() ? jsonResponse.optString("error", "too_many_requests") : rateLimit.error
                                );
                                retError.put(
                                    "message",
                                    rateLimit.message.isEmpty() ? jsonResponse.optString("message", "Too many requests") : rateLimit.message
                                );
                                if (jsonResponse.has("kind") && !jsonResponse.isNull("kind")) {
                                    retError.put("kind", jsonResponse.getString("kind"));
                                } else {
                                    retError.put("kind", "failed");
                                }
                                if (jsonResponse.has("version") && !jsonResponse.isNull("version")) {
                                    retError.put("version", jsonResponse.getString("version"));
                                }
                                retError.put("statusCode", statusCode);
                                callback.callback(retError);
                                return;
                            }
                            Map<String, Object> retError = new HashMap<>();
                            if (jsonResponse.has("error") && !jsonResponse.isNull("error")) {
                                retError.put("error", jsonResponse.getString("error"));
                            }
                            if (jsonResponse.has("kind") && !jsonResponse.isNull("kind")) {
                                retError.put("kind", jsonResponse.getString("kind"));
                            }
                            if (jsonResponse.has("message") && !jsonResponse.isNull("message")) {
                                retError.put("message", jsonResponse.getString("message"));
                            } else {
                                retError.put("message", "server did not provide a message");
                            }
                            if (jsonResponse.has("version") && !jsonResponse.isNull("version")) {
                                retError.put("version", jsonResponse.getString("version"));
                            }
                            retError.put("statusCode", statusCode);
                            callback.callback(retError);
                            return;
                        }

                        // Check for 429 rate limit without JSON body
                        final RemoteBlockResult rateLimit = checkAndHandleRateLimitResponse(response, responseData);
                        if (rateLimit.blocked) {
                            Map<String, Object> retError = new HashMap<>();
                            retError.put("message", rateLimit.message);
                            retError.put("error", rateLimit.error);
                            retError.put("kind", "failed");
                            retError.put("statusCode", statusCode);
                            callback.callback(retError);
                            return;
                        }

                        if (!response.isSuccessful()) {
                            Map<String, Object> retError = new HashMap<>();
                            retError.put("message", "Server error: " + response.code());
                            retError.put("error", "response_error");
                            retError.put("kind", "failed");
                            retError.put("statusCode", statusCode);
                            callback.callback(retError);
                            return;
                        }

                        if (jsonResponse == null) {
                            throw new JSONException("Response is not a JSON object");
                        }

                        Map<String, Object> ret = new HashMap<>();
                        ret.put("statusCode", statusCode);

                        Iterator<String> keys = jsonResponse.keys();
                        while (keys.hasNext()) {
                            String key = keys.next();
                            if (jsonResponse.has(key)) {
                                if ("session_key".equals(key)) {
                                    ret.put("sessionKey", jsonResponse.get(key));
                                } else {
                                    ret.put(key, jsonResponse.get(key));
                                }
                            }
                        }
                        callback.callback(ret);
                    } catch (IOException e) {
                        if (response.isSuccessful()) {
                            onFailure(call, e);
                            return;
                        }
                        final RemoteBlockResult rateLimit = checkAndHandleRateLimitResponse(response, "");
                        Map<String, Object> retError = new HashMap<>();
                        retError.put("message", rateLimit.blocked ? rateLimit.message : "Server error: " + response.code());
                        retError.put("error", rateLimit.blocked ? rateLimit.error : "response_error");
                        retError.put("kind", "failed");
                        retError.put("statusCode", response.code());
                        callback.callback(retError);
                    } catch (JSONException e) {
                        Map<String, Object> retError = new HashMap<>();
                        retError.put("message", "JSON parse error: " + e.getMessage());
                        retError.put("error", "parse_error");
                        retError.put("kind", "failed");
                        callback.callback(retError);
                    }
                }
            }
        );
    }

    public void getLatest(final String updateUrl, final String channel, final Callback callback) {
        this.getLatest(updateUrl, channel, null, callback);
    }

    public void getLatest(final String updateUrl, final String channel, final String appIdOverride, final Callback callback) {
        if (isRemoteBlocked()) {
            final RemoteBlockResult blocked = remoteBlockedClientError();
            logger.debug("Skipping getLatest due to remote block (" + blocked.error + ").");
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", blocked.message);
            retError.put("error", blocked.error);
            retError.put("kind", "failed");
            callback.callback(retError);
            return;
        }
        JSONObject json;
        try {
            json = this.createInfoObject(appIdOverride);
            if (channel != null && json != null) {
                json.put("defaultChannel", channel);
            }
        } catch (JSONException e) {
            logger.error("Error getting latest version");
            logger.debug("JSONException: " + e.getMessage());
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", "Cannot get info: " + e);
            retError.put("error", "json_error");
            callback.callback(retError);
            return;
        }

        if (logger != null) {
            logger.info("Auto-update parameters: " + json);
        }

        makeJsonRequest(updateUrl, json, callback);
    }

    public void unsetChannel(
        final SharedPreferences.Editor editor,
        final String defaultChannelKey,
        final String configDefaultChannel,
        final boolean allowSetDefaultChannel,
        final Callback callback
    ) {
        if (!allowSetDefaultChannel) {
            logger.error("unsetChannel is disabled by allowSetDefaultChannel config");
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", "unsetChannel is disabled by configuration");
            retError.put("error", "disabled_by_config");
            callback.callback(retError);
            return;
        }

        // Clear persisted defaultChannel and revert to config value
        editor.remove(defaultChannelKey);
        editor.remove(CapacitorUpdaterPlugin.DEFAULT_CHANNEL_FROM_SET_CHANNEL_PREF_KEY);
        editor.apply();
        this.defaultChannel = configDefaultChannel;
        logger.info("Persisted defaultChannel cleared, reverted to config value: " + configDefaultChannel);

        Map<String, Object> ret = new HashMap<>();
        ret.put("status", "ok");
        ret.put("message", "Channel override removed");
        callback.callback(ret);
    }

    public void setChannel(
        final String channel,
        final SharedPreferences.Editor editor,
        final String defaultChannelKey,
        final boolean allowSetDefaultChannel,
        final String configDefaultChannel,
        final Callback callback
    ) {
        // Check if setting defaultChannel is allowed
        if (!allowSetDefaultChannel) {
            logger.error("setChannel is disabled by allowSetDefaultChannel config");
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", "setChannel is disabled by configuration");
            retError.put("error", "disabled_by_config");
            callback.callback(retError);
            return;
        }

        if (isRemoteBlocked()) {
            final RemoteBlockResult blocked = remoteBlockedClientError();
            logger.debug("Skipping setChannel due to remote block (" + blocked.error + ").");
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", blocked.message);
            retError.put("error", blocked.error);
            callback.callback(retError);
            return;
        }

        String channelUrl = this.channelUrl;
        if (channelUrl == null || channelUrl.isEmpty()) {
            logger.error("Channel URL is not set");
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", "channelUrl missing");
            retError.put("error", "missing_config");
            callback.callback(retError);
            return;
        }
        JSONObject json;
        try {
            json = this.createInfoObject();
            json.put("channel", channel);
        } catch (JSONException e) {
            logger.error("Error setting channel");
            logger.debug("JSONException: " + e.getMessage());
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", "Cannot get info: " + e);
            retError.put("error", "json_error");
            callback.callback(retError);
            return;
        }

        makeJsonRequest(channelUrl, json, (res) -> {
            if (res.containsKey("error")) {
                callback.callback(res);
            } else if (Boolean.TRUE.equals(res.get("unset"))) {
                // Server requested to unset channel (public channel was requested)
                // Clear persisted defaultChannel and revert to config value
                editor.remove(defaultChannelKey);
                editor.remove(CapacitorUpdaterPlugin.DEFAULT_CHANNEL_FROM_SET_CHANNEL_PREF_KEY);
                editor.apply();
                this.defaultChannel = configDefaultChannel;
                logger.info("Public channel requested, channel override removed");
                callback.callback(res);
            } else {
                this.defaultChannel = channel;
                editor.putString(defaultChannelKey, channel);
                editor.putBoolean(CapacitorUpdaterPlugin.DEFAULT_CHANNEL_FROM_SET_CHANNEL_PREF_KEY, true);
                editor.apply();
                logger.info("defaultChannel persisted locally: " + channel);
                callback.callback(res);
            }
        });
    }

    public void getChannel(
        final Callback callback,
        final SharedPreferences.Editor editor,
        final String defaultChannelKey,
        final String defaultChannelFromSetChannelKey,
        final String configDefaultChannel
    ) {
        if (isRemoteBlocked()) {
            final RemoteBlockResult blocked = remoteBlockedClientError();
            logger.debug("Skipping getChannel due to remote block (" + blocked.error + ").");
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", blocked.message);
            retError.put("error", blocked.error);
            callback.callback(retError);
            return;
        }

        String channelUrl = this.channelUrl;
        if (channelUrl == null || channelUrl.isEmpty()) {
            logger.error("Channel URL is not set");
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", "Channel URL is not set");
            retError.put("error", "missing_config");
            callback.callback(retError);
            return;
        }
        JSONObject json;
        try {
            json = this.createInfoObject();
        } catch (JSONException e) {
            logger.error("Error getting channel");
            logger.debug("JSONException: " + e.getMessage());
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", "Cannot get info: " + e);
            retError.put("error", "json_error");
            callback.callback(retError);
            return;
        }

        final HttpUrl parsedChannelUrl = HttpUrl.parse(channelUrl);
        if (parsedChannelUrl == null) {
            logger.error("Invalid channel URL");
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", "Invalid channel URL");
            retError.put("error", "invalid_url");
            callback.callback(retError);
            return;
        }

        Request request = new Request.Builder()
            .url(parsedChannelUrl)
            .put(RequestBody.create(json.toString(), MediaType.get("application/json")))
            .build();

        DownloadService.sharedClient.newCall(request).enqueue(
            new okhttp3.Callback() {
                @Override
                public void onFailure(@NonNull Call call, @NonNull IOException e) {
                    Map<String, Object> retError = new HashMap<>();
                    retError.put("message", "Request failed: " + e.getMessage());
                    retError.put("error", "network_error");
                    callback.callback(retError);
                }

                @Override
                public void onResponse(@NonNull Call call, @NonNull Response response) throws IOException {
                    try (ResponseBody responseBody = response.body()) {
                        final String responseData = responseBody != null ? responseBody.string() : "";
                        final RemoteBlockResult rateLimit = checkAndHandleRateLimitResponse(response, responseData);
                        if (rateLimit.blocked) {
                            Map<String, Object> retError = new HashMap<>();
                            retError.put("message", rateLimit.message);
                            retError.put("error", rateLimit.error);
                            callback.callback(retError);
                            return;
                        }

                        if (response.code() == 400) {
                            if (responseData.contains("channel_not_found") && !defaultChannel.isEmpty()) {
                                Map<String, Object> ret = new HashMap<>();
                                ret.put("channel", defaultChannel);
                                ret.put("status", "default");
                                logger.info("Channel get to \"" + ret);
                                callback.callback(ret);
                                return;
                            }
                        }

                        if (!response.isSuccessful()) {
                            Map<String, Object> retError = new HashMap<>();
                            retError.put("message", "Server error: " + response.code());
                            retError.put("error", "response_error");
                            callback.callback(retError);
                            return;
                        }

                        if (responseData.isEmpty()) {
                            Map<String, Object> retError = new HashMap<>();
                            retError.put("message", "Empty response body");
                            retError.put("error", "no_response_body");
                            callback.callback(retError);
                            return;
                        }
                        JSONObject jsonResponse = new JSONObject(responseData);

                        // Check for server-side errors first
                        if (jsonResponse.has("error")) {
                            Map<String, Object> retError = new HashMap<>();
                            retError.put("error", jsonResponse.getString("error"));
                            if (jsonResponse.has("message")) {
                                retError.put("message", jsonResponse.getString("message"));
                            } else {
                                retError.put("message", "server did not provide a message");
                            }
                            callback.callback(retError);
                            return;
                        }

                        Map<String, Object> ret = new HashMap<>();

                        Iterator<String> keys = jsonResponse.keys();
                        while (keys.hasNext()) {
                            String key = keys.next();
                            if (jsonResponse.has(key)) {
                                ret.put(key, jsonResponse.get(key));
                            }
                        }
                        persistDefaultChannelFromResponse(
                            ret.get("channel"),
                            ret.get("status"),
                            editor,
                            defaultChannelKey,
                            defaultChannelFromSetChannelKey,
                            configDefaultChannel
                        );
                        logger.info("Channel get to \"" + ret);
                        callback.callback(ret);
                    } catch (IOException e) {
                        onFailure(call, e);
                    } catch (JSONException e) {
                        Map<String, Object> retError = new HashMap<>();
                        retError.put("message", "JSON parse error: " + e.getMessage());
                        retError.put("error", "parse_error");
                        callback.callback(retError);
                    }
                }
            }
        );
    }

    void persistDefaultChannelFromResponse(
        final Object channel,
        final Object status,
        final SharedPreferences.Editor editor,
        final String defaultChannelKey,
        final String defaultChannelFromSetChannelKey,
        final String configDefaultChannel
    ) {
        if (status instanceof String && "default".equals(status)) {
            if (channel instanceof String) {
                final String channelName = ((String) channel).trim();
                if (!channelName.isEmpty() && channelName.equals(this.defaultChannel)) {
                    // Match iOS: compare in-memory defaultChannel; iOS also consults prefs when memory diverges.
                    boolean fromSetChannel = false;
                    if (this.prefs != null && defaultChannelFromSetChannelKey != null && !defaultChannelFromSetChannelKey.isEmpty()) {
                        fromSetChannel = this.prefs.getBoolean(defaultChannelFromSetChannelKey, false);
                    }
                    if (!fromSetChannel) {
                        this.defaultChannel = configDefaultChannel != null ? configDefaultChannel : "";
                        if (editor != null && defaultChannelKey != null && !defaultChannelKey.isEmpty()) {
                            editor.remove(defaultChannelKey);
                            if (defaultChannelFromSetChannelKey != null && !defaultChannelFromSetChannelKey.isEmpty()) {
                                editor.remove(defaultChannelFromSetChannelKey);
                            }
                            editor.apply();
                        }
                        logger.info("defaultChannel cleared stale getChannel() fallback: " + channelName);
                    }
                }
            }
            return;
        }

        if (!(channel instanceof String)) {
            return;
        }

        final String channelName = ((String) channel).trim();
        if (channelName.isEmpty() || BundleInfo.ID_BUILTIN.equals(channelName)) {
            return;
        }

        final boolean preserveSetChannelMarker =
            this.prefs != null &&
            defaultChannelFromSetChannelKey != null &&
            !defaultChannelFromSetChannelKey.isEmpty() &&
            this.prefs.getBoolean(defaultChannelFromSetChannelKey, false) &&
            channelName.equals(this.defaultChannel);

        this.defaultChannel = channelName;
        if (editor != null && defaultChannelKey != null && !defaultChannelKey.isEmpty()) {
            editor.putString(defaultChannelKey, channelName);
            if (defaultChannelFromSetChannelKey != null && !defaultChannelFromSetChannelKey.isEmpty() && !preserveSetChannelMarker) {
                editor.putBoolean(defaultChannelFromSetChannelKey, false);
            }
            editor.apply();
        }
        logger.info("defaultChannel synchronized from getChannel(): " + channelName);
    }

    public void listChannels(final Callback callback) {
        if (isRemoteBlocked()) {
            final RemoteBlockResult blocked = remoteBlockedClientError();
            logger.debug("Skipping listChannels due to remote block (" + blocked.error + ").");
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", blocked.message);
            retError.put("error", blocked.error);
            callback.callback(retError);
            return;
        }

        String channelUrl = this.channelUrl;
        if (channelUrl == null || channelUrl.isEmpty()) {
            logger.error("Channel URL is not set");
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", "Channel URL is not set");
            retError.put("error", "missing_config");
            callback.callback(retError);
            return;
        }

        JSONObject json;
        try {
            json = this.createInfoObject();
        } catch (JSONException e) {
            logger.error("Error creating info object");
            logger.debug("JSONException: " + e.getMessage());
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", "Cannot get info: " + e);
            retError.put("error", "json_error");
            callback.callback(retError);
            return;
        }

        // Build URL with query parameters from JSON
        final HttpUrl parsedChannelUrl = HttpUrl.parse(channelUrl);
        if (parsedChannelUrl == null) {
            logger.error("Invalid channel URL");
            final Map<String, Object> retError = new HashMap<>();
            retError.put("message", "Invalid channel URL");
            retError.put("error", "invalid_url");
            callback.callback(retError);
            return;
        }
        HttpUrl.Builder urlBuilder = parsedChannelUrl.newBuilder();
        try {
            Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object value = json.get(key);
                if (value != null) {
                    urlBuilder.addQueryParameter(key, value.toString());
                }
            }
        } catch (JSONException e) {
            logger.error("Error adding query parameters");
            logger.debug("JSONException: " + e.getMessage());
        }

        Request request = new Request.Builder().url(urlBuilder.build()).get().build();

        DownloadService.sharedClient.newCall(request).enqueue(
            new okhttp3.Callback() {
                @Override
                public void onFailure(@NonNull Call call, @NonNull IOException e) {
                    Map<String, Object> retError = new HashMap<>();
                    retError.put("message", "Request failed: " + e.getMessage());
                    retError.put("error", "network_error");
                    callback.callback(retError);
                }

                @Override
                public void onResponse(@NonNull Call call, @NonNull Response response) throws IOException {
                    try (ResponseBody responseBody = response.body()) {
                        final String data = responseBody != null ? responseBody.string() : "";
                        final RemoteBlockResult rateLimit = checkAndHandleRateLimitResponse(response, data);
                        if (rateLimit.blocked) {
                            Map<String, Object> retError = new HashMap<>();
                            retError.put("message", rateLimit.message);
                            retError.put("error", rateLimit.error);
                            callback.callback(retError);
                            return;
                        }

                        if (!response.isSuccessful()) {
                            Map<String, Object> retError = new HashMap<>();
                            retError.put("message", "Server error: " + response.code());
                            retError.put("error", "response_error");
                            callback.callback(retError);
                            return;
                        }

                        if (data.isEmpty()) {
                            Map<String, Object> retError = new HashMap<>();
                            retError.put("message", "Empty response body");
                            retError.put("error", "no_response_body");
                            callback.callback(retError);
                            return;
                        }

                        try {
                            Map<String, Object> ret = parseListChannelsResponse(data);

                            logger.info("Channels listed successfully");
                            callback.callback(ret);
                        } catch (JSONException arrayException) {
                            // If not an array, try to parse as error object
                            try {
                                JSONObject json = new JSONObject(data);
                                if (json.has("error")) {
                                    Map<String, Object> retError = new HashMap<>();
                                    retError.put("error", json.getString("error"));
                                    if (json.has("message")) {
                                        retError.put("message", json.getString("message"));
                                    } else {
                                        retError.put("message", "server did not provide a message");
                                    }
                                    callback.callback(retError);
                                    return;
                                }
                                Map<String, Object> retError = new HashMap<>();
                                retError.put("message", "Unexpected channels response format");
                                retError.put("error", "parse_error");
                                callback.callback(retError);
                                return;
                            } catch (JSONException objException) {
                                // If neither array nor object, throw parse error
                                arrayException.addSuppressed(objException);
                                Map<String, Object> retError = new HashMap<>();
                                retError.put("message", "JSON parse error: " + arrayException.getMessage());
                                retError.put("error", "parse_error");
                                callback.callback(retError);
                            }
                        }
                    } catch (IOException e) {
                        onFailure(call, e);
                    }
                }
            }
        );
    }

    static Map<String, Object> parseListChannelsResponse(final String data) throws JSONException {
        JSONArray channelsJson = new JSONArray(data);
        List<Map<String, Object>> channelsList = new ArrayList<>();

        for (int i = 0; i < channelsJson.length(); i++) {
            JSONObject channelJson = channelsJson.getJSONObject(i);
            Object channelId = channelJson.get("id");
            if (!(channelId instanceof Number)) {
                throw new JSONException("Channel id must be a number");
            }
            Map<String, Object> channel = new HashMap<>();
            channel.put("id", channelId);
            channel.put("name", channelJson.optString("name", ""));
            channel.put("public", channelJson.optBoolean("public", false));
            channel.put("allow_self_set", channelJson.optBoolean("allow_self_set", false));
            channelsList.add(channel);
        }

        Map<String, Object> ret = new HashMap<>();
        ret.put("channels", channelsList);
        return ret;
    }

    public void sendStats(final String action) {
        this.sendStats(action, this.getCurrentBundle().getVersionName());
    }

    public void sendStats(final String action, final String versionName) {
        this.sendStats(action, versionName, "");
    }

    public void sendStats(final String action, final String versionName, final String oldVersionName) {
        this.sendStats(action, versionName, oldVersionName, null);
    }

    public void sendStats(final String action, final String versionName, final String oldVersionName, final Map<String, String> metadata) {
        this.sendStats(action, versionName, oldVersionName, metadata, null);
    }

    public void sendStats(
        final String action,
        final String versionName,
        final String oldVersionName,
        final Map<String, String> metadata,
        final Runnable onSent
    ) {
        this.enqueueStats(action, versionName, oldVersionName, metadata, onSent);
    }

    boolean enqueueStats(
        final String action,
        final String versionName,
        final String oldVersionName,
        final Map<String, String> metadata,
        final Runnable onSent
    ) {
        return enqueueStats(action, versionName, oldVersionName, metadata, onSent, null);
    }

    boolean enqueueStats(
        final String action,
        final String versionName,
        final String oldVersionName,
        final Map<String, String> metadata,
        final Runnable onSent,
        final String appIdOverride
    ) {
        if (statsStopped.get()) {
            return false;
        }

        if (this.previewSession) {
            if (logger != null) {
                logger.debug("Skipping sendStats during preview session.");
            }
            return false;
        }

        String statsUrl = this.statsUrl;
        if (statsUrl == null || statsUrl.isEmpty()) {
            return false;
        }

        JSONObject json;
        try {
            json = this.createInfoObject(appIdOverride);
            json.put("version_name", versionName);
            json.put("old_version_name", oldVersionName);
            json.put("action", action);
            json.put("timestamp", System.currentTimeMillis());
            if (metadata != null && !metadata.isEmpty()) {
                json.put("metadata", new JSONObject(metadata));
            }
        } catch (JSONException e) {
            if (logger != null) {
                logger.error("Error preparing stats");
                logger.debug("JSONException: " + e.getMessage());
            }
            return false;
        }

        synchronized (statsQueue) {
            if (!canQueueStats()) {
                return false;
            }
            // A cleanup burst must not displace earlier reports from the combined retry snapshot.
            if ("delete".equals(action) && statsQueue.size() + statsInFlight.size() >= MAX_PENDING_STATS) {
                return false;
            }
            if (statsQueue.size() >= MAX_PENDING_STATS) {
                statsQueue.subList(0, statsQueue.size() - MAX_PENDING_STATS + 1).clear();
            }
            statsQueue.add(new QueuedStatsEvent(json, onSent));
            statsUnsaved = true;
        }
        ensureStatsTimerStarted();
        return true;
    }

    void restoreAndClaimStatsOwnership() {
        // A stopped owner may still be persisting a headless handoff.
        synchronized (pendingStatsPersistLock) {
            restorePendingStats();
            claimStatsOwnership();
        }
    }

    public void restorePendingStats() {
        synchronized (pendingStatsPersistLock) {
            restoredStatsGeneration = statsOwnershipGeneration;
            final File dir = pendingStatsDirectory();
            if (dir == null) {
                return;
            }
            if (!dir.equals(lastSweptPendingStatsDirectory)) {
                sweepPendingStatsTempFiles(dir);
                lastSweptPendingStatsDirectory = dir;
            }
            final File file = new File(dir, PENDING_STATS_FILE);
            final File backup = new File(file.getAbsolutePath() + ".bak");
            if (!file.exists() && backup.exists() && !backup.renameTo(file)) {
                if (logger != null) {
                    logger.error("Failed to restore stats backup");
                }
                return;
            }
            if (!file.exists()) {
                synchronized (statsQueue) {
                    if (statsInFlight.isEmpty() && statsQueue.isEmpty() && !statsUnsaved) {
                        clearPendingStatsDiskStateLocked();
                    }
                }
                return;
            }
            try {
                final PendingStatsFileStamp before = readPendingStatsFileStamp(file, pendingStatsWriteGeneration);
                final String raw = readFileUtf8(file);
                if (afterPendingStatsReadForTests != null) afterPendingStatsReadForTests.run();
                final JSONArray arr = new JSONArray(raw);
                boolean backupDeletedOrAbsent = true;
                if (backup.exists() && !backup.delete()) {
                    backupDeletedOrAbsent = false;
                    if (logger != null) {
                        logger.error("Failed to delete stats backup");
                    }
                }
                final PendingStatsFileStamp stamp =
                    backupDeletedOrAbsent && before != null && before.matches(readPendingStatsFileStamp(file, pendingStatsWriteGeneration))
                        ? before.withContent(raw.getBytes(StandardCharsets.UTF_8))
                        : null;
                boolean hadMalformed = false;
                final int restoredCount;
                synchronized (statsQueue) {
                    final boolean wasEmpty = statsInFlight.isEmpty() && statsQueue.isEmpty();
                    for (int i = 0; i < arr.length(); i++) {
                        if (statsQueue.size() >= MAX_PENDING_STATS) {
                            break;
                        }
                        final JSONObject entry = arr.optJSONObject(i);
                        if (entry == null) {
                            hadMalformed = true;
                            if (logger != null) {
                                logger.warn("Skipping malformed pending stats entry at index " + i);
                            }
                            continue;
                        }
                        statsQueue.add(new QueuedStatsEvent(entry, null, true));
                    }
                    restoredCount = statsQueue.size();
                    if (wasEmpty && !statsUnsaved && !hadMalformed && stamp != null) {
                        if (arr.length() == 0) {
                            markPendingStatsCleanEmptyLocked(stamp);
                        } else if (arr.length() <= MAX_PENDING_STATS) {
                            markPendingStatsCleanNonEmptyLocked(stamp);
                        } else {
                            clearPendingStatsDiskStateLocked();
                        }
                    } else {
                        if (arr.length() > 0) statsUnsaved = true;
                        clearPendingStatsDiskStateLocked();
                    }
                }
                if (restoredCount > 0) {
                    if (logger != null) {
                        logger.info("Restored " + restoredCount + " pending stats events");
                    }
                    ensureStatsTimerStarted();
                }
            } catch (Exception e) {
                if (logger != null) {
                    logger.error("Failed to restore pending stats");
                    logger.debug("Error: " + e.getMessage());
                }
            }
        }
    }

    /** Makes this instance the stats file owner and adopts events handed over before it loaded. */
    public void claimStatsOwnership() {
        final List<JSONObject> adopted;
        synchronized (statsOwnerLock) {
            statsOwner = this;
            restoredStatsGeneration = ++statsOwnershipGeneration;
            adopted = new ArrayList<>(orphanedStats);
            orphanedStats.clear();
        }
        if (!adoptPendingStats(adopted)) {
            parkOrphanedStats(adopted);
        }
    }

    void shutdownHeadless(boolean pluginRegistered) {
        // A plugin can unregister before it finishes draining its stats file.
        boolean handOver;
        synchronized (statsOwnerLock) {
            handOver = pluginRegistered || (statsOwner != null && statsOwner != this);
        }
        if (handOver) handOverPendingStats();
        shutdown(!handOver);
    }

    public void releaseStatsOwnership() {
        synchronized (statsOwnerLock) {
            if (statsOwner == this) {
                statsOwner = null;
                statsOwnershipGeneration++;
            }
        }
    }

    /** Moves this instance's unsent events to the stats file owner (or parks them until one claims). */
    void handOverPendingStats() {
        // Stop first so a flush finishing later cannot requeue or persist what we hand over.
        statsStopped.set(true);
        final CapgoUpdater owner;
        synchronized (statsOwnerLock) {
            owner = statsOwner == this ? null : statsOwner;
        }
        final List<JSONObject> events = new ArrayList<>();
        synchronized (statsQueue) {
            collectHandoverEvents(statsInFlight, events, owner);
            statsInFlight.clear();
            collectHandoverEvents(statsQueue, events, owner);
            statsQueue.clear();
        }
        if (events.isEmpty()) {
            return;
        }
        // In-flight events precede the queued events. Apply the same FIFO cap
        // before adoption so an intentional eviction cannot become an orphan.
        if (events.size() > MAX_PENDING_STATS) events.subList(0, events.size() - MAX_PENDING_STATS).clear();
        // adoptPendingStats persists; never call it while holding statsOwnerLock (lock order).
        if (owner != null && owner.adoptPendingStats(events)) {
            return;
        }
        // A stopped owner cannot adopt events. Serialize the append with its
        // final write so a restart does not depend on the in-memory orphan queue.
        if (owner != null && owner.statsStopped.get() && sharesPendingStatsFileWith(owner)) {
            synchronized (pendingStatsPersistLock) {
                if (owner.adoptPendingStats(events, true)) return;
            }
        }
        List<JSONObject> retryEvents = null;
        CapgoUpdater retryOwner = null;
        synchronized (statsOwnerLock) {
            addOrphanedStats(events);
            retryOwner = statsOwner == this ? null : statsOwner;
            if (retryOwner != null && !orphanedStats.isEmpty()) {
                retryEvents = new ArrayList<>(orphanedStats);
                orphanedStats.clear();
            }
        }
        if (retryOwner != null && retryEvents != null) {
            if (retryOwner.adoptPendingStats(retryEvents)) {
                return;
            }
            parkOrphanedStats(retryEvents);
        }
    }

    private void collectHandoverEvents(final List<QueuedStatsEvent> source, final List<JSONObject> events, final CapgoUpdater owner) {
        for (final QueuedStatsEvent queued : source) {
            if (shouldHandOverQueuedEvent(queued, owner)) {
                events.add(queued.event);
            }
        }
    }

    /**
     * Restored file events are not re-sent to an owner that shares the same pending-stats path
     * (the owner already loaded them from disk). They are still handed over when the paths differ.
     */
    private boolean shouldHandOverQueuedEvent(final QueuedStatsEvent queued, final CapgoUpdater owner) {
        if (!queued.restored) {
            return true;
        }
        if (owner == null) {
            return true;
        }
        return !sharesPendingStatsFileWith(owner);
    }

    private boolean sharesPendingStatsFileWith(final CapgoUpdater other) {
        final File mine = pendingStatsFile();
        final File theirs = other.pendingStatsFile();
        return mine != null && theirs != null && mine.getAbsolutePath().equals(theirs.getAbsolutePath());
    }

    private static void addOrphanedStats(final List<JSONObject> events) {
        orphanedStats.addAll(events);
        if (orphanedStats.size() > MAX_PENDING_STATS) {
            orphanedStats.subList(0, orphanedStats.size() - MAX_PENDING_STATS).clear();
        }
    }

    private static void parkOrphanedStats(final List<JSONObject> events) {
        synchronized (statsOwnerLock) {
            addOrphanedStats(events);
        }
    }

    /** Returns false (keeping nothing) when this instance has stopped and can no longer send the events. */
    private boolean adoptPendingStats(final List<JSONObject> events) {
        return adoptPendingStats(events, false);
    }

    private boolean adoptPendingStats(final List<JSONObject> events, boolean persistStopped) {
        if (events.isEmpty()) {
            return true;
        }
        final int incomingSize = events.size();
        final List<QueuedStatsEvent> displaced;
        final List<QueuedStatsEvent> retainedAdopted;
        final List<QueuedStatsEvent> allAdopted;
        synchronized (statsQueue) {
            if (statsStopped.get() && !persistStopped) {
                return false;
            }
            final int existingSize = statsQueue.size();
            final int totalEvicted = Math.max(0, existingSize + incomingSize - MAX_PENDING_STATS);
            final int displacedCount = Math.min(existingSize, totalEvicted);
            final int evictedIncomingCount = totalEvicted - displacedCount;

            if (displacedCount == 0) {
                displaced = Collections.emptyList();
            } else if (displacedCount == existingSize) {
                displaced = new ArrayList<>(statsQueue);
                statsQueue.clear();
            } else {
                final List<QueuedStatsEvent> evictedSlice = statsQueue.subList(0, displacedCount);
                displaced = new ArrayList<>(evictedSlice);
                evictedSlice.clear();
            }

            if (persistStopped) {
                allAdopted = new ArrayList<>(incomingSize);
                for (int i = 0; i < incomingSize; i++) {
                    allAdopted.add(new QueuedStatsEvent(events.get(i), null));
                }
                retainedAdopted = evictedIncomingCount == 0 ? allAdopted : allAdopted.subList(evictedIncomingCount, incomingSize);
            } else {
                final int retainedCount = incomingSize - evictedIncomingCount;
                retainedAdopted = new ArrayList<>(retainedCount);
                for (int i = evictedIncomingCount; i < incomingSize; i++) {
                    retainedAdopted.add(new QueuedStatsEvent(events.get(i), null));
                }
                allAdopted = retainedAdopted;
            }

            statsQueue.addAll(retainedAdopted);
            statsUnsaved = true;
        }
        final Runnable beforeOwnerCheck = statsAdoptionBeforeOwnerCheckForTests;
        if (beforeOwnerCheck != null) {
            beforeOwnerCheck.run();
        }
        synchronized (statsOwnerLock) {
            if (statsOwner != null && statsOwner != this) {
                rollbackAdoptedEvents(retainedAdopted, displaced);
                return false;
            }
        }
        if (persistStopped) {
            JSONArray saved = persistStatsQueue(true, allAdopted);
            // Retry a transient atomic write failure before relying on process memory.
            if (saved == null) saved = persistStatsQueue(true, allAdopted);
            if (saved != null) {
                shutdownStatsWriteFailed = false;
                // Match mergePendingStats, which also retains identical events already on disk.
                Set<String> retained = new HashSet<>();
                for (int i = 0; i < saved.length(); i++) retained.add(saved.optJSONObject(i).toString());
                events.removeIf((event) -> retained.contains(event.toString()));
                if (events.isEmpty()) return true;
            }
            rollbackAdoptedEvents(retainedAdopted, displaced);
            return false;
        }
        persistStatsQueue();
        ensureStatsTimerStarted();
        return true;
    }

    private void rollbackAdoptedEvents(final List<QueuedStatsEvent> adopted, final List<QueuedStatsEvent> displaced) {
        final Set<QueuedStatsEvent> adoptedSet = Collections.newSetFromMap(new IdentityHashMap<>(adopted.size()));
        adoptedSet.addAll(adopted);
        synchronized (statsQueue) {
            statsQueue.removeAll(adoptedSet);
            statsUnsaved = true;
            if (!displaced.isEmpty()) {
                statsQueue.addAll(0, displaced);
            }
        }
    }

    /** Unit tests only: disable scheduling or override the flush interval. */
    static void configureStatsFlushForTests(final Long intervalMs, final boolean schedulingEnabled) {
        statsFlushIntervalOverrideMs = intervalMs;
        statsFlushSchedulingDisabledForTests = !schedulingEnabled;
    }

    /** Unit tests only: restore default stats flush scheduling. */
    static void resetStatsFlushForTests() {
        statsFlushIntervalOverrideMs = null;
        statsFlushSchedulingDisabledForTests = false;
        statsFailureElapsedRealtimeStubForTests = false;
    }

    static void stubStatsFailureElapsedRealtimeForTests(final boolean enabled) {
        statsFailureElapsedRealtimeStubForTests = enabled;
    }

    int pendingStatsCount() {
        return statsQueue.size();
    }

    void flushStatsQueueForTests() {
        flushStatsQueue();
    }

    void enqueuePendingStatsEventForTests(final String action) {
        try {
            final JSONObject json = new JSONObject();
            json.put("action", action);
            json.put("timestamp", 1);
            synchronized (statsQueue) {
                statsQueue.add(new QueuedStatsEvent(json, null));
                statsUnsaved = true;
            }
        } catch (final JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    List<String> pendingStatsActionsForTests() {
        final List<String> actions = new ArrayList<>();
        synchronized (statsQueue) {
            for (final QueuedStatsEvent queued : statsQueue) {
                try {
                    actions.add(queued.event.getString("action"));
                } catch (final JSONException ignored) {
                    actions.add("");
                }
            }
        }
        return actions;
    }

    public void persistPendingStats() {
        persistStatsQueue();
    }

    private File pendingStatsDirectory() {
        return this.noBackupDir != null ? this.noBackupDir : this.documentsDir;
    }

    private File pendingStatsFile() {
        final File dir = pendingStatsDirectory();
        if (dir == null) {
            return null;
        }
        return new File(dir, PENDING_STATS_FILE);
    }

    private static PendingStatsFileStamp readPendingStatsFileStamp(final File file, final long writeGeneration) {
        return readPendingStatsFileStamp(file, file, writeGeneration);
    }

    private static PendingStatsFileStamp readPendingStatsFileStamp(final File source, final File destination, final long writeGeneration) {
        // Older Android releases lack NIO attributes. Keep persisting existing files there.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null;
        try {
            final BasicFileAttributes attrs = Files.readAttributes(source.toPath(), BasicFileAttributes.class);
            if (!attrs.isRegularFile()) return null;
            return new PendingStatsFileStamp(
                destination.getAbsolutePath(),
                writeGeneration,
                attrs.size(),
                attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS),
                attrs.fileKey()
            );
        } catch (IOException | SecurityException | UnsupportedOperationException ignored) {
            return null;
        }
    }

    private void clearPendingStatsDiskStateLocked() {
        this.lastPersistedStatsStamp = null;
        this.lastPersistedEmptyStamp = null;
    }

    private void markPendingStatsCleanEmptyLocked(final PendingStatsFileStamp stamp) {
        this.lastPersistedStatsStamp = null;
        this.lastPersistedEmptyStamp = stamp;
    }

    private void markPendingStatsCleanNonEmptyLocked(final PendingStatsFileStamp stamp) {
        this.lastPersistedStatsStamp = stamp;
        this.lastPersistedEmptyStamp = null;
    }

    private static JSONArray buildPendingStatsArray(final List<QueuedStatsEvent> combined) {
        final JSONArray arr = new JSONArray();
        final int start = Math.max(0, combined.size() - MAX_PENDING_STATS);
        for (int i = start; i < combined.size(); i++) {
            arr.put(combined.get(i).event);
        }
        return arr;
    }

    private void persistStatsQueue() {
        persistStatsQueue(false);
    }

    // Called under pendingStatsPersistLock. A stale worker cannot replace the
    // foreground queue or resurrect restored entries already sent by the plugin.
    private JSONArray mergePendingStats(File file, List<QueuedStatsEvent> local, boolean handoff) throws Exception {
        File source = file.exists() ? file : new File(file.getAbsolutePath() + ".bak");
        JSONArray latest = source.exists() ? new JSONArray(readFileUtf8(source)) : new JSONArray();
        Map<String, Integer> existing = new HashMap<>();
        for (int i = 0; i < latest.length(); i++) existing.merge(latest.getJSONObject(i).toString(), 1, Integer::sum);
        for (QueuedStatsEvent item : local) {
            if (item.restored || existing.containsKey(item.event.toString())) continue;
            // Match live FIFO eviction. An evicted disk entry no longer
            // satisfies a later item in this handoff.
            if (handoff && latest.length() >= MAX_PENDING_STATS) {
                String removed = latest.remove(0).toString();
                existing.computeIfPresent(removed, (key, count) -> count == 1 ? null : count - 1);
            }
            if (latest.length() < MAX_PENDING_STATS) latest.put(item.event);
        }
        return latest;
    }

    // Retry older foreground events only in space left after the latest disk
    // contents and the fresh handoff. They must never evict a newer report.
    private JSONArray recoverUnsavedStats(JSONArray latest, List<QueuedStatsEvent> combined) throws JSONException {
        if (latest.length() >= MAX_PENDING_STATS) return latest;
        Set<String> saved = new HashSet<>();
        for (int i = 0; i < latest.length(); i++) saved.add(latest.getJSONObject(i).toString());
        List<JSONObject> older = new ArrayList<>();
        for (QueuedStatsEvent item : combined) {
            if (!item.restored && !saved.contains(item.event.toString())) older.add(item.event);
        }
        JSONArray result = new JSONArray();
        int start = Math.max(0, older.size() + latest.length() - MAX_PENDING_STATS);
        for (int i = start; i < older.size(); i++) result.put(older.get(i));
        for (int i = 0; i < latest.length(); i++) result.put(latest.getJSONObject(i));
        return result;
    }

    private JSONArray persistStatsQueue(final boolean force) {
        return persistStatsQueue(force, null, false);
    }

    private JSONArray persistStatsQueue(final boolean force, final List<QueuedStatsEvent> handoff) {
        return persistStatsQueue(force, handoff, handoff != null);
    }

    private boolean isCleanEmptyOnDiskLocked(final File file) {
        final File backup = new File(file.getAbsolutePath() + ".bak");
        if (backup.exists()) {
            return false;
        }
        if (!file.exists()) {
            markPendingStatsCleanEmptyLocked(null);
            return true;
        }
        final PendingStatsFileStamp emptyStamp = this.lastPersistedEmptyStamp;
        if (
            emptyStamp == null ||
            emptyStamp.writeGeneration != pendingStatsWriteGeneration ||
            !emptyStamp.path.equals(file.getAbsolutePath())
        ) {
            return false;
        }
        return emptyStamp.matchesFile(file);
    }

    private boolean matchesPersistedStatsStampLocked(final File file) {
        final PendingStatsFileStamp stamp = this.lastPersistedStatsStamp;
        if (stamp == null || stamp.writeGeneration != pendingStatsWriteGeneration || !stamp.path.equals(file.getAbsolutePath())) {
            return false;
        }
        return stamp.matchesFile(file);
    }

    private JSONArray persistStatsQueue(final boolean force, final List<QueuedStatsEvent> handoff, final boolean needResult) {
        final File dir = pendingStatsDirectory();
        if (dir == null) {
            return null;
        }
        synchronized (pendingStatsPersistLock) {
            synchronized (statsOwnerLock) {
                if (statsOwner != null && statsOwner != this) {
                    return null;
                }
            }
            if (statsStopped.get() && !force) {
                return null;
            }
            final File file = new File(dir, PENDING_STATS_FILE);
            if (!force && handoff == null) {
                final boolean checkEmpty;
                final boolean checkNonEmpty;
                synchronized (statsQueue) {
                    final boolean empty = statsInFlight.isEmpty() && statsQueue.isEmpty();
                    final boolean unsaved = statsUnsaved;
                    if (!unsaved && empty) {
                        checkEmpty = true;
                        checkNonEmpty = false;
                    } else if (
                        !unsaved &&
                        !empty &&
                        restoredStatsGeneration == statsOwnershipGeneration &&
                        this.lastPersistedStatsStamp != null &&
                        this.lastPersistedStatsStamp.writeGeneration == pendingStatsWriteGeneration
                    ) {
                        checkEmpty = false;
                        checkNonEmpty = true;
                    } else {
                        checkEmpty = false;
                        checkNonEmpty = false;
                    }
                }
                if (checkEmpty && isCleanEmptyOnDiskLocked(file)) {
                    synchronized (statsQueue) {
                        if (statsInFlight.isEmpty() && statsQueue.isEmpty() && !statsUnsaved) {
                            return null;
                        }
                    }
                } else if (checkNonEmpty && matchesPersistedStatsStampLocked(file)) {
                    synchronized (statsQueue) {
                        if (!statsUnsaved && !(statsInFlight.isEmpty() && statsQueue.isEmpty())) {
                            if (!needResult) {
                                return null;
                            }
                            final List<QueuedStatsEvent> snapshot = new ArrayList<>(statsInFlight.size() + statsQueue.size());
                            snapshot.addAll(statsInFlight);
                            snapshot.addAll(statsQueue);
                            return buildPendingStatsArray(snapshot);
                        }
                    }
                }
            }
            clearPendingStatsDiskStateLocked();
            boolean writeSucceeded = false;
            List<QueuedStatsEvent> combined;
            synchronized (statsQueue) {
                combined = new ArrayList<>(statsInFlight.size() + statsQueue.size());
                combined.addAll(statsInFlight);
                combined.addAll(statsQueue);
                statsUnsaved = false;
            }
            try {
                JSONArray arr;
                if (restoredStatsGeneration != statsOwnershipGeneration) {
                    if (combined.stream().allMatch((item) -> item.restored)) {
                        writeSucceeded = true;
                        return null;
                    }
                    arr = mergePendingStats(file, handoff == null ? combined : handoff, handoff != null);
                    if (handoff != null && shutdownStatsWriteFailed) arr = recoverUnsavedStats(arr, combined);
                } else {
                    arr = buildPendingStatsArray(combined);
                }
                final PendingStatsFileStamp written = writeFileAtomically(file, arr.toString().getBytes(StandardCharsets.UTF_8));
                if (afterPendingStatsRenameForTests != null) afterPendingStatsRenameForTests.run();
                pendingStatsWriteGeneration++;
                writeSucceeded = true;
                if (arr.length() == 0) {
                    File backup = new File(file.getAbsolutePath() + ".bak");
                    if (backup.exists() && !backup.delete()) {
                        if (logger != null) {
                            logger.error("Failed to delete empty stats backup");
                        }
                        clearPendingStatsDiskStateLocked();
                    } else {
                        markPendingStatsCleanEmptyLocked(written);
                    }
                    return null;
                }
                markPendingStatsCleanNonEmptyLocked(written);
                return arr;
            } catch (Exception e) {
                if (force && handoff == null && !combined.isEmpty()) shutdownStatsWriteFailed = true;
                if (logger != null) {
                    logger.error("Failed to persist stats queue");
                    logger.debug("Error: " + e.getMessage());
                }
                return null;
            } finally {
                if (!writeSucceeded) {
                    pendingStatsWriteGeneration++;
                    clearPendingStatsDiskStateLocked();
                    synchronized (statsQueue) {
                        statsUnsaved = true;
                    }
                }
            }
        }
    }

    private static String readFileUtf8(final File file) throws IOException {
        final long length = file.length();
        final byte[] buf = new byte[length > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) length];
        try (FileInputStream in = new FileInputStream(file)) {
            int offset = 0;
            while (offset < buf.length) {
                final int read = in.read(buf, offset, buf.length - offset);
                if (read < 0) {
                    break;
                }
                offset += read;
            }
            return new String(buf, 0, offset, StandardCharsets.UTF_8);
        }
    }

    private void sweepPendingStatsTempFiles(final File directory) {
        final String prefix = PENDING_STATS_FILE + ".";
        final String ownName = pendingStatsTempFile(directory).getName();
        final File[] candidates;
        try {
            candidates = directory.listFiles(
                (dir, name) ->
                    name.startsWith(prefix) &&
                    !name.equals(ownName) &&
                    (name.equals(prefix + "tmp") ||
                        name.substring(prefix.length()).matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\\.tmp"))
            );
        } catch (SecurityException ignored) {
            return;
        }
        if (candidates == null) return;
        final long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1);
        for (final File candidate : candidates) {
            try {
                final long modified = candidate.lastModified();
                if (modified <= 0 || modified >= cutoff || !candidate.isFile()) continue;
                // Never create a missing file or wait for another process, even if its write is old.
                try (
                    FileInputStream input = new FileInputStream(candidate);
                    FileLock lock = input.getChannel().tryLock(0, Long.MAX_VALUE, true)
                ) {
                    if (lock != null && candidate.lastModified() == modified && !candidate.delete() && logger != null) {
                        logger.debug("Could not remove stale pending stats staging file");
                    }
                }
            } catch (IOException | OverlappingFileLockException | SecurityException ignored) {
                // Cleanup is best effort and must never prevent restore.
            }
        }
    }

    static File pendingStatsTempFile(final File directory) {
        // pendingStatsPersistLock serializes local writers. Other processes need separate staging files.
        return new File(directory, PENDING_STATS_FILE + "." + PROCESS_ID + ".tmp");
    }

    private PendingStatsFileStamp writeFileAtomically(final File file, final byte[] bytes) throws IOException {
        final File tmp = pendingStatsTempFile(file.getParentFile());
        File backup = null;
        try (FileOutputStream out = new FileOutputStream(tmp); FileLock lock = out.getChannel().tryLock()) {
            if (lock == null) throw new IOException("Stats staging file is busy");
            out.write(bytes);
            out.flush();
            // Rename preserves the staged inode and mtime. A subsequent stat of the destination
            // could instead describe a replacement published by another process.
            final PendingStatsFileStamp stagedStamp = readPendingStatsFileStamp(tmp, file, pendingStatsWriteGeneration + 1);
            final PendingStatsFileStamp written = stagedStamp == null ? null : stagedStamp.withContent(bytes);
            if (tmp.renameTo(file)) {
                return written;
            }
            if (file.exists()) {
                backup = new File(file.getAbsolutePath() + ".bak");
                if (backup.exists() && !backup.delete()) {
                    throw new IOException("Failed to replace " + file.getAbsolutePath());
                }
                if (!file.renameTo(backup)) {
                    throw new IOException("Failed to replace " + file.getAbsolutePath());
                }
            }
            if (tmp.renameTo(file)) {
                if (backup != null && backup.exists() && !backup.delete()) {
                    if (logger != null) {
                        logger.error("Failed to delete stats backup");
                    }
                }
                backup = null;
                return written;
            }
            throw new IOException("Failed to persist " + file.getAbsolutePath());
        } finally {
            if (backup != null && !file.exists()) {
                backup.renameTo(file);
            }
            if (tmp.exists() && !tmp.delete()) {
                tmp.deleteOnExit();
            }
        }
    }

    private void ensureStatsTimerStarted() {
        synchronized (statsSchedulerLock) {
            if (statsStopped.get() || statsFlushSchedulingDisabledForTests || statsScheduler.isShutdown()) {
                return;
            }
            final long intervalMs = statsFlushIntervalOverrideMs != null ? statsFlushIntervalOverrideMs : STATS_FLUSH_INTERVAL_MS;
            if (statsFlushTask == null || statsFlushTask.isCancelled() || statsFlushTask.isDone()) {
                try {
                    statsFlushTask = statsScheduler.scheduleAtFixedRate(
                        this::flushStatsQueue,
                        intervalMs,
                        intervalMs,
                        TimeUnit.MILLISECONDS
                    );
                } catch (RejectedExecutionException e) {
                    if (logger != null) {
                        logger.debug("Stats scheduler shut down, skipping timer start");
                    }
                }
            }
        }
    }

    /** Delays the next stats retry. Retry-After replaces the backoff when the server sent one. */
    private void backOffStats() {
        if (isRemoteBlocked()) return;
        synchronized (statsBackoffLock) {
            final long ceilingMs = Math.min(STATS_BACKOFF_MAX_MS, STATS_FLUSH_INTERVAL_MS << Math.min(statsFailedAttempts, 20));
            statsFailedAttempts++;
            // Jitter keeps devices that failed together from retrying together.
            final long delayMs = ThreadLocalRandom.current().nextLong(ceilingMs / 2, ceilingMs + 1);
            statsRetryAtNanos = statsBackoffClock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(delayMs);
        }
    }

    /** Lets the next periodic flush send right away: the stats server answered, or the app returned to the foreground. */
    void resetStatsBackoff() {
        synchronized (statsBackoffLock) {
            statsFailedAttempts = 0;
        }
    }

    private boolean isStatsBackoffActive() {
        synchronized (statsBackoffLock) {
            return statsFailedAttempts > 0 && statsBackoffClock.getAsLong() - statsRetryAtNanos < 0L;
        }
    }

    private void flushStatsQueue() {
        if (statsStopped.get() || restoredStatsGeneration != statsOwnershipGeneration) {
            return;
        }
        if (statsQueue.isEmpty() && !recoveredReportsWaiting) return;

        // While Retry-After is active, save new events but skip the network call.
        if (isRemoteBlocked()) {
            logger.debug("Deferring stats flush until Retry-After expires.");
            if (statsUnsaved) persistStatsQueue();
            return;
        }

        String statsUrl = this.statsUrl;
        if (statsUrl == null || statsUrl.isEmpty()) {
            synchronized (statsQueue) {
                if (!statsQueue.isEmpty() || !statsInFlight.isEmpty()) {
                    statsQueue.clear();
                    statsInFlight.clear();
                    statsUnsaved = true;
                }
            }
            persistStatsQueue();
            return;
        }

        if (!statsFlushInFlight.compareAndSet(false, true)) {
            return;
        }

        // Retry one failed handoff per periodic flush, outside the queue lock.
        if (
            prefs != null &&
            (recoveredReportsWaiting ||
                statsQueue.stream().anyMatch((item) -> {
                    String id = recoveredFailureId(item.event);
                    return id != null && prefs.contains(RECOVERED_FAILURE_PREFIX + id);
                }))
        ) {
            reportRecoveredFailures();
        }
        // The backoff only delays the network call: save events queued since the last write, as a send would.
        if (isStatsBackoffActive()) {
            if (statsUnsaved) persistStatsQueue();
            statsFlushInFlight.set(false);
            return;
        }
        final List<QueuedStatsEvent> eventsToSend;
        synchronized (statsQueue) {
            if (statsQueue.isEmpty()) {
                statsFlushInFlight.set(false);
                return;
            }
            // The report remains authoritative until the queue is durable and
            // acknowledged. A failed write must never expose it to the sender.
            eventsToSend = new ArrayList<>();
            String batchAppId = null;
            for (QueuedStatsEvent item : statsQueue) {
                String id = recoveredFailureId(item.event);
                if (id != null && prefs != null && prefs.contains(RECOVERED_FAILURE_PREFIX + id)) continue;
                String eventAppId = item.event.optString("app_id", "");
                if (batchAppId == null) {
                    batchAppId = eventAppId;
                } else if (!batchAppId.equals(eventAppId)) {
                    continue;
                }
                eventsToSend.add(item);
            }
            if (eventsToSend.isEmpty()) {
                statsFlushInFlight.set(false);
                return;
            }
            if (eventsToSend.size() == statsQueue.size()) statsQueue.clear();
            else statsQueue.removeAll(eventsToSend);
            statsInFlight.clear();
            statsInFlight.addAll(eventsToSend);
        }
        persistStatsQueue();

        try {
            JSONArray jsonArray = new JSONArray();
            for (QueuedStatsEvent queuedEvent : eventsToSend) {
                jsonArray.put(queuedEvent.event);
            }

            Request request = new Request.Builder()
                .url(statsUrl)
                .post(RequestBody.create(jsonArray.toString(), MediaType.get("application/json")))
                .build();

            final int eventCount = eventsToSend.size();
            final long requestStartElapsedRealtime = statsFailureElapsedRealtimeStubForTests ? 0L : SystemClock.elapsedRealtime();
            DownloadService.sharedClient.newCall(request).enqueue(
                new okhttp3.Callback() {
                    @Override
                    public void onFailure(@NonNull Call call, @NonNull IOException e) {
                        if (abandonStoppedStatsFlush()) {
                            return;
                        }
                        final long elapsedMs = statsFailureElapsedRealtimeStubForTests
                            ? 0L
                            : SystemClock.elapsedRealtime() - requestStartElapsedRealtime;
                        requeueStatsEvents(eventsToSend);
                        if (logger != null) {
                            logger.error(
                                StatsBatchFailureDiagnostics.formatFailureMessage(
                                    "Failed to send stats batch",
                                    StatsBatchFailureDiagnostics.safeDestinationUrl(call.request().url()),
                                    StatsBatchFailureDiagnostics.STATUS_UNAVAILABLE,
                                    elapsedMs
                                )
                            );
                        }
                        statsFlushInFlight.set(false);
                    }

                    @Override
                    public void onResponse(@NonNull Call call, @NonNull Response response) throws IOException {
                        boolean continueFlush = false;
                        try (ResponseBody responseBody = response.body()) {
                            if (abandonStoppedStatsFlush()) {
                                return;
                            }
                            final String safeDestination = StatsBatchFailureDiagnostics.safeDestinationUrl(response.request().url());
                            final String responseData;
                            try {
                                responseData = responseBody != null ? responseBody.string() : "";
                            } catch (IOException readEx) {
                                final long readFailureElapsedMs = statsFailureElapsedRealtimeStubForTests
                                    ? 0L
                                    : SystemClock.elapsedRealtime() - requestStartElapsedRealtime;
                                checkAndHandleRateLimitResponse(response, "");
                                if (response.isSuccessful()) {
                                    clearStatsInFlightAndPersist();
                                    runStatsCallbacks(eventsToSend);
                                    continueFlush = true;
                                    return;
                                }
                                if (!isTransientStatsFailure(response.code())) {
                                    clearStatsInFlightAndPersist();
                                    if (logger != null) {
                                        logger.error(
                                            StatsBatchFailureDiagnostics.formatFailureMessage(
                                                "Dropping stats batch after permanent error",
                                                safeDestination,
                                                String.valueOf(response.code()),
                                                readFailureElapsedMs
                                            )
                                        );
                                    }
                                    continueFlush = true;
                                    return;
                                }
                                requeueStatsEvents(eventsToSend);
                                if (logger != null) {
                                    logger.error(
                                        StatsBatchFailureDiagnostics.formatFailureMessage(
                                            "Error sending stats batch",
                                            safeDestination,
                                            String.valueOf(response.code()),
                                            readFailureElapsedMs
                                        )
                                    );
                                }
                                return;
                            }
                            final long normalElapsedMs = statsFailureElapsedRealtimeStubForTests
                                ? 0L
                                : SystemClock.elapsedRealtime() - requestStartElapsedRealtime;
                            if (checkAndHandleRateLimitResponse(response, responseData).blocked) {
                                requeueStatsEvents(eventsToSend);
                                if (logger != null) {
                                    logger.error(
                                        StatsBatchFailureDiagnostics.formatFailureMessage(
                                            "Error sending stats batch",
                                            safeDestination,
                                            String.valueOf(response.code()),
                                            normalElapsedMs
                                        )
                                    );
                                }
                                return;
                            }

                            if (response.isSuccessful()) {
                                clearStatsInFlightAndPersist();
                                if (logger != null) {
                                    logger.info("Stats batch sent successfully");
                                    logger.debug("Sent " + eventCount + " events");
                                }
                                runStatsCallbacks(eventsToSend);
                                continueFlush = true;
                            } else if (isTransientStatsFailure(response.code())) {
                                requeueStatsEvents(eventsToSend);
                                if (logger != null) {
                                    logger.error(
                                        StatsBatchFailureDiagnostics.formatFailureMessage(
                                            "Error sending stats batch",
                                            safeDestination,
                                            String.valueOf(response.code()),
                                            normalElapsedMs
                                        )
                                    );
                                }
                            } else {
                                clearStatsInFlightAndPersist();
                                if (logger != null) {
                                    logger.error(
                                        StatsBatchFailureDiagnostics.formatFailureMessage(
                                            "Dropping stats batch after permanent error",
                                            safeDestination,
                                            String.valueOf(response.code()),
                                            normalElapsedMs
                                        )
                                    );
                                }
                                continueFlush = true;
                            }
                        } finally {
                            statsFlushInFlight.set(false);
                            if (continueFlush && !statsQueue.isEmpty()) {
                                flushStatsQueue();
                            }
                        }
                    }
                }
            );
        } catch (RuntimeException e) {
            if (logger != null) {
                logger.error("Failed to dispatch stats batch: " + e.getMessage());
            }
            requeueStatsEvents(eventsToSend);
            statsFlushInFlight.set(false);
        }
    }

    private boolean abandonStoppedStatsFlush() {
        if (!statsStopped.get()) {
            return false;
        }
        statsFlushInFlight.set(false);
        return true;
    }

    /**
     * Only 429, request timeout and 5xx are worth retrying; other 4xx are permanent rejections.
     */
    private static boolean isTransientStatsFailure(final int statusCode) {
        return statusCode == 429 || statusCode == 408 || statusCode >= 500;
    }

    private void clearStatsInFlightAndPersist() {
        resetStatsBackoff();
        synchronized (statsQueue) {
            if (!statsInFlight.isEmpty()) {
                statsInFlight.clear();
                statsUnsaved = true;
            }
        }
        persistStatsQueue();
    }

    private void requeueStatsEvents(final List<QueuedStatsEvent> events) {
        if (statsStopped.get() || events == null || events.isEmpty()) {
            return;
        }
        backOffStats();
        synchronized (statsQueue) {
            statsInFlight.clear();
            statsQueue.addAll(0, events);
            if (statsQueue.size() > MAX_PENDING_STATS) {
                statsQueue.subList(0, statsQueue.size() - MAX_PENDING_STATS).clear();
                statsUnsaved = true;
            }
        }
        persistStatsQueue();
        ensureStatsTimerStarted();
    }

    private void runStatsCallbacks(final List<QueuedStatsEvent> sentEvents) {
        for (final QueuedStatsEvent sentEvent : sentEvents) {
            if (sentEvent.onSent == null) {
                continue;
            }

            try {
                sentEvent.onSent.run();
            } catch (Exception e) {
                if (logger != null) {
                    logger.error("Error running stats sent callback");
                    logger.debug("Error: " + e.getMessage());
                }
            }
        }
    }

    public BundleInfo getBundleInfo(final String id) {
        String trueId = BundleInfo.VERSION_UNKNOWN;
        if (id != null) {
            trueId = id;
        }
        BundleInfo result;
        if (BundleInfo.ID_BUILTIN.equals(trueId)) {
            result = new BundleInfo(
                trueId,
                this.versionBuild == null || this.versionBuild.isEmpty() ? null : this.versionBuild,
                BundleStatus.SUCCESS,
                "",
                ""
            );
        } else if (BundleInfo.VERSION_UNKNOWN.equals(trueId)) {
            result = new BundleInfo(trueId, null, BundleStatus.ERROR, "", "");
        } else {
            String stored = null;
            try {
                stored = this.prefs.getString(trueId + INFO_SUFFIX, "");
                if (stored == null || stored.isEmpty()) {
                    this.bundleInfoCache.remove(trueId);
                    result = new BundleInfo(trueId, null, BundleStatus.PENDING, "", "");
                } else {
                    final CachedBundleInfo cached = this.bundleInfoCache.get(trueId);
                    if (cached != null && (cached.rawJson == stored || cached.rawJson.equals(stored))) {
                        result = cached.bundleInfo;
                    } else {
                        result = BundleInfo.fromJSON(stored);
                        this.cacheBundleInfo(trueId, stored, result);
                    }
                }
            } catch (JSONException e) {
                this.bundleInfoCache.remove(trueId);
                logger.error("Failed to parse bundle info");
                logger.debug("Bundle ID: " + trueId + ", Error: " + e.getMessage());
                // Clear corrupted data under the per-bundle metadata lock only if the row still holds the
                // value that failed to parse so repaired rows are preserved and removal cannot race
                // rollback's hasStoredBundleInfo -> getBundleInfo check.
                synchronized (bundleInfoLockFor(trueId)) {
                    final String currentStored = this.prefs.getString(trueId + INFO_SUFFIX, null);
                    if (Objects.equals(stored, currentStored)) {
                        final SharedPreferences.Editor prefsEditor = this.editPrefs();
                        if (prefsEditor != null) {
                            prefsEditor.remove(trueId + INFO_SUFFIX);
                            prefsEditor.remove(trueId + RECOVERY_RECEIPT_SUFFIX);
                            this.commitPrefs(prefsEditor);
                        }
                    }
                }
                result = new BundleInfo(trueId, null, BundleStatus.ERROR, "", "");
            }
        }
        return result;
    }

    public BundleInfo getBundleInfoByName(final String versionName) {
        final List<BundleInfo> installed = this.list(false);
        for (final BundleInfo i : installed) {
            if (i.getVersionName().equals(versionName)) {
                return i;
            }
        }
        return null;
    }

    /** A same-version bundle that is fully stored and installable, regardless of directory listing order. */
    BundleInfo findReusableBundleByVersionName(final String versionName) {
        return this.findReusableBundleByVersionName(versionName, null);
    }

    /** First installable same-version bundle that {@code accept} also admits (all of them are examined). */
    BundleInfo findReusableBundleByVersionName(final String versionName, final java.util.function.Predicate<BundleInfo> accept) {
        if (versionName == null || versionName.isEmpty() || this.documentsDir == null) {
            return null;
        }
        for (final BundleInfo i : this.list(false)) {
            if (
                i != null &&
                versionName.equals(i.getVersionName()) &&
                i.isDownloaded() &&
                !i.isErrorStatus() &&
                !i.isDeleted() &&
                !i.isDeleting() &&
                BundleStatus.DOWNLOADING != i.getStatus() &&
                this.isBundleOnDisk(i.getId()) &&
                (accept == null || accept.test(i))
            ) {
                return i;
            }
        }
        return null;
    }

    /**
     * Finds a same-version registry record only when {@link #getBundleInfoByName(String)} returned null,
     * typically a deleted tombstone or other incomplete state kept in prefs.
     */
    public BundleInfo findRegistryBundleByVersionName(final String versionName) {
        if (versionName == null || versionName.isEmpty() || this.prefs == null) {
            return null;
        }
        BundleInfo tombstoneMatch = null;
        for (final BundleInfo i : this.list(true)) {
            if (i == null || i.isBuiltin() || i.isUnknown() || !versionName.equals(i.getVersionName())) {
                continue;
            }
            if (!i.isDeleted() && !i.isDeleting()) {
                return i;
            }
            if (tombstoneMatch == null) {
                tombstoneMatch = i;
            }
        }
        return tombstoneMatch;
    }

    private void removeBundleInfo(final String id) {
        this.saveBundleInfo(id, null);
    }

    public boolean saveBundleInfo(final String id, final BundleInfo info) {
        return saveBundleInfo(id, info, null, false);
    }

    private static String normalizeOptionalBundleField(final String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private static boolean isPersistedBundleInfoMatching(final String storedJson, final BundleInfo expected) {
        if (storedJson == null || storedJson.isEmpty() || expected == null) {
            return false;
        }
        try {
            final JSONObject storedObject = new JSONObject(new JSONTokener(storedJson));
            // An unrecognized stored status reads back as ERROR, but the row must still be rewritten with a valid one.
            if (storedObject.has("status") && BundleStatus.fromString(storedObject.getString("status")) == null) {
                return false;
            }
            final BundleInfo existing = BundleInfo.fromJSON(storedObject);
            return (
                existing.getId().equals(expected.getId()) &&
                existing.getVersionName().equals(expected.getVersionName()) &&
                existing.getStatus() == expected.getStatus() &&
                existing.getDownloaded().equals(expected.getDownloaded()) &&
                existing.getChecksum().equals(expected.getChecksum()) &&
                Objects.equals(normalizeOptionalBundleField(existing.getLink()), normalizeOptionalBundleField(expected.getLink())) &&
                Objects.equals(normalizeOptionalBundleField(existing.getComment()), normalizeOptionalBundleField(expected.getComment()))
            );
        } catch (JSONException ignored) {
            return false;
        }
    }

    private boolean saveBundleInfo(final String id, final BundleInfo info, final String receipt, final boolean recoveredFailure) {
        if (id == null || (info != null && (info.isBuiltin() || info.isUnknown()))) {
            logger.debug("Not saving info for bundle: [" + id + "] " + info);
            return false;
        }

        synchronized (bundleInfoLockFor(id)) {
            final boolean removeDownloadGen = info == null || info.getStatus() != BundleStatus.DOWNLOADING;
            final boolean removeFailureSettlement =
                recoveredFailure || info == null || info.isDeleted() || info.getStatus() == BundleStatus.DOWNLOADING;
            final boolean removeReceipt =
                receipt == null &&
                (info == null || info.getStatus() == BundleStatus.DOWNLOADING || info.isDeleted() || info.isErrorStatus());
            if (!this.needsPrefsCommitRepair() && info != null && receipt == null && !recoveredFailure && this.prefs != null) {
                final BundleInfo update = info.setId(id);
                final boolean genPresent = removeDownloadGen && this.prefs.contains(id + DOWNLOAD_GENERATION_SUFFIX);
                final boolean failurePresent =
                    removeFailureSettlement &&
                    (this.prefs.contains(id + FAILURE_SETTLEMENT_SUFFIX) || this.prefs.contains(id + FAILURE_COUNT_SUFFIX));
                final boolean receiptPresent = removeReceipt && this.prefs.contains(id + RECOVERY_RECEIPT_SUFFIX);
                if (
                    !genPresent &&
                    !failurePresent &&
                    !receiptPresent &&
                    isPersistedBundleInfoMatching(this.prefs.getString(id + INFO_SUFFIX, null), update)
                ) {
                    return true;
                }
            }
            final SharedPreferences.Editor prefsEditor = this.editPrefs();
            if (prefsEditor == null) {
                return false;
            }
            if (removeDownloadGen) prefsEditor.remove(id + DOWNLOAD_GENERATION_SUFFIX);
            // Save the failure handoff atomically with ERROR, before the next launch can skip the row.
            if (removeFailureSettlement) {
                prefsEditor.remove(id + FAILURE_SETTLEMENT_SUFFIX);
                prefsEditor.remove(id + FAILURE_COUNT_SUFFIX);
                prefsEditor.remove(id + FAILURE_DETAIL_SUFFIX);
            }
            if (recoveredFailure) {
                prefsEditor.putBoolean(INTERRUPTED_DOWNLOAD_BUNDLE_PREFIX + id, true);
                if (
                    recoveryGeneration == prefs.getLong(RESET_GENERATION, 0) &&
                    !previewSession &&
                    !prefs.getBoolean(INCOMPLETE_FAIL_REPORTED_PREFIX + id, false)
                ) {
                    // Claim the report with ERROR. The queue removes its handoff key after persistence,
                    // but a delayed waiter must still see that recovery owns the failure.
                    prefsEditor.putBoolean(INCOMPLETE_FAIL_REPORTED_PREFIX + id, true);
                    prefsEditor.putString(RECOVERED_FAILURE_PREFIX + id, info.getVersionName());
                    if ("insufficient_disk_space".equals(recoveryFailureDetail)) prefsEditor.putBoolean(RECOVERED_DISK_PREFIX + id, true);
                }
            }
            // The receipt and PENDING row must survive the same crash boundary.
            if (receipt != null) {
                prefsEditor.putString(id + RECOVERY_RECEIPT_SUFFIX, receipt);
            } else if (removeReceipt) {
                prefsEditor.remove(id + RECOVERY_RECEIPT_SUFFIX);
            }
            if (info == null) {
                logger.debug("Removing info for bundle [" + id + "]");
                prefsEditor.remove(id + INFO_SUFFIX);
            } else {
                final BundleInfo update = info.setId(id);
                String jsonString = update.toString();
                logger.debug("Storing info for bundle [" + id + "] " + update.getClass().getName() + " -> " + jsonString);
                prefsEditor.putString(id + INFO_SUFFIX, jsonString);
            }
            final boolean committed = this.commitPrefs(prefsEditor);
            if (committed) {
                this.bundleInfoCache.remove(id);
            }
            return committed;
        }
    }

    private void cacheBundleInfo(final String id, final String rawJson, final BundleInfo bundleInfo) {
        synchronized (this.bundleInfoCache) {
            if (this.bundleInfoCache.size() >= BUNDLE_INFO_CACHE_MAX_ENTRIES && !this.bundleInfoCache.containsKey(id)) {
                this.bundleInfoCache.clear();
            }
            this.bundleInfoCache.put(id, new CachedBundleInfo(rawJson, bundleInfo));
        }
    }

    int getBundleInfoCacheSizeForTesting() {
        return this.bundleInfoCache.size();
    }

    private void setBundleStatus(final String id, final BundleStatus status) {
        if (id != null && status != null) {
            BundleInfo info = this.getBundleInfo(id);
            logger.debug("Setting status for bundle [" + id + "] to " + status);
            this.saveBundleInfo(id, info.setStatus(status));
        }
    }

    private String getCurrentBundleId() {
        if (this.isUsingBuiltin()) {
            return BundleInfo.ID_BUILTIN;
        } else {
            final String path = this.getCurrentBundlePath();
            return path.substring(path.lastIndexOf('/') + 1);
        }
    }

    public BundleInfo getCurrentBundle() {
        return this.getBundleInfo(this.getCurrentBundleId());
    }

    public String getCurrentBundlePath() {
        String path = this.prefs.getString(this.CAP_SERVER_PATH, "public");
        if (path.trim().isEmpty()) {
            return "public";
        }
        return path;
    }

    public Boolean isUsingBuiltin() {
        return this.getCurrentBundlePath().equals("public");
    }

    public BundleInfo getFallbackBundle() {
        final String id = this.prefs.getString(FALLBACK_VERSION, BundleInfo.ID_BUILTIN);
        return this.getBundleInfo(id);
    }

    private boolean isFallbackBundleDirty(final String targetId) {
        return this.prefs == null || !Objects.equals(this.prefs.getString(FALLBACK_VERSION, null), targetId);
    }

    private void setFallbackBundle(final BundleInfo fallback) {
        final String targetId = fallback == null ? BundleInfo.ID_BUILTIN : fallback.getId();
        if (!this.needsPrefsCommitRepair() && !this.isFallbackBundleDirty(targetId)) {
            return;
        }
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor != null) {
            prefsEditor.putString(FALLBACK_VERSION, targetId);
            this.commitPrefs(prefsEditor);
        }
    }

    public BundleInfo getNextBundle() {
        final String id = this.prefs.getString(NEXT_VERSION, null);
        if (id == null) return null;
        return this.getBundleInfo(id);
    }

    public boolean clearNextBundleIfCurrent() {
        return this.clearNextBundleIfMatches(this.getCurrentBundle().getId());
    }

    boolean clearNextBundleIfMatches(final String installedBundleId) {
        synchronized (nextBundleLock) {
            final BundleInfo next = this.getNextBundle();
            if (next == null || !next.getId().equals(installedBundleId)) {
                return false;
            }
            return this.setNextBundle(null);
        }
    }

    /**
     * Captures the raw stored next bundle ID atomically under {@code nextBundleLock}.
     * Returns an empty string when no next bundle is queued (distinguishing an empty slot from null mock returns).
     */
    String captureNextBundleId() {
        synchronized (nextBundleLock) {
            final String rawCurrent = this.prefs != null ? this.prefs.getString(NEXT_VERSION, null) : null;
            return rawCurrent == null || rawCurrent.isEmpty() ? "" : rawCurrent;
        }
    }

    private void clearRejectedBelowFloorMarkerLocked() {
        if (this.prefs == null || !this.prefs.contains(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID)) {
            return;
        }
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor != null) {
            prefsEditor.remove(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID);
            this.commitPrefs(prefsEditor);
        }
    }

    private boolean isNextBundleEligibleLocked(final String bundleId) {
        if (BundleInfo.ID_BUILTIN.equals(bundleId)) {
            return true;
        }
        if (this.hasUnpublishedDownloadFinalizationLocked(bundleId)) {
            return false;
        }
        synchronized (bundleInfoLockFor(bundleId)) {
            final boolean hasStoredInfo = this.hasStoredBundleInfo(bundleId);
            final BundleInfo info = this.getBundleInfo(bundleId);
            return (
                hasStoredInfo &&
                !this.isBundleBeingDeleted(bundleId) &&
                !info.isErrorStatus() &&
                !info.isDeleted() &&
                !info.isDeleting() &&
                !this.isVersionBelowBuiltin(info.getVersionName()) &&
                this.bundleExists(bundleId)
            );
        }
    }

    private boolean commitNextBundleSnapshotLocked(
        final String currentNextId,
        final String targetNextId,
        final boolean needsPendingStatus,
        final BundleInfo pendingBundle,
        final BundleInfo[] bundleToNotifyOut
    ) {
        final boolean queueChanged = !Objects.equals(currentNextId, targetNextId);
        if (!queueChanged && !needsPendingStatus) {
            this.clearRejectedBelowFloorMarkerLocked();
            return true;
        }
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null) {
            return false;
        }
        if (targetNextId == null) {
            prefsEditor.remove(NEXT_VERSION);
        } else {
            prefsEditor.putString(NEXT_VERSION, targetNextId);
        }
        if (needsPendingStatus && targetNextId != null && pendingBundle != null) {
            logger.debug("Setting status for bundle [" + targetNextId + "] to " + BundleStatus.PENDING);
            prefsEditor.putString(targetNextId + INFO_SUFFIX, pendingBundle.toString());
        }
        prefsEditor.remove(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID);
        if (!this.commitPrefs(prefsEditor)) {
            logger.error("Failed to restore pre-preview next bundle target: " + targetNextId);
            final String rawAfterFail = this.prefs != null ? this.prefs.getString(NEXT_VERSION, null) : null;
            final String afterFailNextId = rawAfterFail == null || rawAfterFail.isEmpty() ? null : rawAfterFail;
            if (!Objects.equals(afterFailNextId, targetNextId)) {
                final SharedPreferences.Editor clearEditor = this.editPrefs();
                if (clearEditor != null) {
                    clearEditor.remove(NEXT_VERSION);
                    clearEditor.remove(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID);
                    this.commitPrefs(clearEditor);
                }
            } else if (queueChanged && targetNextId != null) {
                bundleToNotifyOut[0] = pendingBundle;
            }
            return false;
        }
        if (queueChanged && targetNextId != null) {
            bundleToNotifyOut[0] = pendingBundle;
        }
        return true;
    }

    /**
     * Restores or clears the pre-preview {@code next} bundle atomically under {@code nextBundleLock}.
     * Discards preview-owned selections by returning the slot to the eligible pre-preview snapshot (or empty
     * when there was none), never revives a bundle cleared by {@code reload()} for {@code VERSION_BELOW_NATIVE},
     * normalizes a restored non-current bundle back to {@code PENDING} for readiness protection, clears an
     * ineligible or below-floor snapshot, and emits {@code setNext} when an eligible bundle changes the slot.
     */
    boolean restoreNextBundleSnapshot(final String previousNextBundleId) {
        final String normalizedSnapshot = previousNextBundleId == null || previousNextBundleId.isEmpty() ? null : previousNextBundleId;
        final BundleInfo[] bundleToNotifyOut = new BundleInfo[1];
        final boolean result;
        deleteLock.lock();
        try {
            synchronized (nextBundleLock) {
                final String rawCurrent = this.prefs != null ? this.prefs.getString(NEXT_VERSION, null) : null;
                final String currentNextId = rawCurrent == null || rawCurrent.isEmpty() ? null : rawCurrent;
                final String rawRejected = this.prefs != null ? this.prefs.getString(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID, null) : null;
                final String rejectedNextId = rawRejected == null || rawRejected.isEmpty() ? null : rawRejected;

                if (normalizedSnapshot == null || normalizedSnapshot.equals(rejectedNextId)) {
                    result = this.commitNextBundleSnapshotLocked(currentNextId, null, false, null, bundleToNotifyOut);
                } else if (BundleInfo.ID_BUILTIN.equals(normalizedSnapshot)) {
                    final BundleInfo builtin = this.getBundleInfo(BundleInfo.ID_BUILTIN);
                    result = this.commitNextBundleSnapshotLocked(currentNextId, BundleInfo.ID_BUILTIN, false, builtin, bundleToNotifyOut);
                } else if (this.hasUnpublishedDownloadFinalizationLocked(normalizedSnapshot)) {
                    logger.warn("Clearing ineligible or below-floor pre-preview next bundle: " + normalizedSnapshot);
                    result = this.commitNextBundleSnapshotLocked(currentNextId, null, false, null, bundleToNotifyOut);
                } else {
                    synchronized (bundleInfoLockFor(normalizedSnapshot)) {
                        if (!this.isNextBundleEligibleLocked(normalizedSnapshot)) {
                            logger.warn("Clearing ineligible or below-floor pre-preview next bundle: " + normalizedSnapshot);
                            result = this.commitNextBundleSnapshotLocked(currentNextId, null, false, null, bundleToNotifyOut);
                        } else {
                            final BundleInfo info = this.getBundleInfo(normalizedSnapshot);
                            final boolean isCurrentSuccess =
                                normalizedSnapshot.equals(this.getCurrentBundleId()) && BundleStatus.SUCCESS == info.getStatus();
                            final boolean needsPendingStatus =
                                !info.isUnknown() &&
                                !isCurrentSuccess &&
                                (BundleStatus.PENDING != info.getStatus() || !normalizedSnapshot.equals(info.getId()));
                            final BundleInfo pendingBundle = needsPendingStatus
                                ? info.setStatus(BundleStatus.PENDING).setId(normalizedSnapshot)
                                : info;
                            result = this.commitNextBundleSnapshotLocked(
                                currentNextId,
                                normalizedSnapshot,
                                needsPendingStatus,
                                pendingBundle,
                                bundleToNotifyOut
                            );
                        }
                    }
                }
            }
        } finally {
            deleteLock.unlock();
        }
        if (bundleToNotifyOut[0] != null) {
            final Map<String, Object> payload = new HashMap<>();
            payload.put("bundle", bundleToNotifyOut[0].toJSONMap());
            this.notifyListeners("setNext", payload);
        }
        return result;
    }

    /**
     * Clears the stored next bundle if it still matches {@code expectedBundleId} and persists a marker
     * so preview exit will not revive the rejected bundle.
     * Returns true when {@code expectedBundleId} is no longer queued (cleared now, already absent,
     * or concurrently replaced), and false only when it remains queued because the preference commit failed.
     */
    boolean ensureNextBundleClearedIfMatches(final String expectedBundleId) {
        synchronized (nextBundleLock) {
            final BundleInfo next = this.getNextBundle();
            if (next == null || !next.getId().equals(expectedBundleId)) {
                return true;
            }
            final SharedPreferences.Editor prefsEditor = this.editPrefs();
            if (prefsEditor == null) {
                return false;
            }
            final boolean hadPreviousRejected = this.prefs != null && this.prefs.contains(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID);
            final String previousRejected = hadPreviousRejected ? this.prefs.getString(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID, null) : null;
            final boolean clearPendingPreviewRestore =
                this.prefs != null && this.prefs.getBoolean(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY, false);
            final boolean hadPreviousPreviewNext = clearPendingPreviewRestore && this.prefs.contains(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY);
            final String previousPreviewNext = hadPreviousPreviewNext
                ? this.prefs.getString(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY, null)
                : null;
            prefsEditor.remove(NEXT_VERSION);
            prefsEditor.putString(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID, expectedBundleId);
            if (clearPendingPreviewRestore) {
                prefsEditor.remove(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY);
                prefsEditor.remove(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY);
            }
            if (!this.commitPrefs(prefsEditor)) {
                logger.error("Failed to commit next bundle preference");
                final SharedPreferences.Editor rollbackEditor = this.editPrefs();
                if (rollbackEditor != null) {
                    rollbackEditor.putString(NEXT_VERSION, expectedBundleId);
                    if (hadPreviousRejected && previousRejected != null) {
                        rollbackEditor.putString(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID, previousRejected);
                    } else {
                        rollbackEditor.remove(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID);
                    }
                    if (clearPendingPreviewRestore) {
                        rollbackEditor.putBoolean(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY, true);
                        if (hadPreviousPreviewNext && previousPreviewNext != null) {
                            rollbackEditor.putString(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY, previousPreviewNext);
                        } else {
                            rollbackEditor.remove(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY);
                        }
                    }
                    this.commitPrefs(rollbackEditor);
                }
                return false;
            }
            if (Boolean.TRUE.equals(this.trackingClearedNextBundle.get())) {
                this.trackedClearedNextBundleId.set(expectedBundleId);
            }
            return true;
        }
    }

    public BundleInfo getPreviewFallbackBundle() {
        final String id = this.prefs.getString(PREVIEW_FALLBACK_VERSION, null);
        if (id == null) return null;
        final BundleInfo bundle = this.getBundleInfo(id);
        if (bundle.isErrorStatus() || (!bundle.isBuiltin() && !this.bundleExists(id))) {
            this.setPreviewFallbackBundle(null);
            return null;
        }
        return bundle;
    }

    public boolean setPreviewFallbackBundle(final String fallback) {
        final SharedPreferences.Editor prefsEditor = this.editPrefs();
        if (prefsEditor == null) {
            return false;
        }
        if (fallback == null) {
            prefsEditor.remove(PREVIEW_FALLBACK_VERSION);
        } else {
            final BundleInfo newBundle = this.getBundleInfo(fallback);
            if (newBundle.isErrorStatus() || (!newBundle.isBuiltin() && !this.bundleExists(fallback))) {
                return false;
            }
            prefsEditor.putString(PREVIEW_FALLBACK_VERSION, fallback);
        }
        this.commitPrefs(prefsEditor);
        return true;
    }

    public boolean setNextBundle(final String next) {
        return this.setNextBundle(next, false);
    }

    boolean clearNextBundleForDirectInstall(final BundleInfo candidate, final java.util.function.BooleanSupplier admitInstall) {
        deleteLock.lock();
        try {
            if (candidate == null || (!candidate.isBuiltin() && !this.bundleExists(candidate.getId()))) {
                return false;
            }
            synchronized (nextBundleLock) {
                if (!admitInstall.getAsBoolean()) {
                    return false;
                }
                // Supersede the old queue only after validating the candidate under deletion admission.
                return this.setNextBundle(null);
            }
        } finally {
            deleteLock.unlock();
        }
    }

    boolean setNextBundleIfEmpty(final String next) {
        return this.setNextBundle(next, true);
    }

    boolean isTrackingClearedNextBundleSupported() {
        return true;
    }

    void beginTrackingClearedNextBundle() {
        this.trackingClearedNextBundle.set(Boolean.TRUE);
        this.trackedClearedNextBundleId.remove();
    }

    String finishTrackingClearedNextBundle() {
        try {
            return this.trackedClearedNextBundleId.get();
        } finally {
            this.trackingClearedNextBundle.remove();
            this.trackedClearedNextBundleId.remove();
        }
    }

    void clearTrackingClearedNextBundle() {
        this.trackingClearedNextBundle.remove();
        this.trackedClearedNextBundleId.remove();
    }

    private boolean setNextBundle(final String next, final boolean onlyIfEmpty) {
        BundleInfo bundleToNotify = null;
        synchronized (nextBundleLock) {
            if (onlyIfEmpty && this.getNextBundle() != null) {
                return false;
            }
            final SharedPreferences.Editor prefsEditor = this.editPrefs();
            if (prefsEditor == null) {
                return false;
            }
            final boolean hadPreviousNext = this.prefs != null && this.prefs.contains(NEXT_VERSION);
            final String previousNext = hadPreviousNext ? this.prefs.getString(NEXT_VERSION, null) : null;
            final boolean clearPendingPreviewRestore =
                this.prefs != null && this.prefs.getBoolean(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY, false);
            final boolean hadPreviousPreviewNext = clearPendingPreviewRestore && this.prefs.contains(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY);
            final String previousPreviewNext = hadPreviousPreviewNext
                ? this.prefs.getString(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY, null)
                : null;
            if (next == null) {
                prefsEditor.remove(NEXT_VERSION);
                if (clearPendingPreviewRestore) {
                    prefsEditor.remove(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY);
                    prefsEditor.remove(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY);
                }
                if (!this.commitPrefs(prefsEditor)) {
                    logger.error("Failed to commit next bundle preference");
                    final SharedPreferences.Editor rollbackEditor = this.editPrefs();
                    if (rollbackEditor != null) {
                        if (hadPreviousNext && previousNext != null) {
                            rollbackEditor.putString(NEXT_VERSION, previousNext);
                        } else {
                            rollbackEditor.remove(NEXT_VERSION);
                        }
                        if (clearPendingPreviewRestore) {
                            rollbackEditor.putBoolean(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY, true);
                            if (hadPreviousPreviewNext && previousPreviewNext != null) {
                                rollbackEditor.putString(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY, previousPreviewNext);
                            } else {
                                rollbackEditor.remove(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY);
                            }
                        }
                        this.commitPrefs(rollbackEditor);
                    }
                    return false;
                }
                if (Boolean.TRUE.equals(this.trackingClearedNextBundle.get())) {
                    this.trackedClearedNextBundleId.set(previousNext != null && !previousNext.isEmpty() ? previousNext : null);
                }
            } else {
                if (!BundleInfo.ID_BUILTIN.equals(next) && this.hasUnpublishedDownloadFinalizationLocked(next)) {
                    return false;
                }
                final String rejectedNextId = this.prefs != null ? this.prefs.getString(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID, null) : null;
                final boolean clearRejectedMarker = next.equals(rejectedNextId);
                synchronized (bundleInfoLockFor(next)) {
                    final BundleInfo newBundle = this.getBundleInfo(next);
                    if (onlyIfEmpty && !newBundle.isBuiltin() && this.isVersionBelowBuiltin(newBundle.getVersionName())) {
                        return false;
                    }
                    if (!newBundle.isBuiltin() && !this.bundleExists(next)) {
                        return false;
                    }
                    if (next.equals(this.getCurrentBundleId()) && BundleStatus.SUCCESS == newBundle.getStatus()) {
                        logger.info("Bundle " + next + " is already the current successful bundle. Skip next().");
                        return true;
                    }
                    prefsEditor.putString(NEXT_VERSION, next);
                    if (clearRejectedMarker) {
                        prefsEditor.remove(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID);
                    }
                    if (clearPendingPreviewRestore) {
                        prefsEditor.remove(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY);
                        prefsEditor.remove(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY);
                    }
                    String writtenInfoKey = null;
                    String writtenInfoValue = null;
                    boolean hadPreviousInfo = false;
                    String previousInfo = null;
                    if (!newBundle.isBuiltin() && !newBundle.isUnknown()) {
                        final String infoKey = next + INFO_SUFFIX;
                        hadPreviousInfo = this.prefs != null && this.prefs.contains(infoKey);
                        previousInfo = hadPreviousInfo ? this.prefs.getString(infoKey, null) : null;
                        final boolean hasStoredInfo = previousInfo != null && !previousInfo.isEmpty();
                        if (!hasStoredInfo || BundleStatus.PENDING != newBundle.getStatus() || !next.equals(newBundle.getId())) {
                            writtenInfoKey = infoKey;
                            final BundleInfo pendingBundle = newBundle.setStatus(BundleStatus.PENDING).setId(next);
                            writtenInfoValue = pendingBundle.toString();
                            logger.debug("Setting status for bundle [" + next + "] to " + BundleStatus.PENDING);
                            prefsEditor.putString(writtenInfoKey, writtenInfoValue);
                            bundleToNotify = pendingBundle;
                        } else {
                            bundleToNotify = newBundle;
                        }
                    } else {
                        bundleToNotify = newBundle;
                    }
                    if (!this.commitPrefs(prefsEditor)) {
                        logger.error("Failed to commit next bundle preference");
                        // Android SharedPreferences updates in-memory reads before commit() reports failure:
                        // restore previous queue under nextBundleLock and only restore bundle metadata when no
                        // intervening status update (e.g. setSuccess/setError) replaced our uncommitted PENDING write.
                        final SharedPreferences.Editor rollbackEditor = this.editPrefs();
                        if (rollbackEditor != null) {
                            if (hadPreviousNext && previousNext != null) {
                                rollbackEditor.putString(NEXT_VERSION, previousNext);
                            } else {
                                rollbackEditor.remove(NEXT_VERSION);
                            }
                            if (clearRejectedMarker) {
                                rollbackEditor.putString(REJECTED_BELOW_FLOOR_NEXT_BUNDLE_ID, rejectedNextId);
                            }
                            if (clearPendingPreviewRestore) {
                                rollbackEditor.putBoolean(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY, true);
                                if (hadPreviousPreviewNext && previousPreviewNext != null) {
                                    rollbackEditor.putString(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY, previousPreviewNext);
                                } else {
                                    rollbackEditor.remove(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY);
                                }
                            }
                            if (writtenInfoKey != null && writtenInfoValue != null) {
                                final String currentInfo = this.prefs != null ? this.prefs.getString(writtenInfoKey, null) : null;
                                if (writtenInfoValue.equals(currentInfo)) {
                                    if (hadPreviousInfo && previousInfo != null) {
                                        rollbackEditor.putString(writtenInfoKey, previousInfo);
                                    } else {
                                        rollbackEditor.remove(writtenInfoKey);
                                    }
                                }
                            }
                            this.commitPrefs(rollbackEditor);
                        }
                        return false;
                    }
                }
            }
        }
        if (bundleToNotify != null) {
            this.sendStats("set_next", bundleToNotify.getVersionName(), this.getCurrentBundle().getVersionName());
            final Map<String, Object> payload = new HashMap<>();
            payload.put("bundle", InternalUtils.mapToJSObject(bundleToNotify.toJSONMap()));
            this.notifyListeners("setNext", payload);
        }
        return true;
    }

    /**
     * Shuts down the stats scheduler and flushes any pending stats.
     * Should be called when the plugin is destroyed to prevent resource leaks.
     */
    public void shutdown() {
        shutdown(true);
    }

    /**
     * @param persistStats false when another live instance owns the stats file (headless worker
     *     handing over to the plugin): writing this instance's queue would replace the newer file.
     */
    public void shutdown(final boolean persistStats) {
        // Detach any LiveData.observeForever download observers and cancel unstarted finalizations.
        for (final Runnable teardown : new ArrayList<>(activeObserverTeardowns)) {
            try {
                teardown.run();
            } catch (Exception ignored) {}
        }
        activeObserverTeardowns.clear();

        synchronized (statsSchedulerLock) {
            statsStopped.set(true);
            // Cancel the scheduled task
            if (statsFlushTask != null) {
                statsFlushTask.cancel(false);
                statsFlushTask = null;
            }
            // Shutdown the scheduler under the same lock as ensureStatsTimerStarted()
            statsScheduler.shutdown();
        }

        // Retry an actual write failure before the owner can be released.
        // Empty queues and writes skipped for another owner do not retry.
        if (persistStats) {
            synchronized (pendingStatsPersistLock) {
                shutdownStatsWriteFailed = false;
                persistStatsQueue(true);
                if (shutdownStatsWriteFailed) {
                    shutdownStatsWriteFailed = false;
                    persistStatsQueue(true);
                }
            }
        }

        try {
            if (!statsScheduler.awaitTermination(2, TimeUnit.SECONDS)) {
                statsScheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            statsScheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
