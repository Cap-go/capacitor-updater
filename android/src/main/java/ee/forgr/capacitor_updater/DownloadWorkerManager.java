package ee.forgr.capacitor_updater;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import androidx.work.BackoffPolicy;
import androidx.work.Configuration;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import androidx.work.WorkQuery;
import androidx.work.WorkRequest;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Native enqueue calls are asynchronous. A return from enqueueDownload does not
 * confirm WorkManager admission. Overlapping attempts for the same queue wait
 * in memory until one succeeds or they are cancelled. If the process exits
 * before handoff, resubmit required work after checking the unique queue.
 * Only a committed WorkManager request with a saved manifest can recover on
 * restart. Logical IDs unsuitable for snapshot paths support live transfer only.
 * If swapping ID and version produces the same legacy name and tags, wait for
 * that legacy work to finish before retrying. Neither role can be verified.
 */
public class DownloadWorkerManager {

    // Keep independent attempts in arrival order until WorkManager accepts one.
    private static final HashMap<String, PendingEnqueue> pendingEnqueues = new HashMap<>();

    // Guarded by pendingEnqueues, from the tag query through the synchronous cancellation pass.
    private static final Set<String> cancellingVersions = new HashSet<>();

    // A timed-out cancel outlives the version gate. Guard its exact queue under
    // pendingEnqueues until WorkManager settles the old UUID. The cancelling
    // set claims the bundle ID under deleteLock through completion, so only
    // one cancellation can be outstanding for that bundle's unique queue.
    private static final HashMap<String, UUID> outstandingCancellations = new HashMap<>();

    // Count outstanding legacy lookups and UUID cancellations under pendingEnqueues.
    private static final HashMap<String, Integer> legacyCancellations = new HashMap<>();

    private static final Constraints CONNECTED = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();

    /**
     * WorkManager's and JobScheduler's CONNECTED also waits for Android to validate the network. Where Android's
     * connectivity check is slow or blocked, a download would wait for it, even though the server is reachable.
     * Only when the current network is in that state, ask for the same network without validation. A download still
     * never starts without a network, also when WorkManager resumes it after process death. Every other case,
     * including a captive portal waiting for sign-in, keeps CONNECTED. So does the last automatic retry: a portal that
     * appears later could otherwise use it up and block the version.
     */
    static Constraints networkConstraints(Context context, boolean isEmulator, boolean retryRemains) {
        final Logger log = logger;
        if (isEmulator) {
            if (log != null) {
                log.info("Emulator detected - using lenient network constraints");
            }
            // On emulators, use NOT_REQUIRED to avoid background network issues
            return new Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build();
        }
        if (retryRemains && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isUnvalidatedInternet(context)) {
            try {
                // Like CONNECTED, accept a VPN. Android 13+ also drops NOT_RESTRICTED for CONNECTED.
                final NetworkRequest request = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                    .build();
                final Constraints relaxed = new Constraints.Builder().setRequiredNetworkRequest(request, NetworkType.CONNECTED).build();
                if (log != null) {
                    log.info("Network is not validated by Android, downloading without waiting for validation");
                }
                return relaxed;
            } catch (LinkageError e) {
                // The host app forces a work-runtime older than 2.10.
                if (log != null) {
                    log.warn("WorkManager is too old to download on a network Android has not validated");
                }
            }
        }
        return CONNECTED;
    }

    /**
     * WorkManager 2.10.0 and 2.10.1, which a host app can force, read a stored request back without VPNs
     * (b/409716532). Go back to CONNECTED unless the stored request still accepts them.
     */
    private static void keepRelaxedOnlyIfStored(WorkManager manager, UUID requestId, OneTimeWorkRequest.Builder work) {
        var lookup = manager.getWorkInfoById(requestId);
        lookup.addListener(() -> {
            try {
                final Constraints stored = lookup.get().getConstraints();
                if (
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    !stored.getRequiredNetworkRequest().hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                ) return;
            } catch (Exception unreadable) {
                // Unknown, or KEEP dropped this request and the update below has no row to change.
            }
            manager.updateWork(work.setId(requestId).setConstraints(CONNECTED).build());
        }, Runnable::run);
    }

    private static boolean isUnvalidatedInternet(Context context) {
        try {
            final ConnectivityManager connectivity = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            final NetworkCapabilities current =
                connectivity == null ? null : connectivity.getNetworkCapabilities(connectivity.getActiveNetwork());
            return (
                current != null &&
                current.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !current.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                !current.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            );
        } catch (RuntimeException e) {
            // WorkManager guards the same call: some devices throw SecurityException (b/163342798).
            return false;
        }
    }

    private static boolean cancellationPending(String name) {
        return outstandingCancellations.containsKey(name) || legacyCancellations.containsKey(name);
    }

    // Only deferred submissions share this gate with version cancellation. A
    // failed lookup leaves the reservation intact. Never wait under the data lock.
    private static final java.util.concurrent.locks.ReentrantLock[] retryGates = java.util.stream.IntStream.range(0, 64)
        .mapToObj((i) -> new java.util.concurrent.locks.ReentrantLock())
        .toArray(java.util.concurrent.locks.ReentrantLock[]::new);

    private static java.util.concurrent.locks.ReentrantLock retryGate(String version) {
        return retryGates[Math.floorMod(version.hashCode(), retryGates.length)];
    }

    private static final class PendingEnqueue {

        final String version;

        final boolean observed;
        boolean relaxed;

        PendingEnqueue(String version, boolean observed) {
            this.observed = observed;
            this.version = version;
        }

        Runnable dispatch;
        // Each caller follows the queue selected after the cancellation gate.
        // A null selection means cancellation before an observer could attach.
        final CompletableFuture<ObservedWork> selection = new CompletableFuture<>();

        void follow(PendingEnqueue parent) {
            parent.selection.whenComplete((work, failure) -> {
                if (failure != null) selection.completeExceptionally(failure);
                else selection.complete(work);
            });
        }

        boolean dispatchHeld;
        java.util.ArrayDeque<PendingEnqueue> parked = new java.util.ArrayDeque<>();

        PendingEnqueue promote() {
            PendingEnqueue next = parked.removeFirst();
            next.parked = parked;
            parked = new java.util.ArrayDeque<>();
            return next;
        }

        void followAccepted() {
            while (!parked.isEmpty()) parked.removeFirst().follow(this);
        }

        boolean deferred;
        UUID submittedId;
        boolean inVersionSnapshot;
        boolean stillPreparing;
        Boolean acceptedDuringCancellation;
        boolean lookupCrossedCancellation;
        UUID coalescedWith;
        UUID cancellationTarget;

        void notifyUnsubmittedCancellation() {
            if (deferred && submittedId == null && coalescedWith == null) {
                // Never invoke observer code on the thread holding the reservation lock.
                selection.complete(null);
            }
        }

        boolean cancelPendingRetry() {
            while (!parked.isEmpty()) parked.removeFirst().notifyUnsubmittedCancellation();
            // A lookup already in flight may still select an old UUID after
            // cancellation settles. Later callers must recheck it independently.
            lookupCrossedCancellation = true;
            // A first call still preparing its payload has not returned to its
            // caller yet. Only parked calls and submitted work precede cancellation.
            return deferred || submittedId != null;
        }
    }

    private static void settleEnqueue(String name, PendingEnqueue pending, boolean accepted) {
        Runnable retry;
        synchronized (pendingEnqueues) {
            if (pending.inVersionSnapshot) {
                // A successor may have parked after the snapshot. Let cancellation
                // decide whether it still has a live predecessor.
                pending.acceptedDuringCancellation = accepted;
                return;
            }
            if (!pendingEnqueues.remove(name, pending) || pending.parked.isEmpty()) return;
            if (accepted && !pending.lookupCrossedCancellation) {
                pending.followAccepted();
                return;
            }
            PendingEnqueue next = pending.promote();
            retry = next.dispatch;
            pendingEnqueues.put(name, next);
        }
        // Never block WorkManager's completion thread on another WorkManager query.
        cancelExecutor.execute(retry);
    }

    private static volatile Logger logger;
    private static final Object LOGGER_LOCK = new Object();

    public static void setLogger(Logger loggerInstance) {
        synchronized (LOGGER_LOCK) {
            logger = loggerInstance;
        }
    }

    public static void setLoggerIfAbsent(Logger loggerInstance) {
        if (loggerInstance == null) {
            return;
        }
        synchronized (LOGGER_LOCK) {
            if (logger == null) {
                logger = loggerInstance;
            }
        }
    }

    public static Logger getLogger() {
        return logger;
    }

    private static volatile boolean isInitialized = false;
    private static final long WORK_QUERY_TIMEOUT_SECONDS = 10;
    private static final List<WorkInfo.State> UNFINISHED_WORK_STATES = Collections.unmodifiableList(
        Arrays.asList(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED)
    );

    private static WorkQuery unfinishedWorkQueryByTag(String tag) {
        return WorkQuery.Builder.fromTags(Collections.singletonList(Objects.requireNonNull(tag, "Work tag must not be null")))
            .addStates(UNFINISHED_WORK_STATES)
            .build();
    }

    private static final java.util.concurrent.ExecutorService cancelExecutor = Executors.newSingleThreadExecutor();
    private static final java.util.concurrent.ExecutorService ownerReads = Executors.newFixedThreadPool(2);
    // Cancellation can block on WorkManager queries. Keep confirmation timers off that queue.
    private static final ScheduledExecutorService keepScheduler = Executors.newSingleThreadScheduledExecutor();
    private static final long KEEP_CONFIRMATION_TIMEOUT_MS = 1000;
    private static final long KEEP_CONFIRMATION_RETRY_MS = 100;

    private static final class CancelledBeforeObservation extends java.util.concurrent.CancellationException {

        CancelledBeforeObservation() {
            super("Download cancelled before observer selection");
        }
    }

    private static synchronized void initializeIfNeeded(Context context) {
        if (!isInitialized) {
            try {
                Configuration config = new Configuration.Builder().setMinimumLoggingLevel(android.util.Log.INFO).build();
                WorkManager.initialize(context, config);
                isInitialized = true;
            } catch (IllegalStateException e) {
                // WorkManager was already initialized, mark initialized to avoid repeated exceptions
                isInitialized = true;
            }
        }
    }

    public enum ActiveDownloadState {
        ACTIVE,
        INACTIVE,
        UNKNOWN
    }

    public static ActiveDownloadState getVersionDownloadState(Context context, String version) {
        initializeIfNeeded(context.getApplicationContext());
        try {
            WorkManager manager = WorkManager.getInstance(context);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WORK_QUERY_TIMEOUT_SECONDS);
            for (WorkInfo work : manager
                .getWorkInfos(unfinishedWorkQueryByTag(version))
                .get(WORK_QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                if (activeDownload(manager, work, version, deadline) != null) return ActiveDownloadState.ACTIVE;
            }
            return ActiveDownloadState.INACTIVE;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            final Logger log = logger;
            if (log != null) {
                log.error("Interrupted checking download status: " + e.getMessage());
            }
            return ActiveDownloadState.UNKNOWN;
        } catch (TimeoutException e) {
            final Logger log = logger;
            if (log != null) {
                log.error("Timed out checking download status: " + e.getMessage());
            }
            return ActiveDownloadState.UNKNOWN;
        } catch (Exception e) {
            final Logger log = logger;
            if (log != null) {
                log.error("Error checking download status: " + e.getMessage());
            }
            return ActiveDownloadState.UNKNOWN;
        }
    }

    public static boolean isVersionDownloading(Context context, String version) {
        // Fail closed on UNKNOWN (timeout/interruption/error) so callers defer instead of
        // treating an indeterminate status check as a definitive "not downloading" result.
        return getVersionDownloadState(context, version) != ActiveDownloadState.INACTIVE;
    }

    static String legacyDownloadName(String id, String version) {
        return "bundle_" + id + "_" + version;
    }

    static String uniqueDownloadName(String id, String version) {
        return ObservedWork.name(id, version);
    }

    // Tags cannot distinguish (A, B) from (B, A). Resolve the unique queue and
    // pin its retained UUID so later work cannot finish this observer's waiter.
    static final class ObservedWork {

        final String name;
        private volatile UUID owner;
        private WorkInfo retainedTerminal;
        boolean confirmedActive;
        boolean provisional;

        UUID pinnedId() {
            return owner;
        }

        static String name(String id, String version) {
            if (!id.contains("_") && !version.contains("_")) return "bundle_" + id + "_" + version;
            return "bundle2_" + id.length() + "_" + id + "_" + version;
        }

        ObservedWork(String name, UUID owner) {
            this.name = name;
            this.owner = owner;
        }

        ObservedWork(WorkManager manager, String id, String version) {
            String current = name(id, version);
            if (id.contains("_") || version.contains("_")) {
                try {
                    var legacy = legacyRequestsWithRetry(manager, id, version, false);
                    if (!legacy.isEmpty()) {
                        owner = legacy.get(0).getId();
                        current = legacyDownloadName(id, version);
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted identifying queued work", interrupted);
                } catch (Exception error) {
                    throw new IllegalStateException("Cannot identify queued work", error);
                }
            }
            name = current;
        }

        WorkInfo select(List<WorkInfo> work) {
            // A subsequent KEEP can prune a finished row before LiveData attaches.
            if (retainedTerminal != null) return retainedTerminal;
            if (owner == null) {
                for (WorkInfo item : work) {
                    if (!item.getState().isFinished()) {
                        owner = item.getId();
                        return item;
                    }
                }
                if (work.size() == 1) return work.get(0);
            }
            for (WorkInfo item : work) if (owner != null && owner.equals(item.getId())) return item;
            return null;
        }
    }

    /** Preserve the original JVM signature for callers without a preview session. */
    public static void enqueueDownload(
        Context context,
        String url,
        String id,
        String documentsDir,
        String dest,
        String version,
        String sessionKey,
        String checksum,
        String publicKey,
        boolean isManifest,
        boolean isEmulator,
        String appId,
        String pluginVersion,
        boolean isProd,
        String installSource,
        String statsUrl,
        String deviceId,
        String versionBuild,
        String versionCode,
        String versionOs,
        String customId,
        String defaultChannel
    ) {
        enqueueDownload(
            context,
            url,
            id,
            documentsDir,
            dest,
            version,
            sessionKey,
            checksum,
            publicKey,
            isManifest,
            isEmulator,
            appId,
            pluginVersion,
            isProd,
            installSource,
            statsUrl,
            deviceId,
            versionBuild,
            versionCode,
            versionOs,
            customId,
            defaultChannel,
            false
        );
    }

    public static void enqueueDownload(
        Context context,
        String url,
        String id,
        String documentsDir,
        String dest,
        String version,
        String sessionKey,
        String checksum,
        String publicKey,
        boolean isManifest,
        boolean isEmulator,
        String appId,
        String pluginVersion,
        boolean isProd,
        String installSource,
        String statsUrl,
        String deviceId,
        String versionBuild,
        String versionCode,
        String versionOs,
        String customId,
        String defaultChannel,
        boolean previewDownload
    ) {
        enqueueDownload(
            context,
            url,
            id,
            documentsDir,
            dest,
            version,
            sessionKey,
            checksum,
            publicKey,
            isManifest,
            isEmulator,
            appId,
            pluginVersion,
            isProd,
            installSource,
            statsUrl,
            deviceId,
            versionBuild,
            versionCode,
            versionOs,
            customId,
            defaultChannel,
            previewDownload,
            (failure) -> {
                Logger log = logger;
                if (failure instanceof CancelledBeforeObservation) {
                    if (log != null) log.debug(failure.getMessage());
                    else android.util.Log.d("CapgoUpdater", failure.getMessage());
                    return;
                }
                if (log != null) log.warn("Download admission failed: " + failure);
                else android.util.Log.w("CapgoUpdater", "Download admission failed", failure);
            }
        );
    }

    /**
     * Synchronous admission failures still throw. If admission is deferred, the
     * callback receives the original failure or a CancellationException on the
     * cancellation executor. Once admitted, observe WorkManager for worker results.
     */
    public static void enqueueDownload(
        Context context,
        String url,
        String id,
        String documentsDir,
        String dest,
        String version,
        String sessionKey,
        String checksum,
        String publicKey,
        boolean isManifest,
        boolean isEmulator,
        String appId,
        String pluginVersion,
        boolean isProd,
        String installSource,
        String statsUrl,
        String deviceId,
        String versionBuild,
        String versionCode,
        String versionOs,
        String customId,
        String defaultChannel,
        boolean previewDownload,
        java.util.function.Consumer<Throwable> onAdmissionFailure
    ) {
        java.util.Objects.requireNonNull(onAdmissionFailure);
        enqueueDownload(
            context,
            url,
            id,
            documentsDir,
            dest,
            version,
            sessionKey,
            checksum,
            publicKey,
            isManifest,
            isEmulator,
            appId,
            pluginVersion,
            isProd,
            installSource,
            statsUrl,
            deviceId,
            versionBuild,
            versionCode,
            versionOs,
            customId,
            defaultChannel,
            previewDownload,
            isManifest ? CapgoUpdater.manifestGeneration(context) : 0,
            null,
            () -> onAdmissionFailure.accept(new CancelledBeforeObservation()),
            onAdmissionFailure,
            false
        );
    }

    static void enqueueDownload(
        Context context,
        String url,
        String id,
        String documentsDir,
        String dest,
        String version,
        String sessionKey,
        String checksum,
        String publicKey,
        boolean isManifest,
        boolean isEmulator,
        String appId,
        String pluginVersion,
        boolean isProd,
        String installSource,
        String statsUrl,
        String deviceId,
        String versionBuild,
        String versionCode,
        String versionOs,
        String customId,
        String defaultChannel,
        boolean previewDownload,
        long manifestGeneration,
        java.util.function.Consumer<ObservedWork> observe,
        Runnable cancelBeforeObservation,
        java.util.function.Consumer<Throwable> enqueueFailed,
        boolean retryRemains
    ) {
        // Freeze the caller's payload before any queue lookup can block.
        DataManager data = DataManager.getInstance();
        org.json.JSONArray staged;
        byte[] manifest;
        synchronized (data) {
            staged = isManifest ? data.getManifest(id) : null;
            manifest = isManifest ? data.captureManifest(id) : null;
        }
        initializeIfNeeded(context.getApplicationContext());

        WorkManager manager = WorkManager.getInstance(context);
        String uniqueWorkName = uniqueDownloadName(id, version);
        // Create input data
        Data.Builder inputs = new Data.Builder();
        if (isManifest) {
            try {
                inputs.putLong(DownloadService.NATIVE_UPDATE_TIME, HeadlessUpdateWorker.getPackageInfo(context).lastUpdateTime);
            } catch (android.content.pm.PackageManager.NameNotFoundException e) {
                throw new IllegalStateException("Cannot identify the installed app", e);
            }
            // Admission is at observer registration, before queue lookups or deferred submission.
            inputs.putLong(CapgoUpdater.RESET_GENERATION, manifestGeneration);
            inputs.putString(CapgoUpdater.RESET_STAGING_PROCESS, CapgoUpdater.PROCESS_ID);
            inputs.putBoolean(DownloadService.QUEUED_PREVIEW, previewDownload);
            inputs.putBoolean(DownloadService.QUEUED_HTTPS_ONLY, DownloadService.httpsOnly);
            inputs.putBoolean(DownloadService.QUEUED_ALLOW_DOWNGRADE, DownloadService.isAllowHttpsToHttpRedirect());
        }
        Data inputData = inputs
            .putString(DownloadService.URL, url)
            .putString(DownloadService.ID, id)
            .putString(DownloadService.DOCDIR, documentsDir)
            .putString(DownloadService.FILEDEST, dest)
            .putString(DownloadService.VERSION, version)
            .putString(DownloadService.SESSIONKEY, sessionKey)
            .putString(DownloadService.CHECKSUM, checksum)
            .putBoolean(DownloadService.IS_MANIFEST, isManifest)
            .putString(DownloadService.PUBLIC_KEY, publicKey)
            .putString(DownloadService.APP_ID, appId)
            .putString(DownloadService.pluginVersion, pluginVersion)
            .putString(DownloadService.INSTALL_SOURCE, installSource)
            .putString(DownloadService.STATS_URL, statsUrl)
            .putString(DownloadService.DEVICE_ID, deviceId)
            .putString(DownloadService.VERSION_BUILD, versionBuild)
            .putString(DownloadService.VERSION_CODE, versionCode)
            .putString(DownloadService.VERSION_OS, versionOs)
            .putString(DownloadService.CUSTOM_ID, customId)
            .putString(DownloadService.DEFAULT_CHANNEL, defaultChannel)
            .putBoolean(DownloadService.IS_PROD, isProd)
            .putBoolean(DownloadService.IS_EMULATOR, isEmulator)
            // A job WorkManager resumes in a fresh process runs before any config is loaded.
            .putBoolean(DownloadService.HTTP3, Http3.isEnabled())
            .build();

        Constraints constraints = networkConstraints(context, isEmulator, retryRemains);

        // Create work request with tags for tracking
        OneTimeWorkRequest.Builder workRequestBuilder = new OneTimeWorkRequest.Builder(DownloadService.class)
            .setConstraints(constraints)
            .setInputData(inputData)
            .addTag(id)
            .addTag(version)
            .addTag("capacitor_updater_download");
        // Android 12+ expedited jobs skip the WorkManager delay without a
        // foreground service. Older APIs require getForegroundInfo().
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            workRequestBuilder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST);
        }

        // More aggressive retry policy for emulators
        if (isEmulator) {
            workRequestBuilder.setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS);
        } else {
            workRequestBuilder.setBackoffCriteria(BackoffPolicy.LINEAR, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS);
        }

        // KEEP is shared by ZIP and manifest downloads. Reserve the name through
        // commit so neither can insert a different UUID during the other's lookup.
        PendingEnqueue reservation = new PendingEnqueue(version, observe != null);
        reservation.relaxed = !isEmulator && !CONNECTED.equals(constraints);
        reservation.selection.whenComplete((selected, failure) -> {
            if (failure != null) cancelExecutor.execute(() -> enqueueFailed.accept(failure));
            else if (selected == null) cancelExecutor.execute(cancelBeforeObservation);
            else if (observe != null) {
                ObservedWork copy = new ObservedWork(selected.name, selected.pinnedId());
                copy.retainedTerminal = selected.retainedTerminal;
                copy.confirmedActive = selected.confirmedActive;
                copy.provisional = selected.provisional;
                observe.accept(copy);
            }
        });
        Runnable submit = () ->
            submitReserved(context, manager, reservation, uniqueWorkName, id, version, manifest, staged, inputs, workRequestBuilder);
        boolean duplicate;
        boolean defer;
        synchronized (pendingEnqueues) {
            PendingEnqueue current = pendingEnqueues.get(uniqueWorkName);
            duplicate = current != null;
            defer = cancellingVersions.contains(version) || cancellationPending(uniqueWorkName);
            if (!duplicate) {
                pendingEnqueues.put(uniqueWorkName, reservation);
            } else {
                current.parked.addLast(reservation);
            }
            if (duplicate || defer) {
                reservation.deferred = true;
                reservation.dispatch = () -> {
                    try {
                        var gate = retryGate(version);
                        gate.lock();
                        try {
                            synchronized (pendingEnqueues) {
                                if (pendingEnqueues.get(uniqueWorkName) != reservation) return;
                                if (reservation.inVersionSnapshot || cancellationPending(uniqueWorkName)) {
                                    reservation.dispatchHeld = true;
                                    return;
                                }
                            }
                            submit.run();
                        } finally {
                            gate.unlock();
                        }
                    } catch (RuntimeException error) {
                        reservation.selection.completeExceptionally(error);
                    }
                };
            }
        }
        if (duplicate || defer) {
            // Even a fresh reservation can join an old UUID via KEEP between
            // the cancellation snapshot and cancelWorkById. Wait behind its gate.
            // Keep the array available for repeat calls until admission settles.
            // Selection can complete under pendingEnqueues, so release outside that lock.
            if (isManifest) reservation.selection.whenCompleteAsync((work, error) -> data.discardUnownedStage(id, staged), cancelExecutor);
            if (!duplicate) cancelExecutor.execute(reservation.dispatch);
            return;
        }
        submit.run();
    }

    private static void coalesce(String name, PendingEnqueue reservation, String selectedName, UUID owner) {
        ObservedWork selected = new ObservedWork(selectedName, owner);
        // A legacy name can also contain rows for an unrelated ID/version pair.
        selected.confirmedActive = name.equals(selectedName);
        synchronized (pendingEnqueues) {
            // A lookup can return an old result even after cancellation completed.
            reservation.coalescedWith = owner;
            settleEnqueue(
                name,
                reservation,
                !reservation.lookupCrossedCancellation &&
                    (reservation.inVersionSnapshot ||
                        reservation.cancellationTarget == null ||
                        !reservation.cancellationTarget.equals(owner))
            );
        }
        // A promoted successor may start first. The selection already pins the retained
        // UUID, so delivery can safely wait until observers can re-enter cancellation outside the lock.
        reservation.selection.complete(selected);
    }

    private static void submitReserved(
        Context context,
        WorkManager manager,
        PendingEnqueue reservation,
        String uniqueWorkName,
        String id,
        String version,
        byte[] manifest,
        org.json.JSONArray staged,
        Data.Builder inputs,
        OneTimeWorkRequest.Builder workRequestBuilder
    ) {
        boolean isManifest = manifest != null;
        DataManager data = DataManager.getInstance();
        UUID requestId = UUID.randomUUID();
        boolean submitted = false;
        try {
            // Check the legacy owner only after any cancellation gate. Otherwise
            // a fresh request can join work that is about to disappear.
            if (!uniqueWorkName.equals(legacyDownloadName(id, version))) {
                List<WorkInfo> legacy = legacyRequestsWithRetry(manager, id, version, false);
                if (!legacy.isEmpty()) {
                    if (isManifest) data.bindLegacyReader(id, version, staged, manifest, legacy.get(0).getId(), null);
                    submitted = true;
                    coalesce(uniqueWorkName, reservation, legacyDownloadName(id, version), legacy.get(0).getId());
                    return;
                }
            }
            boolean checkKeepOutcome = false;
            if (isManifest) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WORK_QUERY_TIMEOUT_SECONDS);
                List<WorkInfo> existing;
                try {
                    existing = queryName(manager, uniqueWorkName, deadline);
                } catch (InterruptedException interrupted) {
                    throw interrupted;
                } catch (Exception unavailable) {
                    // KEEP remains authoritative even if we cannot identify a possible duplicate.
                    if (logger != null) logger.warn("Manifest lookup unavailable, submitting with KEEP: " + unavailable);
                    existing = java.util.Collections.emptyList();
                    checkKeepOutcome = true;
                }
                UUID legacyReader = null;
                for (WorkInfo work : existing) {
                    if (work.getState().isFinished()) continue;
                    // A cancelled reservation must not resurrect its captured UUID.
                    // Otherwise this read is only a hint. The old request may end
                    // before KEEP runs, in which case this payload must be admitted.
                    boolean targeted;
                    synchronized (pendingEnqueues) {
                        targeted = reservation.cancellationTarget != null && reservation.cancellationTarget.equals(work.getId());
                    }
                    if (targeted) {
                        data.discardStagedManifest(id, staged);
                        submitted = true;
                        coalesce(uniqueWorkName, reservation, uniqueWorkName, work.getId());
                        return;
                    }
                    if (uniqueWorkName.equals(legacyDownloadName(id, version))) legacyReader = work.getId();
                    checkKeepOutcome = true;
                }
                String digest;
                synchronized (data) {
                    digest = data.prepareManifest(context, id, requestId, manifest, version, staged, inputs);
                    if (checkKeepOutcome && uniqueWorkName.equals(legacyDownloadName(id, version))) {
                        data.bindLegacyReader(id, version, staged, manifest, legacyReader, requestId);
                    }
                }
                workRequestBuilder.setId(requestId).setInputData(inputs.putString(DataManager.MANIFEST_DIGEST, digest).build());
            }
            OneTimeWorkRequest request = workRequestBuilder.build();
            var continuation = manager.beginUniqueWork(uniqueWorkName, ExistingWorkPolicy.KEEP, request);
            androidx.work.Operation submission;
            // A cancellation snapshot must see either an unsubmitted request or one
            // already handed to WorkManager. Never wait for the operation under this lock.
            synchronized (data) {
                // Cancellation and submission share this lock. A retry already
                // dispatched to the executor must still own this exact reservation.
                synchronized (pendingEnqueues) {
                    if (pendingEnqueues.get(uniqueWorkName) != reservation) return;
                    reservation.submittedId = request.getId();
                }
                submission = continuation.enqueue();
                if (isManifest) data.beginSubmission(id, requestId);
            }
            final boolean verifyKeptRequest = checkKeepOutcome;
            var result = submission.getResult();
            result.addListener(() -> {
                if (isManifest) data.endSubmission(requestId);
                try {
                    // A completion listener only runs once the future is done.
                    result.get();
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException failure) {
                    if (isManifest) data.rollbackEnqueue(id, requestId);
                    settleEnqueue(uniqueWorkName, reservation, false);
                    reservation.selection.completeExceptionally(failure);
                    return;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                if (reservation.relaxed) keepRelaxedOnlyIfStored(manager, request.getId(), workRequestBuilder);
                // KEEP success alone cannot tell parked callers which work was admitted.
                boolean waiting;
                synchronized (pendingEnqueues) {
                    // Even without parked callers a new request can arrive before LiveData attaches.
                    // Pay for the bounded UUID read on observed downloads: KEEP success alone
                    // cannot distinguish the submitted UUID from a retained predecessor.
                    waiting = reservation.observed || !reservation.parked.isEmpty() || reservation.inVersionSnapshot;
                    if (!waiting) settleEnqueue(uniqueWorkName, reservation, true);
                }
                if (verifyKeptRequest || waiting) {
                    confirmKeep(manager, id, request.getId(), true, (owner, outcome, terminal) -> {
                        if (!waiting) return;
                        // With no confirmed UUID, resolve the queue while this reservation
                        // still excludes successors. Never fall back to a later queue by name.
                        if (outcome == KeepOutcome.DROPPED || (outcome == KeepOutcome.UNKNOWN && owner == null)) {
                            ownerReads.execute(() -> observeRetainedWork(manager, uniqueWorkName, reservation, outcome));
                            return;
                        }
                        // Pin only a confirmed UUID before a successor can become observable.
                        ObservedWork selected = new ObservedWork(uniqueWorkName, owner);
                        selected.retainedTerminal = terminal;
                        selected.confirmedActive = outcome == KeepOutcome.ACTIVE;
                        reservation.selection.complete(selected);
                        settleEnqueue(uniqueWorkName, reservation, outcome == KeepOutcome.ACTIVE);
                    });
                }
            }, Runnable::run);
            submitted = true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted checking queued download", interrupted);
        } catch (RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("Cannot confirm queued download ownership", error);
        } finally {
            if (!submitted) {
                if (isManifest) data.endSubmission(requestId);
                if (isManifest) data.rollbackEnqueue(id, requestId);
                settleEnqueue(uniqueWorkName, reservation, false);
            }
        }
    }

    private enum KeepOutcome {
        ACTIVE,
        FINISHED,
        DROPPED,
        UNKNOWN
    }

    // Read the retained row before the next submission can replace it in the unique queue.
    private static void observeRetainedWork(WorkManager manager, String name, PendingEnqueue reservation, KeepOutcome outcome) {
        try {
            long start = System.nanoTime();
            long budget = TimeUnit.SECONDS.toNanos(WORK_QUERY_TIMEOUT_SECONDS);
            List<WorkInfo> rows;
            try {
                rows = queryName(manager, name, start + budget / 2);
            } catch (TimeoutException | java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException unavailable) {
                rows = queryName(manager, name, start + budget);
            }
            if (rows.size() != 1) throw new IllegalStateException("Cannot identify retained download");
            WorkInfo retained = rows.get(0);
            // Cancellation can release the name during either blocking read. Only
            // an exact match can still establish ownership after that handoff.
            synchronized (pendingEnqueues) {
                if (pendingEnqueues.get(name) != reservation && !retained.getId().equals(reservation.submittedId)) {
                    throw new java.util.concurrent.CancellationException("Download reservation superseded");
                }
            }
            if (!retained.getState().isFinished()) {
                coalesce(name, reservation, name, retained.getId());
                return;
            }
            ObservedWork selected = new ObservedWork(name, retained.getId());
            selected.retainedTerminal = retained;
            reservation.selection.complete(selected);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            // Loss of the reservation during a lookup is cancellation, including when
            // the read timed out or returned no row. Do not report an enqueue failure
            // or refund an attempt that already reached WorkManager.
            boolean cancelled;
            synchronized (pendingEnqueues) {
                cancelled = pendingEnqueues.get(name) != reservation;
            }
            if (cancelled) reservation.selection.complete(null);
            else if (outcome == KeepOutcome.UNKNOWN) {
                // Submission succeeded. Let LiveData reconcile this UUID only, without
                // refunding a transfer or touching staging on an inconclusive read.
                ObservedWork candidate = new ObservedWork(name, reservation.submittedId);
                candidate.provisional = true;
                reservation.selection.complete(candidate);
            } else reservation.selection.completeExceptionally(failure);
        }
        settleEnqueue(name, reservation, false);
    }

    // KEEP also reports success when another request won. Only a confirmed missing UUID
    // permits cleanup. Never wait on WorkManager's own completion thread for another query.
    private interface KeepDecision {
        void accept(UUID owner, KeepOutcome outcome, WorkInfo terminal);
    }

    private static void confirmKeep(WorkManager manager, String id, UUID requestId, boolean retry, KeepDecision settle) {
        // Re-query the exact UUID once off the completion thread. An unknown
        // result is never evidence that KEEP discarded this payload.
        java.util.function.Consumer<Exception> unavailable = (failure) -> {
            if (retry) {
                keepScheduler.schedule(
                    () -> confirmKeep(manager, id, requestId, false, settle),
                    KEEP_CONFIRMATION_RETRY_MS,
                    TimeUnit.MILLISECONDS
                );
            } else {
                if (logger != null) logger.warn("Cannot confirm KEEP outcome: " + failure);
                settle.accept(null, KeepOutcome.UNKNOWN, null);
            }
        };
        var completed = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            var lookup = manager.getWorkInfoById(requestId);
            var deadline = keepScheduler.schedule(
                () -> {
                    if (!completed.compareAndSet(false, true)) return;
                    try {
                        lookup.cancel(false);
                    } finally {
                        unavailable.accept(new TimeoutException("Timed out confirming KEEP"));
                    }
                },
                KEEP_CONFIRMATION_TIMEOUT_MS,
                TimeUnit.MILLISECONDS
            );
            lookup.addListener(() -> {
                if (!completed.compareAndSet(false, true)) return;
                UUID owner = null;
                WorkInfo terminal = null;
                KeepOutcome outcome = KeepOutcome.UNKNOWN;
                try {
                    deadline.cancel(false);
                    WorkInfo admitted = lookup.get();
                    // A terminal UUID proves admission, but cannot serve a parked caller.
                    if (admitted == null) {
                        DataManager.getInstance().discardKeepCandidate(id, requestId);
                        outcome = KeepOutcome.DROPPED;
                    } else {
                        owner = requestId;
                        DataManager.getInstance().confirmAdmission(id, requestId);
                        outcome = admitted.getState().isFinished() ? KeepOutcome.FINISHED : KeepOutcome.ACTIVE;
                        if (outcome == KeepOutcome.FINISHED) terminal = admitted;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException failure) {
                    unavailable.accept(failure);
                    return;
                } catch (RuntimeException failure) {
                    // The listener already owns completion. Do not strand parked callers.
                    if (logger != null) logger.warn("Unexpected KEEP confirmation failure: " + failure);
                }
                settle.accept(owner, outcome, terminal);
            }, Runnable::run);
        } catch (RuntimeException failure) {
            if (completed.compareAndSet(false, true)) unavailable.accept(failure);
        }
    }

    // A version can be another job's ID. Only the unique name establishes which tag is which.
    private record ActiveDownload(String id, String reservationName) {}

    private static ActiveDownload activeDownload(WorkManager manager, WorkInfo work, String version, long deadline) throws Exception {
        if (work.getState().isFinished() || !work.getTags().contains("capacitor_updater_download")) return null;
        // Public callers supply their own IDs. Normally only the ID remains after
        // removing known tags. WorkManager coalesces equal tags, so if the ID
        // overlaps one of them, check the original set against the unique name.
        Set<String> candidates = new HashSet<>(work.getTags());
        candidates.remove(version);
        candidates.remove("capacitor_updater_download");
        candidates.remove(DownloadService.class.getName());
        for (String id : candidates.isEmpty() ? work.getTags() : candidates) {
            String name = uniqueDownloadName(id, version);
            if (matchesActiveWork(manager, work, name, deadline)) return new ActiveDownload(id, name);
            String legacy = legacyDownloadName(id, version);
            if (!name.equals(legacy) && matchesActiveWork(manager, work, legacy, deadline) && ownsLegacyWork(work, id, version)) {
                return new ActiveDownload(id, name);
            }
        }
        return null;
    }

    private static long remainingNanos(long deadline) throws TimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new TimeoutException("Timed out identifying download");
        return remaining;
    }

    private static List<WorkInfo> queryName(WorkManager manager, String name, long deadline) throws Exception {
        return manager.getWorkInfosForUniqueWork(name).get(remainingNanos(deadline), TimeUnit.NANOSECONDS);
    }

    private static boolean matchesActiveWork(WorkManager manager, WorkInfo work, String name, long deadline) throws Exception {
        for (WorkInfo candidate : queryName(manager, name, deadline)) {
            if (work.getId().equals(candidate.getId()) && !candidate.getState().isFinished()) return true;
        }
        return false;
    }

    private static boolean ownsLegacyWork(WorkInfo work, String id, String version) {
        Set<String> tags = work.getTags();
        if (!tags.contains("capacitor_updater_download") || !tags.contains(id) || !tags.contains(version)) return false;
        if (!id.equals(version) && legacyDownloadName(id, version).equals(legacyDownloadName(version, id))) {
            // Neither the original name nor the unordered tags encode which role belongs to which value.
            throw new IllegalStateException("Ambiguous legacy download identity");
        }
        return true;
    }

    // KEEP cannot arbitrate across names. Reserve half the existing budget for
    // a fresh read if the first query fails. Never retry ambiguous ownership.
    private static List<WorkInfo> legacyRequestsWithRetry(
        WorkManager manager,
        String id,
        String version,
        boolean backgroundCancel
    ) throws Exception {
        long start = System.nanoTime();
        long budget = TimeUnit.SECONDS.toNanos(WORK_QUERY_TIMEOUT_SECONDS);
        try {
            return legacyRequests(manager, id, version, start + budget / 2);
        } catch (InterruptedException interrupted) {
            // Only the detached cancellation task may finish the handoff after
            // interruption. Synchronous admission still stops immediately.
            if (!backgroundCancel) throw interrupted;
            try {
                return legacyRequests(manager, id, version, start + budget);
            } finally {
                Thread.currentThread().interrupt();
            }
        } catch (TimeoutException | java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException unavailable) {
            return legacyRequests(manager, id, version, start + budget);
        }
    }

    private static List<WorkInfo> legacyRequests(WorkManager manager, String id, String version, long deadline) throws Exception {
        String legacy = legacyDownloadName(id, version);
        if (legacy.equals(uniqueDownloadName(id, version))) return java.util.Collections.emptyList();
        List<WorkInfo> owned = new java.util.ArrayList<>();
        for (WorkInfo work : queryName(manager, legacy, deadline)) {
            if (!work.getState().isFinished() && ownsLegacyWork(work, id, version)) owned.add(work);
        }
        return owned;
    }

    static boolean hasUnfinishedRequest(Context context, String id, String version) {
        try {
            WorkManager manager = WorkManager.getInstance(context);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WORK_QUERY_TIMEOUT_SECONDS);
            for (WorkInfo work : queryName(manager, uniqueDownloadName(id, version), deadline)) {
                if (!work.getState().isFinished() && work.getTags().contains("capacitor_updater_download")) return true;
            }
            return !legacyRequests(manager, id, version, deadline).isEmpty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            final Logger log = logger;
            if (log != null) log.warn("Cannot confirm queued manifest request: " + e.getMessage());
        }
        // Unknown is not proof of abandonment. Recheck on the next launch.
        return true;
    }

    private static final Set<String> cancelling = new HashSet<>();

    // All reads and writes are under the same lock as cold finalization registration.
    static boolean isCancelling(String id) {
        return cancelling.contains(id);
    }

    private static void releaseCancellation(String id) {
        CapgoUpdater.deleteLock.lock();
        try {
            cancelling.remove(id);
        } finally {
            CapgoUpdater.deleteLock.unlock();
        }
    }

    // Take the work snapshot before checking ownership. A later manual enqueue has a different UUID.
    // Retire each confirmed cancellation immediately, even if a later entry forces recovery to defer.
    static boolean cancelOrphanedDownloads(
        Context context,
        String version,
        java.util.function.Predicate<String> observed,
        java.util.function.Consumer<String> retire
    ) {
        return cancelOrphanedDownloads(
            context,
            version,
            observed,
            retire,
            null,
            System.nanoTime() + TimeUnit.SECONDS.toNanos(WORK_QUERY_TIMEOUT_SECONDS)
        );
    }

    private static boolean cancelOrphanedDownloads(
        Context context,
        String version,
        java.util.function.Predicate<String> observed,
        java.util.function.Consumer<String> retire,
        Set<PendingEnqueue> cutoff,
        long deadline
    ) {
        try {
            WorkManager manager = WorkManager.getInstance(context);
            java.util.concurrent.Future<List<WorkInfo>> query;
            // Capture the exact parked calls at the same boundary as the WorkManager
            // query. Neither submission nor parking can interleave with this snapshot.
            synchronized (DataManager.getInstance()) {
                synchronized (pendingEnqueues) {
                    if (cutoff != null) {
                        // A timed-out cancellation still owns its reservation until the
                        // completion listener runs. A second pass must not settle it.
                        for (PendingEnqueue pending : pendingEnqueues.values()) {
                            if (pending.inVersionSnapshot && pending.version.equals(version)) return false;
                        }
                        for (PendingEnqueue pending : pendingEnqueues.values()) {
                            if (!pending.version.equals(version)) continue;
                            // An initial lookup is not itself cancelled. It may still
                            // coalesce with the exact UUID covered by this pass.
                            pending.stillPreparing = !pending.deferred && pending.submittedId == null;
                            pending.inVersionSnapshot = true;
                            cutoff.add(pending);
                            for (PendingEnqueue attempt : pending.parked) {
                                attempt.inVersionSnapshot = true;
                                cutoff.add(attempt);
                            }
                        }
                    }
                    if (cutoff != null) cancellingVersions.add(version);
                    query = manager.getWorkInfos(unfinishedWorkQueryByTag(version));
                }
            }
            List<WorkInfo> snapshot = query.get(remainingNanos(deadline), TimeUnit.NANOSECONDS);
            for (WorkInfo work : snapshot) {
                ActiveDownload active = activeDownload(manager, work, version, deadline);
                if (active == null) continue;
                String id = active.id();
                if (!CapgoUpdater.deleteLock.tryLock(remainingNanos(deadline), TimeUnit.NANOSECONDS)) return false;
                try {
                    if (observed.test(id) || !cancelling.add(id)) return false;
                } finally {
                    CapgoUpdater.deleteLock.unlock();
                }
                boolean release = true;
                try {
                    DataManager data = DataManager.getInstance();
                    Cancellation cancellation;
                    // Serialize submission with the cancellation request, never the wait.
                    // KEEP may have retained this UUID during the version lookup. Its
                    // success cannot stand in for a successor parked after the cutoff.
                    synchronized (data) {
                        if (cutoff != null) {
                            synchronized (pendingEnqueues) {
                                PendingEnqueue pending = pendingEnqueues.get(active.reservationName());
                                if (pending != null && cutoff.contains(pending) && pending.submittedId != null) {
                                    pending.stillPreparing = false;
                                }
                            }
                        }
                        Runnable cleanup = data.cancellationCleanup(id, version, work.getId());
                        cancellation = new Cancellation(manager.cancelWorkById(work.getId()), cleanup);
                    }
                    try {
                        cancellation.operation().getResult().get(remainingNanos(deadline), TimeUnit.NANOSECONDS);
                    } catch (TimeoutException | InterruptedException e) {
                        // The operation still owns this request even though the caller stopped waiting.
                        var deferred = takeCancellation(cutoff, active.reservationName(), work.getId());
                        // A verified legacy owner also blocks fresh reservations under the current name.
                        String name = active.reservationName();
                        UUID target = work.getId();
                        synchronized (pendingEnqueues) {
                            outstandingCancellations.put(name, target);
                        }
                        try {
                            finishCancellationAsync(
                                cancellation,
                                () -> {
                                    sweepCancelledSnapshots(manager, context, id, 0);
                                    retire.accept(id);
                                },
                                (succeeded) -> {
                                    // Keep the bundle claimed until its marker is retired. Retries
                                    // dispatched on cancelExecutor run after this callback returns.
                                    try {
                                        finishTimedOutCancellation(name, target, deferred, succeeded);
                                    } finally {
                                        releaseCancellation(id);
                                    }
                                },
                                cancelExecutor
                            );
                        } catch (RuntimeException failure) {
                            finishTimedOutCancellation(name, target, deferred, false);
                            throw failure;
                        }
                        release = false;
                        throw e;
                    }
                    // A later query or cancellation failure cannot undo this UUID's cancellation.
                    settleVersionSnapshot(takeCancellation(cutoff, active.reservationName(), work.getId()), true);
                    cancellation.cleanup().run();
                    sweepCancelledSnapshots(manager, context, id, deadline);
                    retire.accept(id);
                } finally {
                    if (release) releaseCancellation(id);
                }
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            final Logger log = logger;
            if (log != null) log.error("Cannot cancel orphaned download: " + e.getMessage());
        }
        return false;
    }

    public static void cancelVersionDownload(Context context, String version) {
        cancelExecutor.execute(() -> cancelVersionDownloadAndAwait(context, version));
    }

    public static boolean cancelVersionDownloadAndAwait(Context context, String version) {
        initializeIfNeeded(context.getApplicationContext());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WORK_QUERY_TIMEOUT_SECONDS);
        var gate = retryGate(version);
        try {
            if (!gate.tryLock(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        try {
            Set<PendingEnqueue> cutoff = new HashSet<>();
            try {
                boolean cancelled = cancelOrphanedDownloads(context, version, (id) -> false, (id) -> {}, cutoff, deadline);
                settleVersionSnapshot(cutoff, cancelled);
                return cancelled;
            } finally {
                synchronized (pendingEnqueues) {
                    cancellingVersions.remove(version);
                }
            }
        } finally {
            gate.unlock();
        }
    }

    // Transfer only the cancelled request and its pre-cutoff attempts to the
    // individual operation. Later arrivals must survive the cancellation.
    private static Set<PendingEnqueue> takeCancellation(Set<PendingEnqueue> cutoff, String name, UUID target) {
        if (cutoff == null) return java.util.Collections.emptySet();
        synchronized (pendingEnqueues) {
            var captured = new HashSet<PendingEnqueue>();
            // KEEP can retain an older UUID. activeDownload already verified
            // the work name, and the cutoff excludes any new reservation.
            var pending = pendingEnqueues.get(name);
            if (pending != null && cutoff.contains(pending)) {
                pending.cancellationTarget = target;
                captured.add(pending);
                for (PendingEnqueue attempt : pending.parked) {
                    if (cutoff.contains(attempt)) captured.add(attempt);
                }
            }
            cutoff.removeAll(captured);
            return captured;
        }
    }

    private static void finishTimedOutCancellation(String name, UUID target, Set<PendingEnqueue> captured, boolean succeeded) {
        synchronized (pendingEnqueues) {
            outstandingCancellations.remove(name, target);
            settleVersionSnapshot(captured, succeeded);
            // A fresh reservation was never in the cutoff. Recheck ownership on
            // either outcome, unless another cancellation now controls dispatch.
            resumeHeldSubmission(name);
        }
    }

    private static void resumeHeldSubmission(String name) {
        PendingEnqueue fresh = pendingEnqueues.get(name);
        if (fresh != null && fresh.dispatchHeld && !fresh.inVersionSnapshot && !cancellationPending(name)) {
            fresh.dispatchHeld = false;
            cancelExecutor.execute(fresh.dispatch);
        }
    }

    private static void settleVersionSnapshot(Set<PendingEnqueue> cutoff, boolean cancelled) {
        if (cutoff.isEmpty()) return;
        synchronized (pendingEnqueues) {
            for (var pending : cutoff) pending.inVersionSnapshot = false;
            var entries = pendingEnqueues.entrySet().iterator();
            while (entries.hasNext()) {
                var entry = entries.next();
                var pending = entry.getValue();
                if (!cutoff.contains(pending)) continue;
                while (cancelled && !pending.parked.isEmpty() && cutoff.contains(pending.parked.getFirst())) {
                    pending.parked.removeFirst().notifyUnsubmittedCancellation();
                }
                Boolean accepted = pending.acceptedDuringCancellation;
                pending.acceptedDuringCancellation = null;
                if (!cancelled) pending.cancellationTarget = null;
                boolean covered =
                    cancelled &&
                    (!pending.stillPreparing ||
                        (pending.coalescedWith != null && pending.coalescedWith.equals(pending.cancellationTarget)));
                if (!covered && accepted == null) {
                    // The original submission is still pending, or its executor
                    // reached the retry gate before asynchronous cancellation finished.
                    if (pending.dispatchHeld) {
                        pending.dispatchHeld = false;
                        cancelExecutor.execute(pending.dispatch);
                    }
                    continue;
                }
                if (covered) pending.notifyUnsubmittedCancellation();
                if (!covered && Boolean.TRUE.equals(accepted)) {
                    // Only callers present at the cutoff can rely on this earlier observation.
                    // Late callers re-enter KEEP because the owner may have finished meanwhile.
                    while (!pending.parked.isEmpty() && cutoff.contains(pending.parked.getFirst())) {
                        pending.parked.removeFirst().follow(pending);
                    }
                }
                if (pending.parked.isEmpty()) {
                    entries.remove();
                } else {
                    PendingEnqueue next = pending.promote();
                    entry.setValue(next);
                    cancelExecutor.execute(next.dispatch);
                }
            }
        }
    }

    static boolean cancelBundleDownloadAndAwait(Context context, String id, String version) {
        try {
            initializeIfNeeded(context.getApplicationContext());
            WorkManager manager = WorkManager.getInstance(context);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WORK_QUERY_TIMEOUT_SECONDS);
            // Resolve ownership before cancelling anything. A legacy name may cover another pair.
            for (WorkInfo work : legacyRequests(manager, id, version, deadline)) {
                Cancellation legacy = submitLegacyCancellation(manager, id, version, work.getId());
                try {
                    legacy.operation().getResult().get(remainingNanos(deadline), TimeUnit.NANOSECONDS);
                } catch (TimeoutException | InterruptedException pending) {
                    finishCancellationAsync(legacy, () -> sweepCancelledSnapshots(manager, context, id, 0));
                    throw pending;
                }
                legacy.cleanup().run();
            }
            var cancellation = submitCancellation(manager, id, version);
            try {
                cancellation.operation().getResult().get(remainingNanos(deadline), TimeUnit.NANOSECONDS);
            } catch (TimeoutException | InterruptedException pending) {
                // The caller's deadline does not cancel the WorkManager operation.
                finishCancellationAsync(cancellation, () -> sweepCancelledSnapshots(manager, context, id, 0));
                throw pending;
            }
            cancellation.cleanup().run();
            sweepCancelledSnapshots(manager, context, id, deadline);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            final Logger log = logger;
            if (log != null) log.error("Cannot cancel bundle download: " + e.getMessage());
        }
        return false;
    }

    /**
     * Returns all non-global tags (bundle IDs and versions) belonging to unfinished download work, or
     * {@code null} if WorkManager state could not be queried within the bounded timeout.
     */
    public static Set<String> getUnfinishedDownloadTags(Context context) {
        Set<String> tags = getAllUnfinishedDownloadTags(context);
        if (tags != null) tags.remove("capacitor_updater_download");
        return tags;
    }

    // Snapshot IDs are caller supplied and can coincide with the global tag.
    static Set<String> getAllUnfinishedDownloadTags(Context context) {
        if (context == null) {
            return new HashSet<>();
        }
        initializeIfNeeded(context.getApplicationContext());
        try {
            List<WorkInfo> workInfos = WorkManager.getInstance(context)
                .getWorkInfos(unfinishedWorkQueryByTag("capacitor_updater_download"))
                .get(WORK_QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            Set<String> activeTags = new HashSet<>();
            for (WorkInfo workInfo : workInfos) {
                if (workInfo != null && !workInfo.getState().isFinished()) {
                    activeTags.addAll(workInfo.getTags());
                }
            }
            return activeTags;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            final Logger log = logger;
            if (log != null) {
                log.error("Interrupted checking unfinished download tags: " + e.getMessage());
            }
            return null;
        } catch (Exception e) {
            final Logger log = logger;
            if (log != null) {
                log.error("Error checking unfinished download tags: " + e.getMessage());
            }
            return null;
        }
    }

    /**
     * Whether any work of this bundle attempt (tagged with its id) has not finished yet, for example a cancelled worker
     * still returning from doWork. Unknown state counts as unfinished so callers keep their cleanup records.
     */
    public static boolean isBundleWorkUnfinished(Context context, String id) {
        return isBundleWorkUnfinished(context, id, null);
    }

    static boolean isBundleWorkUnfinished(Context context, String id, UUID completed) {
        if (context == null || id == null || id.isEmpty()) {
            return false;
        }
        initializeIfNeeded(context.getApplicationContext());
        try {
            return WorkManager.getInstance(context)
                .getWorkInfos(unfinishedWorkQueryByTag(id))
                .get(WORK_QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .stream()
                .anyMatch((workInfo) -> !workInfo.getState().isFinished() && (completed == null || !completed.equals(workInfo.getId())));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            final Logger log = logger;
            if (log != null) {
                log.error("Interrupted checking bundle work status: " + e.getMessage());
            }
            return true;
        } catch (Exception e) {
            final Logger log = logger;
            if (log != null) {
                log.error("Error checking bundle work status: " + e.getMessage());
            }
            return true;
        }
    }

    private static void sweepCancelledSnapshots(WorkManager manager, Context context, String id, long deadline) {
        DataManager data = DataManager.getInstance();
        Runnable cleanup = data.captureIdleCleanup(context, id);
        if (cleanup == null) return;
        var remaining = manager.getWorkInfos(unfinishedWorkQueryByTag(id));
        Runnable sweep = () -> {
            try {
                List<WorkInfo> work = deadline == 0 ? remaining.get() : remaining.get(remainingNanos(deadline), TimeUnit.NANOSECONDS);
                for (WorkInfo item : work) if (!item.getState().isFinished()) return;
                cleanup.run();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                // A later launch can retry when ownership is known.
            }
        };
        if (deadline == 0) remaining.addListener(sweep, Runnable::run);
        else sweep.run();
    }

    private record Cancellation(androidx.work.Operation operation, Runnable cleanup) {}

    // Called under the submission lock. Unsubmitted retries can be withdrawn
    // immediately. Submitted reservations still exclude replacements until the
    // cancel commits or their own owner lookup settles, even on rejection.
    private static Runnable prepareCancellation(String name) {
        synchronized (pendingEnqueues) {
            var submitted = new java.util.HashMap<String, PendingEnqueue>();
            pendingEnqueues.entrySet().removeIf((entry) -> {
                if (name != null && !entry.getKey().equals(name)) return false;
                PendingEnqueue pending = entry.getValue();
                if (!pending.cancelPendingRetry()) return false;
                if (pending.submittedId != null) {
                    submitted.put(entry.getKey(), pending);
                    return false;
                }
                pending.notifyUnsubmittedCancellation();
                return true;
            });
            return () -> submitted.forEach((key, pending) -> settleEnqueue(key, pending, false));
        }
    }

    private static Cancellation submitCancellation(WorkManager manager, String id, String version) {
        DataManager data = DataManager.getInstance();
        // Share the enqueue submission lock, never the asynchronous wait.
        synchronized (data) {
            Runnable cleanup = data.cancellationCleanup(id, version, null);
            String name = uniqueDownloadName(id, version);
            Runnable confirmed = prepareCancellation(name);
            return new Cancellation(manager.cancelUniqueWork(name), () -> {
                try {
                    cleanup.run();
                } finally {
                    confirmed.run();
                }
            });
        }
    }

    static void cancelDetachedManifest(Context context, String id, UUID requestId, Runnable onCancelled) {
        WorkManager manager = WorkManager.getInstance(context.getApplicationContext());
        var cancellation = new Cancellation(manager.cancelWorkById(requestId), onCancelled);
        finishCancellationAsync(cancellation, () -> sweepCancelledSnapshots(manager, context, id, 0), (ignored) -> {}, cancelExecutor);
    }

    public static void cancelBundleDownload(Context context, String id, String version) {
        initializeIfNeeded(context.getApplicationContext());
        WorkManager manager = WorkManager.getInstance(context);
        String name = uniqueDownloadName(id, version);
        // Hand the canonical cancel to WorkManager before returning. Only legacy
        // UUIDs require a lookup, which must never cancel a later canonical retry.
        boolean legacy = !name.equals(legacyDownloadName(id, version));
        if (legacy) holdLegacyCancellation(name);
        Cancellation cancellation;
        try {
            cancellation = submitCancellation(manager, id, version);
            if (legacy) cancelExecutor.execute(() -> cancelLegacyWork(manager, context, id, version, name));
        } catch (RuntimeException failure) {
            if (legacy) releaseLegacyCancellation(name);
            throw failure;
        }
        finishCancellationAsync(cancellation, () -> sweepCancelledSnapshots(manager, context, id, 0));
    }

    private static void holdLegacyCancellation(String name) {
        synchronized (pendingEnqueues) {
            legacyCancellations.merge(name, 1, Integer::sum);
        }
    }

    private static void releaseLegacyCancellation(String name) {
        synchronized (pendingEnqueues) {
            legacyCancellations.compute(name, (key, count) -> count == 1 ? null : count - 1);
            resumeHeldSubmission(name);
        }
    }

    private static Cancellation submitLegacyCancellation(WorkManager manager, String id, String version, UUID owner) {
        DataManager data = DataManager.getInstance();
        synchronized (data) {
            Runnable cleanup = data.cancellationCleanup(id, version, owner);
            return new Cancellation(manager.cancelWorkById(owner), cleanup);
        }
    }

    private static void cancelLegacyWork(WorkManager manager, Context context, String id, String version, String name) {
        try {
            for (WorkInfo work : legacyRequestsWithRetry(manager, id, version, true)) {
                var cancellation = submitLegacyCancellation(manager, id, version, work.getId());
                holdLegacyCancellation(name);
                try {
                    finishCancellationAsync(
                        cancellation,
                        () -> sweepCancelledSnapshots(manager, context, id, 0),
                        (ignored) -> releaseLegacyCancellation(name),
                        cancelExecutor
                    );
                } catch (RuntimeException error) {
                    releaseLegacyCancellation(name);
                    throw error;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            final Logger log = logger;
            if (log != null) log.warn("Cannot cancel legacy download: " + failure);
            else android.util.Log.w("CapgoUpdater", "Cannot cancel legacy download", failure);
        } finally {
            releaseLegacyCancellation(name);
        }
    }

    private static void finishCancellationAsync(Cancellation cancellation, Runnable sweep) {
        finishCancellationAsync(cancellation, sweep, (ignored) -> {}, Runnable::run);
    }

    private static void finishCancellationAsync(
        Cancellation cancellation,
        Runnable sweep,
        java.util.function.Consumer<Boolean> release,
        java.util.concurrent.Executor executor
    ) {
        var result = cancellation.operation().getResult();
        result.addListener(() -> {
            boolean succeeded = false;
            try {
                result.get();
                // Local cleanup cannot undo WorkManager's confirmed cancellation.
                succeeded = true;
                try {
                    cancellation.cleanup().run();
                } catch (RuntimeException error) {
                    final Logger log = logger;
                    if (log != null) log.warn("Cancelled download cleanup failed: " + error.getMessage());
                }
                sweep.run();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException ignored) {
                // Work may still be active. Leave its snapshot for the launch sweep.
            } finally {
                release.accept(succeeded);
            }
        }, executor);
    }

    public static void cancelAllDownloads(Context context) {
        initializeIfNeeded(context.getApplicationContext());
        WorkManager workManager = WorkManager.getInstance(context);
        DataManager data = DataManager.getInstance();
        Cancellation cancellation;
        synchronized (data) {
            Runnable confirmed = prepareCancellation(null);
            Runnable cleanup = data.allSubmittedCleanup();
            cancellation = new Cancellation(workManager.cancelAllWorkByTag("capacitor_updater_download"), () -> {
                try {
                    cleanup.run();
                } finally {
                    confirmed.run();
                }
            });
        }
        // Reconcile cold snapshots off the WorkManager completion thread.
        finishCancellationAsync(cancellation, () -> cancelExecutor.execute(() -> data.cleanupFinishedManifests(context)));
    }
}
