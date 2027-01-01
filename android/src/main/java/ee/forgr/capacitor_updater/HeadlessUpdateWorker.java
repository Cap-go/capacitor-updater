/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.NonNull;
import androidx.core.content.pm.PackageInfoCompat;
import androidx.work.Constraints;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import com.getcapacitor.CapConfig;
import com.getcapacitor.PluginConfig;
import com.getcapacitor.plugin.WebView;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONException;

/**
 * Runs a live update check with no Activity and no Capacitor bridge, for example when an
 * update-check push wakes a killed app. The bundle is downloaded and, when the app has no UI,
 * applied as the current bundle so the next launch opens the new version (it still has to call
 * notifyAppReady). Enqueued as unique expedited work so the process stays alive until the bundle
 * is unzipped and stored.
 *
 * When a plugin instance is running in the process, use its native trigger instead
 * (CapacitorUpdaterPlugin#triggerBackgroundUpdateCheck); this worker then only stores the bundle as
 * next and lets that instance install it.
 */
public class HeadlessUpdateWorker extends Worker {

    static final String UNIQUE_WORK_NAME = "capacitor_updater_headless_update_check";
    private static final long FINISH_TIMEOUT_MINUTES = 9;

    public HeadlessUpdateWorker(@NonNull final Context context, @NonNull final WorkerParameters params) {
        super(context, params);
    }

    /** Queue a headless update check. Safe to call from any thread, including an FCM service. */
    public static void enqueue(@NonNull final Context context) {
        final OneTimeWorkRequest.Builder builder = new OneTimeWorkRequest.Builder(HeadlessUpdateWorker.class)
            .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag(UNIQUE_WORK_NAME);
        // Same as downloads: expedited work starts right away on Android 12+ without a foreground service.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST);
        }
        WorkManager.getInstance(context.getApplicationContext()).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            builder.build()
        );
    }

    @NonNull
    @Override
    public Result doWork() {
        final Context context = getApplicationContext();
        final Logger logger;
        try {
            final PluginConfig config = CapConfig.loadDefault(context).getPluginConfiguration("CapacitorUpdater");
            final boolean osLogging = config.getBoolean("osLogging", true);
            logger = new Logger("CapgoUpdater", new Logger.Options(osLogging));
            try {
                final String status = run(context, logger);
                logger.info("Headless update check finished: " + status);
            } catch (final Exception e) {
                logger.error("Headless update check failed: " + e.getMessage());
            }
        } catch (final Exception e) {
            final Logger fallback = new Logger("CapgoUpdater", new Logger.Options(true));
            fallback.error("Headless update check skipped: invalid Capacitor config (" + e.getMessage() + ")");
        }
        // Never retry: the next launch or push runs a fresh check.
        return Result.success();
    }

    static String run(final Context context, final Logger logger) throws PackageManager.NameNotFoundException {
        if (CapacitorUpdaterPlugin.isInstanceLoaded()) {
            // The running plugin instance owns downloads and installs in this process.
            return "handed_over";
        }
        final CapConfig capConfig = CapConfig.loadDefault(context);
        final PluginConfig config = capConfig.getPluginConfiguration("CapacitorUpdater");
        final String serverUrl = capConfig.getServerUrl();
        if (serverUrl != null && !serverUrl.isEmpty()) {
            return "unavailable";
        }
        final String autoUpdateMode = CapacitorUpdaterPlugin.autoUpdateModeFromConfig(config, logger);
        if (!CapacitorUpdaterPlugin.isAutoUpdateModeEnabled(autoUpdateMode)) {
            return "unavailable";
        }

        final SharedPreferences prefs = context.getSharedPreferences(WebView.WEBVIEW_PREFS_NAME, Activity.MODE_PRIVATE);
        final boolean allowPreview = config.getBoolean("allowPreview", false);
        if (allowPreview && prefs.getBoolean(CapacitorUpdaterPlugin.PREVIEW_SESSION_PREF_KEY, false)) {
            return "preview_session";
        }

        final PackageInfo packageInfo = getPackageInfo(context);
        final String versionCode = Long.toString(PackageInfoCompat.getLongVersionCode(packageInfo));
        // After a native update the launch resets bundles first (resetWhenUpdate): leave it to the launch.
        if (nativeBuildChanged(prefs, versionCode)) {
            return "native_update_pending";
        }

        final boolean setNext = CapacitorUpdaterPlugin.shouldAutoUpdateModeSetNextBundle(autoUpdateMode);
        final CountDownLatch finished = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>("no_update");
        final CapgoUpdater updater = new CapgoUpdater(logger) {
            @Override
            void nextBundleReady(final BundleInfo bundle) {
                result.set(applyIfNoUi(this, bundle, logger) ? "installed" : "queued");
                finished.countDown();
            }

            @Override
            void notifyListeners(final String id, final Map<String, Object> res) {
                if ("downloadFailed".equals(id)) {
                    result.set("failed");
                    finished.countDown();
                } else if ("updateAvailable".equals(id) && !setNext) {
                    result.set("downloaded");
                    finished.countDown();
                }
            }

            @Override
            void backgroundDownloadSettled(final BundleInfo bundle, final String status) {
                if (finished.getCount() > 0) {
                    if ("Error downloading file".equals(status)) {
                        result.compareAndSet("no_update", "failed");
                    } else if (setNext) {
                        result.compareAndSet("no_update", "skipped");
                    } else {
                        result.compareAndSet("no_update", "downloaded");
                    }
                    finished.countDown();
                }
            }
        };
        configure(updater, context, config, prefs, packageInfo, versionCode, logger);
        try {
            String updateUrl = config.getString("updateUrl", CapacitorUpdaterPlugin.updateUrlDefault);
            if (config.getBoolean("persistModifyUrl", false) && prefs.contains(CapacitorUpdaterPlugin.UPDATE_URL_PREF_KEY)) {
                updateUrl = prefs.getString(CapacitorUpdaterPlugin.UPDATE_URL_PREF_KEY, updateUrl);
            }
            if (updateUrl == null || updateUrl.isEmpty()) {
                return "unavailable";
            }

            final AtomicReference<Map<String, Object>> latestRef = new AtomicReference<>();
            final CountDownLatch latestDone = new CountDownLatch(1);
            final long failedActivationGeneration = updater.failedActivationGeneration();
            updater.getLatest(updateUrl, null, (res) -> {
                latestRef.set(res);
                latestDone.countDown();
            });
            try {
                if (!latestDone.await(updater.timeout + 5000L, TimeUnit.MILLISECONDS)) {
                    return "failed";
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return "failed";
            }
            final Map<String, Object> latest = latestRef.get();
            if (latest == null || latest.containsKey("error") || latest.containsKey("kind")) {
                if (latest != null && "up_to_date".equals(latest.get("kind"))) {
                    final Object error = latest.get("error");
                    final Object status = latest.get("statusCode");
                    final int statusCode = status instanceof Number ? ((Number) status).intValue() : 0;
                    updater.clearFailedActivationOnUpToDate(
                        error instanceof String ? (String) error : null,
                        failedActivationGeneration,
                        statusCode
                    );
                }
                return "no_update";
            }
            final BundleInfo current = updater.getCurrentBundle();
            final LatestUpdateTarget target = parseLatestUpdateTarget(latest, current.getVersionName());
            final Object offeredVersion = latest.get("version");
            if (BundleInfo.ID_BUILTIN.equals(offeredVersion) || current.getVersionName().equals(offeredVersion)) {
                // The server moved away from the failed bundle: a later re-promotion may download it again.
                updater.clearFailedActivation();
            }
            if (target == null) {
                return "no_update";
            }
            final String version = target.version;
            final String url = target.url;
            final JSONArray manifest = target.manifest;
            final String sessionKey = latest.get("sessionKey") instanceof String ? (String) latest.get("sessionKey") : "";
            final String checksum = latest.get("checksum") instanceof String ? (String) latest.get("checksum") : "";
            if (updater.isFailedActivationOffer(version, offeredZipChecksum(manifest, checksum, sessionKey, updater.publicKey))) {
                logger.info("Latest bundle " + version + " already failed to activate, skipping automatic download");
                return "no_update";
            }

            BundleInfo existing = updater.getBundleInfoByName(version);
            if (existing == null) {
                existing = updater.findRegistryBundleByVersionName(version);
            }
            boolean retryDownloadSlot = false;
            final BundleInfo next = updater.getNextBundle();
            final boolean isQueuedNext = existing != null && next != null && existing.getId().equals(next.getId());
            final boolean isCurrent =
                existing != null &&
                existing.getId().equals(current.getId()) &&
                BundleStatus.SUCCESS == current.getStatus() &&
                version.equals(current.getVersionName());
            if (existing != null) {
                final boolean interrupted = updater.isInterruptedDownloadBundle(existing.getId());
                final int retryCount = updater.incompleteDownloadRetryCount(version);
                final boolean integrityBlocked = updater.isIntegrityBlockedVersion(version);
                final boolean bundleOnDisk = updater.isBundleOnDisk(existing.getId());
                if (
                    existing.isErrorStatus() &&
                    !CapgoUpdater.shouldRetryDownloadForExistingBundle(
                        existing,
                        bundleOnDisk,
                        retryCount,
                        integrityBlocked,
                        interrupted,
                        isCurrent,
                        isQueuedNext
                    )
                ) {
                    return "failed";
                }
                final boolean replaceExisting = CapgoUpdater.shouldRetryDownloadForExistingBundle(
                    existing,
                    bundleOnDisk,
                    retryCount,
                    integrityBlocked,
                    interrupted,
                    isCurrent,
                    isQueuedNext
                );
                // A finished worker whose bundle is still being finalized owns this row too: deleting it now would
                // cancel the finalization and discard a completed transfer.
                final boolean versionDownloadActive = hasLiveDownloadOwner(updater, version, existing.getId());
                if (replaceExisting && BundleStatus.DOWNLOADING != existing.getStatus() && versionDownloadActive) {
                    // Another live attempt (e.g. a manual download()) owns this version: deleting the older row
                    // would cancel its work by version. Defer to it.
                    if (CapacitorUpdaterPlugin.isInstanceLoaded()) {
                        updater.handOverPendingStats();
                        return "handed_over";
                    }
                    return "skipped";
                }
                if (replaceExisting && !(BundleStatus.DOWNLOADING == existing.getStatus() && versionDownloadActive)) {
                    // WorkManager may have completed while we queried ownership. Never use a stale
                    // DOWNLOADING observation to reserve a retry or delete a newly published bundle.
                    if (existing.getStatus() == BundleStatus.DOWNLOADING) {
                        BundleInfo latestRow = updater.getBundleInfo(existing.getId());
                        if (
                            latestRow == null ||
                            !existing.getId().equals(latestRow.getId()) ||
                            !version.equals(latestRow.getVersionName()) ||
                            latestRow.isDeleted() ||
                            latestRow.isDeleting()
                        ) {
                            return "skipped";
                        }
                        if (latestRow.isErrorStatus()) {
                            existing = latestRow;
                            if (
                                !CapgoUpdater.shouldRetryDownloadForExistingBundle(
                                    existing,
                                    updater.isBundleOnDisk(existing.getId()),
                                    updater.incompleteDownloadRetryCount(version),
                                    updater.isIntegrityBlockedVersion(version),
                                    updater.isInterruptedDownloadBundle(existing.getId()),
                                    isCurrent,
                                    isQueuedNext
                                )
                            ) return "failed";
                        } else if (latestRow.getStatus() != BundleStatus.DOWNLOADING) {
                            String reused = reuseDownloadedBundle(updater, latestRow, version, setNext, logger);
                            return reused == null ? "skipped" : reused;
                        }
                    }
                    // An ordinary deletion tombstone (a retired bundle) carries no retry history: removing it is
                    // cleanup, and the next transfer is a first download. Anything else is a charged retry.
                    final boolean retryHistory =
                        !(existing.isDeleted() || existing.isDeleting()) ||
                        interrupted ||
                        retryCount > 0 ||
                        integrityBlocked ||
                        updater.hasIncompleteDownloadRetryReservation(version);
                    retryDownloadSlot = retryHistory;
                    if (isQueuedNext) {
                        updater.clearNextBundleIfMatches(existing.getId());
                    }
                    if (retryHistory) {
                        // Persist the retry before deleting the record that proves it (survives process death).
                        updater.reserveIncompleteDownloadRetry(version);
                    }
                    boolean deleted = false;
                    try {
                        deleted = Boolean.TRUE.equals(updater.delete(existing.getId(), true));
                    } catch (final IOException e) {
                        logger.error("Failed to delete incomplete bundle: " + version + " " + e.getMessage());
                    }
                    if (!deleted) {
                        // A pending deletion of the old record can cancel same-version work when it resumes;
                        // do not start a replacement until it is gone (the reservation keeps the retry charged).
                        logger.error("Incomplete bundle still pending deletion, skipping replacement: " + version);
                        return "skipped";
                    }
                    final String deletedId = existing.getId();
                    existing = updater.getBundleInfoByName(version);
                    if (existing == null) {
                        existing = updater.findRegistryBundleByVersionName(version);
                    }
                    if (existing != null && !deletedId.equals(existing.getId()) && existing.isErrorStatus()) {
                        // Another failed row of this version surfaced: run the eligibility decision again for it.
                        final boolean refreshedEligible = CapgoUpdater.shouldRetryDownloadForExistingBundle(
                            existing,
                            updater.isBundleOnDisk(existing.getId()),
                            updater.incompleteDownloadRetryCount(version),
                            updater.isIntegrityBlockedVersion(version),
                            updater.isInterruptedDownloadBundle(existing.getId()),
                            false,
                            next != null && existing.getId().equals(next.getId())
                        );
                        // Eligible rows are replaced by the next check (the reservation keeps that retry charged).
                        return refreshedEligible ? "skipped" : "failed";
                    }
                }
            }
            if (existing != null && BundleStatus.DOWNLOADING == existing.getStatus()) {
                final int retryCount = updater.incompleteDownloadRetryCount(version);
                final boolean interrupted = updater.isInterruptedDownloadBundle(existing.getId());
                final boolean integrityBlocked = updater.isIntegrityBlockedVersion(version);
                final boolean bundleOnDisk = updater.isBundleOnDisk(existing.getId());
                if (
                    !CapgoUpdater.shouldRetryDownloadForExistingBundle(
                        existing,
                        bundleOnDisk,
                        retryCount,
                        integrityBlocked,
                        interrupted,
                        isCurrent,
                        isQueuedNext
                    )
                ) {
                    return "failed";
                }
                if (hasLiveDownloadOwner(updater, version, existing.getId())) {
                    if (CapacitorUpdaterPlugin.isInstanceLoaded()) {
                        updater.handOverPendingStats();
                        return "handed_over";
                    }
                    return "skipped";
                }
                // The owner may have finished between the checks: reread so a finalized PENDING bundle is reused.
                final BundleInfo reread = updater.getBundleInfo(existing.getId());
                if (reread != null && BundleStatus.DOWNLOADING != reread.getStatus()) {
                    existing = reread;
                }
                // The stale DOWNLOADING row's owner has ended: what follows replaces that attempt, so charge it.
                retryDownloadSlot = true;
            }
            final String reused = reuseDownloadedBundle(updater, existing, version, setNext, logger);
            if (reused != null) {
                return reused;
            }

            if (existing != null && existing.isDeleting()) {
                // The old row's deletion has not finished: when it resumes it cancels same-version work, so do
                // not start (or charge) a replacement yet. Any reservation keeps the retry charged.
                logger.info("Bundle still pending deletion, skipping replacement: " + version);
                return "skipped";
            }
            // downloadBackground returns null when it refuses the download (blocked encryption, gate,
            // version already downloading): only wait for a download it started.
            if (updater.incompleteDownloadRetryCount(version) >= CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES) {
                return "failed";
            }
            if (updater.incompleteDownloadRetryCount(version) > 0 || updater.isIntegrityBlockedVersion(version)) {
                retryDownloadSlot = true;
            }
            if (
                manifest == null &&
                (retryDownloadSlot || updater.hasIncompleteDownloadRetryReservation(version)) &&
                !updater.hasDiskSpaceForZipDownload()
            ) {
                // The ZIP worker would refuse before any request: do not spend a retry slot on it.
                updater.sendStats("insufficient_disk_space", version);
                return "failed";
            }
            final int retryCharge = updater.chargeIncompleteDownloadRetry(version, retryDownloadSlot);
            if (retryCharge == CapgoUpdater.RETRY_REFUSED) {
                return "failed";
            }
            final boolean retryCharged = retryCharge == CapgoUpdater.RETRY_CHARGED;
            final String startedId;
            try {
                startedId = updater.downloadBackground(url, version, sessionKey, checksum, manifest, setNext);
            } catch (final RuntimeException e) {
                updater.settleIncompleteDownloadRetry(version, retryCharged, false, false);
                throw e;
            }
            updater.settleIncompleteDownloadRetry(version, retryCharged, startedId != null, false);
            if (startedId == null) {
                return "skipped";
            }
            try {
                // A foreground updater defers to this finalization. Keep its observer alive until
                // completion, even if the UI opens. applyIfNoUi still guards activation.
                if (!finished.await(FINISH_TIMEOUT_MINUTES, TimeUnit.MINUTES)) return "timeout";
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return "interrupted";
            }
            return result.get();
        } finally {
            // Once the plugin instance is up it owns the stats file: hand it our unsent events
            // instead of overwriting its newer file.
            synchronized (CapacitorUpdaterPlugin.INSTANCE_LOADED_LOCK) {
                updater.shutdownHeadless(CapacitorUpdaterPlugin.instanceLoaded);
            }
        }
    }

    // A persisted manifest can finish without a plugin or observer. Check its exact request
    // before reserving a retry or deleting the row, then check for a concurrent worker claim.
    static boolean hasLiveDownloadOwner(final CapgoUpdater updater, final String version, final String bundleId) {
        if (updater.hasQueuedManifest(bundleId, version) || updater.hasPendingDownloadFinalizationForBundleId(bundleId)) {
            return true;
        }
        final DownloadWorkerManager.ActiveDownloadState state = updater.getVersionDownloadState(version);
        if (state == DownloadWorkerManager.ActiveDownloadState.UNKNOWN) {
            // Indeterminate status query: defer rather than replacing or cancelling live work.
            return true;
        }
        if (state != DownloadWorkerManager.ActiveDownloadState.ACTIVE) {
            return false;
        }
        return CapacitorUpdaterPlugin.isInstanceLoaded() || updater.isVersionDownloadObservedInThisProcess(version);
    }

    /**
     * With no plugin instance (no bridge, no WebView) nothing shows the current bundle, so switching
     * it is the same as installing on a background transition. Delay conditions keep it as next.
     */
    static boolean applyIfNoUi(final CapgoUpdater updater, final BundleInfo bundle, final Logger logger) {
        if (CapacitorUpdaterPlugin.isInstanceLoaded()) {
            // Headless completion can hold deleteLock. Builtin admission takes automaticInstallLock
            // before deleteLock, so never enter plugin admission on this call stack.
            new Handler(Looper.getMainLooper()).post(() -> {
                CapacitorUpdaterPlugin plugin = CapacitorUpdaterPlugin.currentPlugin();
                if (plugin != null) plugin.installNextIfInBackground();
            });
            return false;
        }
        final String delays = updater.prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]");
        if (delays != null && !"[]".equals(delays.trim())) {
            logger.info("Update delayed until delay conditions met");
            return false;
        }
        if (updater.set(bundle)) {
            updater.setNextBundle(null);
            logger.info("Installed bundle " + bundle.getVersionName() + " for the next launch");
            return true;
        }
        return false;
    }

    /**
     * When builtinMinimum is on, refuse an existing downloaded bundle whose version is below the native build.
     * Shared by tests and {@link #run} so removing the guard breaks a unit test.
     */
    static boolean builtinMinimumBlocksExistingBundle(final CapgoUpdater updater, final String bundleVersion, final Logger logger) {
        try {
            updater.requireVersionNotBelowBuiltin(bundleVersion);
            return false;
        } catch (final IOException e) {
            logger.error(e.getMessage() == null ? "Download blocked" : e.getMessage());
            return true;
        }
    }

    static final class LatestUpdateTarget {

        final String version;
        final String url;
        final JSONArray manifest;

        LatestUpdateTarget(final String version, final String url, final JSONArray manifest) {
            this.version = version;
            this.url = url;
            this.manifest = manifest;
        }
    }

    static LatestUpdateTarget parseLatestUpdateTarget(final Map<String, Object> latest, final String currentVersionName) {
        if (latest == null) {
            return null;
        }
        final Object rawVersion = latest.get("version");
        final String version = rawVersion instanceof String ? ((String) rawVersion).trim() : "";
        if (version.isEmpty() || BundleInfo.ID_BUILTIN.equals(version) || version.equals(currentVersionName)) {
            return null;
        }
        final JSONArray rawManifest = manifestOf(latest);
        final JSONArray manifest = rawManifest != null && rawManifest.length() > 0 ? rawManifest : null;
        final Object rawUrl = latest.get("url");
        final String url = rawUrl instanceof String ? ((String) rawUrl).trim() : "";
        if (manifest == null && url.isEmpty()) {
            return null;
        }
        return new LatestUpdateTarget(version, url, manifest);
    }

    /** The checksum a ZIP offer expects, decrypted like the foreground path; null for a manifest offer. */
    static String offeredZipChecksum(final JSONArray manifest, final String checksum, final String sessionKey, final String publicKey) {
        if (manifest != null) {
            return null;
        }
        if (checksum == null || checksum.isEmpty() || !CryptoCipher.isValidSessionKey(sessionKey)) {
            return checksum;
        }
        try {
            return CryptoCipher.decryptChecksum(checksum, publicKey);
        } catch (final Exception e) {
            return "";
        }
    }

    static JSONArray manifestOf(final Map<String, Object> latest) {
        final Object manifest = latest.get("manifest");
        if (manifest instanceof JSONArray) {
            return (JSONArray) manifest;
        }
        if (manifest instanceof String) {
            try {
                return new JSONArray((String) manifest);
            } catch (final JSONException e) {
                return null;
            }
        }
        return null;
    }

    static boolean nativeBuildChanged(final SharedPreferences prefs, final String versionCode) {
        String previous = prefs.getString("LatestNativeBuildVersion", "");
        if (previous == null || previous.isEmpty()) {
            previous = prefs.getString("LatestVersionNative", "");
        }
        return previous != null && !previous.isEmpty() && !previous.equals(versionCode);
    }

    static PackageInfo getPackageInfo(final Context context) throws PackageManager.NameNotFoundException {
        final PackageManager packageManager = context.getPackageManager();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return packageManager.getPackageInfo(context.getPackageName(), PackageManager.PackageInfoFlags.of(0));
        }
        return packageManager.getPackageInfo(context.getPackageName(), 0);
    }

    /**
     * Reuses a bundle already downloaded for {@code version}: queues it, and installs it when no UI runs, after
     * the same builtinMinimum gate a fresh download goes through. Returns null when there is nothing to reuse.
     */
    static String reuseDownloadedBundle(
        final CapgoUpdater updater,
        final BundleInfo existing,
        final String version,
        final boolean setNext,
        final Logger logger
    ) {
        if (existing == null || !existing.isDownloaded() || BundleStatus.DOWNLOADING == existing.getStatus()) {
            return null;
        }
        if (builtinMinimumBlocksExistingBundle(updater, version, logger)) {
            if (CapacitorUpdaterPlugin.isInstanceLoaded()) {
                updater.handOverPendingStats();
            }
            return "skipped";
        }
        if (!updater.canSet(existing)) {
            return null;
        }
        if (setNext && updater.setNextBundle(existing.getId())) {
            return applyIfNoUi(updater, existing, logger) ? "installed" : "queued";
        }
        return "downloaded";
    }

    /** Mirrors the identity, URL and builtinMinimum setup of CapacitorUpdaterPlugin#load. */
    private static void configure(
        final CapgoUpdater updater,
        final Context context,
        final PluginConfig config,
        final SharedPreferences prefs,
        final PackageInfo packageInfo,
        final String versionCode,
        final Logger headlessLogger
    ) {
        updater.appContext = context;
        updater.prefs = prefs;
        updater.editor = prefs.edit();
        updater.documentsDir = context.getFilesDir();
        updater.noBackupDir = context.getNoBackupFilesDir();
        // Shares the plugin's pending-stats file: load it first so a flush does not overwrite it.
        updater.restorePendingStats();
        updater.CAP_SERVER_PATH = WebView.CAP_SERVER_PATH;
        updater.pluginVersion = CapacitorUpdaterPlugin.PLUGIN_VERSION;
        updater.versionBuild = config.getString("version", packageInfo.versionName);
        updater.versionCode = versionCode;
        updater.versionOs = Build.VERSION.RELEASE;

        String appId = InternalUtils.getPackageName(context.getPackageManager(), context.getPackageName());
        appId = InternalUtils.getRootConfigString(context, "appId", appId);
        updater.appId = config.getString("appId", appId);
        updater.setPublicKey(config.getString("publicKey", ""));
        // Same default as CapacitorUpdaterPlugin#load: on unless the app opts out or is a preview container.
        updater.builtinMinimum = CapacitorUpdaterPlugin.builtinMinimumFromConfig(config, config.getBoolean("allowPreview", false));

        updater.httpsOnly = config.getBoolean("httpsOnly", true);
        synchronized (CapacitorUpdaterPlugin.INSTANCE_LOADED_LOCK) {
            if (!CapacitorUpdaterPlugin.instanceLoaded) {
                DownloadService.setAllowHttpsToHttpRedirect(config.getBoolean("allowHttpsToHttpRedirect", false));
                Http3.setEnabled(config.getBoolean("http3", true));
                DownloadService.setHttpsOnly(updater.httpsOnly);
            }
        }
        DownloadService.setLoggerIfAbsent(headlessLogger);
        DownloadWorkerManager.setLoggerIfAbsent(headlessLogger);
        CryptoCipher.setLoggerIfAbsent(headlessLogger);

        final boolean persistModifyUrl = config.getBoolean("persistModifyUrl", false);
        updater.statsUrl = config.getString("statsUrl", CapacitorUpdaterPlugin.statsUrlDefault);
        updater.channelUrl = config.getString("channelUrl", CapacitorUpdaterPlugin.channelUrlDefault);
        if (persistModifyUrl) {
            updater.statsUrl = prefs.getString(CapacitorUpdaterPlugin.STATS_URL_PREF_KEY, updater.statsUrl);
            updater.channelUrl = prefs.getString(CapacitorUpdaterPlugin.CHANNEL_URL_PREF_KEY, updater.channelUrl);
        }

        final String storedDefaultChannel = prefs.getString(CapacitorUpdaterPlugin.DEFAULT_CHANNEL_PREF_KEY, "");
        updater.defaultChannel =
            storedDefaultChannel != null && !storedDefaultChannel.isEmpty() ? storedDefaultChannel : config.getString("defaultChannel", "");

        if (config.getBoolean("persistCustomId", true)) {
            final String storedCustomId = prefs.getString(CapacitorUpdaterPlugin.CUSTOM_ID_PREF_KEY, "");
            if (storedCustomId != null && !storedCustomId.isEmpty()) {
                updater.customId = storedCustomId;
            }
        }
        updater.deviceID = DeviceIdHelper.getOrCreateDeviceId(context, prefs);

        final int responseTimeoutSeconds = config.getInt("responseTimeout", 20);
        final long responseTimeoutMillis = DownloadService.responseTimeoutSeconds(responseTimeoutSeconds) * 1000L;
        updater.timeout = (int) Math.min(Integer.MAX_VALUE, responseTimeoutMillis);
        DownloadService.applyHttpTimeouts(updater.timeout);
        DownloadService.updateUserAgent(updater.appId, updater.pluginVersion, updater.versionOs);
    }
}
