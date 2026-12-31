/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package ee.forgr.capacitor_updater;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.RenderProcessGoneDetail;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import androidx.core.content.pm.PackageInfoCompat;
import com.getcapacitor.Bridge;
import com.getcapacitor.CapConfig;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginConfig;
import com.getcapacitor.PluginHandle;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.PluginResult;
import com.getcapacitor.WebViewListener;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.plugin.WebView;
import com.google.android.gms.tasks.Task;
// Play Store In-App Updates
import com.google.android.play.core.appupdate.AppUpdateInfo;
import com.google.android.play.core.appupdate.AppUpdateManager;
import com.google.android.play.core.appupdate.AppUpdateManagerFactory;
import com.google.android.play.core.appupdate.AppUpdateOptions;
import com.google.android.play.core.install.InstallState;
import com.google.android.play.core.install.InstallStateUpdatedListener;
import com.google.android.play.core.install.model.AppUpdateType;
import com.google.android.play.core.install.model.InstallStatus;
import com.google.android.play.core.install.model.UpdateAvailability;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TimeZone;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

@CapacitorPlugin(name = "CapacitorUpdater")
public class CapacitorUpdaterPlugin extends Plugin {

    static final String SHAKE_MENU_EXCLUDED =
        "Shake menu gestures were excluded at cap sync. Set keepShakeMenu: true or stripShakeMenu: false in plugins.CapacitorUpdater " +
        "and run cap sync again. Enabling shakeMenu, allowShakeChannelSelector or allowPreview also keeps the code.";
    static final String SHAKE_MENU_GESTURE_SHAKE = "shake";
    static final String SHAKE_MENU_GESTURE_THREE_FINGER_PINCH = "threeFingerPinch";

    private static final String AUTO_UPDATE_MODE_OFF = "off";
    private static final String AUTO_UPDATE_MODE_BACKGROUND = "atBackground";
    private static final String AUTO_UPDATE_MODE_INSTALL = "atInstall";
    private static final String AUTO_UPDATE_MODE_LAUNCH = "onLaunch";
    private static final String AUTO_UPDATE_MODE_ALWAYS = "always";
    private static final String AUTO_UPDATE_MODE_ONLY_DOWNLOAD = "onlyDownload";

    // Stats action for a failed update check (offline, timeout, unreadable response, 429 block).
    // Nothing was downloaded, so it is reported apart from download_fail.
    static final String UPDATE_CHECK_ERROR_ACTION = "update_check_error";

    // Single listener that receives every plugin event as { type, data }.
    static final String UPDATER_EVENT = "updaterEvent";
    // Config key removed in 9.0.0. Still read once at load to warn apps that kept it.
    static final String REMOVED_DIRECT_UPDATE_CONFIG_KEY = "directUpdate";
    static final String REMOVED_DIRECT_UPDATE_CONFIG_MESSAGE =
        "The directUpdate config option was removed in 9.0.0 and is ignored. Use autoUpdate: \"atInstall\", \"onLaunch\" or \"always\" instead.";

    private Logger logger;

    static final String updateUrlDefault = "https://plugin.capgo.app/updates";
    static final String statsUrlDefault = "https://plugin.capgo.app/stats";
    static final String channelUrlDefault = "https://plugin.capgo.app/channel_self";
    private static final String KEEP_URL_FLAG_KEY = "__capgo_keep_url_path_after_reload";
    static final String CUSTOM_ID_PREF_KEY = "CapacitorUpdater.customId";
    static final String UPDATE_URL_PREF_KEY = "CapacitorUpdater.updateUrl";
    static final String STATS_URL_PREF_KEY = "CapacitorUpdater.statsUrl";
    static final String CHANNEL_URL_PREF_KEY = "CapacitorUpdater.channelUrl";
    static final String DEFAULT_CHANNEL_PREF_KEY = "CapacitorUpdater.defaultChannel";
    static final String DEFAULT_CHANNEL_FROM_SET_CHANNEL_PREF_KEY = "CapacitorUpdater.defaultChannelFromSetChannel";
    static final String PREVIEW_SESSION_PREF_KEY = "CapacitorUpdater.previewSession";
    private static final String DEFAULT_CHANNEL_INSTALL_MARKER_PREF_KEY = "CapacitorUpdater.defaultChannelInstallMarkerCreated";
    private static final String DEFAULT_CHANNEL_INSTALL_MARKER_FILE = "CapacitorUpdater.defaultChannelInstallMarker";
    private static final String PREVIEW_PREVIOUS_SHAKE_MENU_PREF_KEY = "CapacitorUpdater.previewPreviousShakeMenu";
    private static final String PREVIEW_PREVIOUS_SHAKE_CHANNEL_SELECTOR_PREF_KEY = "CapacitorUpdater.previewPreviousShakeChannelSelector";
    private static final String PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY = CapgoUpdater.PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY;
    private static final String PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY = CapgoUpdater.PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY;
    private static final String PREVIEW_PREVIOUS_APP_ID_PREF_KEY = "CapacitorUpdater.previewPreviousAppId";
    private static final String PREVIEW_PREVIOUS_DEFAULT_CHANNEL_PREF_KEY = "CapacitorUpdater.previewPreviousDefaultChannel";
    private static final String PREVIEW_PREVIOUS_DEFAULT_CHANNEL_WAS_SET_PREF_KEY = "CapacitorUpdater.previewPreviousDefaultChannelWasSet";
    private static final String PREVIEW_APP_ID_PREF_KEY = "CapacitorUpdater.previewAppId";
    private static final String PREVIEW_PAYLOAD_URL_PREF_KEY = "CapacitorUpdater.previewPayloadUrl";
    private static final String PREVIEW_NAME_PREF_KEY = "CapacitorUpdater.previewName";
    private static final String PREVIEW_SOURCE_PREF_KEY = "CapacitorUpdater.previewSource";
    private static final String PREVIEW_SESSIONS_PREF_KEY = "CapacitorUpdater.previewSessions";
    private static final String PREVIEW_SESSION_ALERT_PENDING_PREF_KEY = "CapacitorUpdater.previewSessionAlertPending";
    private static final String LAST_FAILED_BUNDLE_PREF_KEY = "CapacitorUpdater.lastFailedBundle";
    private static final String LAST_REPORTED_APP_EXIT_TIMESTAMP_PREF_KEY = "CapacitorUpdater.lastReportedAppExitTimestamp";
    private static final String LAST_WEBVIEW_RENDER_PROCESS_GONE_PREF_KEY = "CapacitorUpdater.lastWebViewRenderProcessGone";
    private static final String LAST_VERSION_OS_PREF_KEY = "CapacitorUpdater.lastVersionOs";
    private static final String LAST_VERSION_BUILD_PREF_KEY = "CapacitorUpdater.lastVersionBuild";
    private static final String LAST_VERSION_CODE_PREF_KEY = "CapacitorUpdater.lastVersionCode";
    private static final String OS_VERSION_CHANGED_ACTION = "os_version_changed";
    private static final String NATIVE_APP_VERSION_CHANGED_ACTION = "native_app_version_changed";
    private static final String SPLASH_SCREEN_PLUGIN_ID = "SplashScreen";
    private static final int SPLASH_SCREEN_RETRY_DELAY_MS = 100;
    private static final int SPLASH_SCREEN_MAX_RETRIES = 20;
    private static final long PREVIEW_TRANSITION_LOADER_TIMEOUT_MS = 60000L;
    private static final int MAX_PREVIEW_PAYLOAD_BYTES = 2 * 1024 * 1024;
    private static final long CLEANUP_WAIT_TIMEOUT_SECONDS = 60L;
    static final int APPLICATION_EXIT_REASON_UNKNOWN = 0;
    static final int APPLICATION_EXIT_REASON_EXIT_SELF = 1;
    static final int APPLICATION_EXIT_REASON_SIGNALED = 2;
    static final int APPLICATION_EXIT_REASON_LOW_MEMORY = 3;
    static final int APPLICATION_EXIT_REASON_CRASH = 4;
    static final int APPLICATION_EXIT_REASON_CRASH_NATIVE = 5;
    static final int APPLICATION_EXIT_REASON_ANR = 6;
    static final int APPLICATION_EXIT_REASON_INITIALIZATION_FAILURE = 7;
    static final int APPLICATION_EXIT_REASON_PERMISSION_CHANGE = 8;
    static final int APPLICATION_EXIT_REASON_EXCESSIVE_RESOURCE_USAGE = 9;
    static final int APPLICATION_EXIT_REASON_USER_REQUESTED = 10;
    static final int APPLICATION_EXIT_REASON_DEPENDENCY_DIED = 12;

    // The release bump (capacitor-plugin-standard-version) rewrites only a private final String field named
    // pluginVersion that holds a string literal, so the version lives in that form below. PLUGIN_VERSION
    // exposes it to code that runs without a plugin instance.
    private static final class VersionHolder {

        private final String pluginVersion = "9.1.9";
    }

    static final String PLUGIN_VERSION = new VersionHolder().pluginVersion;
    // Set while a plugin instance (with its bridge) runs in this process. The headless update
    // check then leaves installing to that instance instead of swapping bundles under it.
    static final Object INSTANCE_LOADED_LOCK = new Object();
    static volatile boolean instanceLoaded = false;

    private static WeakReference<CapacitorUpdaterPlugin> loadedPlugin = new WeakReference<>(null);

    static void registerLoadedPlugin(CapacitorUpdaterPlugin plugin) {
        synchronized (INSTANCE_LOADED_LOCK) {
            // Recovery consults this same lock. Publish the bridge only after its transport is ready.
            if (plugin != null) {
                PluginConfig config = plugin.getConfig();
                DownloadService.setHttpsOnly(config.getBoolean("httpsOnly", true));
                DownloadService.setAllowHttpsToHttpRedirect(config.getBoolean("allowHttpsToHttpRedirect", false));
                Http3.setEnabled(config.getBoolean("http3", true));
            }
            loadedPlugin = new WeakReference<>(plugin);
            instanceLoaded = plugin != null;
        }
    }

    static CapacitorUpdaterPlugin currentPlugin() {
        synchronized (INSTANCE_LOADED_LOCK) {
            CapacitorUpdaterPlugin plugin = loadedPlugin.get();
            return instanceLoaded && plugin != null && !plugin.destroyed ? plugin : null;
        }
    }

    static boolean isInstanceLoaded() {
        synchronized (INSTANCE_LOADED_LOCK) {
            return instanceLoaded;
        }
    }

    private final String pluginVersion = PLUGIN_VERSION;
    private static final String DELAY_CONDITION_PREFERENCES = "";

    private SharedPreferences.Editor editor;
    private SharedPreferences prefs;
    private final Object previewSessionsLock = new Object();
    protected CapgoUpdater implementation;
    volatile java.util.concurrent.CompletableFuture<Boolean> statsDestinationReady;
    private Boolean persistCustomId = true;
    private Boolean persistModifyUrl = false;
    private Boolean persistDefaultChannelOnReinstall = true;

    private Integer appReadyTimeout = 10000;
    private Integer periodCheckDelay = 0;
    private Boolean autoDeleteFailed = true;
    private Boolean autoDeletePrevious = true;
    private Boolean autoUpdate = false;
    private String autoUpdateMode = AUTO_UPDATE_MODE_OFF;
    private volatile String updateUrl = "";
    private Version currentVersionNative;
    private String currentBuildVersion;
    private Thread backgroundTask;
    private Boolean taskRunning = false;
    private Boolean keepUrlPathAfterReload = false;
    private Boolean autoSplashscreen = false;
    private Boolean autoSplashscreenLoader = false;
    private Integer autoSplashscreenTimeout = 10000;
    private volatile Boolean autoSplashscreenTimedOut = false;
    private int splashscreenInvocationToken = 0;
    private String directUpdateMode = "false";
    private Boolean wasRecentlyInstalledOrUpdated = false;
    private volatile boolean onLaunchDirectUpdateUsed = false;
    volatile Boolean shakeMenuEnabled = false;
    volatile Boolean shakeChannelSelectorEnabled = false;
    volatile String shakeMenuGesture = SHAKE_MENU_GESTURE_SHAKE;
    volatile Boolean previewSessionEnabled = false;
    private Boolean previewSessionAlertPending = false;
    private volatile Boolean isLeavingPreviewForIncomingLink = false;
    private Boolean allowManualBundleError = false;
    private Boolean allowPreview = false;
    Boolean allowSetDefaultChannel = true;
    static final ThreadLocal<Boolean> reloadFailedDueToAppReadyTimeout = ThreadLocal.withInitial(() -> false);

    String getUpdateUrl() {
        return this.updateUrl;
    }

    private boolean isPreviewSessionStateActive() {
        return (
            Boolean.TRUE.equals(this.previewSessionEnabled) ||
            Boolean.TRUE.equals(this.isLeavingPreviewForIncomingLink) ||
            (this.implementation != null && this.implementation.previewSession)
        );
    }

    private boolean shouldBlockAutoUpdateForPreviewSession() {
        if (!this.isPreviewSessionStateActive()) {
            return false;
        }

        logger.info("Preview session is active. Skipping normal auto-update work.");
        return true;
    }

    private void clearIncomingPreviewTransition() {
        this.isLeavingPreviewForIncomingLink = false;
        if (!Boolean.TRUE.equals(this.previewSessionEnabled) && this.implementation != null) {
            this.implementation.previewSession = false;
        }
    }

    // Used for activity-based foreground/background detection on Android < 14
    private Boolean isPreviousMainActivity = true;

    private volatile Thread backgroundDownloadTask;
    // Guarded by this. Check readiness and accepted update work have separate owners.
    private CapgoUpdater.BackgroundDownloadContext backgroundDownloadContext;
    private CapgoUpdater.BackgroundDownloadContext backgroundUpdateContext;
    private long backgroundCheckSequence;
    private long acceptedBackgroundCheckSequence;
    private BackgroundReadyState backgroundReadyState = new BackgroundReadyState(-1);

    private static final class BackgroundReadyState {

        boolean claimed;
        int pendingCompletions;
        int waitPhase;
        boolean pageReplaced;

        BackgroundReadyState(final int waitPhase) {
            this.waitPhase = waitPhase;
        }
    }

    private static final class ReloadReadyWait {

        final int phase;
        final StagedTransition stagedTransition;
        final CountDownLatch sideEffectsDone = new CountDownLatch(1);
        volatile int expectedGeneration = -1;
        volatile boolean notified;
        volatile boolean hasSideEffects;
        volatile boolean retired;
        volatile boolean retiredByDifferentStage;

        ReloadReadyWait(final int phase, final StagedTransition stagedTransition) {
            this.phase = phase;
            this.stagedTransition = stagedTransition;
        }
    }

    private static final class BackgroundReloadOwner {

        final int phase;
        final long clearEpoch;
        final StagedTransition stagedTransition;
        boolean active = true;

        BackgroundReloadOwner(final int phase, final long clearEpoch, final StagedTransition stagedTransition) {
            this.phase = phase;
            this.clearEpoch = clearEpoch;
            this.stagedTransition = stagedTransition;
        }
    }

    // A phase can advance because it was retired, without its page ever reporting ready.
    private final Map<Integer, ReloadReadyWait> reloadReadyWaits = new HashMap<>();
    private BackgroundReloadOwner activeBackgroundReloadOwner;
    // The readiness phase the last accepted notifyAppReady released, and the bundle that page showed
    // (guarded by this). A completion released by that phase names that bundle, not a later selection.
    private int acknowledgedReadyPhase = -1;
    private BundleInfo acknowledgedReadyBundle = null;
    private final ThreadLocal<Boolean> reloadSupersededByPageReplacement = ThreadLocal.withInitial(() -> false);
    private final ThreadLocal<Boolean> reloadRetiredByDifferentStage = ThreadLocal.withInitial(() -> false);
    private final ThreadLocal<StagedTransition> pendingReloadStagedTransition = new ThreadLocal<>();
    private final ThreadLocal<Long> pendingReloadExpectedStagingSequence = new ThreadLocal<>();
    private final ThreadLocal<ReloadReadyWait> pendingReloadReadyWait = new ThreadLocal<>();
    private final ThreadLocal<Long> pendingReloadWaitClearEpoch = new ThreadLocal<>();
    private final ThreadLocal<Integer> lastReloadReadyGeneration = new ThreadLocal<>();
    private final ThreadLocal<Boolean> lastDispatchSkippedSuperseded = ThreadLocal.withInitial(() -> false);
    private final ThreadLocal<Long> lastAttemptedDispatchGeneration = ThreadLocal.withInitial(() -> -1L);
    private final ThreadLocal<Long> lastNavigatedSequenceByThread = ThreadLocal.withInitial(() -> -1L);
    private final ThreadLocal<Integer> lastNavigatedGenerationByThread = ThreadLocal.withInitial(() -> -1);
    private long lastNavigatedStagingSequence = -1L;
    private long lastNavigatedDispatchGeneration = -1L;
    private long pendingRecoveryReadinessCheckSequence = -1L;
    private long pendingRecoveryReadinessDispatchGeneration = -1L;
    // A reload number taken with this thread's readiness phase, for its next applyCurrentBundleToBridge (0: none).
    private final ThreadLocal<Long> armedReloadNumber = ThreadLocal.withInitial(() -> 0L);
    private volatile Thread appReadyCheck;
    // Between appMovedToBackground and appMovedToForeground. Android freezes backgrounded apps, so the
    // page cannot call notifyAppReady until the next foreground, which arms a fresh rollback check.
    private volatile boolean appInBackground = false;
    private volatile boolean activityPaused;
    private final Object automaticInstallLock = new Object();
    private boolean automaticInstallInProgress = false;
    private int automaticInstallPageGeneration = -1;
    private boolean watchdogRollbackInProgress = false;
    // When true, sendReadyToJs should wait for notifyAppReady before hiding splash.
    private volatile boolean pendingNotifyAppReadyWait = false;
    // Armed before staging or reload. The next document stamps this generation into notifyAppReady.
    private final Object readyGuardLock = new Object();
    private volatile int readyGeneration = 0;
    // The highest readiness generation ever handed to a document. Restoring an older page's guard
    // rewinds readyGeneration, never this, so a generation another document received is not reused
    // (its late notifyAppReady would otherwise match a newer page's guard).
    private int lastIssuedReadyGeneration = 0;
    // Counts preview selections, so a preview exit carried by a newer load knows no preview was chosen meanwhile.
    private final AtomicLong previewSelections = new AtomicLong();
    // Orders a preview selection against a preview exit's check-and-finalize (see finishPreviewExit).
    // Lock hierarchy: always acquire previewSelectionLock BEFORE the plugin monitor (`this` / stageTrackedTransition).
    private final Object previewSelectionLock = new Object();
    // Guarded by previewSelectionLock: ensures overlapping preview exits finalize a given preview session at most once,
    // while startPreviewSession() advances previewSessionGeneration so a new session can exit cleanly even without a
    // new bundle selection (and without perturbing previewSelections).
    private final AtomicLong previewSessionGeneration = new AtomicLong();
    private long lastFinalizedPreviewSelectionToken = -1L;
    private long lastFinalizedPreviewSessionGeneration = -1L;
    // The newest reload whose dispatch failed before loadUrl (guarded by readyGuardLock): its page never
    // loads, so a failed stage that would restore its guard gives readiness to the live page instead.
    private long lastUndispatchedReload = 0L;
    private volatile boolean readyGuardArmed = false;
    // Advances only on actual reload arms, successful staging, or rollback (never on a failed stage attempt).
    private long dispatchGeneration = 0L;
    private long highestDispatchGenerationReload = 0L;
    private volatile String lastHostedBundlePath = null;
    // The reload whose arm set readyGeneration (READY_GUARD_NOT_A_RELOAD for other arms, 0 once restored to
    // the live page). A loading reload takes readiness back from an older reload that armed after it.
    private long readyGuardReloadOwner = 0L;
    // The generation of the newest reload that began loading (see markReloadLoading), and whether its
    // page's stamp armed the guard (null until its dispatch knows).
    private int newestLoadingGeneration = Integer.MIN_VALUE;
    private Boolean newestLoadingGuardArmed = null;
    private static final long READY_GUARD_NOT_A_RELOAD = Long.MAX_VALUE;
    // The generation of a reload that was superseded before it armed: it arms nothing.
    private static final int NO_READY_GENERATION = Integer.MIN_VALUE;
    // The document actually dispatched to the WebView, not a bundle staged for a future load.
    private ReadyPageState liveReadyPage;
    // Guarded by readyGuardLock: committed together with newestNavigatedReload after loadUrl succeeds.
    private ReadyPageState pendingNavigationLivePage;
    // Guarded by readyGuardLock: the live page when notifyAppReady last accepted a report, so a preview
    // exit that finalizes afterwards knows that page already reported ready.
    private ReadyPageState readyReportedPage;

    private static final class ReadyPageState {

        final String bundlePath;
        final int generation;
        boolean guardArmed;
        boolean awaitingPageStart;
        boolean pageStartDisarmScheduled;
        final StagedTransition stageOwner;

        ReadyPageState(final String bundlePath, final int generation, final boolean guardArmed) {
            this(bundlePath, generation, guardArmed, false, null);
        }

        ReadyPageState(
            final String bundlePath,
            final int generation,
            final boolean guardArmed,
            final boolean awaitingPageStart,
            final StagedTransition stageOwner
        ) {
            this.bundlePath = bundlePath;
            this.generation = generation;
            this.guardArmed = guardArmed;
            this.awaitingPageStart = awaitingPageStart;
            this.stageOwner = stageOwner;
        }
    }

    private volatile int pendingNotifyAppReadyPhase = -1;
    private long pendingNotifyAppReadyClearEpoch = 0L;
    private volatile long downloadStartTimeMs = 0;
    private static final long DOWNLOAD_TIMEOUT_MS = 600000; // 10 minute timeout

    private final Phaser semaphoreReady = new Phaser(0) {
        @Override
        protected boolean onAdvance(final int phase, final int registeredParties) {
            return false;
        }
    };

    // Lock to ensure cleanup completes before downloads start
    private final Object cleanupLock = new Object();
    private volatile CountDownLatch cleanupLatch = new CountDownLatch(0);
    private volatile boolean cleanupComplete = false;
    private volatile Thread cleanupThread = null;
    private volatile boolean defaultChannelCleanupMustRetry = false;

    private int lastNotifiedStatPercent = 0;
    private String lastNotifiedStatBundleId = null;
    private final Object downloadStatLock = new Object();

    private DelayUpdateUtils delayUpdateUtils;

    private ShakeMenuController shakeMenu;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final long launchStartedAtMs = System.currentTimeMillis();
    private volatile long webViewPageStartedAtMs = 0;
    private volatile boolean launchStartReported = false;
    private volatile boolean launchReadyReported = false;
    private volatile boolean launchTimeoutReported = false;
    private final Object launchReportLock = new Object();
    private FrameLayout splashscreenLoaderOverlay;
    private final Object splashscreenTimeoutLock = new Object();
    private SplashscreenTimeout splashscreenTimeoutRunnable;
    // Unlike the foreground flag, this keeps expired work invalid after a background reset.
    private long splashscreenTimeoutGeneration = 0;
    private boolean launchSplashAttemptActive = false;
    private boolean launchSplashInstallStarted = false;
    private long launchSplashDeadlineMs = 0L;

    private static final class StagedTransition {

        final long token;
        volatile long activeSequence;
        final CapgoUpdater.ResetState previousState;
        final String clearedNextBundleId;
        final Runnable customRestoreState;
        final boolean rollbackOnReadinessTimeout;
        final boolean requirePageStartWithoutStatsListener;
        volatile boolean failed = false;
        boolean committed = false;
        volatile boolean rollbackPendingOnNextFailure = false;
        int pendingRollbackDispatchedGeneration = -1;
        volatile boolean dispatched = false;
        volatile int dispatchedGeneration = -1;
        volatile int lastUserDispatchedGeneration = -1;
        volatile boolean dispatchedByRecovery = false;
        volatile boolean navigationCommitted = false;
        Runnable onCommitStateLocked;
        Runnable onCommitSideEffects;
        Runnable onRollback;
        boolean commitActionExecuted = false;
        boolean rollbackActionExecuted = false;
        boolean deferredCommitOnRegainOwnership = false;
        boolean committedViaRollbackRecovery = false;
        StagedTransition previous;

        StagedTransition(
            final long token,
            final CapgoUpdater.ResetState previousState,
            final String clearedNextBundleId,
            final StagedTransition previous
        ) {
            this(token, previousState, clearedNextBundleId, null, false, true, previous);
        }

        StagedTransition(
            final long token,
            final CapgoUpdater.ResetState previousState,
            final String clearedNextBundleId,
            final Runnable customRestoreState,
            final boolean rollbackOnReadinessTimeout,
            final boolean requirePageStartWithoutStatsListener,
            final StagedTransition previous
        ) {
            this.token = token;
            this.activeSequence = token;
            this.previousState = previousState;
            this.clearedNextBundleId = clearedNextBundleId;
            this.customRestoreState = customRestoreState;
            this.rollbackOnReadinessTimeout = rollbackOnReadinessTimeout;
            this.requirePageStartWithoutStatsListener = requirePageStartWithoutStatsListener;
            this.previous = previous;
        }
    }

    private final Object previewFallbackLock = new Object();
    private int activePreviewFallbackEntries = 0;
    private PreviewFallbackSnapshot pendingPreviewFallbackSnapshot;
    private int activeStagedPreviewNextEntries = 0;
    private boolean hasPendingStagedPreviewNextBundle = false;
    private String pendingStagedPreviewNextBundleId;
    // Serializes staging/rollback sequence advances with UI-thread host/load dispatch.
    private final Object bundleDispatchLock = new Object();
    private volatile long bundleStagingSequence = 0L;
    private int inFlightDispatchesForSequence = 0;
    private final ThreadLocal<Long> pendingRecoveryStagingSequence = new ThreadLocal<>();
    private volatile StagedTransition activeStagedTransition;
    private volatile boolean destroyed = false;
    private volatile FrameLayout previewTransitionLoaderOverlay;
    private volatile Runnable previewTransitionLoaderTimeoutRunnable;
    private volatile boolean previewTransitionLoaderRequested = false;
    private WebViewListener webViewStatsListener;
    private WebViewListener webViewRenderProcessGoneListener;
    private WebViewListener pageTransitionListener;
    private Object readyGenerationScriptHandler;
    private volatile Object webViewStatsScriptHandler;
    private volatile java.lang.ref.WeakReference<android.webkit.WebView> webViewStatsScriptWebView;
    private volatile Set<String> webViewStatsScriptAllowedOrigins;
    private Timer periodicCheckTimer;
    private final PageTransitionEventGate<HeldPluginEvent> pageTransitionEvents = new PageTransitionEventGate<>();
    // Matches the reload dispatch wait. Only reached when the next page never starts.
    private static final long PAGE_TRANSITION_PLUGIN_THREAD_HOLD_MS = 10000;
    // Hold timeout of each reload; tests shorten it.
    long pageTransitionHoldMs = PAGE_TRANSITION_PLUGIN_THREAD_HOLD_MS;
    // How often a posted reload dispatch checks again while an earlier load is still on its way.
    private static final long PAGE_TRANSITION_DISPATCH_RETRY_MS = 16;
    // How long a reload waits for its dispatch to run. Time spent behind an earlier load that is
    // still on its way does not count, up to RELOAD_DISPATCH_MAX_BUDGETS budgets in all.
    long reloadDispatchTimeoutMs = 10_000L;
    // Each applyCurrentBundleToBridge call takes the next number; the highest one whose dispatch began
    // loading is kept, so an older dispatch that runs after it knows it was superseded.
    private final AtomicLong reloadSequence = new AtomicLong();
    private final AtomicLong newestLoadingReload = new AtomicLong();
    // The highest reload whose dispatch reached loadUrl. A reload that began loading (newestLoadingReload)
    // can still fail before loadUrl: only one that navigated supersedes an older reload.
    private final AtomicLong newestNavigatedReload = new AtomicLong();
    // The highest reload whose dispatch finished, navigated or not (guarded by dispatchOutcomeLock).
    private long newestSettledReload = 0L;
    private final Object dispatchOutcomeLock = new Object();
    // Whether the last reload run on this thread was superseded by a newer one (cleared when each reload
    // starts). Each call runs and waits on its own thread, so this is per request: callers read it right
    // after a reload and skip the install work and events of one that loaded nothing.
    private final ThreadLocal<Boolean> lastReloadSuperseded = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final int RELOAD_DISPATCH_MAX_BUDGETS = PageTransitionEventGate.PENDING_MAX_TIMEOUTS;
    private static final long RELOAD_DISPATCH_POLL_MS = 100;
    // Name of Capacitor's plugin HandlerThread (Bridge). A reload started on it cannot wait for its own barrier.
    private static final String CAPACITOR_PLUGIN_THREAD_NAME = "CapacitorPlugins";
    private volatile boolean pageTransitionListenerInstalled = false;
    // Set by load() when it posts the listener install. Every main thread task posted after that
    // runs after the install, so a reload dispatch, which installs it too, never loads unwatched.
    private volatile boolean pageTransitionListenerPosted = false;

    private static final class HeldPluginEvent {

        final String eventName;
        final JSObject data;
        final boolean retainUntilConsumed;

        HeldPluginEvent(final String eventName, final JSObject data, final boolean retainUntilConsumed) {
            this.eventName = eventName;
            this.data = data;
            this.retainUntilConsumed = retainUntilConsumed;
        }
    }

    private static final class FireAndForgetPluginCall extends PluginCall {

        FireAndForgetPluginCall(final String methodName, final JSObject data) {
            super(null, SPLASH_SCREEN_PLUGIN_ID, PluginCall.CALLBACK_ID_DANGLING, methodName, data);
        }

        @Override
        public void successCallback(final PluginResult successResult) {}

        @Override
        public void resolve(final JSObject data) {}

        @Override
        public void resolve() {}

        @Override
        public void errorCallback(final String msg) {}

        @Override
        public void reject(final String msg, final String code, final Exception ex, final JSObject data) {}
    }

    // App lifecycle observer using ProcessLifecycleOwner for reliable foreground/background detection
    private AppLifecycleObserver appLifecycleObserver;

    private boolean isProcessLifecycleObserverActive() {
        return this.appLifecycleObserver != null && this.appLifecycleObserver.isRegistered();
    }

    // Play Store In-App Updates
    private final Object appUpdateFlowLock = new Object();
    private AppUpdateManager appUpdateManager;
    private PluginCall pendingAppUpdateCall;
    private volatile AppUpdateInfo cachedAppUpdateInfo;
    static final int APP_UPDATE_REQUEST_CODE = 9001;
    private InstallStateUpdatedListener installStateUpdatedListener;
    private NativeUpdatePrompt nativeUpdatePrompt;

    SharedPreferences.Editor editPrefs() {
        if (this.prefs != null) {
            final SharedPreferences.Editor freshEditor = this.prefs.edit();
            if (freshEditor != null) {
                return freshEditor;
            }
        }
        return this.editor;
    }

    static String trimmedOrNull(final String value) {
        return value == null ? null : value.trim();
    }

    static String trimmedOrEmpty(final String value) {
        return value == null ? "" : value.trim();
    }

    private Context safeGetContext() {
        try {
            return this.getContext();
        } catch (final NullPointerException e) {
            return null;
        }
    }

    private CapConfig resolveCapConfig() {
        if (this.bridge != null) {
            final CapConfig config = this.bridge.getConfig();
            if (config != null) {
                return config;
            }
        }
        final Context context = this.safeGetContext();
        return context != null ? CapConfig.loadDefault(context) : null;
    }

    private static final class DocumentStartScriptReflection {

        static final String DOCUMENT_START_SCRIPT_FEATURE;
        static final java.lang.reflect.Method IS_FEATURE_SUPPORTED;
        static final java.lang.reflect.Method ADD_DOCUMENT_START_JAVASCRIPT;
        static final java.lang.reflect.Method SCRIPT_HANDLER_REMOVE;
        static final boolean AVAILABLE;

        static {
            String feature = null;
            java.lang.reflect.Method isFeatureSupported = null;
            java.lang.reflect.Method addDocumentStartJavaScript = null;
            java.lang.reflect.Method scriptHandlerRemove = null;
            boolean available = false;
            try {
                final ClassLoader classLoader = CapacitorUpdaterPlugin.class.getClassLoader();
                final Class<?> webViewFeature = Class.forName("androidx.webkit.WebViewFeature", false, classLoader);
                feature = (String) webViewFeature.getField("DOCUMENT_START_SCRIPT").get(null);
                isFeatureSupported = webViewFeature.getMethod("isFeatureSupported", String.class);
                final Class<?> webViewCompat = Class.forName("androidx.webkit.WebViewCompat", false, classLoader);
                addDocumentStartJavaScript = webViewCompat.getMethod(
                    "addDocumentStartJavaScript",
                    android.webkit.WebView.class,
                    String.class,
                    Set.class
                );
                scriptHandlerRemove = resolveScriptHandlerRemove(classLoader);
                available = feature != null && isFeatureSupported != null && addDocumentStartJavaScript != null;
            } catch (final Exception | LinkageError ignored) {
                // androidx.webkit document-start APIs are optional at runtime.
            }
            DOCUMENT_START_SCRIPT_FEATURE = feature;
            IS_FEATURE_SUPPORTED = isFeatureSupported;
            ADD_DOCUMENT_START_JAVASCRIPT = addDocumentStartJavaScript;
            SCRIPT_HANDLER_REMOVE = scriptHandlerRemove;
            AVAILABLE = available;
        }

        private static java.lang.reflect.Method resolveScriptHandlerRemove(final ClassLoader classLoader) {
            try {
                final Class<?> scriptHandler = Class.forName("androidx.webkit.ScriptHandler", false, classLoader);
                return scriptHandler.getMethod("remove");
            } catch (final Exception | LinkageError ignored) {
                // Fall back to per-handler reflection if ScriptHandler is unavailable.
                return null;
            }
        }
    }

    static boolean isDocumentStartScriptSupported() throws Exception {
        if (!DocumentStartScriptReflection.AVAILABLE) {
            return false;
        }
        final Boolean supported = (Boolean) DocumentStartScriptReflection.IS_FEATURE_SUPPORTED.invoke(
            null,
            DocumentStartScriptReflection.DOCUMENT_START_SCRIPT_FEATURE
        );
        return Boolean.TRUE.equals(supported);
    }

    private Object addDocumentStartJavaScript(
        final android.webkit.WebView webView,
        final String script,
        final String allowedOrigin
    ) throws Exception {
        return DocumentStartScriptReflection.ADD_DOCUMENT_START_JAVASCRIPT.invoke(
            null,
            webView,
            script,
            java.util.Collections.singleton(allowedOrigin)
        );
    }

    private void removeScriptHandler(final Object handler) {
        if (handler == null) {
            return;
        }
        try {
            final java.lang.reflect.Method removeMethod = DocumentStartScriptReflection.SCRIPT_HANDLER_REMOVE;
            if (removeMethod != null && removeMethod.getDeclaringClass().isInstance(handler)) {
                removeMethod.invoke(handler);
            } else {
                handler.getClass().getMethod("remove").invoke(handler);
            }
        } catch (final Exception e) {
            if (logger != null) {
                logger.debug("Unable to remove document-start script handler: " + e.getMessage());
            }
        }
    }

    private PackageInfo getCurrentPackageInfo() throws PackageManager.NameNotFoundException {
        final PackageManager packageManager = this.getContext().getPackageManager();
        final String packageName = this.getContext().getPackageName();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0));
        }
        return packageManager.getPackageInfo(packageName, 0);
    }

    private String getVersionCode(final PackageInfo packageInfo) {
        return Long.toString(PackageInfoCompat.getLongVersionCode(packageInfo));
    }

    /** Emits the breakingAvailable updater event for {@code version}. Empty versions are skipped. */
    private void notifyBreakingEvents(final String version) {
        if (version == null || version.isEmpty()) {
            return;
        }
        final JSObject payload = new JSObject();
        payload.put("version", version);
        CapacitorUpdaterPlugin.this.notifyListeners("breakingAvailable", payload, false);
    }

    private boolean shouldNotifyBreakingEvents(final JSObject response) {
        return NativeUpdatePrompt.isNativeStoreUpdateBlock(response);
    }

    private void notifyBreakingEventsIfNeeded(final JSObject response, final String version) {
        if (shouldNotifyBreakingEvents(response)) {
            notifyBreakingEvents(version);
        }
        if (this.nativeUpdatePrompt != null) {
            this.nativeUpdatePrompt.maybeShowForUpdateBlock(response);
        }
    }

    private void persistLastFailedBundle(BundleInfo bundle) {
        if (this.prefs == null) {
            return;
        }
        final SharedPreferences.Editor localEditor = this.prefs.edit();
        if (bundle == null) {
            localEditor.remove(LAST_FAILED_BUNDLE_PREF_KEY);
        } else {
            final JSONObject json = new JSONObject(bundle.toJSONMap());
            localEditor.putString(LAST_FAILED_BUNDLE_PREF_KEY, json.toString());
        }
        localEditor.apply();
    }

    private BundleInfo readLastFailedBundle() {
        if (this.prefs == null) {
            return null;
        }
        final String raw = this.prefs.getString(LAST_FAILED_BUNDLE_PREF_KEY, null);
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        try {
            return BundleInfo.fromJSON(raw);
        } catch (final JSONException e) {
            logger.error("Failed to parse failed bundle info: " + e.getMessage());
            this.persistLastFailedBundle(null);
            return null;
        }
    }

    private String nowIsoString() {
        final SimpleDateFormat formatter = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US);
        formatter.setTimeZone(TimeZone.getTimeZone("UTC"));
        return formatter.format(new Date());
    }

    private String normalizedPreviewMetadataValue(final String rawValue) {
        if (rawValue == null) {
            return null;
        }

        final String value = rawValue.trim();
        if (value.isEmpty()) {
            return null;
        }

        final String lowercased = value.toLowerCase(java.util.Locale.ROOT);
        if ("undefined".equals(lowercased) || "null".equals(lowercased)) {
            return null;
        }

        return value;
    }

    private JSONObject previewSessionsJson() {
        final String raw = this.prefs == null ? null : this.prefs.getString(PREVIEW_SESSIONS_PREF_KEY, null);
        if (raw == null || raw.trim().isEmpty()) {
            return new JSONObject();
        }
        try {
            return new JSONObject(raw);
        } catch (final JSONException e) {
            logger.warn("Could not parse preview sessions, clearing them: " + e.getMessage());
            final SharedPreferences.Editor localEditor = this.editPrefs();
            if (localEditor != null) {
                localEditor.remove(PREVIEW_SESSIONS_PREF_KEY).apply();
            }
            return new JSONObject();
        }
    }

    private void savePreviewSessionsJson(final JSONObject sessions) {
        final SharedPreferences.Editor localEditor = this.editPrefs();
        if (localEditor != null) {
            localEditor.putString(PREVIEW_SESSIONS_PREF_KEY, sessions.toString()).apply();
        }
    }

    private boolean hasSavedPreviewSessions() {
        synchronized (this.previewSessionsLock) {
            return this.previewSessionsJson().length() > 0;
        }
    }

    private String metadataString(final JSONObject metadata, final String key) {
        return this.normalizedPreviewMetadataValue(metadata.optString(key, null));
    }

    private String currentPreviewMetadataValue(final String key) {
        return this.normalizedPreviewMetadataValue(this.prefs.getString(key, null));
    }

    private Set<String> availableBundleIds() {
        final Set<String> ids = new HashSet<>();
        for (final BundleInfo bundle : this.implementation.list(false)) {
            ids.add(bundle.getId());
        }
        return ids;
    }

    private JSObject previewInfo(
        final String id,
        final JSONObject metadata,
        final Set<String> availableBundleIds,
        final String currentBundleId
    ) throws JSONException {
        final BundleInfo bundle = this.implementation.getBundleInfo(id);
        if (!bundle.isBuiltin() && !availableBundleIds.contains(id)) {
            return null;
        }
        if (bundle.isDeleted() || bundle.isErrorStatus()) {
            return null;
        }

        final String now = this.nowIsoString();
        final JSObject info = new JSObject();
        info.put("id", id);
        info.put("bundle", InternalUtils.mapToJSObject(bundle.toJSONMap()));
        info.put("createdAt", Objects.requireNonNullElse(this.metadataString(metadata, "createdAt"), now));
        info.put("updatedAt", Objects.requireNonNullElse(this.metadataString(metadata, "updatedAt"), now));
        info.put("lastUsedAt", Objects.requireNonNullElse(this.metadataString(metadata, "lastUsedAt"), now));
        info.put("isActive", Boolean.TRUE.equals(this.previewSessionEnabled) && id.equals(currentBundleId));

        for (final String key : new String[] { "name", "source", "appId", "payloadUrl" }) {
            final String value = this.metadataString(metadata, key);
            if (value != null) {
                info.put(key, value);
            }
        }

        return info;
    }

    private JSArray listPreviewInfos(final boolean cleanup) {
        synchronized (this.previewSessionsLock) {
            final JSONObject sessions = this.previewSessionsJson();
            final Set<String> availableBundleIds = this.availableBundleIds();
            final String currentBundleId = this.implementation.getCurrentBundle().getId();
            final JSArray previews = new JSArray();
            final List<String> staleIds = new ArrayList<>();

            final JSONArray names = sessions.names();
            if (names == null) {
                return previews;
            }

            final List<JSObject> sortedPreviews = new ArrayList<>();
            for (int i = 0; i < names.length(); i++) {
                final String id = names.optString(i, "");
                if (id.isEmpty()) {
                    continue;
                }
                final JSONObject metadata = sessions.optJSONObject(id);
                if (metadata == null) {
                    staleIds.add(id);
                    continue;
                }
                try {
                    final JSObject info = this.previewInfo(id, metadata, availableBundleIds, currentBundleId);
                    if (info == null) {
                        staleIds.add(id);
                    } else {
                        sortedPreviews.add(info);
                    }
                } catch (final JSONException e) {
                    logger.warn("Could not read preview metadata for " + id + ": " + e.getMessage());
                    staleIds.add(id);
                }
            }

            sortedPreviews.sort((first, second) -> second.optString("lastUsedAt", "").compareTo(first.optString("lastUsedAt", "")));
            for (final JSObject preview : sortedPreviews) {
                previews.put(preview);
            }

            if (cleanup && !staleIds.isEmpty()) {
                for (final String id : staleIds) {
                    sessions.remove(id);
                }
                this.savePreviewSessionsJson(sessions);
            }

            return previews;
        }
    }

    private JSObject storedPreviewInfo(final String id) {
        synchronized (this.previewSessionsLock) {
            final JSONObject metadata = this.previewSessionsJson().optJSONObject(id);
            if (metadata == null) {
                return null;
            }
            try {
                return this.previewInfo(id, metadata, this.availableBundleIds(), this.implementation.getCurrentBundle().getId());
            } catch (final JSONException e) {
                logger.warn("Could not read preview metadata for " + id + ": " + e.getMessage());
                return null;
            }
        }
    }

    private JSObject recordPreviewBundle(final BundleInfo bundle) {
        return this.recordPreviewBundle(bundle, null);
    }

    /** Why {@link #selectPreviewMarkingIt} did not select a preview. */
    private enum PreviewSelectionFailure {
        FALLBACK,
        SET
    }

    /**
     * Selects preview {@code id} as setPreview and the Shake Menu do: saves the preview fallback if no
     * session is active, switches to the preview, and marks the selection only when the switch succeeded.
     * All under previewSelectionLock, so a preview exit finalizes either before (and its finalization
     * cannot clear the fallback saved here) or after the selection was marked (and keeps its session),
     * and a rejected switch leaves the count unchanged. Returns null on success.
     */
    private PreviewSelectionFailure selectPreviewMarkingIt(final String id) {
        synchronized (this.previewSelectionLock) {
            if (!this.preparePreviewFallbackIfNeeded()) {
                return PreviewSelectionFailure.FALLBACK;
            }
            if (!this.implementation.set(id)) {
                return PreviewSelectionFailure.SET;
            }
            this.previewSelections.incrementAndGet();
            return null;
        }
    }

    // Records preview metadata only. Each path that selects a preview marks it when its switch succeeds,
    // under previewSelectionLock acquired before staging (selectPreviewMarkingIt, set, setPreview,
    // setPreviewFromShakeMenu, handlePreviewUpdate, refreshPreviewSessionFromPayloadUrl).
    private JSObject recordPreviewBundle(final BundleInfo bundle, final String oldId) {
        final String now = this.nowIsoString();
        final String id = bundle.getId();
        synchronized (this.previewSessionsLock) {
            final JSONObject sessions = this.previewSessionsJson();
            JSONObject metadata = sessions.optJSONObject(id);
            final boolean replacingPreview = oldId != null && !oldId.equals(id);

            try {
                if (metadata == null && replacingPreview) {
                    final JSONObject oldMetadata = sessions.optJSONObject(oldId);
                    if (oldMetadata != null) {
                        metadata = new JSONObject(oldMetadata.toString());
                    }
                }
                if (metadata == null) {
                    metadata = new JSONObject();
                }

                if (!metadata.has("createdAt")) {
                    metadata.put("createdAt", now);
                }
                metadata.put("updatedAt", now);
                if (metadata.isNull("lastUsedAt") || this.implementation.getCurrentBundle().getId().equals(id)) {
                    metadata.put("lastUsedAt", now);
                }
                metadata.put("version", bundle.getVersionName());

                if (!replacingPreview) {
                    final String appId = this.currentPreviewMetadataValue(PREVIEW_APP_ID_PREF_KEY);
                    if (appId == null) {
                        metadata.remove("appId");
                    } else {
                        metadata.put("appId", appId);
                    }

                    final String payloadUrl = this.currentPreviewMetadataValue(PREVIEW_PAYLOAD_URL_PREF_KEY);
                    if (payloadUrl == null) {
                        metadata.remove("payloadUrl");
                    } else {
                        metadata.put("payloadUrl", payloadUrl);
                    }
                }

                if (!replacingPreview) {
                    final String name = this.currentPreviewMetadataValue(PREVIEW_NAME_PREF_KEY);
                    if (name == null) {
                        metadata.remove("name");
                    } else {
                        metadata.put("name", name);
                    }

                    final String source = this.currentPreviewMetadataValue(PREVIEW_SOURCE_PREF_KEY);
                    if (source == null) {
                        metadata.remove("source");
                    } else {
                        metadata.put("source", source);
                    }
                }
                if (this.metadataString(metadata, "name") == null) {
                    metadata.put("name", bundle.getVersionName());
                }

                if (oldId != null && !oldId.equals(id)) {
                    sessions.remove(oldId);
                }
                sessions.put(id, metadata);
                this.savePreviewSessionsJson(sessions);

                return this.previewInfo(id, metadata, this.availableBundleIds(), this.implementation.getCurrentBundle().getId());
            } catch (final JSONException e) {
                logger.warn("Could not store preview metadata: " + e.getMessage());
            }
        }

        final JSObject fallback = new JSObject();
        fallback.put("id", id);
        fallback.put("bundle", InternalUtils.mapToJSObject(bundle.toJSONMap()));
        fallback.put("createdAt", now);
        fallback.put("updatedAt", now);
        fallback.put("lastUsedAt", now);
        fallback.put(
            "isActive",
            Boolean.TRUE.equals(this.previewSessionEnabled) && this.implementation.getCurrentBundle().getId().equals(id)
        );
        return fallback;
    }

    private void updateCurrentPreviewSessionMetadataFrom(final JSObject preview, final SharedPreferences.Editor targetEditor) {
        final String appId = this.normalizedPreviewMetadataValue(preview.optString("appId", null));
        if (appId == null) {
            this.restorePreviewPreviousAppId();
            if (targetEditor != null) {
                targetEditor.remove(PREVIEW_APP_ID_PREF_KEY);
            }
        } else {
            this.setActiveAppId(appId);
            if (targetEditor != null) {
                targetEditor.putString(PREVIEW_APP_ID_PREF_KEY, appId);
            }
        }

        if (targetEditor == null) {
            return;
        }

        final String payloadUrl = this.normalizedPreviewMetadataValue(preview.optString("payloadUrl", null));
        if (payloadUrl == null) {
            targetEditor.remove(PREVIEW_PAYLOAD_URL_PREF_KEY);
        } else {
            targetEditor.putString(PREVIEW_PAYLOAD_URL_PREF_KEY, payloadUrl);
        }

        final String name = this.normalizedPreviewMetadataValue(preview.optString("name", null));
        if (name == null) {
            targetEditor.remove(PREVIEW_NAME_PREF_KEY);
        } else {
            targetEditor.putString(PREVIEW_NAME_PREF_KEY, name);
        }

        final String source = this.normalizedPreviewMetadataValue(preview.optString("source", null));
        if (source == null) {
            targetEditor.remove(PREVIEW_SOURCE_PREF_KEY);
        } else {
            targetEditor.putString(PREVIEW_SOURCE_PREF_KEY, source);
        }
    }

    public Thread startNewThread(final Runnable function, Number waitTime) {
        Thread bgTask = new Thread(() -> {
            try {
                if (waitTime.longValue() > 0) {
                    Thread.sleep(waitTime.longValue());
                }
                function.run();
            } catch (Exception e) {
                if (logger != null) {
                    logger.error("Background thread failed: " + e.getMessage());
                } else {
                    e.printStackTrace();
                }
            }
        });
        bgTask.start();
        return bgTask;
    }

    public Thread startNewThread(final Runnable function) {
        return startNewThread(function, 0);
    }

    static Map<String, String> updateCheckErrorMetadata(final String error, final int statusCode) {
        final Map<String, String> metadata = new HashMap<>();
        metadata.put("error", error == null || error.isEmpty() ? "unknown" : error);
        if (statusCode > 0) {
            metadata.put("status_code", String.valueOf(statusCode));
        }
        return metadata;
    }

    static JSObject updaterEventPayload(final String eventName, final JSObject data) {
        final JSObject payload = new JSObject();
        payload.put("type", eventName);
        payload.put("data", data != null ? data : new JSObject());
        return payload;
    }

    /** Emits {@code eventName} as an updaterEvent without retaining it. See the three-argument overload. */
    @Override
    protected void notifyListeners(final String eventName, final JSObject data) {
        // Capacitor replays retained events through this overload. A replay held during a page
        // transition goes back to the retained queue, ahead of events emitted during the hold, so
        // the next page's listener receives them in their original order.
        this.pageTransitionEvents.offerReplayOrDeliver(
            new HeldPluginEvent(eventName, data, true),
            (event) -> this.deliverPluginEvent(eventName, data, false),
            this::deliverHeldPluginEvent
        );
    }

    /**
     * Every plugin event reaches JavaScript as a single updaterEvent with { type, data }. eventName is the
     * event type (download, appReady, ...). The per-event listeners were removed in 9.0.0.
     */
    @Override
    protected void notifyListeners(final String eventName, final JSObject data, final boolean retainUntilConsumed) {
        // Holding or delivering in one gate step keeps a reload from starting its hold, and then its
        // load, between the check and the delivery of an event sent from a background thread.
        // An event that goes out immediately keeps its own retention. One held across the transition
        // goes out after the outgoing page's listeners are gone: appReloaded is then retained, so the
        // incoming page's listener still receives it.
        final boolean retainWhenHeld = retainUntilConsumed || RETAINED_WHEN_HELD_EVENTS.contains(eventName);
        // The immediate callback sends this event with the caller's retention; held events drained first
        // (when this call ends an expired load) go out as held.
        this.pageTransitionEvents.offerOrDeliver(
            new HeldPluginEvent(eventName, data, retainWhenHeld),
            (event) -> this.deliverPluginEvent(eventName, data, retainUntilConsumed),
            this::deliverHeldPluginEvent
        );
    }

    /** Events for the page that is loading, retained when they are held across its transition. */
    private static final Set<String> RETAINED_WHEN_HELD_EVENTS = Collections.singleton("appReloaded");

    private void deliverPluginEvent(final String eventName, final JSObject data, final boolean retainUntilConsumed) {
        if (UPDATER_EVENT.equals(eventName)) {
            // Already wrapped: Capacitor replays retained updaterEvent payloads through this path.
            super.notifyListeners(eventName, data, retainUntilConsumed);
            return;
        }
        super.notifyListeners(UPDATER_EVENT, updaterEventPayload(eventName, data), retainUntilConsumed);
    }

    private void deliverHeldPluginEvent(final HeldPluginEvent event) {
        this.deliverPluginEvent(event.eventName, event.data, event.retainUntilConsumed);
    }

    /**
     * Returns this reload's id in the page transition hold, or NO_HOLD when it holds nothing.
     * {@code onBarrierReached} runs on the plugin thread with that id once the work queued before
     * the hold has finished, right before the plugin thread parks. It can run before this method
     * returns. It does not run when NO_HOLD is returned.
     */
    private long holdPluginTrafficForPageTransition(final LongConsumer onBarrierReached) {
        // Without the onPageStarted listener nothing would end the hold early. Its install is
        // posted by load(), and the dispatch installs it before loading if it has not run yet.
        if ((!this.pageTransitionListenerInstalled && !this.pageTransitionListenerPosted) || this.bridge == null) {
            return PageTransitionEventGate.NO_HOLD;
        }
        final long hold = this.pageTransitionEvents.hold(this.pageTransitionHoldMs);
        // Calls the outgoing page makes from now on queue behind this task on Capacitor's plugin
        // thread, so they are answered only after that page's frame is gone.
        this.bridge.execute(() -> {
            if (onBarrierReached != null) {
                onBarrierReached.accept(hold);
            }
            switch (this.pageTransitionEvents.awaitRelease(hold, this::deliverHeldPluginEvent)) {
                case DEADLINE:
                    logger.warn("Next page did not start in time, resuming plugin calls");
                    break;
                case INTERRUPTED:
                    logger.warn("Page transition wait interrupted before the next page started, resuming plugin calls");
                    break;
                default:
                    break;
            }
        });
        return hold;
    }

    // Main thread, from onPageStarted. Capacitor has already dropped the outgoing page's listeners.
    private void finishPageTransition() {
        if (!this.pageTransitionEvents.pageStarted()) {
            return;
        }
        if (this.bridge == null) {
            this.pageTransitionEvents.cleanupDone(this::deliverHeldPluginEvent);
            return;
        }
        // This runs after the calls the outgoing page queued during the hold. Drop the listeners
        // they added, then deliver held events so retained ones wait for the next page.
        this.bridge.execute(() -> {
            try {
                this.bridge.reset();
            } finally {
                // pageStarted counted this cleanup: it must run even if a plugin's removeAllListeners
                // throws inside reset, or held events would never be delivered.
                this.pageTransitionEvents.cleanupDone(this::deliverHeldPluginEvent);
            }
        });
    }

    private void installPageTransitionEventRelease() {
        if (this.bridge == null || this.pageTransitionListenerInstalled) {
            return;
        }
        this.pageTransitionListenerInstalled = true;
        this.pageTransitionListener = new WebViewListener() {
            @Override
            public void onPageStarted(final android.webkit.WebView view) {
                CapacitorUpdaterPlugin.this.handleWebViewPageStarted(view);
                CapacitorUpdaterPlugin.this.finishPageTransition();
            }
        };
        this.bridge.addWebViewListener(this.pageTransitionListener);
    }

    /**
     * Reads the plugin config, applies its defaults (httpsOnly, builtinMinimum and persistCustomId are on unless
     * the app opts out) and starts the updater.
     */
    @Override
    public void load() {
        super.load();
        this.destroyed = false;
        var ready = new java.util.concurrent.CompletableFuture<Boolean>();
        statsDestinationReady = ready;
        boolean initialized = false;
        try {
            registerLoadedPlugin(this);
            initialized = initializeUpdaterAndDestinations();
        } finally {
            ready.complete(initialized);
        }
        if (initialized) startConfiguredUpdater();
    }

    private boolean initializeUpdaterAndDestinations() {
        // Initialize logger with osLogging config
        // Default to true for both platforms to enable system logging by default
        boolean osLogging = this.getConfig().getBoolean("osLogging", true);
        Logger.Options loggerOptions = new Logger.Options(osLogging);
        this.logger = new Logger("CapgoUpdater", loggerOptions);

        this.prefs = this.getContext().getSharedPreferences(WebView.WEBVIEW_PREFS_NAME, Activity.MODE_PRIVATE);
        this.editor = this.prefs.edit();

        try {
            this.implementation = new CapgoUpdater(logger) {
                @Override
                public void notifyDownload(final String id, final int percent) {
                    if (activity != null) {
                        activity.runOnUiThread(() -> {
                            CapacitorUpdaterPlugin.this.notifyDownload(id, percent);
                        });
                    } else {
                        logger.warn("notifyDownload: Activity is null, skipping notification");
                    }
                }

                @Override
                public void directUpdateFinish(final BundleInfo latest) {
                    CapacitorUpdaterPlugin.this.scheduleDirectUpdateFinish(latest);
                }

                @Override
                public void directUpdateFinish(final BundleInfo latest, final CapgoUpdater.BackgroundDownloadContext downloadContext) {
                    CapacitorUpdaterPlugin.this.scheduleDirectUpdateFinish(latest, downloadContext);
                }

                @Override
                public void backgroundDownloadSettled(final BundleInfo bundle, final String status) {
                    CapacitorUpdaterPlugin.this.emitLaunchDownloadReady(bundle, status);
                }

                @Override
                public void backgroundDownloadSettled(
                    final BundleInfo bundle,
                    final String status,
                    final CapgoUpdater.BackgroundDownloadContext downloadContext
                ) {
                    CapacitorUpdaterPlugin.this.emitLaunchDownloadReady(bundle, status, downloadContext);
                }

                @Override
                public void backgroundDownloadStarted(final CapgoUpdater.BackgroundDownloadContext downloadContext) {
                    CapacitorUpdaterPlugin.this.acceptBackgroundUpdate(downloadContext);
                }

                @Override
                public void backgroundDownloadReused(
                    final CapgoUpdater.BackgroundDownloadContext original,
                    final CapgoUpdater.BackgroundDownloadContext replacement
                ) {
                    CapacitorUpdaterPlugin.this.reuseBackgroundDownload(original, replacement);
                }

                @Override
                public void nextBundleReady(final BundleInfo bundle) {
                    CapacitorUpdaterPlugin.this.installNextIfInBackground();
                }

                @Override
                public void notifyListeners(final String id, final Map<String, Object> res) {
                    if (activity != null) {
                        activity.runOnUiThread(() -> CapacitorUpdaterPlugin.this.emitCoreEvent(id, res));
                    } else {
                        logger.warn("notifyListeners: Activity is null, skipping notification for event: " + id);
                    }
                }
            };
            final PackageInfo pInfo = this.getCurrentPackageInfo();
            this.implementation.activity = this.getActivity();
            this.implementation.appContext = this.getContext().getApplicationContext();
            this.implementation.versionBuild = this.getConfig().getString("version", pInfo.versionName);
            this.implementation.CAP_SERVER_PATH = WebView.CAP_SERVER_PATH;
            this.implementation.pluginVersion = this.pluginVersion;
            this.implementation.versionCode = this.getVersionCode(pInfo);
            this.currentVersionNative = new Version(this.getConfig().getString("version", pInfo.versionName));
            this.currentBuildVersion = this.getVersionCode(pInfo);
            this.delayUpdateUtils = new DelayUpdateUtils(this.prefs, this.editor, this.currentVersionNative, logger);
        } catch (final PackageManager.NameNotFoundException e) {
            logger.error("Error instantiating implementation " + e.getMessage());
            return false;
        } catch (final Exception e) {
            logger.error("Error getting current native app version " + e.getMessage());
            return false;
        }

        boolean disableJSLogging = this.getConfig().getBoolean("disableJSLogging", false);
        // Set the bridge in the Logger when webView is available
        if (this.bridge != null && this.bridge.getWebView() != null && !disableJSLogging) {
            logger.setBridge(this.bridge);
            logger.info("WebView set successfully for logging");
        } else {
            logger.info("WebView not ready yet, will be set later");
        }

        // Set logger for shared classes
        CryptoCipher.setLogger(logger);
        DownloadService.setLogger(logger);
        DownloadWorkerManager.setLogger(logger);

        this.implementation.appId = InternalUtils.getPackageName(getContext().getPackageManager(), getContext().getPackageName());
        this.implementation.appId = trimmedOrEmpty(InternalUtils.getRootConfigString(getContext(), "appId", this.implementation.appId));
        this.implementation.appId = trimmedOrEmpty(this.getConfig().getString("appId", this.implementation.appId));
        if (this.implementation.appId == null || this.implementation.appId.isEmpty()) {
            // crash the app on purpose it should not happen
            throw new RuntimeException(
                "appId is missing in capacitor.config.json or plugin config, and cannot be retrieved from the native app, please add it globally or in the plugin config"
            );
        }
        this.allowPreview = this.getConfig().getBoolean("allowPreview", false);
        logger.info("appId: " + implementation.appId);

        this.persistCustomId = this.getConfig().getBoolean("persistCustomId", true);
        this.persistModifyUrl = this.getConfig().getBoolean("persistModifyUrl", false);
        this.persistDefaultChannelOnReinstall = this.getConfig().getBoolean("persistDefaultChannelOnReinstall", true);
        this.allowSetDefaultChannel = this.getConfig().getBoolean("allowSetDefaultChannel", true);
        this.implementation.setPublicKey(normalizeConfiguredPublicKey(this.getConfig().getString("publicKey", "")));
        // Log public key prefix if encryption is enabled
        String keyId = this.implementation.getKeyId();
        if (keyId != null && !keyId.isEmpty()) {
            logger.info("Public key prefix: " + keyId);
        }
        this.implementation.statsUrl = trimmedOrEmpty(this.getConfig().getString("statsUrl", statsUrlDefault));
        this.implementation.channelUrl = trimmedOrEmpty(this.getConfig().getString("channelUrl", channelUrlDefault));
        if (Boolean.TRUE.equals(this.persistModifyUrl)) {
            if (this.prefs.contains(STATS_URL_PREF_KEY)) {
                final String storedStatsUrl = trimmedOrNull(this.prefs.getString(STATS_URL_PREF_KEY, this.implementation.statsUrl));
                if (storedStatsUrl != null) {
                    this.implementation.statsUrl = storedStatsUrl;
                    logger.info("Loaded persisted statsUrl");
                }
            }
            if (this.prefs.contains(CHANNEL_URL_PREF_KEY)) {
                final String storedChannelUrl = trimmedOrNull(this.prefs.getString(CHANNEL_URL_PREF_KEY, this.implementation.channelUrl));
                if (storedChannelUrl != null) {
                    this.implementation.channelUrl = storedChannelUrl;
                    logger.info("Loaded persisted channelUrl");
                }
            }
        }

        return true;
    }

    private void startConfiguredUpdater() {
        final boolean resetWhenUpdate = this.getConfig().getBoolean("resetWhenUpdate", true);
        final boolean nativeBuildVersionChanged = this.hasNativeBuildVersionChanged();
        final boolean defaultChannelPersistenceDisabled = !Boolean.TRUE.equals(this.persistDefaultChannelOnReinstall);
        final boolean restoredReinstall = defaultChannelPersistenceDisabled && this.isRestoredReinstall();
        boolean installMarkerCanBePrepared = true;
        if (
            shouldClearPersistedDefaultChannel(
                Boolean.TRUE.equals(this.persistDefaultChannelOnReinstall),
                resetWhenUpdate,
                nativeBuildVersionChanged,
                restoredReinstall
            )
        ) {
            installMarkerCanBePrepared = clearPersistedDefaultChannel(this.editPrefs());
            if (installMarkerCanBePrepared) {
                logger.info("Cleared persisted defaultChannel because reinstall persistence is disabled");
            } else {
                logger.warn("Cannot durably clear persisted defaultChannel");
                this.defaultChannelCleanupMustRetry = true;
                if (!invalidateDefaultChannelInstallMarker(this.defaultChannelInstallMarker())) {
                    logger.warn("Cannot invalidate default channel install marker for cleanup retry");
                }
            }
        }
        if (defaultChannelPersistenceDisabled && installMarkerCanBePrepared) {
            this.prepareDefaultChannelInstallMarker();
        }

        final String configDefaultChannel = trimmedOrEmpty(this.getConfig().getString("defaultChannel", ""));
        // Load defaultChannel: first try from persistent storage (set via setChannel), then fall back to config
        if (this.prefs.contains(DEFAULT_CHANNEL_PREF_KEY)) {
            final String storedDefaultChannel = trimmedOrEmpty(this.prefs.getString(DEFAULT_CHANNEL_PREF_KEY, ""));
            if (!storedDefaultChannel.isEmpty()) {
                this.implementation.defaultChannel = storedDefaultChannel;
                logger.info("Loaded persisted defaultChannel from setChannel()");
            } else {
                this.implementation.defaultChannel = configDefaultChannel;
            }
        } else {
            this.implementation.defaultChannel = configDefaultChannel;
        }

        this.periodCheckDelay = normalizedPeriodCheckDelayMs(this.getConfig().getInt("periodCheckDelay", 0));

        this.implementation.documentsDir = this.getContext().getFilesDir();
        this.implementation.noBackupDir = this.getContext().getNoBackupFilesDir();
        this.implementation.prefs = this.prefs;
        this.implementation.editor = this.editor;
        this.implementation.versionOs = Build.VERSION.RELEASE;
        // Use DeviceIdHelper to get or create device ID that persists across reinstalls
        this.implementation.deviceID = DeviceIdHelper.getOrCreateDeviceId(this.getContext(), this.prefs);
        this.implementation.restoreAndClaimStatsOwnership();

        // Update User-Agent for shared OkHttpClient with OS version
        DownloadService.updateUserAgent(this.implementation.appId, this.pluginVersion, this.implementation.versionOs);

        if (Boolean.TRUE.equals(this.persistCustomId)) {
            final String storedCustomId = this.prefs.getString(CUSTOM_ID_PREF_KEY, "");
            if (storedCustomId != null && !storedCustomId.isEmpty()) {
                this.implementation.customId = storedCustomId;
                logger.info("Loaded persisted customId");
            }
        }
        logger.info("init for device " + this.implementation.deviceID);
        logger.info("version native " + this.currentVersionNative.getOriginalString());
        this.autoDeleteFailed = this.getConfig().getBoolean("autoDeleteFailed", true);
        this.autoDeletePrevious = this.getConfig().getBoolean("autoDeletePrevious", true);
        this.updateUrl = trimmedOrEmpty(this.getConfig().getString("updateUrl", updateUrlDefault));
        if (Boolean.TRUE.equals(this.persistModifyUrl)) {
            if (this.prefs.contains(UPDATE_URL_PREF_KEY)) {
                final String storedUpdateUrl = trimmedOrNull(this.prefs.getString(UPDATE_URL_PREF_KEY, this.updateUrl));
                if (storedUpdateUrl != null) {
                    this.updateUrl = storedUpdateUrl;
                    logger.info("Loaded persisted updateUrl");
                }
            }
        }
        this.configureAutoUpdateModeFromConfig();
        this.appReadyTimeout = Math.max(1000, this.getConfig().getInt("appReadyTimeout", 10000)); // Minimum 1 second
        this.keepUrlPathAfterReload = this.getConfig().getBoolean("keepUrlPathAfterReload", false);
        this.syncKeepUrlPathFlag(this.keepUrlPathAfterReload);
        this.allowManualBundleError = this.getConfig().getBoolean("allowManualBundleError", false);
        this.autoSplashscreen = this.getConfig().getBoolean("autoSplashscreen", false);
        this.autoSplashscreenLoader = this.getConfig().getBoolean("autoSplashscreenLoader", false);
        int splashscreenTimeoutValue = this.getConfig().getInt("autoSplashscreenTimeout", 10000);
        this.autoSplashscreenTimeout = Math.max(0, splashscreenTimeoutValue);
        int responseTimeoutSeconds = this.getConfig().getInt("responseTimeout", 20);
        long responseTimeoutMillis = DownloadService.responseTimeoutSeconds(responseTimeoutSeconds) * 1000L;
        this.implementation.timeout = (int) Math.min(Integer.MAX_VALUE, responseTimeoutMillis);
        DownloadService.applyHttpTimeouts(this.implementation.timeout);
        this.implementation.httpsOnly = this.getConfig().getBoolean("httpsOnly", true);
        this.implementation.builtinMinimum = builtinMinimumFromConfig(this.getConfig(), Boolean.TRUE.equals(this.allowPreview));
        // Do not crash at load: requests to a non-https URL fail later with the same message.
        this.warnIfNotHttps("updateUrl", this.updateUrl);
        this.warnIfNotHttps("statsUrl", this.implementation.statsUrl);
        this.warnIfNotHttps("channelUrl", this.implementation.channelUrl);
        this.shakeMenuEnabled = ShakeMenuFactory.isSupported() && this.getConfig().getBoolean("shakeMenu", false);
        this.shakeChannelSelectorEnabled =
            ShakeMenuFactory.isSupported() && this.getConfig().getBoolean("allowShakeChannelSelector", false);
        this.shakeMenuGesture = normalizedShakeMenuGesture(this.getConfig().getString("shakeMenuGesture", SHAKE_MENU_GESTURE_SHAKE));
        this.nativeUpdatePrompt = new NativeUpdatePrompt(
            this.getConfig(),
            this.prefs,
            this.logger,
            new NativeUpdatePrompt.NativeUpdatePromptHost() {
                @Override
                public Activity getActivity() {
                    return CapacitorUpdaterPlugin.this.getActivity();
                }

                @Override
                public String getNativeBuildVersion() {
                    return CapacitorUpdaterPlugin.this.currentBuildVersion;
                }

                @Override
                public AppUpdateManager getAppUpdateManager() {
                    return CapacitorUpdaterPlugin.this.getAppUpdateManager();
                }

                @Override
                public AppUpdateInfo getCachedAppUpdateInfo() {
                    return CapacitorUpdaterPlugin.this.cachedAppUpdateInfo;
                }

                @Override
                public void setCachedAppUpdateInfo(final AppUpdateInfo info) {
                    CapacitorUpdaterPlugin.this.cachedAppUpdateInfo = info;
                }

                @Override
                public String getPackageNameForStore() {
                    final Context context = CapacitorUpdaterPlugin.this.getContext();
                    return context != null ? context.getPackageName() : "";
                }
            }
        );
        this.previewSessionEnabled = Boolean.TRUE.equals(this.allowPreview) && this.prefs.getBoolean(PREVIEW_SESSION_PREF_KEY, false);
        if (!Boolean.TRUE.equals(this.allowPreview) && this.prefs.getBoolean(PREVIEW_SESSION_PREF_KEY, false)) {
            this.clearPreviewSessionBecauseDisabled();
        }
        if (
            !Boolean.TRUE.equals(this.previewSessionEnabled) && this.prefs.getBoolean(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY, false)
        ) {
            this.recoverPendingPreviewNextBundleRestore();
        }
        this.implementation.previewSession = Boolean.TRUE.equals(this.previewSessionEnabled);
        if (Boolean.TRUE.equals(this.previewSessionEnabled)) {
            this.previewSessionAlertPending = this.prefs.contains(PREVIEW_SESSION_ALERT_PENDING_PREF_KEY)
                ? this.prefs.getBoolean(PREVIEW_SESSION_ALERT_PENDING_PREF_KEY, false)
                : true;
            final String previewAppId = this.prefs.getString(PREVIEW_APP_ID_PREF_KEY, "");
            if (previewAppId != null && !previewAppId.isEmpty()) {
                this.setActiveAppId(previewAppId);
                logger.info("Using preview appId " + previewAppId);
            }
            this.shakeMenuEnabled = ShakeMenuFactory.isSupported();
            this.shakeChannelSelectorEnabled =
                ShakeMenuFactory.isSupported() &&
                (this.prefs.contains(PREVIEW_PREVIOUS_SHAKE_CHANNEL_SELECTOR_PREF_KEY)
                    ? this.prefs.getBoolean(PREVIEW_PREVIOUS_SHAKE_CHANNEL_SELECTOR_PREF_KEY, false)
                    : Boolean.TRUE.equals(this.shakeChannelSelectorEnabled));
        }

        // Check if app was recently installed/updated BEFORE cleanupObsoleteVersions updates LatestVersionNative
        this.wasRecentlyInstalledOrUpdated = this.checkIfRecentlyInstalledOrUpdated();

        this.resetStartupBundleAndReportAppLaunchStart(resetWhenUpdate, nativeBuildVersionChanged);
        this.captureInitialReadyPage();
        this.reportNativeVersionStatsIfChanged();
        this.reportPreviousAppExitReasons();
        this.reportPreviousWebViewRenderProcessGone();
        this.installWebViewStatsReporter();
        // Bridge.Builder replaces the WebView listener list after plugins load, so a listener
        // added here would be lost. Add it once the bridge is built.
        this.pageTransitionListenerPosted = true;
        new Handler(Looper.getMainLooper()).post(this::installPageTransitionEventRelease);
        // Downloads (including shake-menu / CapgoUpdater entry points) wait on this gate.
        this.implementation.downloadGate = this::waitForCleanupIfNeeded;
        // Always run async cleanup: delete obsolete bundles on native update (when enabled)
        // and sweep orphan folders every launch. Must not block app startup.
        if (!resetWhenUpdate) {
            this.persistCurrentNativeBuildVersion();
        }
        this.cleanupObsoleteVersions(resetWhenUpdate);

        // Check for 'kill' delay condition on app launch
        // This handles cases where the app was killed by the system (onDestroy is not reliable)
        this.delayUpdateUtils.checkCancelDelay(DelayUpdateUtils.CancelDelaySource.KILLED);

        this.checkForUpdateAfterDelay();
        this.showPreviewSessionNoticeIfNeeded();
        this.syncShakeMenuLifecycle();

        // Expect notifyAppReady before the first appReady/splash hide (same idea as iOS).
        // Arm before registering ProcessLifecycleOwner because addObserver() can synchronously
        // dispatch onStart() -> appMovedToForeground() when the process is already started.
        this.armPendingNotifyAppReadyWait();

        // On Android 14+ (API 34+), topActivity in RecentTaskInfo returns null due to
        // security restrictions (StrandHogg task hijacking mitigations). Use ProcessLifecycleOwner
        // for reliable app-level foreground/background detection on these versions.
        // On older versions, we use the traditional activity lifecycle callbacks in handleOnStart/handleOnStop.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            this.appLifecycleObserver = new AppLifecycleObserver(
                new AppLifecycleObserver.AppLifecycleListener() {
                    @Override
                    public void onAppMovedToForeground() {
                        CapacitorUpdaterPlugin.this.appMovedToForeground();
                    }

                    @Override
                    public void onAppMovedToBackground() {
                        CapacitorUpdaterPlugin.this.appMovedToBackground();
                    }
                },
                logger
            );
            this.appLifecycleObserver.register(this.getContext());
            if (!this.appLifecycleObserver.isRegistered()) {
                logger.warn("ProcessLifecycleOwner unavailable; using activity lifecycle callbacks");
            } else {
                logger.info("Using ProcessLifecycleOwner for foreground/background detection (Android 14+)");
            }
        } else {
            logger.info("Using activity lifecycle callbacks for foreground/background detection (Android <14)");
        }
    }

    private boolean semaphoreWait(final int phase, Number waitTime) {
        return this.semaphoreWait(phase, waitTime, false);
    }

    private boolean semaphoreWait(final int phase, Number waitTime, final boolean trackReloadAppReadyTimeout) {
        if (trackReloadAppReadyTimeout) {
            CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(false);
        }
        try {
            semaphoreReady.awaitAdvanceInterruptibly(phase, waitTime.longValue(), TimeUnit.MILLISECONDS);
            logger.info("semaphoreReady count " + semaphoreReady.getPhase());
            return true;
        } catch (InterruptedException e) {
            logger.info("semaphoreWait InterruptedException");
            cleanupFailedSemaphoreWait(phase, trackReloadAppReadyTimeout);
            Thread.currentThread().interrupt(); // Restore interrupted status
            return false;
        } catch (TimeoutException e) {
            logger.error("Semaphore timeout: " + e.getMessage());
            cleanupFailedSemaphoreWait(phase, trackReloadAppReadyTimeout);
            if (trackReloadAppReadyTimeout) {
                CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(true);
            }
            return false;
        }
    }

    static boolean shouldRestoreStateAfterPendingBundleReloadFailure(
        final boolean reloadFailedDueToAppReadyTimeout,
        final BundleInfo activeBundle,
        final boolean watchdogRollbackInProgress,
        final BundleInfo attemptedBundle,
        final boolean previewModeSkipsWatchdogRollback
    ) {
        if (!reloadFailedDueToAppReadyTimeout) {
            return true;
        }
        if (watchdogRollbackInProgress) {
            return false;
        }
        if (attemptedBundle != null && activeBundle != null && !attemptedBundle.getId().equals(activeBundle.getId())) {
            return false;
        }
        if (previewModeSkipsWatchdogRollback) {
            return true;
        }
        // checkRevert skips builtin bundles and SUCCESS current bundles, so reload() must restore on its own.
        if (activeBundle != null && activeBundle.isBuiltin()) {
            return true;
        }
        if (activeBundle != null && BundleStatus.SUCCESS == activeBundle.getStatus()) {
            return true;
        }
        // App-ready watchdog and reload()/performReset share the same timeout. Restoring here races performReset.
        return false;
    }

    private int semaphoreUp() {
        logger.info("semaphoreUp");
        return semaphoreReady.register();
    }

    private synchronized void semaphoreDown() {
        this.semaphoreDown(false, -1);
    }

    private synchronized void semaphoreDown(final boolean hasGeneration, final int acceptedGeneration) {
        if (semaphoreReady.getRegisteredParties() == 0) {
            logger.info("semaphoreDown skipped, no pending app ready wait");
            return;
        }
        logger.info("semaphoreDown");
        logger.info("semaphoreDown count " + semaphoreReady.getPhase());
        final int phase = semaphoreReady.getPhase();
        final ReloadReadyWait reloadWait = this.reloadReadyWaits.get(phase);
        if (reloadWait != null) {
            if (reloadWait.expectedGeneration < 0) {
                logger.info("semaphoreDown skipped, reload wait has not dispatched its document yet");
                return;
            }
            if (hasGeneration && acceptedGeneration != reloadWait.expectedGeneration) {
                logger.info("semaphoreDown skipped, notifyAppReady generation does not match active reload wait");
                return;
            }
            reloadWait.notified = true;
        }
        semaphoreReady.arriveAndDeregister();
        this.retirePendingNotifyAppReadyPhase(phase);
    }

    private synchronized void cleanupFailedSemaphoreWait(final int phase, final boolean reloadWait) {
        if (reloadWait || !this.reloadReadyWaits.containsKey(phase)) {
            this.cleanupTimedOutSemaphoreWait(phase);
        }
    }

    private synchronized ReloadReadyWait armReloadReadyWait() {
        return this.armReloadReadyWait(null, null);
    }

    private synchronized ReloadReadyWait armReloadReadyWait(final StagedTransition callerTransition) {
        return this.armReloadReadyWait(callerTransition, null);
    }

    private synchronized ReloadReadyWait armReloadReadyWait(final StagedTransition callerTransition, final Long expectedStagingSequence) {
        if (callerTransition != null && this.activeStagedTransition != callerTransition) {
            return null;
        }
        if (expectedStagingSequence != null && this.bundleStagingSequence != expectedStagingSequence) {
            return null;
        }
        final StagedTransition ownerTransition = callerTransition != null ? callerTransition : this.activeStagedTransition;
        final ReloadReadyWait wait = new ReloadReadyWait(this.armPendingNotifyAppReadyWait(ownerTransition), ownerTransition);
        this.reloadReadyWaits.put(wait.phase, wait);
        this.takeReloadNumberWithReadyWait();
        return wait;
    }

    /** The readiness wait of a background reload, which does not wait for it: see armReloadReadyWait. */
    private synchronized int armBackgroundReloadReadyWait() {
        final int phase = this.armPendingNotifyAppReadyWait();
        this.takeReloadNumberWithReadyWait();
        return phase;
    }

    /**
     * Clears the pending readiness wait only while it is still {@code phase}: a newer reload that armed
     * its own wait meanwhile keeps it, so its page cannot report ready before it calls notifyAppReady.
     */
    private synchronized void clearPendingNotifyAppReadyWaitIfStill(final int phase) {
        if (this.pendingNotifyAppReadyPhase == phase) {
            this.clearPendingNotifyAppReadyWait();
        }
    }

    /**
     * Takes this reload's number in the same monitor step that armed its readiness phase (retiring the
     * previous one), so reload order and phase order agree: the reload with the newest number owns the
     * active phase, and a reload superseded by it loads nothing and leaves that phase alone. The next
     * applyCurrentBundleToBridge on this thread uses it.
     */
    private void takeReloadNumberWithReadyWait() {
        this.armedReloadNumber.set(this.reloadSequence.incrementAndGet());
    }

    private synchronized void cleanupTimedOutSemaphoreWait(final int phase) {
        if (semaphoreReady.getPhase() != phase || semaphoreReady.getRegisteredParties() == 0) {
            return;
        }
        logger.info("Cleaning up stale app ready wait for phase " + phase);
        semaphoreReady.arriveAndDeregister();
        this.retirePendingNotifyAppReadyPhase(phase);
    }

    private void retirePendingNotifyAppReadyPhase(final int phase) {
        if (this.pendingNotifyAppReadyPhase == phase) {
            this.pendingNotifyAppReadyWait = false;
            this.pendingNotifyAppReadyPhase = -1;
        }
    }

    private synchronized int armPendingNotifyAppReadyWait() {
        return this.armPendingNotifyAppReadyWait(null);
    }

    private synchronized int armPendingNotifyAppReadyWait(final StagedTransition retiringTransition) {
        final BackgroundReadyState readyState = this.backgroundReadyState;
        final boolean carryCompletion =
            readyState.pendingCompletions > 0 &&
            readyState.waitPhase >= 0 &&
            this.semaphoreReady.getPhase() == readyState.waitPhase &&
            this.semaphoreReady.getRegisteredParties() > 0;
        this.clearPendingNotifyAppReadyWait(retiringTransition);
        this.pendingNotifyAppReadyPhase = this.semaphoreUp();
        this.pendingNotifyAppReadyWait = true;
        if (carryCompletion) {
            // This check still owns a completion, even if a different check initiated the reload.
            readyState.pageReplaced = true;
            this.backgroundReadyState = readyState;
        }
        // A replacement may acknowledge before its superseded completion claims the wait.
        // Keep the phase with the page so only its own acknowledgement can supply the bundle.
        this.backgroundReadyState.waitPhase = this.pendingNotifyAppReadyPhase;
        return this.pendingNotifyAppReadyPhase;
    }

    private synchronized void clearPendingNotifyAppReadyWait() {
        this.clearPendingNotifyAppReadyWait(null);
    }

    private synchronized void clearPendingNotifyAppReadyWaitIfPhaseMatches(final int expectedPhase) {
        if (this.pendingNotifyAppReadyPhase == expectedPhase) {
            this.clearPendingNotifyAppReadyWait();
        }
    }

    private synchronized void clearPendingNotifyAppReadyWait(final StagedTransition retiringTransition) {
        this.pendingNotifyAppReadyClearEpoch++;
        if (this.activeBackgroundReloadOwner != null) {
            this.activeBackgroundReloadOwner.active = false;
            this.activeBackgroundReloadOwner = null;
        }
        final int phase = this.pendingNotifyAppReadyPhase;
        this.pendingNotifyAppReadyWait = false;
        this.pendingNotifyAppReadyPhase = -1;
        // Invalidate old page completions before releasing their waiters.
        this.backgroundReadyState = new BackgroundReadyState(-1);
        if (phase >= 0) {
            final ReloadReadyWait retiredWait = this.reloadReadyWaits.get(phase);
            if (retiredWait != null && !retiredWait.notified) {
                retiredWait.retired = true;
                final StagedTransition effectiveRetiring = retiringTransition != null ? retiringTransition : this.activeStagedTransition;
                retiredWait.retiredByDifferentStage =
                    retiredWait.stagedTransition != null && retiredWait.stagedTransition != effectiveRetiring;
            }
            this.cleanupTimedOutSemaphoreWait(phase);
        }
    }

    private boolean consumePendingNotifyAppReadyWait(final int[] phaseOut) {
        if (!this.pendingNotifyAppReadyWait) {
            return false;
        }
        phaseOut[0] = this.pendingNotifyAppReadyPhase;
        this.pendingNotifyAppReadyWait = false;
        // Retain the phase until the page is replaced, even after a completion claims its wait.
        return true;
    }

    private long resolveAppReadyCheckTimeoutMs() {
        return this.appReadyTimeout.longValue();
    }

    private void sendReadyToJs(final BundleInfo current, final String msg) {
        sendReadyToJs(current, msg, false);
    }

    /**
     * Whether the last reload run on this thread was superseded by a newer one: it succeeded, but loaded
     * nothing, so the events of its request (appReloaded, set) are left to the newer reload.
     */
    protected boolean lastReloadWasSuperseded() {
        return this.lastReloadSuperseded.get();
    }

    /**
     * Whether the reload of the request running on this thread returned false only because a newer reload
     * or page replaced its page: superseded before it loaded, or its page replaced before it reported
     * ready. The request did not fail: the newer reload carries it (whichever bundle that one loads, as
     * for any later request), so a public call resolves instead of rejecting. Dispatch and load failures
     * leave the flag unset and still reject.
     */
    private boolean requestReloadSupersededByNewerReload() {
        return this.reloadSupersededByPageReplacement.get();
    }

    /**
     * A superseded reload whose newer reload loaded the bundle this request staged (the live page shows
     * {@code stagedPath}), with no preview selected since {@code previewSelectionsAtStart}: that load
     * carried this request, so it is not superseded (a preview exit then still ends the session). A
     * newer request that loaded another bundle, or selected a preview meanwhile, keeps it superseded.
     */
    private void adoptNewerLoadOfTheSameBundle(final String stagedPath, final long previewSelectionsAtStart) {
        // Under previewSelectionLock (see finishPreviewExit), so no selection starts before the exit finalizes.
        if (!this.lastReloadWasSuperseded() || stagedPath == null) {
            return;
        }
        final ReadyPageState livePage;
        synchronized (this.readyGuardLock) {
            livePage = this.currentNavigationReadyPageLocked();
        }
        if (livePage != null && stagedPath.equals(livePage.bundlePath) && this.previewSelections.get() == previewSelectionsAtStart) {
            this.lastReloadSuperseded.set(Boolean.FALSE);
        }
    }

    private ReadyPageState currentNavigationReadyPageLocked() {
        final ReadyPageState pending = this.pendingNavigationLivePage;
        return pending != null ? pending : this.liveReadyPage;
    }

    /**
     * Ends a preview exit whose reload just ran on this thread: unless a preview was selected since the
     * exit began, adopts a newer load of the same fallback (see adoptNewerLoadOfTheSameBundle) and, unless
     * the exit stays superseded, runs {@code finish}. The
     * check and {@code finish} hold previewSelectionLock, so a preview selected meanwhile either keeps the
     * session (it was marked before the check) or is applied after the exit finalized.
     */
    private boolean finishPreviewExit(
        final String stagedPath,
        final long previewSelectionsAtStart,
        final long previewSessionGenerationAtStart,
        final Runnable finish,
        final java.util.concurrent.atomic.AtomicBoolean exitFinalized
    ) {
        synchronized (this.previewSelectionLock) {
            if (exitFinalized != null && exitFinalized.get()) {
                return true;
            }
            if (
                this.previewSelections.get() != previewSelectionsAtStart ||
                this.previewSessionGeneration.get() != previewSessionGenerationAtStart
            ) {
                // A preview or new session was activated after this exit began: this exit finalizes nothing.
                return false;
            }
            if (
                this.lastFinalizedPreviewSelectionToken == previewSelectionsAtStart &&
                this.lastFinalizedPreviewSessionGeneration == previewSessionGenerationAtStart
            ) {
                // Only this exit's own finalize counts: another exit in the same session shares the token pair.
                return false;
            }
            this.adoptNewerLoadOfTheSameBundle(stagedPath, previewSelectionsAtStart);
            if (this.lastReloadWasSuperseded()) {
                return false;
            }
            this.lastFinalizedPreviewSelectionToken = previewSelectionsAtStart;
            this.lastFinalizedPreviewSessionGeneration = previewSessionGenerationAtStart;
            finish.run();
            return true;
        }
    }

    /** What {@link #stagePreviewFallbackForExit} did. */
    private enum PreviewExitStage {
        STAGED,
        FAILED,
        /** A preview was selected after the exit began: it owns the bundle and the session. */
        SUPERSEDED
    }

    /**
     * Stages the preview fallback for an exit that began at {@code previewSelectionsAtStart}, unless a
     * preview was selected since: the exit must not stage its fallback over that newer selection. Under
     * previewSelectionLock, so a selection either comes first (nothing is staged) or switches the bundle
     * after the staging (the exit's reload then loads that selection, and finishPreviewExit finalizes
     * nothing). When STAGED, {@code stagedPathOut[0]} is the bundle path the staging stored: the page a
     * newer load must show to carry this exit, captured with the staging rather than resolved again.
     */
    private PreviewExitStage stagePreviewFallbackForExit(
        final BundleInfo fallback,
        final long previewSelectionsAtStart,
        final String[] stagedPathOut
    ) {
        synchronized (this.previewSelectionLock) {
            if (this.previewSelections.get() != previewSelectionsAtStart) {
                return PreviewExitStage.SUPERSEDED;
            }
            final String stagedPath = this.implementation.stagePreviewFallbackReloadPath(fallback);
            stagedPathOut[0] = stagedPath;
            return stagedPath != null ? PreviewExitStage.STAGED : PreviewExitStage.FAILED;
        }
    }

    /** The set event of a request whose reload just ran on this thread, skipped when it was superseded. */
    private void notifyBundleSetAfterReload(final BundleInfo bundle) {
        if (this.lastReloadWasSuperseded()) {
            return;
        }
        this.notifyBundleSet(bundle);
    }

    private void notifyBundleSet(final BundleInfo bundle) {
        if (bundle == null) {
            return;
        }
        final JSObject ret = new JSObject();
        ret.put("bundle", InternalUtils.mapToJSObject(bundle.toJSONMap()));
        this.notifyListeners("set", ret, true);
    }

    private void sendReadyToJs(final BundleInfo current, final String msg, final boolean isDirectUpdate) {
        this.sendReadyToJs(current, msg, isDirectUpdate, null);
    }

    private void sendReadyToJs(
        final BundleInfo current,
        final String msg,
        final boolean isDirectUpdate,
        final CapgoUpdater.BackgroundDownloadContext downloadContext
    ) {
        logger.info("sendReadyToJs: " + msg);
        final int[] pendingPhase = new int[] { -1 };
        final BackgroundReadyState readyState;
        boolean shouldWait;
        synchronized (this) {
            if (!this.ownsBackgroundDownload(downloadContext)) {
                return;
            }
            readyState = this.backgroundReadyState;
            if (downloadContext != null) {
                if (readyState.claimed) {
                    return;
                }
                readyState.claimed = true;
            }
            shouldWait = this.consumePendingNotifyAppReadyWait(pendingPhase);
            if (shouldWait) {
                readyState.waitPhase = pendingPhase[0];
            } else if (
                readyState.waitPhase >= 0 &&
                this.semaphoreReady.getPhase() == readyState.waitPhase &&
                this.semaphoreReady.getRegisteredParties() > 0
            ) {
                // Consuming a waiter does not release the page's gate, including for contextless completions.
                pendingPhase[0] = readyState.waitPhase;
                shouldWait = true;
            }
            if (shouldWait) {
                readyState.pendingCompletions++;
            }
        }

        final Runnable emitReady = () -> {
            synchronized (this) {
                if (!this.ownsBackgroundReadiness(downloadContext, readyState)) {
                    return;
                }
                // A null bundle (a superseded install's completion) names the bundle of the page that
                // acknowledged the phase it waited on, even if another bundle was selected since. A wait
                // that ended without that acknowledgement (timeout, retired phase) names the bundle
                // selected when it ended.
                final BundleInfo readyBundle;
                if (readyState.pageReplaced || current == null) {
                    readyBundle =
                        this.acknowledgedReadyBundle != null &&
                        readyState.waitPhase >= 0 &&
                        readyState.waitPhase == this.acknowledgedReadyPhase
                            ? this.acknowledgedReadyBundle
                            : this.implementation.getCurrentBundle();
                } else {
                    readyBundle = current;
                }
                final JSObject ret = new JSObject();
                ret.put("bundle", InternalUtils.mapToJSObject(readyBundle.toJSONMap()));
                ret.put("status", msg);
                this.notifyListeners("appReady", ret, true);
                // A listener can synchronously start another check on this same thread.
                if (!this.ownsBackgroundReadiness(downloadContext, readyState)) {
                    return;
                }
                if (
                    !this.autoSplashscreen &&
                    !this.previewTransitionLoaderRequested &&
                    this.previewTransitionLoaderOverlay == null &&
                    this.previewTransitionLoaderTimeoutRunnable == null
                ) {
                    return;
                }
            }

            final Runnable hideReadyLoaders = () -> {
                synchronized (this) {
                    if (!this.ownsBackgroundReadiness(downloadContext, readyState)) {
                        return;
                    }
                    if (this.autoSplashscreen) {
                        this.hideSplashscreenInternal(downloadContext, readyState);
                    }
                    if (this.ownsBackgroundReadiness(downloadContext, readyState)) {
                        this.hidePreviewTransitionLoader("app-ready");
                    }
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) {
                hideReadyLoaders.run();
            } else {
                this.mainHandler.post(hideReadyLoaders);
            }
        };

        if (!shouldWait) {
            emitReady.run();
            return;
        }

        // Completion callers may hold download ownership locks or still need to dispatch an install.
        // Keep every readiness wait off their stack, not only waits originating on the UI thread.
        final java.util.concurrent.atomic.AtomicBoolean completionReleased = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            startNewThread(() -> {
                try {
                    int phase = pendingPhase[0];
                    while (true) {
                        this.semaphoreWait(phase, this.appReadyTimeout);
                        synchronized (this) {
                            if (!this.ownsBackgroundReadiness(downloadContext, readyState)) {
                                return;
                            }
                            if (phase == readyState.waitPhase) {
                                emitReady.run();
                                return;
                            }
                            // Page replacement retires the old party without completing this check.
                            phase = readyState.waitPhase;
                        }
                    }
                } finally {
                    this.releasePendingReadyCompletion(readyState, completionReleased);
                }
            });
        } catch (final RuntimeException e) {
            this.releasePendingReadyCompletion(readyState, completionReleased);
            throw e;
        }
    }

    private synchronized void releasePendingReadyCompletion(
        final BackgroundReadyState readyState,
        final java.util.concurrent.atomic.AtomicBoolean released
    ) {
        if (released.compareAndSet(false, true)) {
            readyState.pendingCompletions--;
        }
    }

    private void hideSplashscreen() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hideSplashscreenInternal();
        } else {
            this.mainHandler.post(this::hideSplashscreenInternal);
        }
    }

    private void hideSplashscreenInternal() {
        this.hideSplashscreenInternal(null, null);
    }

    private void hideSplashscreenInternal(
        final CapgoUpdater.BackgroundDownloadContext downloadContext,
        final BackgroundReadyState readyState
    ) {
        cancelSplashscreenTimeout();
        removeSplashscreenLoader();
        invokeSplashScreenPluginMethod(
            "hide",
            new JSObject(),
            SPLASH_SCREEN_MAX_RETRIES,
            ++this.splashscreenInvocationToken,
            downloadContext,
            readyState
        );
    }

    private void showSplashscreen() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            showSplashscreenNow();
        } else {
            this.mainHandler.post(this::showSplashscreenNow);
        }
    }

    private void showSplashscreenNow() {
        synchronized (this.splashscreenTimeoutLock) {
            if (this.appInBackground && this.launchSplashAttemptActive) {
                this.pauseSplashscreenTimeoutLocked();
            } else {
                this.cancelSplashscreenTimeout();
                this.autoSplashscreenTimedOut = false;
            }
        }

        final JSObject options = new JSObject();
        options.put("autoHide", false);
        invokeSplashScreenPluginMethod("show", options, SPLASH_SCREEN_MAX_RETRIES, ++this.splashscreenInvocationToken);

        addSplashscreenLoaderIfNeeded();
        scheduleSplashscreenTimeout();
    }

    private void invokeSplashScreenPluginMethod(
        final String methodName,
        final JSObject options,
        final int retriesRemaining,
        final int requestToken
    ) {
        this.invokeSplashScreenPluginMethod(methodName, options, retriesRemaining, requestToken, null, null);
    }

    private synchronized void invokeSplashScreenPluginMethod(
        final String methodName,
        final JSObject options,
        final int retriesRemaining,
        final int requestToken,
        final CapgoUpdater.BackgroundDownloadContext downloadContext,
        final BackgroundReadyState readyState
    ) {
        if (
            requestToken != this.splashscreenInvocationToken ||
            (readyState != null && !this.ownsBackgroundReadiness(downloadContext, readyState))
        ) {
            return;
        }

        try {
            final Bridge bridge = getBridge();
            if (bridge == null) {
                retrySplashScreenInvocation(
                    methodName,
                    options,
                    retriesRemaining,
                    requestToken,
                    downloadContext,
                    readyState,
                    "Bridge not ready for " + ("show".equals(methodName) ? "showing" : "hiding") + " splashscreen"
                );
                return;
            }

            final PluginHandle splashScreenPlugin = bridge.getPlugin(SPLASH_SCREEN_PLUGIN_ID);
            if (splashScreenPlugin == null) {
                retrySplashScreenInvocation(
                    methodName,
                    options,
                    retriesRemaining,
                    requestToken,
                    downloadContext,
                    readyState,
                    "autoSplashscreen: SplashScreen plugin not found. Install @capacitor/splash-screen plugin."
                );
                return;
            }

            splashScreenPlugin.invoke(methodName, new FireAndForgetPluginCall(methodName, options));
            logger.info("Splashscreen " + methodName + " invoked automatically");
        } catch (final Exception e) {
            retrySplashScreenInvocation(
                methodName,
                options,
                retriesRemaining,
                requestToken,
                downloadContext,
                readyState,
                "Failed to call SplashScreen " + methodName + " method: " + e.getMessage()
            );
        }
    }

    private void retrySplashScreenInvocation(
        final String methodName,
        final JSObject options,
        final int retriesRemaining,
        final int requestToken,
        final CapgoUpdater.BackgroundDownloadContext downloadContext,
        final BackgroundReadyState readyState,
        final String message
    ) {
        if (retriesRemaining > 0) {
            logger.info(message + ". Retrying.");
            this.mainHandler.postDelayed(
                () -> invokeSplashScreenPluginMethod(methodName, options, retriesRemaining - 1, requestToken, downloadContext, readyState),
                SPLASH_SCREEN_RETRY_DELAY_MS
            );
            return;
        }

        if ("show".equals(methodName)) {
            logger.warn(message);
        } else {
            logger.error(message);
        }
    }

    boolean isCurrentSplashscreenInvocationTokenForTesting(final int requestToken) {
        return requestToken == this.splashscreenInvocationToken;
    }

    private FrameLayout createLoaderOverlay(final Activity activity, final boolean blocksTouches, final int backgroundColor) {
        final ProgressBar progressBar = new ProgressBar(activity);
        progressBar.setIndeterminate(true);

        final FrameLayout overlay = new FrameLayout(activity);
        overlay.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overlay.setClickable(blocksTouches);
        overlay.setFocusable(blocksTouches);
        overlay.setBackgroundColor(backgroundColor);
        overlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);

        final FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        params.gravity = Gravity.CENTER;
        overlay.addView(progressBar, params);
        return overlay;
    }

    private void attachLoaderOverlay(final Activity activity, final FrameLayout overlay) {
        final ViewGroup decorView = (ViewGroup) activity.getWindow().getDecorView();
        decorView.addView(overlay);
    }

    private void removeLoaderOverlay(final FrameLayout overlay) {
        final ViewGroup parent = (ViewGroup) overlay.getParent();
        if (parent != null) {
            parent.removeView(overlay);
        }
    }

    private void addSplashscreenLoaderIfNeeded() {
        if (!Boolean.TRUE.equals(this.autoSplashscreenLoader)) {
            return;
        }

        Runnable addLoader = () -> {
            if (this.splashscreenLoaderOverlay != null) {
                return;
            }

            Activity activity = getActivity();
            if (activity == null) {
                logger.warn("autoSplashscreen: Activity not available for loader overlay");
                return;
            }

            FrameLayout overlay = createLoaderOverlay(activity, false, Color.TRANSPARENT);
            attachLoaderOverlay(activity, overlay);
            this.splashscreenLoaderOverlay = overlay;
        };

        if (Looper.myLooper() == Looper.getMainLooper()) {
            addLoader.run();
        } else {
            this.mainHandler.post(addLoader);
        }
    }

    private void removeSplashscreenLoader() {
        Runnable removeLoader = () -> {
            if (this.splashscreenLoaderOverlay != null) {
                removeLoaderOverlay(this.splashscreenLoaderOverlay);
                this.splashscreenLoaderOverlay = null;
            }
        };

        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeLoader.run();
        } else {
            this.mainHandler.post(removeLoader);
        }
    }

    private void showPreviewTransitionLoader(final String reason) {
        this.previewTransitionLoaderRequested = true;
        final Runnable showLoader = () -> {
            if (!this.previewTransitionLoaderRequested) {
                return;
            }

            if (this.previewTransitionLoaderOverlay != null) {
                cancelPreviewTransitionLoaderTimeout();
                schedulePreviewTransitionLoaderTimeout();
                this.previewTransitionLoaderOverlay.bringToFront();
                return;
            }

            final Activity activity = getActivity();
            if (activity == null) {
                logger.warn("Preview transition loader unavailable: activity missing for " + reason);
                this.previewTransitionLoaderRequested = false;
                return;
            }

            cancelPreviewTransitionLoaderTimeout();
            schedulePreviewTransitionLoaderTimeout();

            final FrameLayout overlay = createLoaderOverlay(activity, true, Color.argb(46, 0, 0, 0));
            attachLoaderOverlay(activity, overlay);
            this.previewTransitionLoaderOverlay = overlay;
            logger.info("Preview transition loader shown: " + reason);
        };

        if (Looper.myLooper() == Looper.getMainLooper()) {
            showLoader.run();
        } else {
            this.mainHandler.post(showLoader);
        }
    }

    private void hidePreviewTransitionLoader(final String reason) {
        if (
            !this.previewTransitionLoaderRequested &&
            this.previewTransitionLoaderOverlay == null &&
            this.previewTransitionLoaderTimeoutRunnable == null
        ) {
            return;
        }
        this.previewTransitionLoaderRequested = false;

        final Runnable hideLoader = () -> {
            if (this.previewTransitionLoaderRequested) {
                return;
            }
            cancelPreviewTransitionLoaderTimeout();
            if (this.previewTransitionLoaderOverlay == null) {
                return;
            }

            removeLoaderOverlay(this.previewTransitionLoaderOverlay);
            this.previewTransitionLoaderOverlay = null;
            logger.info("Preview transition loader hidden: " + reason);
        };

        this.mainHandler.post(hideLoader);
    }

    private void schedulePreviewTransitionLoaderTimeout() {
        cancelPreviewTransitionLoaderTimeout();
        this.previewTransitionLoaderTimeoutRunnable = () -> hidePreviewTransitionLoader("preview-transition-timeout");
        this.mainHandler.postDelayed(this.previewTransitionLoaderTimeoutRunnable, PREVIEW_TRANSITION_LOADER_TIMEOUT_MS);
    }

    private void cancelPreviewTransitionLoaderTimeout() {
        if (this.previewTransitionLoaderTimeoutRunnable != null) {
            this.mainHandler.removeCallbacks(this.previewTransitionLoaderTimeoutRunnable);
            this.previewTransitionLoaderTimeoutRunnable = null;
        }
    }

    private boolean isDirectUpdateEligibleForLaunchSplashTimeout() {
        if (!Boolean.TRUE.equals(this.autoUpdate) || AUTO_UPDATE_MODE_ONLY_DOWNLOAD.equals(this.autoUpdateMode)) {
            return false;
        }
        if (Boolean.TRUE.equals(this.autoSplashscreenTimedOut)) {
            return false;
        }
        switch (this.directUpdateMode) {
            case "false":
                return false;
            case "always":
                return true;
            case "atInstall":
                return Boolean.TRUE.equals(this.wasRecentlyInstalledOrUpdated);
            case "onLaunch":
                return !this.onLaunchDirectUpdateUsed;
            default:
                return false;
        }
    }

    long monotonicNowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    private void scheduleLaunchSplashscreenTimeoutIfNeeded() {
        boolean expireNow = false;
        synchronized (this.splashscreenTimeoutLock) {
            if (this.appInBackground || this.splashscreenTimeoutRunnable != null || !Boolean.TRUE.equals(this.autoSplashscreen)) {
                return;
            }
            if (this.launchSplashAttemptActive) {
                final long remainingMs = this.launchSplashDeadlineMs - this.monotonicNowMs();
                if (remainingMs <= 0L) {
                    this.expireLaunchSplashAttemptLocked();
                    expireNow = true;
                } else {
                    this.scheduleSplashscreenTimeoutLocked(remainingMs, this.launchSplashInstallStarted);
                }
            } else if (this.isDirectUpdateEligibleForLaunchSplashTimeout()) {
                if (this.autoSplashscreenTimeout != null && this.autoSplashscreenTimeout > 0) {
                    this.launchSplashAttemptActive = true;
                    this.launchSplashInstallStarted = false;
                    this.launchSplashDeadlineMs = this.monotonicNowMs() + this.autoSplashscreenTimeout;
                    this.scheduleSplashscreenTimeoutLocked(this.autoSplashscreenTimeout, false);
                }
            }
        }
        if (expireNow) {
            logger.info("autoSplashscreen timeout reached, hiding splashscreen");
            this.hideSplashscreen();
        }
    }

    boolean hasSplashscreenTimeoutScheduledForTesting() {
        synchronized (this.splashscreenTimeoutLock) {
            return this.splashscreenTimeoutRunnable != null;
        }
    }

    void scheduleLaunchSplashscreenTimeoutIfNeededForTesting() {
        this.scheduleLaunchSplashscreenTimeoutIfNeeded();
    }

    private void scheduleSplashscreenTimeout() {
        if (this.autoSplashscreenTimeout == null || this.autoSplashscreenTimeout <= 0 || this.appInBackground) {
            return;
        }

        synchronized (this.splashscreenTimeoutLock) {
            if (this.appInBackground) {
                return;
            }
            this.launchSplashAttemptActive = true;
            this.launchSplashInstallStarted = false;
            this.launchSplashDeadlineMs = this.monotonicNowMs() + this.autoSplashscreenTimeout;
            this.scheduleSplashscreenTimeoutLocked(this.autoSplashscreenTimeout, false);
        }
    }

    private void scheduleSplashscreenTimeoutLocked(final long delayMs, final boolean installStarted) {
        if (delayMs <= 0L || this.appInBackground) {
            return;
        }
        if (this.splashscreenTimeoutRunnable != null) {
            this.mainHandler.removeCallbacks(this.splashscreenTimeoutRunnable);
            this.splashscreenTimeoutRunnable = null;
        }
        final SplashscreenTimeout runnable = new SplashscreenTimeout();
        runnable.installStarted = installStarted;
        this.splashscreenTimeoutRunnable = runnable;
        this.mainHandler.postDelayed(runnable, delayMs);
    }

    private void expireLaunchSplashAttemptLocked() {
        final boolean installStarted = this.launchSplashInstallStarted;
        this.splashscreenTimeoutRunnable = null;
        this.launchSplashAttemptActive = false;
        this.launchSplashInstallStarted = false;
        this.launchSplashDeadlineMs = 0L;
        this.splashscreenTimeoutGeneration++;
        this.autoSplashscreenTimedOut = true;
        if (!installStarted && this.implementation != null) {
            this.implementation.directUpdate = false;
        }
    }

    private final class SplashscreenTimeout implements Runnable {

        private boolean installStarted;

        @Override
        public void run() {
            synchronized (splashscreenTimeoutLock) {
                if (splashscreenTimeoutRunnable != this) {
                    return;
                }
                if (this.installStarted) {
                    launchSplashInstallStarted = true;
                }
                expireLaunchSplashAttemptLocked();
            }
            logger.info("autoSplashscreen timeout reached, hiding splashscreen");
            hideSplashscreen();
        }
    }

    private long getSplashscreenTimeoutGeneration() {
        synchronized (this.splashscreenTimeoutLock) {
            return this.splashscreenTimeoutGeneration;
        }
    }

    private void pauseSplashscreenTimeoutLocked() {
        if (this.splashscreenTimeoutRunnable != null) {
            this.mainHandler.removeCallbacks(this.splashscreenTimeoutRunnable);
            this.splashscreenTimeoutRunnable = null;
        }
    }

    private void cancelSplashscreenTimeout() {
        synchronized (this.splashscreenTimeoutLock) {
            this.pauseSplashscreenTimeoutLocked();
            this.launchSplashAttemptActive = false;
            this.launchSplashInstallStarted = false;
            this.launchSplashDeadlineMs = 0L;
        }
    }

    private boolean claimDirectUpdateInstall(final long timeoutGeneration, final BundleInfo candidate) {
        synchronized (this.automaticInstallLock) {
            if (this.automaticInstallInProgress || this.watchdogRollbackInProgress) {
                return false;
            }
            final java.util.function.BooleanSupplier admitInstall = () ->
                this.implementation.clearNextBundleForDirectInstall(candidate, () ->
                    this.beginDirectUpdateInstallBeforeTimeout(timeoutGeneration)
                );
            if (!(candidate.isBuiltin() ? this.implementation.admitBuiltinInstall(admitInstall) : admitInstall.getAsBoolean())) {
                return false;
            }
            this.automaticInstallInProgress = true;
            this.automaticInstallPageGeneration = -1;
            return true;
        }
    }

    private boolean beginDirectUpdateInstallBeforeTimeout(final long timeoutGeneration) {
        synchronized (this.splashscreenTimeoutLock) {
            if (!this.isDirectUpdateCurrentlyAllowed(true, timeoutGeneration)) {
                return false;
            }
            // Keep the hide deadline while an admitted install waits for JS readiness.
            if (this.launchSplashAttemptActive) {
                this.launchSplashInstallStarted = true;
            }
            if (this.splashscreenTimeoutRunnable != null) {
                this.splashscreenTimeoutRunnable.installStarted = true;
            }
            return true;
        }
    }

    private boolean checkIfRecentlyInstalledOrUpdated() {
        String currentVersion = this.currentBuildVersion;
        String lastKnownVersion = this.getStoredNativeBuildVersion();

        if (lastKnownVersion.isEmpty()) {
            // First time running, consider it as recently installed
            return true;
        } else if (!lastKnownVersion.equals(currentVersion)) {
            // Version changed, consider it as recently updated
            return true;
        }

        return false;
    }

    static boolean shouldClearPersistedDefaultChannel(
        final boolean persistDefaultChannelOnReinstall,
        final boolean resetWhenUpdate,
        final boolean nativeBuildVersionChanged,
        final boolean restoredReinstall
    ) {
        return !persistDefaultChannelOnReinstall && (restoredReinstall || (resetWhenUpdate && nativeBuildVersionChanged));
    }

    static boolean clearPersistedDefaultChannel(final SharedPreferences.Editor editor) {
        editor.remove(DEFAULT_CHANNEL_PREF_KEY);
        editor.remove(DEFAULT_CHANNEL_FROM_SET_CHANNEL_PREF_KEY);
        editor.remove(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_PREF_KEY);
        editor.remove(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_WAS_SET_PREF_KEY);
        return editor.commit();
    }

    private File defaultChannelInstallMarker() {
        return new File(this.getContext().getNoBackupFilesDir(), DEFAULT_CHANNEL_INSTALL_MARKER_FILE);
    }

    static boolean invalidateDefaultChannelInstallMarker(final File marker) {
        return !marker.exists() || marker.delete();
    }

    private boolean isRestoredReinstall() {
        return isRestoredReinstall(
            this.defaultChannelInstallMarker(),
            this.prefs.getBoolean(DEFAULT_CHANNEL_INSTALL_MARKER_PREF_KEY, false)
        );
    }

    static boolean isRestoredReinstall(final File marker, final boolean markerWasCreated) {
        return markerWasCreated && !marker.exists();
    }

    private void prepareDefaultChannelInstallMarker() {
        prepareDefaultChannelInstallMarker(
            this.defaultChannelInstallMarker(),
            this.prefs.getBoolean(DEFAULT_CHANNEL_INSTALL_MARKER_PREF_KEY, false),
            this.editPrefs(),
            this.logger
        );
    }

    static void prepareDefaultChannelInstallMarker(
        final File marker,
        final boolean markerWasCreated,
        final SharedPreferences.Editor editor,
        final Logger logger
    ) {
        if (!marker.exists()) {
            try {
                if (!marker.createNewFile() && !marker.exists()) {
                    throw new IOException("Marker file was not created");
                }
            } catch (final IOException e) {
                logger.warn("Cannot create default channel install marker: " + e.getMessage());
                editor.remove(DEFAULT_CHANNEL_INSTALL_MARKER_PREF_KEY);
                editor.commit();
                return;
            }
        }
        if (!markerWasCreated) {
            editor.putBoolean(DEFAULT_CHANNEL_INSTALL_MARKER_PREF_KEY, true);
            editor.apply();
        }
    }

    private boolean hasNativeBuildVersionChanged() {
        final String lastKnownVersion = this.getStoredNativeBuildVersion();
        return !lastKnownVersion.isEmpty() && !lastKnownVersion.equals(this.currentBuildVersion);
    }

    void reportNativeVersionStatsIfChanged() {
        if (this.implementation == null || this.prefs == null) {
            return;
        }

        this.reportNativeVersionStatsIfChanged(
            this.implementation.versionBuild,
            this.implementation.versionCode,
            this.implementation.versionOs
        );
    }

    void reportNativeVersionStatsIfChanged(
        final String currentVersionBuild,
        final String currentVersionCode,
        final String currentVersionOs
    ) {
        if (this.implementation == null || this.prefs == null) {
            return;
        }

        final String normalizedVersionBuild = this.normalizedStatsValue(currentVersionBuild);
        final String normalizedVersionCode = this.normalizedStatsValue(currentVersionCode);
        final String normalizedVersionOs = this.normalizedStatsValue(currentVersionOs);
        final String previousVersionOs = this.prefs.getString(LAST_VERSION_OS_PREF_KEY, "");
        final String previousVersionBuild = this.prefs.getString(LAST_VERSION_BUILD_PREF_KEY, "");
        final String previousVersionCode = this.prefs.getString(LAST_VERSION_CODE_PREF_KEY, "");
        final boolean osVersionChanged =
            !normalizedVersionOs.isEmpty() &&
            previousVersionOs != null &&
            !previousVersionOs.isEmpty() &&
            !previousVersionOs.equals(normalizedVersionOs);

        if (osVersionChanged) {
            final Map<String, String> metadata = new HashMap<>();
            metadata.put("previous_version_os", previousVersionOs);
            metadata.put("current_version_os", normalizedVersionOs);
            this.implementation.sendStats(
                OS_VERSION_CHANGED_ACTION,
                this.implementation.getCurrentBundle().getVersionName(),
                "",
                metadata,
                () -> this.persistLastVersionOs(normalizedVersionOs)
            );
        }

        final boolean hasPreviousNativeVersion =
            (previousVersionBuild != null && !previousVersionBuild.isEmpty()) ||
            (previousVersionCode != null && !previousVersionCode.isEmpty());
        final boolean nativeVersionChanged =
            hasPreviousNativeVersion &&
            (!Objects.equals(previousVersionBuild, normalizedVersionBuild) || !Objects.equals(previousVersionCode, normalizedVersionCode));

        if (nativeVersionChanged) {
            final Map<String, String> metadata = new HashMap<>();
            metadata.put("previous_version_build", previousVersionBuild == null ? "" : previousVersionBuild);
            metadata.put("current_version_build", normalizedVersionBuild);
            metadata.put("previous_version_code", previousVersionCode == null ? "" : previousVersionCode);
            metadata.put("current_version_code", normalizedVersionCode);
            this.implementation.sendStats(
                NATIVE_APP_VERSION_CHANGED_ACTION,
                this.implementation.getCurrentBundle().getVersionName(),
                "",
                metadata,
                () -> this.persistLastNativeAppVersion(normalizedVersionBuild, normalizedVersionCode)
            );
        }

        if (!osVersionChanged || !nativeVersionChanged) {
            final SharedPreferences.Editor localEditor = this.editPrefs();
            if (localEditor != null) {
                if (!osVersionChanged) {
                    localEditor.putString(LAST_VERSION_OS_PREF_KEY, normalizedVersionOs);
                }
                if (!nativeVersionChanged) {
                    localEditor.putString(LAST_VERSION_BUILD_PREF_KEY, normalizedVersionBuild);
                    localEditor.putString(LAST_VERSION_CODE_PREF_KEY, normalizedVersionCode);
                }
                localEditor.apply();
            }
        }
    }

    private void persistLastVersionOs(final String versionOs) {
        final SharedPreferences.Editor localEditor = this.editPrefs();
        if (localEditor == null) {
            return;
        }

        localEditor.putString(LAST_VERSION_OS_PREF_KEY, versionOs);
        localEditor.apply();
    }

    private void persistLastNativeAppVersion(final String versionBuild, final String versionCode) {
        final SharedPreferences.Editor localEditor = this.editPrefs();
        if (localEditor == null) {
            return;
        }

        localEditor.putString(LAST_VERSION_BUILD_PREF_KEY, versionBuild);
        localEditor.putString(LAST_VERSION_CODE_PREF_KEY, versionCode);
        localEditor.apply();
    }

    private String normalizedStatsValue(final String value) {
        return value == null ? "" : value;
    }

    private void reportPreviousAppExitReasons() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || this.implementation == null || this.implementation.statsUrl.isEmpty()) {
            return;
        }

        AndroidAppExitReporter.reportPreviousAppExitReasons(
            this.getContext(),
            this.prefs,
            this.implementation,
            this.logger,
            LAST_REPORTED_APP_EXIT_TIMESTAMP_PREF_KEY
        );
    }

    static String statsActionForApplicationExitReason(final int reason) {
        switch (reason) {
            case APPLICATION_EXIT_REASON_CRASH:
                return "app_crash";
            case APPLICATION_EXIT_REASON_CRASH_NATIVE:
                return "app_crash_native";
            case APPLICATION_EXIT_REASON_ANR:
                return "app_anr";
            case APPLICATION_EXIT_REASON_LOW_MEMORY:
                return "app_killed_low_memory";
            case APPLICATION_EXIT_REASON_EXCESSIVE_RESOURCE_USAGE:
                return "app_killed_excessive_resource_usage";
            case APPLICATION_EXIT_REASON_INITIALIZATION_FAILURE:
                return "app_initialization_failure";
            default:
                return null;
        }
    }

    static String applicationExitReasonName(final int reason) {
        switch (reason) {
            case APPLICATION_EXIT_REASON_EXIT_SELF:
                return "exit_self";
            case APPLICATION_EXIT_REASON_SIGNALED:
                return "signaled";
            case APPLICATION_EXIT_REASON_LOW_MEMORY:
                return "low_memory";
            case APPLICATION_EXIT_REASON_CRASH:
                return "crash";
            case APPLICATION_EXIT_REASON_CRASH_NATIVE:
                return "crash_native";
            case APPLICATION_EXIT_REASON_ANR:
                return "anr";
            case APPLICATION_EXIT_REASON_INITIALIZATION_FAILURE:
                return "initialization_failure";
            case APPLICATION_EXIT_REASON_PERMISSION_CHANGE:
                return "permission_change";
            case APPLICATION_EXIT_REASON_EXCESSIVE_RESOURCE_USAGE:
                return "excessive_resource_usage";
            case APPLICATION_EXIT_REASON_USER_REQUESTED:
                return "user_requested";
            case APPLICATION_EXIT_REASON_DEPENDENCY_DIED:
                return "dependency_died";
            default:
                return "unknown";
        }
    }

    static String truncateStatsMetadataValue(final String value, final int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private void installWebViewStatsReporter() {
        if (this.bridge == null || this.bridge.getWebView() == null || this.webViewStatsListener != null) {
            return;
        }

        final android.webkit.WebView webView = this.bridge.getWebView();
        final String script = buildWebViewStatsReporterScript();
        this.installDocumentStartWebViewStatsReporter(webView, script);

        this.webViewStatsListener = new WebViewListener() {
            @Override
            public void onPageStarted(final android.webkit.WebView view) {
                CapacitorUpdaterPlugin.this.handleWebViewPageStarted(view);
                if (!CapacitorUpdaterPlugin.this.isCoveredByDocumentStartWebViewStatsReporter(view)) {
                    CapacitorUpdaterPlugin.this.evaluateWebViewStatsReporterScript(view, script);
                }
            }

            @Override
            public void onPageLoaded(final android.webkit.WebView view) {
                CapacitorUpdaterPlugin.this.reportWebViewPageLoaded(view);
                if (!CapacitorUpdaterPlugin.this.isCoveredByDocumentStartWebViewStatsReporter(view)) {
                    CapacitorUpdaterPlugin.this.evaluateWebViewStatsReporterScript(view, script);
                }
            }
        };

        this.bridge.addWebViewListener(this.webViewStatsListener);
        this.installWebViewRenderProcessGoneReporter();
        this.evaluateWebViewStatsReporterScript(webView, script);
    }

    private void installWebViewRenderProcessGoneReporter() {
        if (this.webViewRenderProcessGoneListener != null) {
            return;
        }
        this.webViewRenderProcessGoneListener = new WebViewListener() {
            @Override
            public boolean onRenderProcessGone(final android.webkit.WebView view, final RenderProcessGoneDetail detail) {
                final Map<String, String> metadata = CapacitorUpdaterPlugin.this.buildWebViewRenderProcessGoneMetadata(detail);
                CapacitorUpdaterPlugin.this.persistPendingWebViewRenderProcessGone(metadata);
                return false;
            }
        };
        this.bridge.addWebViewListener(this.webViewRenderProcessGoneListener);
    }

    static String extractOrigin(final String url) {
        if (url == null || url.isEmpty()) {
            return null;
        }
        try {
            final java.net.URI uri = new java.net.URI(url);
            final String scheme = uri.getScheme();
            final String host = uri.getHost();
            if (scheme == null || scheme.isEmpty() || host == null || host.isEmpty()) {
                return null;
            }
            final StringBuilder origin = new StringBuilder(scheme.length() + host.length() + 10);
            origin.append(scheme.toLowerCase(java.util.Locale.ROOT)).append("://").append(host.toLowerCase(java.util.Locale.ROOT));
            if (uri.getPort() != -1) {
                origin.append(':').append(uri.getPort());
            }
            return origin.toString();
        } catch (final Exception ignored) {
            // Unparseable URLs conservatively fall back to evaluateJavascript.
            return null;
        }
    }

    boolean isCoveredByDocumentStartWebViewStatsReporter(final android.webkit.WebView view) {
        if (view == null || this.webViewStatsScriptHandler == null) {
            return false;
        }
        final java.lang.ref.WeakReference<android.webkit.WebView> registeredRef = this.webViewStatsScriptWebView;
        final Set<String> allowedOrigins = this.webViewStatsScriptAllowedOrigins;
        if (registeredRef == null || registeredRef.get() != view || allowedOrigins == null || allowedOrigins.isEmpty()) {
            return false;
        }
        final String currentOrigin = extractOrigin(view.getUrl());
        return currentOrigin != null && allowedOrigins.contains(currentOrigin);
    }

    private void installDocumentStartWebViewStatsReporter(final android.webkit.WebView webView, final String script) {
        try {
            if (!isDocumentStartScriptSupported() || this.bridge == null || this.bridge.getAppUrl() == null) {
                return;
            }

            final String allowedOrigin = Uri.parse(this.bridge.getAppUrl())
                .buildUpon()
                .path(null)
                .fragment(null)
                .clearQuery()
                .build()
                .toString();
            final String normalizedOrigin = extractOrigin(allowedOrigin);
            final Set<String> allowedOrigins = java.util.Collections.singleton(normalizedOrigin != null ? normalizedOrigin : allowedOrigin);
            final Object previousHandler = this.webViewStatsScriptHandler;
            this.webViewStatsScriptHandler = null;
            this.webViewStatsScriptWebView = null;
            this.webViewStatsScriptAllowedOrigins = null;
            this.removeScriptHandler(previousHandler);
            final Object handler = this.addDocumentStartJavaScript(webView, script, allowedOrigin);
            if (handler != null) {
                this.webViewStatsScriptWebView = new java.lang.ref.WeakReference<>(webView);
                this.webViewStatsScriptAllowedOrigins = allowedOrigins;
                this.webViewStatsScriptHandler = handler;
            }
        } catch (final Exception e) {
            logger.debug("Unable to install document-start WebView stats reporter: " + e.getMessage());
        }
    }

    private void evaluateWebViewStatsReporterScript(final android.webkit.WebView webView, final String script) {
        if (webView == null) {
            return;
        }

        this.mainHandler.post(() -> {
            try {
                webView.evaluateJavascript(script, null);
            } catch (final Exception e) {
                logger.debug("Unable to evaluate WebView stats reporter: " + e.getMessage());
            }
        });
    }

    private void reportAppLaunchStart() {
        if (
            this.implementation == null ||
            this.implementation.statsUrl == null ||
            this.implementation.statsUrl.isEmpty() ||
            this.launchStartReported
        ) {
            return;
        }

        this.launchStartReported = true;
        final BundleInfo current = this.implementation.getCurrentBundle();
        final Map<String, String> metadata = new HashMap<>();
        metadata.put("launch_started_at", Long.toString(this.launchStartedAtMs));
        metadata.put("source", "plugin_load");
        this.implementation.sendStats("app_launch_start", current == null ? "" : current.getVersionName(), "", metadata);
    }

    private void reportAppLaunchReady(final BundleInfo bundle) {
        synchronized (this.launchReportLock) {
            if (
                this.implementation == null ||
                this.implementation.statsUrl == null ||
                this.implementation.statsUrl.isEmpty() ||
                this.launchReadyReported ||
                this.launchTimeoutReported
            ) {
                return;
            }
            this.launchReadyReported = true;
        }
        final Map<String, String> metadata = new HashMap<>();
        metadata.put("duration_ms", Long.toString(Math.max(0, System.currentTimeMillis() - this.launchStartedAtMs)));
        metadata.put("launch_started_at", Long.toString(this.launchStartedAtMs));
        metadata.put("source", "notify_app_ready");
        this.implementation.sendStats("app_launch_ready", bundle == null ? "" : bundle.getVersionName(), "", metadata);
    }

    private void reportAppLaunchTimeout(final BundleInfo bundle) {
        synchronized (this.launchReportLock) {
            if (
                this.implementation == null ||
                this.implementation.statsUrl == null ||
                this.implementation.statsUrl.isEmpty() ||
                this.launchReadyReported ||
                this.launchTimeoutReported
            ) {
                return;
            }
            this.launchTimeoutReported = true;
        }
        final Map<String, String> metadata = new HashMap<>();
        metadata.put("duration_ms", Long.toString(Math.max(0, System.currentTimeMillis() - this.launchStartedAtMs)));
        metadata.put("launch_started_at", Long.toString(this.launchStartedAtMs));
        metadata.put("timeout_ms", Long.toString(this.resolveAppReadyCheckTimeoutMs()));
        metadata.put("source", "app_ready_timeout");
        this.implementation.sendStats("app_launch_timeout", bundle == null ? "" : bundle.getVersionName(), "", metadata);
    }

    private void reportWebViewPageLoaded(final android.webkit.WebView view) {
        if (this.implementation == null || this.implementation.statsUrl == null || this.implementation.statsUrl.isEmpty()) {
            return;
        }

        final Map<String, String> metadata = new HashMap<>();
        metadata.put("source", "android_webview_listener");
        final long pageStartedAt = this.webViewPageStartedAtMs;
        if (pageStartedAt > 0) {
            metadata.put("duration_ms", Long.toString(Math.max(0, System.currentTimeMillis() - pageStartedAt)));
            metadata.put("page_started_at", Long.toString(pageStartedAt));
        }
        if (view != null && view.getUrl() != null && !view.getUrl().isEmpty()) {
            metadata.put("href", truncateStatsMetadataValue(sanitizeStatsMetadataUrl(view.getUrl()), 512));
        }
        this.reportWebViewStats("webview_page_loaded", metadata);
    }

    private Map<String, String> buildWebViewRenderProcessGoneMetadata(final Object detailObj) {
        final Map<String, String> metadata = new HashMap<>();
        metadata.put("error_type", "render_process_gone");
        metadata.put("source", "android_on_render_process_gone");
        metadata.put("timestamp", Long.toString(System.currentTimeMillis()));
        if (detailObj instanceof RenderProcessGoneDetail) {
            final RenderProcessGoneDetail detail = (RenderProcessGoneDetail) detailObj;
            metadata.put("did_crash", Boolean.toString(detail.didCrash()));
            metadata.put("renderer_priority_at_exit", Integer.toString(detail.rendererPriorityAtExit()));
        }
        return metadata;
    }

    private void persistPendingWebViewRenderProcessGone(final Map<String, String> metadata) {
        try {
            final JSONObject json = new JSONObject(metadata);
            this.prefs.edit().putString(LAST_WEBVIEW_RENDER_PROCESS_GONE_PREF_KEY, json.toString()).commit();
        } catch (final Exception e) {
            logger.debug("Unable to persist WebView render process crash metadata: " + e.getMessage());
        }
    }

    private void reportPreviousWebViewRenderProcessGone() {
        if (this.implementation == null || this.implementation.statsUrl.isEmpty()) {
            return;
        }

        final String rawMetadata = this.prefs.getString(LAST_WEBVIEW_RENDER_PROCESS_GONE_PREF_KEY, "");
        if (rawMetadata == null || rawMetadata.isEmpty()) {
            return;
        }

        try {
            final Map<String, String> metadata = jsonObjectToStringMap(new JSONObject(rawMetadata));
            metadata.put("reported_after_restart", "true");
            this.reportWebViewStats("webview_render_process_gone", metadata);
            this.prefs.edit().remove(LAST_WEBVIEW_RENDER_PROCESS_GONE_PREF_KEY).apply();
        } catch (final JSONException e) {
            this.prefs.edit().remove(LAST_WEBVIEW_RENDER_PROCESS_GONE_PREF_KEY).apply();
        }
    }

    private static Map<String, String> jsonObjectToStringMap(final JSONObject json) throws JSONException {
        final Map<String, String> map = new HashMap<>();
        final JSONArray names = json.names();
        if (names == null) {
            return map;
        }

        for (int i = 0; i < names.length(); i++) {
            final String key = names.getString(i);
            final String value = json.optString(key, "");
            if (!value.isEmpty()) {
                map.put(key, value);
            }
        }
        return map;
    }

    private static JSObject jsonObjectToJSObject(final JSONObject json) throws JSONException {
        final JSObject ret = new JSObject();
        final JSONArray names = json.names();
        if (names == null) {
            return ret;
        }
        for (int i = 0; i < names.length(); i++) {
            final String key = names.getString(i);
            ret.put(key, json.get(key));
        }
        return ret;
    }

    @PluginMethod
    public void reportWebViewError(final PluginCall call) {
        final JSObject data = call.getData();
        this.reportWebViewStats(
            statsActionForWebViewErrorType(data.optString("type", "javascript_error")),
            buildWebViewErrorMetadata(data)
        );
        call.resolve();
    }

    private void reportWebViewStats(final String action, final Map<String, String> metadata) {
        if (this.implementation == null) {
            return;
        }

        final BundleInfo current = this.implementation.getCurrentBundle();
        final String versionName = current == null ? "" : current.getVersionName();
        this.implementation.sendStats(action, versionName, "", metadata);
    }

    static String statsActionForWebViewErrorType(final String type) {
        switch (type) {
            case "unhandled_rejection":
                return "webview_unhandled_rejection";
            case "resource_error":
                return "webview_resource_error";
            case "security_policy_violation":
                return "webview_security_policy_violation";
            case "webview_unclean_restart":
                return "webview_unclean_restart";
            case "render_process_gone":
                return "webview_render_process_gone";
            case "web_content_process_terminated":
                return "webview_content_process_terminated";
            case "webview_dom_content_loaded":
                return "webview_dom_content_loaded";
            case "webview_page_loaded":
                return "webview_page_loaded";
            case "javascript_error":
            default:
                return "webview_javascript_error";
        }
    }

    static Map<String, String> buildWebViewErrorMetadata(final JSObject data) {
        final Map<String, String> metadata = new HashMap<>();
        putStatsMetadataValue(metadata, "error_type", data.optString("type", "javascript_error"), 64);
        putStatsMetadataValue(metadata, "message", data.optString("message", ""), 1024);
        putStatsMetadataValue(metadata, "source", sanitizeStatsMetadataUrl(data.optString("source", "")), 512);
        putStatsMetadataValue(metadata, "line", data.optString("line", data.optString("lineno", "")), 32);
        putStatsMetadataValue(metadata, "column", data.optString("column", data.optString("colno", "")), 32);
        putStatsMetadataValue(metadata, "stack", data.optString("stack", ""), 2048);
        putStatsMetadataValue(metadata, "tag_name", data.optString("tag_name", ""), 64);
        putStatsMetadataValue(metadata, "href", sanitizeStatsMetadataUrl(data.optString("href", "")), 512);
        putStatsMetadataValue(metadata, "user_agent", data.optString("user_agent", ""), 256);
        putStatsMetadataValue(metadata, "session_id", data.optString("session_id", ""), 128);
        putStatsMetadataValue(metadata, "duration_ms", data.optString("duration_ms", ""), 32);
        putStatsMetadataValue(metadata, "page_started_at", data.optString("page_started_at", ""), 64);
        putStatsMetadataValue(metadata, "previous_session_id", data.optString("previous_session_id", ""), 128);
        putStatsMetadataValue(metadata, "previous_href", sanitizeStatsMetadataUrl(data.optString("previous_href", "")), 512);
        putStatsMetadataValue(metadata, "previous_started_at", data.optString("previous_started_at", ""), 64);
        putStatsMetadataValue(metadata, "previous_updated_at", data.optString("previous_updated_at", ""), 64);
        return metadata;
    }

    private static void putStatsMetadataValue(
        final Map<String, String> metadata,
        final String key,
        final String value,
        final int maxLength
    ) {
        if (value == null || value.isEmpty()) {
            return;
        }

        metadata.put(key, truncateStatsMetadataValue(value, maxLength));
    }

    static String sanitizeStatsMetadataUrl(final String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }

        try {
            final java.net.URI uri = new java.net.URI(value);
            if (uri.getScheme() != null && uri.getHost() != null) {
                final String path = sanitizeStatsMetadataUrlPath(uri.getPath());
                return new java.net.URI(
                    uri.getScheme(),
                    null,
                    uri.getHost(),
                    uri.getPort(),
                    path.isEmpty() ? null : path,
                    null,
                    null
                ).toString();
            }
        } catch (Exception ignored) {}

        try {
            final Uri uri = Uri.parse(value);
            if (uri.getScheme() != null && uri.getHost() != null) {
                final String host = stripUrlUserInfo(uri.getHost());
                if (host.isEmpty()) {
                    return stripUrlQueryAndFragment(value);
                }
                final StringBuilder authority = new StringBuilder(host);
                if (uri.getPort() != -1) {
                    authority.append(':').append(uri.getPort());
                }
                final Uri.Builder builder = new Uri.Builder().scheme(uri.getScheme()).authority(authority.toString());
                final String path = sanitizeStatsMetadataUrlPath(uri.getPath());
                if (!path.isEmpty()) {
                    builder.path(path);
                }
                return builder.build().toString();
            }
        } catch (Exception ignored) {}

        return stripUrlQueryAndFragment(value);
    }

    static String sanitizeStatsMetadataUrlPath(final String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }

        final int length = path.length();
        StringBuilder result = null;
        int lastCopied = 0;
        int start = 0;

        while (start < length) {
            final int slash = path.indexOf('/', start);
            final int end = slash >= 0 ? slash : length;
            if (isSensitiveUrlPathSegment(path, start, end)) {
                if (result == null) {
                    result = new StringBuilder(length + 8);
                }
                result.append(path, lastCopied, start);
                result.append("redacted");
                lastCopied = end;
            }
            if (slash < 0) {
                break;
            }
            start = slash + 1;
        }

        if (result == null) {
            return path;
        }
        result.append(path, lastCopied, length);
        return result.toString();
    }

    private static String stripUrlUserInfo(final String host) {
        if (host == null || host.isEmpty()) {
            return "";
        }

        final int userInfoIndex = host.lastIndexOf('@');
        if (userInfoIndex < 0) {
            return host;
        }
        return host.substring(userInfoIndex + 1);
    }

    static boolean isSensitiveUrlPathSegment(final String segment) {
        if (segment == null) {
            return false;
        }
        return isSensitiveUrlPathSegment(segment, 0, segment.length());
    }

    private static boolean isSensitiveUrlPathSegment(final CharSequence segment, final int start, final int end) {
        final int length = end - start;
        if (length < 6) {
            return false;
        }
        if (length == 36 && isUuidSegment(segment, start)) {
            return true;
        }
        boolean allDigits = true;
        for (int index = start; index < end; index++) {
            final char c = segment.charAt(index);
            if (c >= '0' && c <= '9') {
                continue;
            }
            allDigits = false;
            if (length < 16 || !isAsciiHexLetter(c)) {
                return false;
            }
        }
        return allDigits || length >= 16;
    }

    private static boolean isAsciiHexLetter(final char c) {
        return (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static boolean isAsciiHexDigit(final char c) {
        return (c >= '0' && c <= '9') || isAsciiHexLetter(c);
    }

    private static boolean isUuidSegment(final CharSequence segment, final int start) {
        if (
            segment.charAt(start + 8) != '-' ||
            segment.charAt(start + 13) != '-' ||
            segment.charAt(start + 18) != '-' ||
            segment.charAt(start + 23) != '-'
        ) {
            return false;
        }
        for (int offset = 0; offset < 36; offset++) {
            if (offset == 8 || offset == 13 || offset == 18 || offset == 23) {
                continue;
            }
            if (!isAsciiHexDigit(segment.charAt(start + offset))) {
                return false;
            }
        }
        return true;
    }

    private static String stripUrlQueryAndFragment(final String value) {
        int end = value.length();
        final int queryIndex = value.indexOf('?');
        final int fragmentIndex = value.indexOf('#');
        if (queryIndex >= 0) {
            end = Math.min(end, queryIndex);
        }
        if (fragmentIndex >= 0) {
            end = Math.min(end, fragmentIndex);
        }
        return value.substring(0, end);
    }

    // Bound URLs at path boundaries so native redaction always sees complete segments.
    static String buildWebViewStatsReporterScript() {
        return (
            "(function(){" +
            "if(window.__capgoWebViewErrorReporterInstalled){return;}" +
            "window.__capgoWebViewErrorReporterInstalled=true;" +
            "var maxReports=20,sentReports=0,queue=[],seen={};" +
            "var sessionKey='CapacitorUpdater.webViewSession';" +
            "var sessionId=String(Date.now())+'-'+Math.random().toString(36).slice(2);" +
            "function boundedUrl(value){" +
            "var end=value.search(/[?#]/);if(end>=0){value=value.slice(0,end);}" +
            "if(value.length<=2048||value.charAt(2048)==='/'){return value.slice(0,2048);}" +
            "var prefix=value.slice(0,value.lastIndexOf('/',2047)+1);" +
            "return prefix==='//'||prefix.endsWith('://')?'':prefix;}" +
            "function c(value,limit){return value.length>limit?value.slice(0,limit):value;}" +
            "function s(value){try{if(value===undefined){return '';}if(value===null){return 'null';}if(typeof value==='string'){return value;}if(value&&typeof value.message==='string'){return value.message;}return String(value);}catch(_){return '';}}" +
            "function stack(value){try{return value&&value.stack?String(value.stack):'';}catch(_){return '';}}" +
            "function h(parts){var a=2166136261,b=5381,len=0;for(var p=0;p<parts.length;p++){var str=parts[p]||'';len+=str.length;for(var i=0;i<str.length;i++){var ch=str.charCodeAt(i);a=Math.imul(a^ch,16777619);b=(Math.imul(b,33)^ch)>>>0;}a=Math.imul(a^124,16777619);b=(Math.imul(b,33)^124)>>>0;}return (a>>>0).toString(16)+'-'+(b>>>0).toString(16)+'-'+len;}" +
            "function updater(){var cap=window.Capacitor;if(!cap||!cap.Plugins){return null;}return cap.Plugins.CapacitorUpdater||null;}" +
            "function flush(){var plugin=updater();if(!plugin||typeof plugin.reportWebViewError!=='function'){return false;}while(queue.length){var payload=queue.shift();try{var result=plugin.reportWebViewError(payload);if(result&&typeof result.catch==='function'){result.catch(function(){});}}catch(_){}}return true;}" +
            "var retries=0;function scheduleFlush(){if(flush()){return;}if(retries++<40){setTimeout(scheduleFlush,250);}}" +
            "function send(payload){try{if(sentReports>=maxReports){return;}var key=h([payload.type,payload.message,payload.source,payload.line,payload.column,payload.tag_name,payload.stack]);if(seen[key]){return;}seen[key]=true;if(payload.message){payload.message=c(payload.message,2048);}if(payload.source){payload.source=boundedUrl(payload.source);}if(payload.stack){payload.stack=c(payload.stack,4096);}if(payload.tag_name){payload.tag_name=c(payload.tag_name,2048);}if(payload.previous_href){payload.previous_href=boundedUrl(payload.previous_href);}if(payload.previous_session_id){payload.previous_session_id=c(payload.previous_session_id,2048);}payload.href=boundedUrl(payload.href||location.href||'');payload.user_agent=c(navigator.userAgent||'',2048);payload.session_id=sessionId;sentReports+=1;queue.push(payload);scheduleFlush();}catch(_){}}" +
            "function readSession(){try{return JSON.parse(localStorage.getItem(sessionKey)||'null')||null;}catch(_){return null;}}" +
            "function writeSession(active){try{localStorage.setItem(sessionKey,JSON.stringify({id:sessionId,active:active,href:location.href||'',started_at:window.__capgoWebViewSessionStartedAt,updated_at:String(Date.now())}));}catch(_){}}" +
            "window.__capgoWebViewSessionStartedAt=String(Date.now());" +
            "var previous=readSession();" +
            "if(previous&&previous.active){send({type:'webview_unclean_restart',message:'WebView restarted without a clean page unload',previous_session_id:s(previous.id),previous_href:s(previous.href),previous_started_at:s(previous.started_at),previous_updated_at:s(previous.updated_at)});}" +
            "writeSession(true);" +
            "setInterval(function(){writeSession(true);},15000);" +
            "function pageDuration(){var started=Number(window.__capgoWebViewSessionStartedAt||Date.now());return String(Math.max(0,Date.now()-started));}" +
            "function markClean(){writeSession(false);}" +
            "window.addEventListener('pagehide',markClean,true);" +
            "window.addEventListener('beforeunload',markClean,true);" +
            "window.addEventListener('error',function(event){if(sentReports>=maxReports){return;}var target=event&&event.target;if(target&&target!==window&&(target.src||target.href)){send({type:'resource_error',message:'Resource failed to load',source:s(target.src||target.href),tag_name:s(target.tagName)});return;}send({type:'javascript_error',message:s((event&&event.message)||(event&&event.error)),source:s(event&&event.filename),line:s(event&&event.lineno),column:s(event&&event.colno),stack:stack(event&&event.error)});},true);" +
            "window.addEventListener('unhandledrejection',function(event){if(sentReports>=maxReports){return;}var reason=event&&event.reason;send({type:'unhandled_rejection',message:s(reason),stack:stack(reason)});},true);" +
            "document.addEventListener('securitypolicyviolation',function(event){if(sentReports>=maxReports){return;}send({type:'security_policy_violation',message:s(event&&event.violatedDirective),source:s(event&&event.blockedURI)});},true);" +
            "document.addEventListener('DOMContentLoaded',function(){send({type:'webview_dom_content_loaded',message:'WebView DOM content loaded',duration_ms:pageDuration(),page_started_at:String(window.__capgoWebViewSessionStartedAt)});},true);" +
            "document.addEventListener('deviceready',scheduleFlush,false);" +
            "setTimeout(scheduleFlush,0);" +
            "})();"
        );
    }

    private boolean shouldUseDirectUpdate() {
        if (!Boolean.TRUE.equals(this.autoUpdate) || AUTO_UPDATE_MODE_ONLY_DOWNLOAD.equals(this.autoUpdateMode)) {
            return false;
        }
        if (Boolean.TRUE.equals(this.autoSplashscreenTimedOut)) {
            return false;
        }
        switch (this.directUpdateMode) {
            case "false":
                return false;
            case "always":
                return true;
            case "atInstall":
                if (this.wasRecentlyInstalledOrUpdated) {
                    // Reset the flag after first use to prevent subsequent foreground events from using direct update
                    this.wasRecentlyInstalledOrUpdated = false;
                    return true;
                }
                return false;
            case "onLaunch":
                if (!this.onLaunchDirectUpdateUsed) {
                    return true;
                }
                return false;
            default:
                logger.error(
                    "Invalid directUpdateMode: \"" +
                        this.directUpdateMode +
                        "\". Supported values are: \"false\", \"always\", \"atInstall\", \"onLaunch\". Defaulting to \"false\" behavior."
                );
                return false;
        }
    }

    private void configureAutoUpdateModeFromConfig() {
        this.autoUpdateMode = autoUpdateModeFromConfig(this.getConfig(), logger);
        this.autoUpdate = isAutoUpdateModeEnabled(this.autoUpdateMode);
        this.directUpdateMode = directUpdateModeForAutoUpdateMode(this.autoUpdateMode);
        this.implementation.directUpdate = isDirectUpdateMode(this.directUpdateMode);
    }

    /**
     * builtinMinimum is on by default, except in preview container apps (allowPreview): their previews load other
     * apps' bundles, whose versions say nothing about the container's own native version. An explicit builtinMinimum
     * in the config always wins.
     */
    static boolean builtinMinimumFromConfig(final PluginConfig pluginConfig, final boolean allowPreview) {
        return pluginConfig.getBoolean("builtinMinimum", !allowPreview);
    }

    /** Resolves autoUpdate from the plugin config. Shared with the headless update check. */
    static String autoUpdateModeFromConfig(final PluginConfig pluginConfig, final Logger logger) {
        final JSONObject rawConfig = pluginConfig.getConfigJSON();
        if (logger != null && rawConfig != null && rawConfig.has(REMOVED_DIRECT_UPDATE_CONFIG_KEY)) {
            logger.error(REMOVED_DIRECT_UPDATE_CONFIG_MESSAGE);
        }
        final String rawConfiguredMode = pluginConfig.getString("autoUpdate", null);
        final String configuredMode = trimmedOrNull(rawConfiguredMode);
        if (configuredMode != null && !configuredMode.isEmpty() && !"true".equals(configuredMode) && !"false".equals(configuredMode)) {
            final String mode = normalizedAutoUpdateMode(configuredMode);
            if (!mode.equals(configuredMode) && logger != null) {
                logger.error(
                    "Invalid autoUpdate value: \"" +
                        configuredMode +
                        "\". Supported values are: true, false, \"off\", \"atBackground\", \"atInstall\", \"onLaunch\", \"always\", \"onlyDownload\". Defaulting to \"atBackground\"."
                );
            }
            return mode;
        }
        final boolean enabled =
            configuredMode != null ? "true".equals(configuredMode) : Boolean.TRUE.equals(pluginConfig.getBoolean("autoUpdate", true));
        return enabled ? AUTO_UPDATE_MODE_BACKGROUND : AUTO_UPDATE_MODE_OFF;
    }

    static String normalizedAutoUpdateMode(final String value) {
        if (value == null) {
            return AUTO_UPDATE_MODE_BACKGROUND;
        }
        switch (value) {
            case "false":
            case AUTO_UPDATE_MODE_OFF:
                return AUTO_UPDATE_MODE_OFF;
            case "true":
            case AUTO_UPDATE_MODE_BACKGROUND:
                return AUTO_UPDATE_MODE_BACKGROUND;
            case AUTO_UPDATE_MODE_INSTALL:
            case AUTO_UPDATE_MODE_LAUNCH:
            case AUTO_UPDATE_MODE_ALWAYS:
            case AUTO_UPDATE_MODE_ONLY_DOWNLOAD:
                return value;
            default:
                return AUTO_UPDATE_MODE_BACKGROUND;
        }
    }

    static String normalizedShakeMenuGesture(final String value) {
        if (value == null || value.trim().isEmpty()) {
            return SHAKE_MENU_GESTURE_SHAKE;
        }
        final String normalized = value.trim();
        if (SHAKE_MENU_GESTURE_THREE_FINGER_PINCH.equals(normalized)) {
            return SHAKE_MENU_GESTURE_THREE_FINGER_PINCH;
        }
        return SHAKE_MENU_GESTURE_SHAKE;
    }

    static boolean isSupportedShakeMenuGesture(final String value) {
        if (value == null) {
            return true;
        }
        final String normalized = value.trim();
        if (normalized.isEmpty()) {
            return false;
        }
        return SHAKE_MENU_GESTURE_SHAKE.equals(normalized) || SHAKE_MENU_GESTURE_THREE_FINGER_PINCH.equals(normalized);
    }

    /**
     * Events from the updater core that wait for a listener. In onlyDownload mode the app applies a fresh download
     * itself, so its updateAvailable must reach a listener that attaches later (as on iOS and the already-downloaded
     * path). Every other core event is delivered only to current listeners.
     */
    /** Forwards an event raised by {@link CapgoUpdater}, retaining it when {@link #retainsUpdaterEvent} says so. */
    void emitCoreEvent(final String eventName, final Map<String, Object> res) {
        this.notifyListeners(eventName, InternalUtils.mapToJSObject(res), this.retainsUpdaterEvent(eventName));
    }

    boolean retainsUpdaterEvent(final String eventName) {
        return "updateAvailable".equals(eventName) && AUTO_UPDATE_MODE_ONLY_DOWNLOAD.equals(this.autoUpdateMode);
    }

    static String directUpdateModeForAutoUpdateMode(final String autoUpdateMode) {
        switch (autoUpdateMode) {
            case AUTO_UPDATE_MODE_INSTALL:
            case AUTO_UPDATE_MODE_LAUNCH:
            case AUTO_UPDATE_MODE_ALWAYS:
                return autoUpdateMode;
            default:
                return "false";
        }
    }

    static boolean isAutoUpdateModeEnabled(final String autoUpdateMode) {
        return !AUTO_UPDATE_MODE_OFF.equals(autoUpdateMode);
    }

    static boolean shouldAutoUpdateModeSetNextBundle(final String autoUpdateMode) {
        return isAutoUpdateModeEnabled(autoUpdateMode) && !AUTO_UPDATE_MODE_ONLY_DOWNLOAD.equals(autoUpdateMode);
    }

    static boolean isDirectUpdateMode(final String directUpdateMode) {
        return (
            AUTO_UPDATE_MODE_INSTALL.equals(directUpdateMode) ||
            AUTO_UPDATE_MODE_LAUNCH.equals(directUpdateMode) ||
            AUTO_UPDATE_MODE_ALWAYS.equals(directUpdateMode)
        );
    }

    private boolean shouldAutoSetNextBundle() {
        return shouldAutoUpdateModeSetNextBundle(this.autoUpdateMode);
    }

    private boolean isDirectUpdateCurrentlyAllowed(final boolean plannedDirectUpdate, final long timeoutGeneration) {
        synchronized (this.splashscreenTimeoutLock) {
            if (
                !plannedDirectUpdate ||
                timeoutGeneration != this.splashscreenTimeoutGeneration ||
                Boolean.TRUE.equals(this.autoSplashscreenTimedOut)
            ) {
                return false;
            }
            if (this.launchSplashAttemptActive && this.monotonicNowMs() >= this.launchSplashDeadlineMs) {
                return false;
            }
            return true;
        }
    }

    static String normalizeConfiguredPublicKey(final String rawPublicKey) {
        if (rawPublicKey == null || rawPublicKey.isEmpty()) {
            return "";
        }
        final String trimmed = rawPublicKey.trim();
        // Preserve RSA validation failure for whitespace-only keys instead of silently disabling encryption.
        return trimmed.isEmpty() ? rawPublicKey : trimmed;
    }

    static boolean shouldConsumeOnLaunchDirectUpdate(final String directUpdateMode, final boolean plannedDirectUpdate) {
        return plannedDirectUpdate && "onLaunch".equals(directUpdateMode);
    }

    static int normalizedPeriodCheckDelayMs(final int valueSeconds) {
        final int normalizedSeconds = normalizedPeriodCheckDelaySeconds(valueSeconds);
        if (normalizedSeconds <= 0) {
            return 0;
        }
        final long delayMs = (long) normalizedSeconds * 1000L;
        return delayMs > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) delayMs;
    }

    static int normalizedPeriodCheckDelaySeconds(final int valueSeconds) {
        if (valueSeconds <= 0) {
            return 0;
        }
        return Math.max(600, valueSeconds);
    }

    private void consumeOnLaunchDirectUpdateAttempt(final boolean plannedDirectUpdate) {
        if (!shouldConsumeOnLaunchDirectUpdate(this.directUpdateMode, plannedDirectUpdate)) {
            return;
        }

        this.onLaunchDirectUpdateUsed = true;
    }

    /**
     * Test hook: sets an instant apply mode ("false", "always", "atInstall", "onLaunch") and the matching
     * autoUpdate mode, as if it came from the config.
     */
    void configureDirectUpdateModeForTesting(final String directUpdateMode, final boolean onLaunchDirectUpdateUsed) {
        this.directUpdateMode = directUpdateMode;
        this.autoUpdateMode = isDirectUpdateMode(directUpdateMode) ? directUpdateMode : AUTO_UPDATE_MODE_BACKGROUND;
        this.autoUpdate = isAutoUpdateModeEnabled(this.autoUpdateMode);
        if (this.implementation != null) {
            this.implementation.directUpdate = isDirectUpdateMode(this.directUpdateMode);
        }
        this.onLaunchDirectUpdateUsed = onLaunchDirectUpdateUsed;
    }

    void setAutoUpdateModeForTesting(final String autoUpdateMode) {
        this.autoUpdateMode = normalizedAutoUpdateMode(autoUpdateMode);
        this.autoUpdate = isAutoUpdateModeEnabled(this.autoUpdateMode);
        this.directUpdateMode = directUpdateModeForAutoUpdateMode(this.autoUpdateMode);
        if (this.implementation != null) {
            this.implementation.directUpdate = isDirectUpdateMode(this.directUpdateMode);
        }
    }

    boolean shouldUseDirectUpdateForTesting() {
        return this.shouldUseDirectUpdate();
    }

    boolean hasConsumedOnLaunchDirectUpdateForTesting() {
        return this.onLaunchDirectUpdateUsed;
    }

    boolean shouldRetryIncompleteDownloadForTesting(final BundleInfo bundle, final String latestVersionName, final BundleInfo current) {
        return this.shouldRetryIncompleteDownload(bundle, latestVersionName, current);
    }

    boolean isVersionDownloadInProgress(final String version) {
        return (
            version != null &&
            !version.isEmpty() &&
            this.implementation != null &&
            this.implementation.activity != null &&
            DownloadWorkerManager.isVersionDownloading(this.implementation.activity, version)
        );
    }

    private BundleInfo preferredAutoUpdateBundle(final BundleInfo existing, final String latestVersionName) {
        if (existing == null) {
            return null;
        }
        final BundleInfo queued = this.implementation.getNextBundle();
        if (
            queued != null &&
            latestVersionName.equals(queued.getVersionName()) &&
            !existing.getId().equals(queued.getId()) &&
            !queued.isDeleted() &&
            !queued.isDeleting() &&
            (!existing.isErrorStatus() || this.isInstallableBundle(queued))
        ) {
            // A failed row keeps its ERROR stop unless the queued same-version bundle is itself installable.
            return queued;
        }
        if (existing.isDeleted() || existing.isDeleting()) {
            return null;
        }
        return existing;
    }

    private boolean isInstallableBundle(final BundleInfo bundle) {
        return (
            bundle.isDownloaded() &&
            !bundle.isErrorStatus() &&
            BundleStatus.DOWNLOADING != bundle.getStatus() &&
            this.implementation.isBundleOnDisk(bundle.getId())
        );
    }

    private boolean shouldRetryIncompleteDownload(final BundleInfo bundle, final String latestVersionName, final BundleInfo current) {
        if (
            bundle != null &&
            BundleStatus.DOWNLOADING != bundle.getStatus() &&
            this.implementation.isVersionDownloadActive(latestVersionName)
        ) {
            // Another live download (e.g. a manual download()) owns this version: deleting the old row would
            // run a version-wide cancel and kill it.
            return false;
        }
        if (
            bundle != null &&
            BundleStatus.DOWNLOADING == bundle.getStatus() &&
            this.isVersionDownloadInProgress(latestVersionName) &&
            !this.implementation.isInterruptedDownloadBundle(bundle.getId())
        ) {
            return false;
        }
        if (bundle != null && BundleStatus.DOWNLOADING == bundle.getStatus()) {
            if (!this.implementation.isInterruptedDownloadBundle(bundle.getId())) {
                return false;
            }
        }
        final BundleInfo next = this.implementation.getNextBundle();
        if (
            bundle != null &&
            (bundle.isDeleted() || bundle.isDeleting()) &&
            next != null &&
            latestVersionName.equals(next.getVersionName()) &&
            !bundle.getId().equals(next.getId()) &&
            !next.isDeleted() &&
            !next.isDeleting()
        ) {
            return false;
        }
        if (
            bundle != null &&
            bundle.isDownloaded() &&
            BundleStatus.DOWNLOADING != bundle.getStatus() &&
            !bundle.isErrorStatus() &&
            this.implementation.isBundleOnDisk(bundle.getId())
        ) {
            return false;
        }
        if (bundle != null && (bundle.isDeleted() || bundle.isDeleting())) {
            if (this.isVersionDownloadInProgress(latestVersionName)) {
                return false;
            }
            final BundleInfo liveSameVersion = this.implementation.findRegistryBundleByVersionName(latestVersionName);
            if (
                liveSameVersion != null &&
                !liveSameVersion.getId().equals(bundle.getId()) &&
                !liveSameVersion.isDeleted() &&
                !liveSameVersion.isDeleting()
            ) {
                return false;
            }
            if (
                !this.implementation.isInterruptedDownloadBundle(bundle.getId()) &&
                this.implementation.incompleteDownloadRetryCount(latestVersionName) == 0
            ) {
                return false;
            }
        }
        final boolean isQueuedNext = bundle != null && next != null && bundle.getId().equals(next.getId());
        final boolean isCurrent =
            bundle != null &&
            bundle.getId().equals(current.getId()) &&
            BundleStatus.SUCCESS == current.getStatus() &&
            latestVersionName.equals(current.getVersionName());
        final boolean interrupted = bundle != null && this.implementation.isInterruptedDownloadBundle(bundle.getId());
        return CapgoUpdater.shouldRetryDownloadForExistingBundle(
            bundle,
            bundle != null && this.implementation.isBundleOnDisk(bundle.getId()),
            this.implementation.incompleteDownloadRetryCount(latestVersionName),
            this.implementation.isIntegrityBlockedVersion(latestVersionName),
            interrupted,
            isCurrent,
            isQueuedNext
        );
    }

    void setLoggerForTesting(final Logger logger) {
        this.logger = logger;
    }

    void reportAppLaunchStartForTesting() {
        this.reportAppLaunchStart();
    }

    void setCurrentBuildVersionForTesting(final String currentBuildVersion) {
        this.currentBuildVersion = currentBuildVersion;
    }

    void resetStartupBundleAndReportAppLaunchStartForTesting(final boolean resetWhenUpdate, final boolean nativeBuildVersionChanged) {
        this.resetStartupBundleAndReportAppLaunchStart(resetWhenUpdate, nativeBuildVersionChanged);
    }

    private void resetStartupBundleAndReportAppLaunchStart(final boolean resetWhenUpdate, final boolean nativeBuildVersionChanged) {
        this.implementation.autoReset(this.currentBuildVersion, resetWhenUpdate);
        if (nativeBuildVersionChanged) {
            this.clearPreviewSessionForNativeBuildChange();
        }
        this.leavePreviewSessionForLaunchIntentIfNeeded();
        this.implementation.enforceStartupVersionFloor();
        this.reportAppLaunchStart();
    }

    void completeBackgroundTaskForTesting(final BundleInfo current, final boolean plannedDirectUpdate) {
        this.endBackGroundTaskWithNotif("test", current.getVersionName(), current, false, plannedDirectUpdate);
    }

    void emitLaunchDownloadReady(final BundleInfo bundle, final String status) {
        final BundleInfo readyBundle = bundle != null ? bundle : this.implementation.getCurrentBundle();
        if (readyBundle == null) {
            return;
        }
        this.endBackGroundTaskWithNotif(
            status,
            readyBundle.getVersionName(),
            readyBundle,
            false,
            false,
            "download_fail",
            "downloadFailed",
            false,
            false
        );
    }

    void scheduleDirectUpdateFinish(final BundleInfo latest) {
        this.scheduleDirectUpdateFinish(latest, null);
    }

    private synchronized boolean ownsBackgroundDownload(final CapgoUpdater.BackgroundDownloadContext downloadContext) {
        return downloadContext == null || this.backgroundDownloadContext == downloadContext;
    }

    synchronized void acceptBackgroundUpdate(final CapgoUpdater.BackgroundDownloadContext downloadContext) {
        if (downloadContext.checkSequence < this.acceptedBackgroundCheckSequence) {
            return;
        }
        // A later pending check does not discard accepted work, but a later accepted update does.
        this.backgroundUpdateContext = downloadContext;
        this.acceptedBackgroundCheckSequence = downloadContext.checkSequence;
    }

    private synchronized boolean canFinishBackgroundDownload(final CapgoUpdater.BackgroundDownloadContext downloadContext) {
        return this.ownsBackgroundDownload(downloadContext) || this.backgroundUpdateContext == downloadContext;
    }

    private synchronized boolean ownsBackgroundReadiness(
        final CapgoUpdater.BackgroundDownloadContext downloadContext,
        final BackgroundReadyState readyState
    ) {
        return this.ownsBackgroundDownload(downloadContext) && this.backgroundReadyState == readyState;
    }

    void reuseBackgroundDownload(
        final CapgoUpdater.BackgroundDownloadContext original,
        final CapgoUpdater.BackgroundDownloadContext replacement
    ) {
        final boolean releaseRetry;
        synchronized (this) {
            if (!this.ownsBackgroundDownload(replacement)) {
                return;
            }
            this.backgroundDownloadContext = original;
            this.backgroundUpdateContext = original;
            this.acceptedBackgroundCheckSequence = replacement.checkSequence;
            releaseRetry = original.deferredForRetry;
            this.implementation.directUpdate =
                !releaseRetry && this.isDirectUpdateCurrentlyAllowed(original.directUpdate, original.timeoutGeneration);
        }
        if (releaseRetry) {
            // The retry notification may have been discarded while this check owned a different context.
            this.emitLaunchDownloadReady(null, CapgoUpdater.launchDownloadReadyStatus(false, false), original);
        }
    }

    void emitLaunchDownloadReady(
        final BundleInfo bundle,
        final String status,
        final CapgoUpdater.BackgroundDownloadContext downloadContext
    ) {
        if (downloadContext == null) {
            this.emitLaunchDownloadReady(bundle, status);
            return;
        }
        final BundleInfo readyBundle = bundle != null ? bundle : this.implementation.getCurrentBundle();
        if (readyBundle == null) {
            return;
        }
        synchronized (this) {
            if (!this.ownsBackgroundDownload(downloadContext)) {
                return;
            }
            this.implementation.directUpdate = false;
            this.clearBackgroundDownloadState();
        }
        this.sendReadyToJs(readyBundle, status, false, downloadContext);
    }

    void scheduleDirectUpdateFinish(final BundleInfo latest, final CapgoUpdater.BackgroundDownloadContext downloadContext) {
        final long timeoutGeneration;
        final Thread downloadTask;
        synchronized (this) {
            if (!this.canFinishBackgroundDownload(downloadContext)) {
                return;
            }
            timeoutGeneration = downloadContext != null ? downloadContext.timeoutGeneration : this.getSplashscreenTimeoutGeneration();
            downloadTask = this.backgroundDownloadTask;
        }
        startNewThread(() -> {
            try {
                if (!this.canFinishBackgroundDownload(downloadContext)) {
                    return;
                }
                if (this.shouldBlockAutoUpdateForPreviewSession()) {
                    logger.info("Skipping direct update install while preview session state is active");
                    this.clearDirectUpdateDownloadState(downloadTask, downloadContext);
                    return;
                }
                Activity currentActivity = this.getActivity();
                if (currentActivity != null) {
                    this.implementation.activity = currentActivity;
                } else {
                    logger.warn("directUpdateFinish: Activity is null, proceeding without refreshing the activity reference");
                }
                this.directUpdateFinish(latest, timeoutGeneration, downloadTask, downloadContext);
            } catch (final Exception e) {
                logger.error("directUpdateFinish failed: " + e.getMessage());
            }
        });
    }

    private void directUpdateFinish(
        final BundleInfo latest,
        final long timeoutGeneration,
        final Thread downloadTask,
        final CapgoUpdater.BackgroundDownloadContext downloadContext
    ) {
        if (this.shouldBlockAutoUpdateForPreviewSession()) {
            logger.info("Skipping direct update finish while preview session state is active");
            this.clearDirectUpdateDownloadState(downloadTask, downloadContext);
            return;
        }
        final String delayUpdatePreferences = this.prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]");
        final ArrayList<DelayCondition> delayConditionList = this.delayUpdateUtils.parseDelayConditions(delayUpdatePreferences);
        if (!delayConditionList.isEmpty()) {
            logger.info("Update delayed until delay conditions met");
            if (!this.queueDeferredDirectUpdate(latest, downloadTask, downloadContext)) {
                return;
            }
            if ("onLaunch".equals(this.directUpdateMode) && this.ownsBackgroundDownload(downloadContext)) {
                this.onLaunchDirectUpdateUsed = true;
            }
            this.sendReadyToJs(this.implementation.getCurrentBundle(), "Update delayed until delay conditions met", true, downloadContext);
            this.installNextIfInBackground();
            return;
        }
        boolean installAdmitted = false;
        boolean installed = false;
        try {
            synchronized (this) {
                final boolean directUpdateAllowed =
                    this.ownsBackgroundDownload(downloadContext) &&
                    this.backgroundDownloadTask == downloadTask &&
                    (downloadContext == null || (downloadContext.directUpdate && !downloadContext.deferredForRetry));
                installAdmitted = directUpdateAllowed && this.claimDirectUpdateInstall(timeoutGeneration, latest);
                if (installAdmitted) {
                    this.implementation.directUpdate = false;
                    this.clearBackgroundDownloadState();
                }
            }
            if (!installAdmitted) {
                if (!this.queueDeferredDirectUpdate(latest, downloadTask, downloadContext)) {
                    return;
                }
                this.sendReadyToJs(
                    this.implementation.getCurrentBundle(),
                    "update downloaded, will install next background",
                    true,
                    downloadContext
                );
                this.installNextIfInBackground();
                return;
            }
            if ("onLaunch".equals(this.directUpdateMode)) {
                this.onLaunchDirectUpdateUsed = true;
                this.implementation.directUpdate = false;
            }
            installed = this.applyDownloadedBundleForDirectUpdate(latest);
            if (installed) {
                this.implementation.clearNextBundleIfMatches(latest.getId());
                this.notifyBundleSetAfterReload(latest);
                sendReadyToJs(latest, "update installed", true, downloadContext);
            } else if (this.reloadSupersededByPageReplacement.get()) {
                // A newer reload or page replaced this one and owns its readiness: this update did not
                // fail. (Set by this update's own _reload; its recovery reload does not change it.) Its ready
                // completion still runs, without failure stats or events: it waits for the newer page's
                // readiness, then reports the bundle actually loaded and hides the splash.
                logger.info("Direct update superseded by a newer reload: " + latest.getVersionName());
                sendReadyToJs(null, "Direct update superseded by a newer reload", false, downloadContext);
            } else {
                final boolean queued =
                    !CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get() &&
                    !this.reloadSupersededByPageReplacement.get() &&
                    this.implementation.setNextBundleIfEmpty(latest.getId());
                if (queued) {
                    final JSObject ret = new JSObject();
                    ret.put("bundle", InternalUtils.mapToJSObject(latest.toJSONMap()));
                    this.notifyListeners("updateAvailable", ret, false);
                }
                sendReadyToJs(
                    this.implementation.getCurrentBundle(),
                    queued ? "Direct update reload failed, update will install next background" : "Direct update reload failed",
                    false,
                    downloadContext
                );
            }
        } finally {
            if (installAdmitted) {
                this.releaseAutomaticInstall();
                this.installNextIfInBackground(installed ? null : latest.getId());
            }
        }
    }

    private boolean applyDownloadedBundleForDirectUpdate(final BundleInfo latest) {
        CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(false);
        this.reloadSupersededByPageReplacement.set(false);
        final CapgoUpdater.ResetState previousState;
        final String previousBundleName;
        final Long stagedSequence;
        synchronized (this) {
            previousState = this.implementation.captureResetState();
            previousBundleName = this.implementation.getCurrentBundle().getVersionName();
            stagedSequence = this.stageBundleForReloadCapturingSequence(
                () -> this.implementation.stagePendingReload(latest),
                previousState,
                false,
                false
            );
            if (stagedSequence == null) {
                this.implementation.restoreResetStatePreservingNextBundle(previousState);
                logger.error("Direct update failed to stage downloaded bundle: " + latest.toString());
                return false;
            }
        }

        if (this.reloadForUntrackedStage(stagedSequence)) {
            this.clearPendingUntrackedRollback(stagedSequence);
            this.implementation.finalizePendingReload(latest, previousBundleName);
            return true;
        }

        if (this.reloadSupersededByPageReplacement.get()) {
            this.finishSupersededUntrackedStage(stagedSequence);
        } else if (
            CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(
                CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get(),
                latest,
                false,
                latest,
                false
            )
        ) {
            this.restoreUntrackedStagingFailure(stagedSequence, () ->
                this.implementation.restoreResetStatePreservingNextBundle(previousState)
            );
        } else {
            this.delegateUntrackedStageToWatchdog(stagedSequence);
        }
        logger.error("Direct update reload failed after staging bundle: " + latest.toString());
        return false;
    }

    private void cleanupObsoleteVersions(final boolean resetWhenUpdate) {
        // Latch created before start so waiters never race past an unstarted cleanup thread.
        final CountDownLatch latch = new CountDownLatch(1);
        this.cleanupComplete = false;
        this.cleanupLatch = latch;
        cleanupThread = startNewThread(() -> {
            try {
                synchronized (cleanupLock) {
                    try {
                        final String previous = this.getStoredNativeBuildVersion();
                        final boolean nativeVersionChanged = !"".equals(previous) && !Objects.equals(this.currentBuildVersion, previous);
                        if (resetWhenUpdate && nativeVersionChanged) {
                            logger.info("New native build version detected: " + this.currentBuildVersion);
                            this.implementation.reset(true);
                            final List<BundleInfo> installed = this.implementation.list(false);
                            for (final BundleInfo bundle : installed) {
                                if (Thread.currentThread().isInterrupted()) {
                                    return;
                                }
                                try {
                                    logger.info("Deleting obsolete bundle: " + bundle.getId());
                                    this.implementation.delete(bundle.getId());
                                } catch (final Exception e) {
                                    logger.error("Failed to delete: " + bundle.getId() + " " + e.getMessage());
                                }
                            }
                            if (Thread.currentThread().isInterrupted()) {
                                return;
                            }
                            this.implementation.cleanupDeltaCache();
                        }

                        // Resume any DELETING leftovers from prior kills, one-by-one.
                        this.implementation.drainPendingDeletes();
                        if (Thread.currentThread().isInterrupted()) {
                            return;
                        }

                        // Always sweep orphan folders so incomplete prior cleanups (or failed deletes)
                        // cannot leave hundreds of MB behind across launches.
                        final Set<String> allowedIds = this.implementation.allowedBundleIdsForCleanup();
                        this.implementation.cleanupDownloadDirectories(allowedIds);
                        this.implementation.cleanupOrphanedTempFolders(null);
                        this.implementation.cleanupOrphanedManifestStagingFolders(null);

                        this.persistCurrentNativeBuildVersion();
                        if (this.implementation != null) {
                            this.implementation.reconcileInterruptedDownloadsOnLaunch();
                        }
                    } catch (Exception e) {
                        logger.error("Error during cleanupObsoleteVersions: " + e.getMessage());
                    } finally {
                        cleanupComplete = true;
                        logger.info("Cleanup complete");
                    }
                }
            } finally {
                latch.countDown();
            }
        });
    }

    String getStoredNativeBuildVersion() {
        String previous = this.prefs.getString("LatestNativeBuildVersion", "");
        if (previous == null || previous.isEmpty()) {
            previous = this.prefs.getString("LatestVersionNative", "");
        }
        return previous == null ? "" : previous;
    }

    void persistCurrentNativeBuildVersion() {
        if (this.defaultChannelCleanupMustRetry) {
            logger.warn("Keeping the previous native build version so default channel cleanup retries");
            return;
        }
        final SharedPreferences.Editor localEditor = this.editPrefs();
        if (localEditor != null) {
            localEditor.putString("LatestNativeBuildVersion", this.currentBuildVersion);
            localEditor.apply();
        }
    }

    private void waitForCleanupIfNeeded() {
        this.waitForCleanupOrThrow(CLEANUP_WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    void waitForCleanupOrThrow(final long timeout, final TimeUnit unit) {
        if (!this.waitForCleanupIfNeeded(timeout, unit)) {
            throw new IllegalStateException("Cleanup still running; download deferred");
        }
    }

    boolean waitForCleanupIfNeeded(final long timeout, final TimeUnit unit) {
        if (cleanupComplete) {
            return true; // Already done, no need to wait
        }

        logger.info("Waiting for cleanup to complete before starting download...");
        try {
            if (!this.cleanupLatch.await(timeout, unit)) {
                logger.warn("Timed out waiting for cleanup after " + timeout + " " + unit + "; cleanup still running");
                return false;
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("Interrupted while waiting for cleanup");
            throw new IllegalStateException("Interrupted while waiting for cleanup");
        }
        logger.info("Cleanup finished, proceeding with download");
        return true;
    }

    /**
     * Returns the {@code download_N} stat to send for this progress, or null. Buckets are tracked per
     * download: a new download (percent 0 or another bundle id) starts from zero again.
     */
    String nextDownloadStatAction(final String id, final int percent) {
        synchronized (this.downloadStatLock) {
            if (percent == 0 || !Objects.equals(id, this.lastNotifiedStatBundleId)) {
                this.lastNotifiedStatBundleId = id;
                this.lastNotifiedStatPercent = 0;
            }
            final int currentStatPercent = (percent / 10) * 10; // Round down to nearest 10
            if (currentStatPercent <= this.lastNotifiedStatPercent) {
                return null;
            }
            this.lastNotifiedStatPercent = currentStatPercent;
            return "download_" + currentStatPercent;
        }
    }

    private void markDownloadStatPercent(final String id, final int percent) {
        synchronized (this.downloadStatLock) {
            this.lastNotifiedStatBundleId = id;
            this.lastNotifiedStatPercent = percent;
        }
    }

    public void notifyDownload(final String id, final int percent) {
        try {
            final JSObject ret = new JSObject();
            ret.put("percent", percent);
            final BundleInfo bundleInfo = this.implementation.getBundleInfo(id);
            ret.put("bundle", InternalUtils.mapToJSObject(bundleInfo.toJSONMap()));
            this.notifyListeners("download", ret, false);

            if (percent == 100) {
                final JSObject retDownloadComplete = new JSObject(ret, new String[] { "bundle" });
                this.notifyListeners("downloadComplete", retDownloadComplete, false);
                this.implementation.sendStats(
                    "download_complete",
                    bundleInfo.getVersionName(),
                    "",
                    java.util.Collections.singletonMap("attempt_id", id)
                );
                this.markDownloadStatPercent(id, 100);
            } else {
                final String statAction = this.nextDownloadStatAction(id, percent);
                if (statAction != null) {
                    this.implementation.sendStats(
                        statAction,
                        bundleInfo.getVersionName(),
                        "",
                        java.util.Collections.singletonMap("attempt_id", id)
                    );
                }
            }
        } catch (final Exception e) {
            logger.error("Could not notify listeners " + e.getMessage());
        }
    }

    @PluginMethod
    public void setUpdateUrl(final PluginCall call) {
        if (!this.getConfig().getBoolean("allowModifyUrl", false)) {
            logger.error("setUpdateUrl not allowed set allowModifyUrl in your config to true to allow it");
            call.reject("setUpdateUrl not allowed");
            return;
        }
        final String url = trimmedOrNull(call.getString("url"));
        if (url == null) {
            logger.error("setUpdateUrl called without url");
            call.reject("setUpdateUrl called without url");
            return;
        }
        if (this.rejectIfNotHttps(call, url)) {
            return;
        }
        if (Boolean.TRUE.equals(this.persistModifyUrl)) {
            final SharedPreferences.Editor localEditor = this.editPrefs();
            if (localEditor == null || !localEditor.putString(UPDATE_URL_PREF_KEY, url).commit()) {
                logger.error("Failed to persist updateUrl");
                call.reject("Failed to persist updateUrl");
                return;
            }
        }
        this.updateUrl = url;
        call.resolve();
    }

    @PluginMethod
    public void setStatsUrl(final PluginCall call) {
        if (!this.getConfig().getBoolean("allowModifyUrl", false)) {
            logger.error("setStatsUrl not allowed set allowModifyUrl in your config to true to allow it");
            call.reject("setStatsUrl not allowed");
            return;
        }
        final String url = trimmedOrNull(call.getString("url"));
        if (url == null) {
            logger.error("setStatsUrl called without url");
            call.reject("setStatsUrl called without url");
            return;
        }
        if (this.rejectIfNotHttps(call, url)) {
            return;
        }
        if (Boolean.TRUE.equals(this.persistModifyUrl)) {
            final SharedPreferences.Editor localEditor = this.editPrefs();
            if (localEditor == null || !localEditor.putString(STATS_URL_PREF_KEY, url).commit()) {
                logger.error("Failed to persist statsUrl");
                call.reject("Failed to persist statsUrl");
                return;
            }
        }
        this.implementation.statsUrl = url;
        this.implementation.resetStatsBackoff();
        call.resolve();
    }

    @PluginMethod
    public void setChannelUrl(final PluginCall call) {
        if (!this.getConfig().getBoolean("allowModifyUrl", false)) {
            logger.error("setChannelUrl not allowed set allowModifyUrl in your config to true to allow it");
            call.reject("setChannelUrl not allowed");
            return;
        }
        final String url = trimmedOrNull(call.getString("url"));
        if (url == null) {
            logger.error("setChannelUrl called without url");
            call.reject("setChannelUrl called without url");
            return;
        }
        if (this.rejectIfNotHttps(call, url)) {
            return;
        }
        if (Boolean.TRUE.equals(this.persistModifyUrl)) {
            final SharedPreferences.Editor localEditor = this.editPrefs();
            if (localEditor == null || !localEditor.putString(CHANNEL_URL_PREF_KEY, url).commit()) {
                logger.error("Failed to persist channelUrl");
                call.reject("Failed to persist channelUrl");
                return;
            }
        }
        this.implementation.channelUrl = url;
        call.resolve();
    }

    @PluginMethod
    public void getBuiltinVersion(final PluginCall call) {
        try {
            final JSObject ret = new JSObject();
            ret.put("version", this.implementation.versionBuild);
            call.resolve(ret);
        } catch (final Exception e) {
            logger.error("Could not get version " + e.getMessage());
            call.reject("Could not get version", e);
        }
    }

    @PluginMethod
    public void getDeviceId(final PluginCall call) {
        try {
            final JSObject ret = new JSObject();
            ret.put("deviceId", this.implementation.deviceID);
            call.resolve(ret);
        } catch (final Exception e) {
            logger.error("Could not get device id " + e.getMessage());
            call.reject("Could not get device id", e);
        }
    }

    @PluginMethod
    public void setCustomId(final PluginCall call) {
        final String customId = call.getString("customId");
        if (customId == null) {
            logger.error("setCustomId called without customId");
            call.reject("setCustomId called without customId");
            return;
        }
        this.implementation.customId = customId;
        if (customId.isEmpty()) {
            final SharedPreferences.Editor localEditor = this.editPrefs();
            if (localEditor != null) {
                localEditor.remove(CUSTOM_ID_PREF_KEY);
                localEditor.apply();
            }
        } else if (Boolean.TRUE.equals(this.persistCustomId)) {
            final SharedPreferences.Editor localEditor = this.editPrefs();
            if (localEditor != null) {
                localEditor.putString(CUSTOM_ID_PREF_KEY, customId);
                localEditor.apply();
            }
        }
        call.resolve();
    }

    @PluginMethod
    public void getPluginVersion(final PluginCall call) {
        try {
            final JSObject ret = new JSObject();
            ret.put("version", this.pluginVersion);
            call.resolve(ret);
        } catch (final Exception e) {
            logger.error("Could not get plugin version " + e.getMessage());
            call.reject("Could not get plugin version", e);
        }
    }

    @PluginMethod
    public void unsetChannel(final PluginCall call) {
        final Boolean triggerAutoUpdate = call.getBoolean("triggerAutoUpdate", false);

        try {
            logger.info("unsetChannel triggerAutoUpdate: " + triggerAutoUpdate);
            startNewThread(() -> {
                try {
                    String configDefaultChannel = trimmedOrEmpty(CapacitorUpdaterPlugin.this.getConfig().getString("defaultChannel", ""));
                    CapacitorUpdaterPlugin.this.implementation.unsetChannel(
                        CapacitorUpdaterPlugin.this.editPrefs(),
                        DEFAULT_CHANNEL_PREF_KEY,
                        configDefaultChannel,
                        CapacitorUpdaterPlugin.this.allowSetDefaultChannel,
                        (res) -> {
                            JSObject jsRes = InternalUtils.mapToJSObject(res);
                            if (jsRes.has("error")) {
                                String errorMessage = jsRes.has("message") ? jsRes.getString("message") : jsRes.getString("error");
                                String errorCode = jsRes.getString("error");

                                JSObject errorObj = new JSObject();
                                errorObj.put("message", errorMessage);
                                errorObj.put("error", errorCode);

                                call.reject(errorMessage, "UNSETCHANNEL_FAILED", null, errorObj);
                            } else {
                                if (CapacitorUpdaterPlugin.this._isAutoUpdateEnabled() && Boolean.TRUE.equals(triggerAutoUpdate)) {
                                    logger.info("Calling autoupdater after channel change!");
                                    // Check if download is already in progress (with timeout protection)
                                    if (!this.isDownloadStuckOrTimedOut()) {
                                        backgroundDownload();
                                    } else {
                                        logger.info("Download already in progress, skipping duplicate download request");
                                    }
                                }
                                call.resolve(jsRes);
                            }
                        }
                    );
                } catch (final Exception e) {
                    logger.error("Failed to unsetChannel: " + e.getMessage());
                    call.reject("Failed to unsetChannel: ", e);
                }
            });
        } catch (final Exception e) {
            logger.error("Failed to unsetChannel: " + e.getMessage());
            call.reject("Failed to unsetChannel: ", e);
        }
    }

    @PluginMethod
    public void setChannel(final PluginCall call) {
        final String channel = trimmedOrNull(call.getString("channel"));
        final Boolean triggerAutoUpdate = call.getBoolean("triggerAutoUpdate", false);

        if (channel == null || channel.isEmpty()) {
            logger.error("setChannel called without channel");
            JSObject errorObj = new JSObject();
            errorObj.put("message", "setChannel called without channel");
            errorObj.put("error", "missing_parameter");
            call.reject("setChannel called without channel", "SETCHANNEL_INVALID_PARAMS", null, errorObj);
            return;
        }
        try {
            logger.info("setChannel " + channel + " triggerAutoUpdate: " + triggerAutoUpdate);
            startNewThread(() -> {
                try {
                    CapacitorUpdaterPlugin.this.implementation.setChannel(
                        channel,
                        CapacitorUpdaterPlugin.this.editPrefs(),
                        DEFAULT_CHANNEL_PREF_KEY,
                        CapacitorUpdaterPlugin.this.allowSetDefaultChannel,
                        trimmedOrEmpty(CapacitorUpdaterPlugin.this.getConfig().getString("defaultChannel", "")),
                        (res) -> {
                            JSObject jsRes = InternalUtils.mapToJSObject(res);
                            if (jsRes.has("error")) {
                                String errorMessage = jsRes.has("message") ? jsRes.getString("message") : jsRes.getString("error");
                                String errorCode = jsRes.getString("error");

                                // Fire channelPrivate event if channel doesn't allow self-assignment
                                if (
                                    errorCode.contains("cannot_update_via_private_channel") ||
                                    errorCode.contains("channel_self_set_not_allowed")
                                ) {
                                    JSObject eventData = new JSObject();
                                    eventData.put("channel", channel);
                                    eventData.put("message", errorMessage);
                                    notifyListeners("channelPrivate", eventData, false);
                                }

                                JSObject errorObj = new JSObject();
                                errorObj.put("message", errorMessage);
                                errorObj.put("error", errorCode);

                                call.reject(errorMessage, "SETCHANNEL_FAILED", null, errorObj);
                            } else {
                                if (CapacitorUpdaterPlugin.this._isAutoUpdateEnabled() && Boolean.TRUE.equals(triggerAutoUpdate)) {
                                    logger.info("Calling autoupdater after channel change!");
                                    // Check if download is already in progress (with timeout protection)
                                    if (!this.isDownloadStuckOrTimedOut()) {
                                        backgroundDownload();
                                    } else {
                                        logger.info("Download already in progress, skipping duplicate download request");
                                    }
                                }
                                call.resolve(jsRes);
                            }
                        }
                    );
                } catch (final Exception e) {
                    logger.error("Failed to setChannel: " + channel + " " + e.getMessage());
                    call.reject("Failed to setChannel: " + channel, e);
                }
            });
        } catch (final Exception e) {
            logger.error("Failed to setChannel: " + channel + " " + e.getMessage());
            call.reject("Failed to setChannel: " + channel, e);
        }
    }

    @PluginMethod
    public void getChannel(final PluginCall call) {
        try {
            logger.info("getChannel");
            startNewThread(() -> {
                try {
                    CapacitorUpdaterPlugin.this.implementation.getChannel(
                        (res) -> {
                            JSObject jsRes = InternalUtils.mapToJSObject(res);
                            if (jsRes.has("error")) {
                                String errorMessage = jsRes.has("message") ? jsRes.getString("message") : jsRes.getString("error");
                                String errorCode = jsRes.getString("error");

                                JSObject errorObj = new JSObject();
                                errorObj.put("message", errorMessage);
                                errorObj.put("error", errorCode);

                                call.reject(errorMessage, "GETCHANNEL_FAILED", null, errorObj);
                            } else {
                                call.resolve(jsRes);
                            }
                        },
                        CapacitorUpdaterPlugin.this.editPrefs(),
                        DEFAULT_CHANNEL_PREF_KEY,
                        DEFAULT_CHANNEL_FROM_SET_CHANNEL_PREF_KEY,
                        trimmedOrEmpty(CapacitorUpdaterPlugin.this.getConfig().getString("defaultChannel", ""))
                    );
                } catch (final Exception e) {
                    logger.error("Failed to getChannel " + e.getMessage());
                    call.reject("Failed to getChannel", e);
                }
            });
        } catch (final Exception e) {
            logger.error("Failed to getChannel " + e.getMessage());
            call.reject("Failed to getChannel", e);
        }
    }

    @PluginMethod
    public void listChannels(final PluginCall call) {
        try {
            logger.info("listChannels");
            startNewThread(() -> {
                try {
                    CapacitorUpdaterPlugin.this.implementation.listChannels((res) -> {
                        JSObject jsRes = InternalUtils.mapToJSObject(res);
                        Object channels = res.get("channels");
                        if (channels instanceof List<?> channelsList) {
                            JSArray channelsArray = new JSArray();
                            for (Object channel : channelsList) {
                                if (channel instanceof Map<?, ?> channelMap) {
                                    JSObject channelObject = new JSObject();
                                    for (Map.Entry<?, ?> entry : channelMap.entrySet()) {
                                        Object key = entry.getKey();
                                        if (key != null) {
                                            channelObject.put(key.toString(), entry.getValue());
                                        }
                                    }
                                    channelsArray.put(channelObject);
                                }
                            }
                            jsRes.put("channels", channelsArray);
                        }
                        if (jsRes.has("error")) {
                            String errorMessage = jsRes.has("message") ? jsRes.getString("message") : jsRes.getString("error");
                            String errorCode = jsRes.getString("error");

                            JSObject errorObj = new JSObject();
                            errorObj.put("message", errorMessage);
                            errorObj.put("error", errorCode);

                            call.reject(errorMessage, "LISTCHANNELS_FAILED", null, errorObj);
                        } else {
                            call.resolve(jsRes);
                        }
                    });
                } catch (final Exception e) {
                    logger.error("Failed to listChannels: " + e.getMessage());
                    call.reject("Failed to listChannels", e);
                }
            });
        } catch (final Exception e) {
            logger.error("Failed to listChannels: " + e.getMessage());
            call.reject("Failed to listChannels", e);
        }
    }

    private BundleInfo downloadBundle(
        final String url,
        final String version,
        final String sessionKey,
        final String checksum,
        final JSONArray manifest
    ) throws IOException {
        return downloadBundle(url, version, sessionKey, checksum, manifest, this.implementation.previewSession);
    }

    private BundleInfo downloadBundle(
        final String url,
        final String version,
        final String sessionKey,
        final String checksum,
        final JSONArray manifest,
        final boolean previewDownload
    ) throws IOException {
        if (!this.implementation.publicKey.isEmpty() && !CryptoCipher.isValidSessionKey(sessionKey)) {
            logger.error("Public key present but no valid session key provided");
            this.implementation.sendStats("session_key_required");
            throw new IOException("Session key required when public key is present");
        }
        if (manifest == null && (checksum == null || checksum.isEmpty())) {
            logger.error("No checksum provided");
            this.implementation.sendStats("checksum_required");
            throw new IOException("Checksum required");
        }
        // https / builtinMinimum gates run before any network IO and before waiting on cleanup.
        this.implementation.runPreDownloadSecurityGates(url, version, manifest);
        // Manual/preview downloads must wait too — launch orphan sweep can delete their temps.
        waitForCleanupIfNeeded();
        if (manifest != null) {
            return this.implementation.downloadManifest(url, version, sessionKey, checksum, manifest, previewDownload);
        }

        return this.implementation.download(url, version, sessionKey, checksum);
    }

    @PluginMethod
    public void download(final PluginCall call) {
        final String url = trimmedOrNull(call.getString("url"));
        final String version = trimmedOrNull(call.getString("version"));
        final String sessionKey = trimmedOrEmpty(call.getString("sessionKey", ""));
        final String checksum = trimmedOrEmpty(call.getString("checksum", ""));
        final JSONArray manifest = call.getData().optJSONArray("manifest");
        if (url == null || url.isEmpty()) {
            logger.error("Download called without url");
            call.reject("Download called without url");
            return;
        }
        if (version == null || version.isEmpty()) {
            logger.error("Download called without version");
            call.reject("Download called without version");
            return;
        }
        try {
            logger.info("Downloading " + url);
            startNewThread(() -> {
                try {
                    final BundleInfo downloaded = this.downloadBundle(url, version, sessionKey, checksum, manifest);
                    if (downloaded.isErrorStatus()) {
                        throw new RuntimeException("Download failed: " + downloaded.getStatus());
                    } else {
                        call.resolve(InternalUtils.mapToJSObject(downloaded.toJSONMap()));
                    }
                } catch (final CapgoUpdater.UnconfirmedDownloadException pending) {
                    // A live observer or cold worker may still finish the transfer.
                    call.reject(pending.getMessage(), "DOWNLOAD_UNCONFIRMED", pending);
                } catch (final Exception e) {
                    logger.error("Failed to download from: " + url + " " + e.getMessage());
                    call.reject("Failed to download from: " + url, e);
                    CapacitorUpdaterPlugin.this.notifyManualDownloadFailed(version, e);
                }
            });
        } catch (final Exception e) {
            logger.error("Failed to download from: " + url + " " + e.getMessage());
            call.reject("Failed to download from: " + url, e);
            this.notifyManualDownloadFailed(version, e);
        }
    }

    /** Emits downloadFailed + download_fail once: the updater already did it for worker failures. */
    void notifyManualDownloadFailed(final String version, final Exception error) {
        if (error instanceof CapgoUpdater.ReportedDownloadFailureException) {
            return;
        }
        final JSObject ret = new JSObject();
        ret.put("version", version);
        this.notifyListeners("downloadFailed", ret, false);
        final BundleInfo current = this.implementation.getCurrentBundle();
        this.implementation.sendStats("download_fail", current.getVersionName());
    }

    private void syncKeepUrlPathFlag(final boolean enabled) {
        if (this.bridge == null || this.bridge.getWebView() == null) {
            return;
        }
        final String script = enabled
            ? "(function(){try{localStorage.setItem('" +
              KEEP_URL_FLAG_KEY +
              "','1');}catch(e){}window.__capgoKeepUrlPathAfterReload=true;var evt;try{evt=new CustomEvent('CapacitorUpdaterKeepUrlPathAfterReload',{detail:{enabled:true}});}catch(err){evt=document.createEvent('CustomEvent');evt.initCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload',false,false,{enabled:true});}window.dispatchEvent(evt);})();"
            : "(function(){try{localStorage.removeItem('" +
              KEEP_URL_FLAG_KEY +
              "');}catch(e){}delete window.__capgoKeepUrlPathAfterReload;var evt;try{evt=new CustomEvent('CapacitorUpdaterKeepUrlPathAfterReload',{detail:{enabled:false}});}catch(err){evt=document.createEvent('CustomEvent');evt.initCustomEvent('CapacitorUpdaterKeepUrlPathAfterReload',false,false,{enabled:false});}window.dispatchEvent(evt);})();";
        final Runnable syncFlag = () -> this.bridge.getWebView().evaluateJavascript(script, null);
        if (Looper.myLooper() == Looper.getMainLooper()) {
            syncFlag.run();
        } else {
            this.bridge.getWebView().post(syncFlag);
        }
    }

    private boolean isDispatchSuperseded(final long expectedStagingSequence, final long expectedDispatchGeneration) {
        if (this.bundleStagingSequence != expectedStagingSequence) {
            return true;
        }
        synchronized (this.readyGuardLock) {
            return this.dispatchGeneration != expectedDispatchGeneration;
        }
    }

    private boolean applyCurrentBundleToBridge() {
        return this.applyCurrentBundleToBridge(null);
    }

    private boolean applyCurrentBundleToBridge(final Long expectedStagingSequence) {
        final StagedTransition expectedTransition = expectedStagingSequence != null ? null : this.pendingReloadStagedTransition.get();
        final Long effectiveExpectedSequence =
            expectedStagingSequence != null ? expectedStagingSequence : this.pendingReloadExpectedStagingSequence.get();
        return this.applyCurrentBundleToBridge(effectiveExpectedSequence, expectedTransition);
    }

    private boolean applyCurrentBundleToBridge(final Long expectedStagingSequence, final StagedTransition expectedTransition) {
        // Taken with the readiness phase for a reload (see takeReloadNumberWithReadyWait), else now.
        final long armedNumber = this.armedReloadNumber.get();
        this.armedReloadNumber.set(0L);
        final long reloadNumber = armedNumber != 0L ? armedNumber : this.reloadSequence.incrementAndGet();
        // Cleared first: a failed reload must not read as superseded from an earlier call on this thread.
        this.lastReloadSuperseded.set(Boolean.FALSE);
        this.lastDispatchSkippedSuperseded.set(false);
        this.lastAttemptedDispatchGeneration.set(-1L);
        this.lastNavigatedSequenceByThread.set(-1L);
        this.lastNavigatedGenerationByThread.set(-1);
        final android.webkit.WebView webView = this.bridge == null ? null : this.bridge.getWebView();
        if (webView == null) {
            logger.error("Cannot reload without a WebView");
            return false;
        }
        final String path;
        final boolean usingBuiltin;
        final long capturedStagingSequence;
        final StagedTransition capturedStageOwner;
        final ReloadReadyWait activeReadyWait = this.pendingReloadReadyWait.get();
        final Long expectedWaitClearEpoch = this.pendingReloadWaitClearEpoch.get();
        final boolean isRecoveryDispatch = this.pendingRecoveryStagingSequence.get() != null;
        // Reject the previous document while the main-thread reload is still queued.
        final int generation;
        final long expectedDispatchGeneration;
        synchronized (this) {
            if (expectedStagingSequence != null && this.bundleStagingSequence != expectedStagingSequence) {
                this.lastDispatchSkippedSuperseded.set(true);
                return false;
            }
            if (expectedTransition != null && this.activeStagedTransition != expectedTransition) {
                this.lastDispatchSkippedSuperseded.set(true);
                return false;
            }
            if (
                activeReadyWait != null &&
                (activeReadyWait.retired ||
                    this.reloadReadyWaits.get(activeReadyWait.phase) != activeReadyWait ||
                    this.pendingNotifyAppReadyPhase != activeReadyWait.phase)
            ) {
                this.lastDispatchSkippedSuperseded.set(true);
                return false;
            }
            if (expectedWaitClearEpoch != null && this.pendingNotifyAppReadyClearEpoch != expectedWaitClearEpoch) {
                this.lastDispatchSkippedSuperseded.set(true);
                return false;
            }
            capturedStagingSequence = this.bundleStagingSequence;
            capturedStageOwner = expectedTransition != null ? expectedTransition : this.activeStagedTransition;
            path = this.implementation.getCurrentBundlePath();
            usingBuiltin = this.implementation.isUsingBuiltin();
            generation = this.armReloadReadyGuard(reloadNumber);
            if (activeReadyWait != null) {
                activeReadyWait.expectedGeneration = generation;
            }
            synchronized (this.readyGuardLock) {
                expectedDispatchGeneration = this.dispatchGeneration;
            }
            this.lastAttemptedDispatchGeneration.set(expectedDispatchGeneration);
            this.inFlightDispatchesForSequence++;
        }
        // Set by the hold below, or by its barrier when that posts the dispatch first.
        final AtomicLong pageTransitionHold = new AtomicLong(PageTransitionEventGate.NO_HOLD);
        final AtomicBoolean pageLoadDispatched = new AtomicBoolean(false);
        // Set when the dispatch ran but did not start the load.
        final AtomicBoolean dispatchSkipped = new AtomicBoolean(false);
        // Set when a newer reload already loaded, so this one leaves the page as it is.
        final AtomicBoolean dispatchSuperseded = new AtomicBoolean(false);
        final Object dispatchLock = new Object();
        // Set once this dispatch runs, so the wait below knows it is no longer behind an earlier load.
        final AtomicBoolean dispatchStarted = new AtomicBoolean(false);
        // Set when the main thread puts this dispatch off behind an earlier load, which a poll of the
        // wait below can miss.
        final AtomicBoolean dispatchDeferred = new AtomicBoolean(false);
        final boolean[] skippedSuperseded = new boolean[] { false };
        final boolean[] navigated = new boolean[] { false };
        final FutureTask<Void> dispatch = new FutureTask<>(() -> {
            dispatchStarted.set(true);
            // Main thread: dispatches run one at a time, so a newer dispatch that began loading has
            // already navigated or failed by now.
            if (this.newestNavigatedReload.get() > reloadNumber) {
                // A newer reload already loaded the newer current bundle (an older retry can run after
                // it). Loading this older path would replace it, so this reload is done: no hosting, no
                // load, and not a failure, so no recovery runs over the newer bundle.
                logger.info("Reload superseded by a newer one, not loading " + path);
                // It did not start a load: the finally below restores the readiness guard if this reload
                // armed it last, so the newer page's notifyAppReady is not rejected as stale.
                dispatchSuperseded.set(true);
                dispatchSkipped.set(true);
                skippedSuperseded[0] = true;
                return null;
            }
            if (this.newestLoadingReload.get() > reloadNumber) {
                // A newer reload began loading but failed before loadUrl, so nothing replaced this page.
                // This older reload may have armed no readiness for it (the newer one owned it), and the
                // selection may be the newer one's: it fails rather than loading its older path, and is
                // not reported as superseded.
                logger.warn("A newer reload failed before loading, not loading " + path);
                dispatchSkipped.set(true);
                throw new IllegalStateException("a newer reload failed before loading");
            }
            if (this.isDispatchSuperseded(capturedStagingSequence, expectedDispatchGeneration)) {
                dispatchSkipped.set(true);
                skippedSuperseded[0] = true;
                return null;
            }
            final long admittedHold = pageTransitionHold.get();
            if (admittedHold != PageTransitionEventGate.NO_HOLD) {
                // Main thread: a no-op once the install posted by load() has run.
                this.installPageTransitionEventRelease();
            }
            final PageTransitionEventGate.Admission admission =
                admittedHold == PageTransitionEventGate.NO_HOLD
                    ? PageTransitionEventGate.Admission.UNHELD
                    : this.pageTransitionEvents.admitDispatch(admittedHold, this::deliverHeldPluginEvent);
            if (admission == PageTransitionEventGate.Admission.WAIT) {
                // Only for a dispatch run synchronously on the main thread, which cannot wait: another
                // load is still on its way. Posted dispatches wait for it before they run.
                dispatchSkipped.set(true);
                throw new IllegalStateException("another page load is still on its way");
            }
            // The hold never fails a reload: one whose hold already ended loads without it (UNHELD).
            // Either way its load takes the one place on its way, so the gate is told how it went.
            final long hold = admittedHold;
            this.markReloadLoading(reloadNumber, generation);
            try {
                String targetUrl = this.bridge.getAppUrl();
                if (this.keepUrlPathAfterReload) {
                    this.syncKeepUrlPathFlag(true);
                    try {
                        final String currentUrl = webView.getUrl();
                        if (currentUrl != null) {
                            final URL appUrl = new URL(targetUrl);
                            targetUrl = new URL(
                                appUrl.getProtocol(),
                                appUrl.getHost(),
                                appUrl.getPort(),
                                new URL(currentUrl).getPath()
                            ).toString();
                        }
                    } catch (final MalformedURLException e) {
                        logger.warn("Cannot preserve the current URL path: " + e.getMessage());
                    }
                }
                synchronized (this.bundleDispatchLock) {
                    if (this.isDispatchSuperseded(capturedStagingSequence, expectedDispatchGeneration)) {
                        dispatchSkipped.set(true);
                        skippedSuperseded[0] = true;
                        return null;
                    }
                    final boolean guardArmed = this.installReadyGenerationScript(webView, generation);
                    logger.info("Reloading: " + path);
                    final ReadyPageState previousLiveReadyPage;
                    final boolean awaitingPageStart;
                    synchronized (this.readyGuardLock) {
                        previousLiveReadyPage = this.liveReadyPage;
                        awaitingPageStart =
                            !guardArmed &&
                            (this.webViewStatsListener != null ||
                                (capturedStageOwner != null && capturedStageOwner.requirePageStartWithoutStatsListener));
                    }
                    if (!guardArmed) {
                        // Best-effort fallback when DOCUMENT_START_SCRIPT is unavailable: cancel any
                        // uncommitted prior load before hosting the replacement bundle.
                        try {
                            webView.stopLoading();
                        } catch (final RuntimeException ignored) {}
                    }
                    // Bridge.setServer*Path posts another load. Keep hosting and loadUrl in this dispatch
                    // so automatic-install admission cannot be released between them.
                    if (usingBuiltin) {
                        this.bridge.getLocalServer().hostAssets(path);
                    } else {
                        this.bridge.getLocalServer().hostFiles(path);
                    }
                    this.lastHostedBundlePath = path;
                    final ReadyPageState nextLiveReadyPage = new ReadyPageState(
                        path,
                        generation,
                        guardArmed || awaitingPageStart,
                        awaitingPageStart,
                        capturedStageOwner
                    );
                    // Associate onPageStarted with this dispatch while loadUrl runs; publish liveReadyPage
                    // and the navigation marker together only after loadUrl succeeds.
                    synchronized (this.readyGuardLock) {
                        this.pendingNavigationLivePage = nextLiveReadyPage;
                    }
                    if (!guardArmed) {
                        // Stamp the outgoing page with stale generation 0 only after hosting succeeds,
                        // right before loadUrl, so its future notifyAppReady calls are rejected by shouldAcceptReadyCall.
                        try {
                            webView.evaluateJavascript(readyGenerationScript(0), null);
                        } catch (final RuntimeException ignored) {}
                    }
                    try {
                        webView.loadUrl(targetUrl);
                    } catch (final RuntimeException e) {
                        synchronized (this.readyGuardLock) {
                            if (this.pendingNavigationLivePage == nextLiveReadyPage) {
                                this.pendingNavigationLivePage = null;
                            }
                        }
                        if (!guardArmed && previousLiveReadyPage != null) {
                            try {
                                webView.evaluateJavascript(readyGenerationScript(previousLiveReadyPage.generation), null);
                            } catch (final RuntimeException ignored) {}
                        }
                        throw e;
                    }
                    synchronized (this.readyGuardLock) {
                        this.liveReadyPage = nextLiveReadyPage;
                        this.pendingNavigationLivePage = null;
                        this.newestNavigatedReload.accumulateAndGet(reloadNumber, Math::max);
                    }
                    if (hold != PageTransitionEventGate.NO_HOLD) {
                        this.pageTransitionEvents.navigationStarted(hold);
                    }
                    pageLoadDispatched.set(true);
                    navigated[0] = true;
                    synchronized (this.readyGuardLock) {
                        this.recordLoadingStampLocked(reloadNumber, generation, guardArmed || awaitingPageStart);
                        if (!guardArmed && !awaitingPageStart && this.readyGeneration == generation) {
                            this.readyGuardArmed = false;
                            logger.warn("Could not stamp notifyAppReady for the next page. Readiness guard disabled for this reload.");
                        }
                        if (capturedStageOwner != null) {
                            capturedStageOwner.dispatched = true;
                            capturedStageOwner.dispatchedGeneration = generation;
                            if (!isRecoveryDispatch) {
                                capturedStageOwner.lastUserDispatchedGeneration = generation;
                                // A newer user dispatch supersedes any prior failure or deferred timeout deadline on
                                // this stage, so a later failing stage must not unwind past this live navigation.
                                capturedStageOwner.failed = false;
                                capturedStageOwner.rollbackPendingOnNextFailure = false;
                            }
                            capturedStageOwner.dispatchedByRecovery = isRecoveryDispatch;
                            capturedStageOwner.navigationCommitted = guardArmed || !nextLiveReadyPage.awaitingPageStart;
                        }
                    }
                }
            } finally {
                if (!pageLoadDispatched.get()) {
                    // It failed before loadUrl, so the page is unchanged. It is no longer the page a
                    // failed stage hands readiness to, and readiness markReloadLoading took for it goes
                    // back to the live page at once (the worker's finally does it too, while this reload
                    // still owns it).
                    dispatchSkipped.set(true);
                    this.forgetUndispatchedLoad(reloadNumber, generation);
                    // A dispatch that fails before its navigation starts ends its load here; a later
                    // failure (such as clearHistory) leaves it to its page start.
                    if (hold != PageTransitionEventGate.NO_HOLD) {
                        this.pageTransitionEvents.dispatchFailed(hold, this::deliverHeldPluginEvent);
                    }
                }
                // Navigated or failed: a reload waiting to learn whether this one replaced it can decide.
                synchronized (this.dispatchOutcomeLock) {
                    this.newestSettledReload = Math.max(this.newestSettledReload, reloadNumber);
                    this.dispatchOutcomeLock.notifyAll();
                }
            }
            if (!this.keepUrlPathAfterReload) {
                try {
                    webView.clearHistory();
                } catch (final RuntimeException ignored) {}
            }
            return null;
        });
        final AtomicBoolean dispatchRejected = new AtomicBoolean(false);
        final Runnable rejectDispatch = () -> {
            dispatchRejected.set(true);
            synchronized (dispatchLock) {
                dispatch.cancel(false);
            }
        };
        final Runnable[] runPostedDispatch = new Runnable[1];
        runPostedDispatch[0] = () -> {
            // One load on its way at a time, so a page start stands for exactly that load (see
            // PageTransitionEventGate). This only waits for the earlier load's page start, or
            // for that load's deadline, and stops once this dispatch was cancelled.
            // A reload superseded by one that already began loading runs now: it loads nothing.
            if (
                !dispatch.isDone() &&
                pageTransitionHold.get() != PageTransitionEventGate.NO_HOLD &&
                this.newestNavigatedReload.get() <= reloadNumber &&
                this.pageTransitionEvents.isLoadOnItsWay()
            ) {
                dispatchDeferred.set(true);
                if (!webView.postDelayed(runPostedDispatch[0], PAGE_TRANSITION_DISPATCH_RETRY_MS)) {
                    rejectDispatch.run();
                }
                return;
            }
            synchronized (dispatchLock) {
                dispatch.run();
            }
        };
        final Runnable postDispatch = () -> {
            if (!webView.post(runPostedDispatch[0])) {
                rejectDispatch.run();
            }
        };
        final boolean onMainThread = Looper.myLooper() == Looper.getMainLooper();
        // Plugin calls already queued on the plugin thread run before the hold's barrier. Off the
        // main and plugin threads, dispatch the load from that barrier, so those calls are answered
        // before the outgoing page starts going away. The wait stays on this thread.
        final boolean dispatchFromBarrier = !onMainThread && !CAPACITOR_PLUGIN_THREAD_NAME.equals(Thread.currentThread().getName());
        // The barrier can post the dispatch before the hold call below returns, so it publishes the
        // hold id first; the store below then leaves it as it is.
        final AtomicBoolean barrierReached = new AtomicBoolean(false);
        final LongConsumer dispatchFromHoldBarrier = (hold) -> {
            pageTransitionHold.compareAndSet(PageTransitionEventGate.NO_HOLD, hold);
            if (!this.pageTransitionEvents.refreshPendingDeadlineBeforeBarrierDispatch(hold, this::deliverHeldPluginEvent)) {
                logger.error("Page transition hold expired before the reload could dispatch from the plugin barrier");
                rejectDispatch.run();
                return;
            }
            postDispatch.run();
            // Set once the post was submitted: a stall before it lets the fallback post too, and the
            // second posted runnable finds the dispatch already done.
            barrierReached.set(true);
        };
        // A plugin thread busy past the dispatch budget must not fail the reload (set() persisted the
        // bundle already): the dispatch is then posted directly, as without the barrier.
        // Returns whether it posted the dispatch: only then does the dispatch get another budget.
        final BooleanSupplier postIfBarrierLate = dispatchFromBarrier
            ? () -> {
                  if (barrierReached.get()) {
                      return false;
                  }
                  logger.warn("Plugin thread busy, waiting for the barrier before dispatching the reload");
                  return true;
              }
            : null;
        // Plugin traffic from here until the next page starts would go to the outgoing page.
        pageTransitionHold.compareAndSet(
            PageTransitionEventGate.NO_HOLD,
            this.holdPluginTrafficForPageTransition(dispatchFromBarrier ? dispatchFromHoldBarrier : null)
        );
        boolean dispatchSucceeded = false;
        try {
            if (onMainThread) {
                dispatch.run();
            } else if (!dispatchFromBarrier || pageTransitionHold.get() == PageTransitionEventGate.NO_HOLD) {
                postDispatch.run();
            }
            if (dispatchRejected.get()) {
                logger.error("WebView rejected reload dispatch");
                return false;
            }
            final boolean held = pageTransitionHold.get() != PageTransitionEventGate.NO_HOLD;
            // Only a dispatch left to the barrier needs the late-barrier fallback.
            try {
                this.awaitReloadDispatch(
                    dispatch,
                    dispatchStarted,
                    dispatchDeferred,
                    held,
                    dispatchFromBarrier && held ? postIfBarrierLate : null
                );
            } catch (final TimeoutException e) {
                if (!this.newerReloadNavigated(reloadNumber)) {
                    throw e;
                }
                // A newer reload began loading while this one waited: it is superseded, not failed,
                // unless its dispatch already ran (then it reports how that went).
                synchronized (dispatchLock) {
                    if (dispatch.cancel(false)) {
                        dispatchSuperseded.set(true);
                        dispatchSkipped.set(true);
                        skippedSuperseded[0] = true;
                        logger.info("Reload superseded by a newer one while it waited, not loading " + path);
                    }
                }
                if (!dispatchSuperseded.get()) {
                    dispatch.get();
                }
            }
            this.lastDispatchSkippedSuperseded.set(skippedSuperseded[0]);
            this.lastReloadSuperseded.set(dispatchSuperseded.get());
            dispatchSucceeded = navigated[0];
            if (dispatchSuperseded.get() && expectedStagingSequence == null && expectedTransition == null) {
                return true;
            }
            return dispatchSucceeded;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.error("Interrupted waiting for WebView reload dispatch");
        } catch (final ExecutionException | TimeoutException | RuntimeException e) {
            logger.error(dispatchRejected.get() ? "WebView rejected reload dispatch" : "WebView reload dispatch failed: " + e.getMessage());
        } finally {
            // Cancel a queued dispatch before releasing install admission. If it has started,
            // let its short native loadUrl call finish before another bundle can be staged.
            final boolean cancelled;
            synchronized (dispatchLock) {
                // A rejected post already cancelled the dispatch before it could run, and a skipped
                // dispatch left the page as it was.
                cancelled = dispatch.cancel(false) || dispatchRejected.get() || dispatchSkipped.get();
            }
            if (cancelled || skippedSuperseded[0] || !navigated[0]) {
                this.restoreUndispatchedReadyGuard(reloadNumber, generation, path, capturedStagingSequence);
            }
            if (!pageLoadDispatched.get() && pageTransitionHold.get() != PageTransitionEventGate.NO_HOLD) {
                // No page change is coming from this reload.
                this.pageTransitionEvents.releaseUndispatched(pageTransitionHold.get(), this::deliverHeldPluginEvent);
            }
            StagedTransition transitionToRollback = null;
            Runnable stageCommitAction = null;
            boolean shouldAttemptRecoveryReadinessSettle = false;
            synchronized (this) {
                if (this.bundleStagingSequence == capturedStagingSequence) {
                    if (this.inFlightDispatchesForSequence > 0) {
                        this.inFlightDispatchesForSequence--;
                    }
                    if (dispatchSucceeded) {
                        this.lastNavigatedSequenceByThread.set(capturedStagingSequence);
                        this.lastNavigatedGenerationByThread.set(generation);
                        synchronized (this.readyGuardLock) {
                            if (
                                capturedStagingSequence > this.lastNavigatedStagingSequence ||
                                (capturedStagingSequence == this.lastNavigatedStagingSequence &&
                                    expectedDispatchGeneration > this.lastNavigatedDispatchGeneration)
                            ) {
                                this.lastNavigatedStagingSequence = capturedStagingSequence;
                                this.lastNavigatedDispatchGeneration = expectedDispatchGeneration;
                            }
                        }
                        if (
                            this.pendingRecoveryReadinessCheckSequence == capturedStagingSequence &&
                            expectedDispatchGeneration >= this.pendingRecoveryReadinessDispatchGeneration
                        ) {
                            this.pendingRecoveryReadinessCheckSequence = -1L;
                            this.pendingRecoveryReadinessDispatchGeneration = -1L;
                        }
                        boolean stillLastUserDispatch = true;
                        if (
                            !isRecoveryDispatch &&
                            activeReadyWait == null &&
                            capturedStageOwner != null &&
                            this.transitionStillOwnsCurrentStageLocked(capturedStageOwner)
                        ) {
                            synchronized (this.readyGuardLock) {
                                stillLastUserDispatch =
                                    capturedStageOwner.lastUserDispatchedGeneration < 0 ||
                                    capturedStageOwner.lastUserDispatchedGeneration == generation;
                            }
                            if (stillLastUserDispatch) {
                                capturedStageOwner.failed = false;
                                stageCommitAction = this.consumeTransitionOnCommitLocked(capturedStageOwner);
                            }
                        }
                        if (
                            !stillLastUserDispatch &&
                            this.inFlightDispatchesForSequence == 0 &&
                            activeReadyWait == null &&
                            expectedWaitClearEpoch == null
                        ) {
                            synchronized (this.bundleDispatchLock) {
                                final StagedTransition active = this.activeStagedTransition;
                                synchronized (this.readyGuardLock) {
                                    final boolean matchesOwner =
                                        active != null && (active == capturedStageOwner || active.token == capturedStagingSequence);
                                    if (
                                        matchesOwner &&
                                        active.failed &&
                                        !active.committed &&
                                        !this.hasActiveSameStageReloadLocked(active) &&
                                        this.isExpiredRollbackMatchingLastUserDispatchLocked(active)
                                    ) {
                                        transitionToRollback = active;
                                    }
                                }
                            }
                        }
                    } else if (
                        !isRecoveryDispatch &&
                        this.inFlightDispatchesForSequence == 0 &&
                        this.pendingRecoveryReadinessCheckSequence == capturedStagingSequence
                    ) {
                        shouldAttemptRecoveryReadinessSettle = true;
                    }
                    final boolean canSettleDeferredRollback =
                        this.inFlightDispatchesForSequence == 0 &&
                        activeReadyWait == null &&
                        expectedWaitClearEpoch == null &&
                        (!navigated[0] || isRecoveryDispatch);
                    if (canSettleDeferredRollback) {
                        synchronized (this.bundleDispatchLock) {
                            final StagedTransition active = this.activeStagedTransition;
                            synchronized (this.readyGuardLock) {
                                final boolean matchesOwner =
                                    active != null && (active == capturedStageOwner || active.token == capturedStagingSequence);
                                final boolean eligibleRollback =
                                    matchesOwner &&
                                    active.failed &&
                                    !active.committed &&
                                    !this.hasActiveSameStageReloadLocked(active) &&
                                    ((!navigated[0] && !active.dispatched) || this.isExpiredRollbackMatchingLastUserDispatchLocked(active));
                                if (eligibleRollback) {
                                    transitionToRollback = active;
                                }
                            }
                        }
                    }
                }
            }
            if (stageCommitAction != null) {
                stageCommitAction.run();
            }
            if (transitionToRollback != null) {
                final boolean savedSkippedSuperseded = this.lastDispatchSkippedSuperseded.get();
                final boolean savedLastReloadSuperseded = this.lastReloadSuperseded.get();
                final long savedAttemptedDispatchGeneration = this.lastAttemptedDispatchGeneration.get();
                final long savedNavigatedSequence = this.lastNavigatedSequenceByThread.get();
                final int savedNavigatedGeneration = this.lastNavigatedGenerationByThread.get();
                try {
                    this.retryPendingStagedTransitionRollbackIfUnowned(transitionToRollback);
                } finally {
                    this.lastDispatchSkippedSuperseded.set(savedSkippedSuperseded);
                    this.lastReloadSuperseded.set(savedLastReloadSuperseded);
                    this.lastAttemptedDispatchGeneration.set(savedAttemptedDispatchGeneration);
                    this.lastNavigatedSequenceByThread.set(savedNavigatedSequence);
                    this.lastNavigatedGenerationByThread.set(savedNavigatedGeneration);
                }
            }
            if (shouldAttemptRecoveryReadinessSettle) {
                synchronized (this) {
                    if (this.pendingRecoveryReadinessCheckSequence == capturedStagingSequence) {
                        this.settleRecoveryReadinessCheckLocked(capturedStagingSequence, this.pendingRecoveryReadinessDispatchGeneration);
                    }
                }
            }
        }
        return false;
    }

    private void settleRecoveryReadinessCheckLocked(final long expectedStagingSequence, final long recoveryDispatchGeneration) {
        if (this.bundleStagingSequence != expectedStagingSequence) {
            if (this.pendingRecoveryReadinessCheckSequence == expectedStagingSequence) {
                this.pendingRecoveryReadinessCheckSequence = -1L;
            }
            return;
        }
        final String currentBundlePath = this.implementation == null ? null : this.implementation.getCurrentBundlePath();
        final boolean newerReloadNavigated;
        final int targetGeneration;
        synchronized (this.readyGuardLock) {
            newerReloadNavigated =
                this.lastNavigatedStagingSequence == expectedStagingSequence &&
                this.lastNavigatedDispatchGeneration > recoveryDispatchGeneration;
            final ReadyPageState livePage = this.liveReadyPage;
            final boolean livePageIsSelected =
                livePage != null && currentBundlePath != null && livePage.bundlePath.equals(currentBundlePath);
            targetGeneration = livePageIsSelected ? livePage.generation : this.readyGeneration;
        }
        if (newerReloadNavigated) {
            if (this.pendingRecoveryReadinessCheckSequence == expectedStagingSequence) {
                this.pendingRecoveryReadinessCheckSequence = -1L;
            }
            return;
        }
        if (this.inFlightDispatchesForSequence > 0) {
            // A superseding same-stage dispatch is in flight; keep validation pending until it
            // either navigates or fails and restores the displayed page's readyGeneration.
            this.pendingRecoveryReadinessCheckSequence = expectedStagingSequence;
            this.pendingRecoveryReadinessDispatchGeneration = recoveryDispatchGeneration;
            return;
        }
        final BundleInfo current = this.implementation == null ? null : this.implementation.getCurrentBundle();
        final String targetBundleId = current == null ? null : current.getId();
        this.pendingRecoveryReadinessCheckSequence = -1L;
        // Bind the watchdog directly to the displayed/restored page under this monitor so a concurrent
        // reload that arms a transient generation and fails to post cannot cause a generation mismatch.
        this.checkAppReadyForPage(this.resolveAppReadyCheckTimeoutMs(), targetBundleId, targetGeneration);
    }

    /**
     * Whether a reload newer than {@code reloadNumber} navigated (reached loadUrl). A newer reload whose
     * dispatch began loading but has not finished yet is waited for, within one dispatch budget: its
     * dispatch runs on the main thread and ends with loadUrl or a failure, so this decides on its
     * outcome rather than on its start. Never called on the main thread, which runs that dispatch.
     */
    private boolean newerReloadNavigated(final long reloadNumber) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(this.reloadDispatchTimeoutMs);
        synchronized (this.dispatchOutcomeLock) {
            while (
                this.newestNavigatedReload.get() <= reloadNumber &&
                this.newestLoadingReload.get() > reloadNumber &&
                this.newestLoadingReload.get() > this.newestSettledReload
            ) {
                final long remainingNanos = deadline - System.nanoTime();
                if (remainingNanos <= 0) {
                    break;
                }
                TimeUnit.NANOSECONDS.timedWait(this.dispatchOutcomeLock, remainingNanos);
            }
            return this.newestNavigatedReload.get() > reloadNumber;
        }
    }

    /**
     * Waits for a reload's dispatch. Its budget is {@code reloadDispatchTimeoutMs} from the moment it
     * no longer waits behind an earlier load that is still on its way (that wait is bounded by the
     * earlier load's own deadline), and never more than RELOAD_DISPATCH_MAX_BUDGETS budgets in all.
     * Once that wait ends, the budget counts from the moment the earlier load ended, also when only
     * the main thread saw it ({@code dispatchDeferred}). Deadlines are compared as offsets from now.
     * When the budget runs out before the dispatch was ever posted, {@code postIfBarrierLate} (if
     * any) posts it and the budget starts again once. A dispatch that was posted in time but has
     * not run gets no extra budget.
     */
    private void awaitReloadDispatch(
        final FutureTask<Void> dispatch,
        final AtomicBoolean dispatchStarted,
        final AtomicBoolean dispatchDeferred,
        final boolean held,
        final BooleanSupplier postIfBarrierLate
    ) throws InterruptedException, ExecutionException, TimeoutException {
        boolean barrierFallbackUsed = postIfBarrierLate == null;
        final long budgetNanos = TimeUnit.MILLISECONDS.toNanos(this.reloadDispatchTimeoutMs);
        final long start = System.nanoTime();
        final long hardEnd = start + RELOAD_DISPATCH_MAX_BUDGETS * budgetNanos;
        long budgetEnd = start + budgetNanos;
        boolean wasBehind = false;
        while (true) {
            final boolean behindEarlierLoad = held && !dispatchStarted.get() && this.pageTransitionEvents.isLoadOnItsWay();
            final long now = System.nanoTime();
            if (behindEarlierLoad) {
                budgetEnd = now + Math.min(budgetNanos, hardEnd - now);
                wasBehind = true;
            } else if (wasBehind || dispatchDeferred.getAndSet(false)) {
                // Also when only the main thread saw the earlier load: it put the dispatch off.
                wasBehind = false;
                // The budget starts when that earlier load ended (the gate records it on the same
                // nanoTime clock), not at the last poll that still saw it on its way.
                final long fromEnd = this.pageTransitionEvents.lastLoadEndedNanos() + budgetNanos;
                if (fromEnd - budgetEnd > 0) {
                    budgetEnd = fromEnd - hardEnd > 0 ? hardEnd : fromEnd;
                }
            }
            final long remainingNanos = budgetEnd - now;
            if (dispatch.isDone()) {
                // It finished within the budget even if this thread wakes after it.
                dispatch.get();
                return;
            }
            // Only while time is left under the cap: a dispatch posted with none could still load after
            // the reload gave up.
            if (remainingNanos <= 0 && hardEnd - now > 0 && !behindEarlierLoad && !dispatchStarted.get() && !barrierFallbackUsed) {
                barrierFallbackUsed = true;
                if (postIfBarrierLate.getAsBoolean()) {
                    budgetEnd = now + Math.min(budgetNanos, hardEnd - now);
                    continue;
                }
            }
            if (remainingNanos <= 0) {
                throw new TimeoutException(
                    behindEarlierLoad ? "timed out waiting for an earlier page load" : "timed out waiting for the dispatch"
                );
            }
            try {
                dispatch.get(Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(RELOAD_DISPATCH_POLL_MS)), TimeUnit.NANOSECONDS);
                return;
            } catch (final TimeoutException e) {
                // Check again whether it still waits behind an earlier load.
            }
        }
    }

    protected void restoreLiveBundleStateAfterFailedReload() {
        final Long expectedStagingSequence = this.pendingRecoveryStagingSequence.get();
        final long sequenceForReadiness;
        final long baselineDispatchGeneration;
        synchronized (this) {
            if (expectedStagingSequence != null && this.bundleStagingSequence != expectedStagingSequence) {
                return;
            }
            sequenceForReadiness = expectedStagingSequence != null ? expectedStagingSequence.longValue() : this.bundleStagingSequence;
            synchronized (this.readyGuardLock) {
                baselineDispatchGeneration = this.dispatchGeneration;
            }
        }
        long attemptedDispatchGeneration = -1L;
        try {
            this.applyCurrentBundleToBridge(expectedStagingSequence);
            attemptedDispatchGeneration = this.lastAttemptedDispatchGeneration.get();
        } catch (final Exception e) {
            logger.warn("Failed to restore live bundle after rejected reload: " + e.getMessage());
        } finally {
            final long recoveryDispatchGeneration =
                attemptedDispatchGeneration >= 0L ? attemptedDispatchGeneration : baselineDispatchGeneration;
            synchronized (this) {
                this.settleRecoveryReadinessCheckLocked(sequenceForReadiness, recoveryDispatchGeneration);
            }
        }
    }

    private boolean reloadForUntrackedStage(final long expectedStagingSequence) {
        this.pendingReloadExpectedStagingSequence.set(expectedStagingSequence);
        try {
            return this._reload();
        } finally {
            this.pendingReloadExpectedStagingSequence.remove();
        }
    }

    private boolean reloadWithoutWaitingForAppReady(final StagedTransition transition) {
        CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(false);
        this.lastReloadReadyGeneration.set(-1);
        this.pendingReloadStagedTransition.set(transition);
        try {
            return this.reloadWithoutWaitingForAppReady();
        } finally {
            this.pendingReloadStagedTransition.remove();
        }
    }

    private boolean reloadWithoutWaitingForAppReadyForUntrackedStage(final long expectedStagingSequence) {
        this.pendingReloadExpectedStagingSequence.set(expectedStagingSequence);
        try {
            return this.reloadWithoutWaitingForAppReady();
        } finally {
            this.pendingReloadExpectedStagingSequence.remove();
        }
    }

    protected boolean _reload() {
        CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(false);
        this.reloadSupersededByPageReplacement.set(false);
        this.reloadRetiredByDifferentStage.set(false);
        this.lastReloadReadyGeneration.set(-1);
        final StagedTransition callerTransition = this.pendingReloadStagedTransition.get();
        final Long expectedStagingSequence = this.pendingReloadExpectedStagingSequence.get();
        if (this.appInBackground) {
            return this.reloadInBackground(callerTransition, expectedStagingSequence);
        }
        // Register reload ownership before a carried notification waiter can time out.
        final ReloadReadyWait readyWait = this.armReloadReadyWait(callerTransition, expectedStagingSequence);
        if (readyWait == null) {
            this.reloadSupersededByPageReplacement.set(true);
            this.reloadRetiredByDifferentStage.set(true);
            return false;
        }
        try {
            final boolean dispatched;
            this.pendingReloadReadyWait.set(readyWait);
            try {
                dispatched = this.applyCurrentBundleToBridge();
            } finally {
                this.pendingReloadReadyWait.remove();
            }
            if (!dispatched) {
                final boolean skippedSuperseded = this.lastDispatchSkippedSuperseded.get();
                this.cleanupTimedOutSemaphoreWait(readyWait.phase);
                if (skippedSuperseded || (readyWait.retired && !readyWait.notified)) {
                    this.reloadSupersededByPageReplacement.set(true);
                    this.reloadRetiredByDifferentStage.set(
                        readyWait.retired
                            ? readyWait.retiredByDifferentStage
                            : (callerTransition != null && this.activeStagedTransition != callerTransition) ||
                                  (expectedStagingSequence != null && this.bundleStagingSequence != expectedStagingSequence)
                    );
                }
                try {
                    this.retryPendingStagedTransitionRollbackIfUnowned(readyWait.stagedTransition);
                } finally {
                    this.lastDispatchSkippedSuperseded.set(skippedSuperseded);
                }
                return false;
            }
            if (this.lastReloadWasSuperseded()) {
                // A newer reload loaded its page and owns its readiness check and appReloaded event. As
                // for a page replaced before it reported ready, this one did not install, and callers
                // run neither install finalization nor failure recovery.
                this.reloadSupersededByPageReplacement.set(true);
                this.reloadRetiredByDifferentStage.set(
                    (callerTransition != null && this.activeStagedTransition != callerTransition) ||
                        (expectedStagingSequence != null && this.bundleStagingSequence != expectedStagingSequence)
                );
                return false;
            }
            this.lastReloadReadyGeneration.set(readyWait.expectedGeneration);

            final long waitTimeMs = this.resolveAppReadyCheckTimeoutMs();
            this.checkAppReadyForDispatchedReload(
                waitTimeMs,
                this.lastNavigatedSequenceByThread.get(),
                this.lastAttemptedDispatchGeneration.get(),
                this.lastNavigatedGenerationByThread.get()
            );
            this.notifyListeners("appReloaded", new JSObject(), false);

            // Retirement and timeout cleanup can advance a phase too. Only the page's
            // notifyAppReady acknowledgement makes this installation successful.
            final boolean advanced = this.semaphoreWait(readyWait.phase, waitTimeMs, true);
            if (advanced && readyWait.notified && readyWait.hasSideEffects) {
                try {
                    readyWait.sideEffectsDone.await(waitTimeMs, TimeUnit.MILLISECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (advanced && !readyWait.notified) {
                this.reloadSupersededByPageReplacement.set(true);
                this.reloadRetiredByDifferentStage.set(readyWait.retiredByDifferentStage);
            } else if (
                callerTransition == null &&
                expectedStagingSequence == null &&
                !advanced &&
                CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get()
            ) {
                this.failTimedOutActiveStagedTransition(readyWait.stagedTransition, readyWait.expectedGeneration);
            }
            return advanced && readyWait.notified;
        } finally {
            // Never leave a number armed for a later, unrelated load on this thread.
            this.armedReloadNumber.set(0L);
            synchronized (this) {
                this.reloadReadyWaits.remove(readyWait.phase);
            }
        }
    }

    /**
     * A backgrounded app is frozen by Android: the reloaded page cannot call notifyAppReady before the
     * next foreground, so waiting here would only time out. Apply the bundle, and let the next appReady
     * wait for the page instead (the next foreground also arms a fresh rollback check).
     */
    private boolean reloadInBackground(final StagedTransition callerTransition, final Long expectedStagingSequence) {
        logger.info("App is in background, reload does not wait for notifyAppReady");
        final int armedPhase;
        final long expectedWaitClearEpoch;
        final long armedStagingSequence;
        final BackgroundReloadOwner bgOwner;
        synchronized (this) {
            if (callerTransition != null && this.activeStagedTransition != callerTransition) {
                this.reloadSupersededByPageReplacement.set(true);
                this.reloadRetiredByDifferentStage.set(true);
                return false;
            }
            if (expectedStagingSequence != null && this.bundleStagingSequence != expectedStagingSequence) {
                this.reloadSupersededByPageReplacement.set(true);
                this.reloadRetiredByDifferentStage.set(true);
                return false;
            }
            armedPhase = this.armPendingNotifyAppReadyWait(callerTransition);
            this.takeReloadNumberWithReadyWait();
            expectedWaitClearEpoch = this.pendingNotifyAppReadyClearEpoch;
            armedStagingSequence = this.bundleStagingSequence;
            final StagedTransition ownerTransition = callerTransition != null ? callerTransition : this.activeStagedTransition;
            bgOwner = new BackgroundReloadOwner(armedPhase, expectedWaitClearEpoch, ownerTransition);
            this.activeBackgroundReloadOwner = bgOwner;
        }
        this.pendingReloadWaitClearEpoch.set(expectedWaitClearEpoch);
        try {
            if (this.reloadWithoutWaitingForAppReady()) {
                if (this.lastReloadWasSuperseded()) {
                    // The newer page's notifyAppReady completes the pending wait; this reload did not install.
                    this.reloadSupersededByPageReplacement.set(true);
                    this.reloadRetiredByDifferentStage.set(
                        (callerTransition != null && this.activeStagedTransition != callerTransition) ||
                            (expectedStagingSequence != null && this.bundleStagingSequence != expectedStagingSequence) ||
                            this.bundleStagingSequence != armedStagingSequence
                    );
                    return false;
                }
                return true;
            }
        } finally {
            this.armedReloadNumber.set(0L);
            this.pendingReloadWaitClearEpoch.remove();
            synchronized (this) {
                bgOwner.active = false;
                if (this.activeBackgroundReloadOwner == bgOwner) {
                    this.activeBackgroundReloadOwner = null;
                }
            }
        }
        final boolean skippedSuperseded = this.lastDispatchSkippedSuperseded.get();
        this.clearPendingNotifyAppReadyWaitIfPhaseMatches(armedPhase);
        if (skippedSuperseded) {
            this.reloadSupersededByPageReplacement.set(true);
            this.reloadRetiredByDifferentStage.set(
                (callerTransition != null && this.activeStagedTransition != callerTransition) ||
                    (expectedStagingSequence != null && this.bundleStagingSequence != expectedStagingSequence) ||
                    this.bundleStagingSequence != armedStagingSequence
            );
        }
        try {
            this.retryPendingStagedTransitionRollbackIfUnowned(bgOwner.stagedTransition);
        } finally {
            this.lastDispatchSkippedSuperseded.set(skippedSuperseded);
        }
        return false;
    }

    protected boolean reloadWithoutWaitingForAppReady() {
        if (!this.applyCurrentBundleToBridge()) {
            return false;
        }
        if (this.lastReloadWasSuperseded()) {
            // The newer reload loaded its page and owns its readiness check and appReloaded event.
            return true;
        }

        final long waitTimeMs = this.resolveAppReadyCheckTimeoutMs();
        this.checkAppReadyForDispatchedReload(
            waitTimeMs,
            this.lastNavigatedSequenceByThread.get(),
            this.lastAttemptedDispatchGeneration.get(),
            this.lastNavigatedGenerationByThread.get()
        );
        this.notifyListeners("appReloaded", new JSObject(), false);
        return true;
    }

    /** Reloads the app, rejecting an incompatible pending bundle with VERSION_BELOW_NATIVE and clearing it from the queue. */
    @PluginMethod
    public void reload(final PluginCall call) {
        startNewThread(() -> {
            try {
                final BundleInfo current = this.implementation.getCurrentBundle();
                final BundleInfo next = this.implementation.getNextBundle();

                if (!this.isPreviewSessionStateActive() && next != null && !next.isErrorStatus() && !next.getId().equals(current.getId())) {
                    if (!next.isBuiltin()) {
                        try {
                            this.implementation.requireVersionNotBelowBuiltin(next.getVersionName());
                        } catch (IOException e) {
                            if (!this.implementation.ensureNextBundleClearedIfMatches(next.getId())) {
                                logger.error("Failed to clear below-floor pending bundle " + next.getId() + " from queue after rejection");
                                call.reject(e.getMessage() + "; failed to clear pending bundle from queue", "VERSION_BELOW_NATIVE", e);
                                return;
                            }
                            call.reject(e.getMessage(), "VERSION_BELOW_NATIVE", e);
                            return;
                        }
                    }
                    final CapgoUpdater.ResetState previousState;
                    final String previousBundleName;
                    final Long stagedSequence;
                    synchronized (this) {
                        previousState = this.implementation.captureResetState();
                        previousBundleName = this.implementation.getCurrentBundle().getVersionName();
                        logger.info("Applying pending bundle before reload: " + next.getVersionName());
                        stagedSequence = this.stageBundleForReloadCapturingSequence(
                            () -> {
                                if (next.isBuiltin()) {
                                    return this.implementation.prepareResetStateForTransition();
                                }
                                return this.implementation.stagePendingReload(next);
                            },
                            previousState,
                            next.isBuiltin(),
                            next.isBuiltin()
                        );
                    }
                    if (stagedSequence != null && this.reloadForUntrackedStage(stagedSequence)) {
                        this.clearPendingUntrackedRollback(stagedSequence);
                        if (next.isBuiltin()) {
                            this.implementation.finalizeResetTransition(previousBundleName, false);
                        } else {
                            this.implementation.finalizePendingReload(next, previousBundleName);
                        }
                        this.notifyBundleSetAfterReload(next);
                        this.implementation.setNextBundle(null);
                        this.showPreviewSessionNoticeIfNeeded();
                        call.resolve();
                        return;
                    }
                    if (stagedSequence == null) {
                        // Failed builtin preparation already rolled back under the updater lock.
                        if (!next.isBuiltin()) this.implementation.restoreResetStatePreservingNextBundle(previousState);
                    } else if (this.reloadSupersededByPageReplacement.get()) {
                        this.finishSupersededUntrackedStage(stagedSequence);
                    } else if (
                        CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(
                            CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get(),
                            this.implementation.getCurrentBundle(),
                            false,
                            next,
                            false
                        )
                    ) {
                        this.restoreUntrackedStagingFailure(stagedSequence, () ->
                            this.implementation.restoreResetStatePreservingNextBundle(previousState)
                        );
                    } else {
                        this.delegateUntrackedStageToWatchdog(stagedSequence);
                    }
                    if (this.requestReloadSupersededByNewerReload()) {
                        logger.info("Reload superseded by a newer reload: " + next.getVersionName());
                        call.resolve();
                        return;
                    }
                    logger.error("Reload failed after applying pending bundle: " + next.getVersionName());
                    call.reject("Reload failed after applying pending bundle: " + next.getVersionName());
                    return;
                }

                if (this._reload()) {
                    this.showPreviewSessionNoticeIfNeeded();
                    call.resolve();
                } else if (this.requestReloadSupersededByNewerReload()) {
                    logger.info("Reload superseded by a newer reload");
                    call.resolve();
                } else {
                    logger.error("Reload failed");
                    call.reject("Reload failed");
                }
            } catch (final Exception e) {
                logger.error("Could not reload " + e.getMessage());
                call.reject("Could not reload", e);
            }
        });
    }

    @PluginMethod
    public void next(final PluginCall call) {
        final String id = trimmedOrNull(call.getString("id"));
        if (id == null || id.isEmpty()) {
            logger.error("Next called without id");
            call.reject("Next called without id");
            return;
        }
        try {
            logger.info("Setting next active id " + id);
            if (!this.implementation.setNextBundle(id)) {
                logger.error("Set next id failed. Bundle " + id + " does not exist.");
                call.reject("Set next id failed. Bundle " + id + " does not exist.");
            } else {
                call.resolve(InternalUtils.mapToJSObject(this.implementation.getBundleInfo(id).toJSONMap()));
            }
        } catch (final Exception e) {
            logger.error("Could not set next id " + id + " " + e.getMessage());
            call.reject("Could not set next id: " + id, e);
        }
    }

    boolean applyBundleFromShakeMenu(final BundleInfo bundle) {
        if (bundle == null || this.implementation == null) {
            return false;
        }
        final StagedTransition transition = this.stageTrackedTransition(bundle.isBuiltin(), () -> this.implementation.set(bundle));
        if (transition == null) {
            return false;
        }
        if (!this.reloadWithoutWaitingForAppReady(transition)) {
            this.handleFailedImmediateReloadTransition(transition);
            return false;
        }
        this.commitStagedTransition(transition);
        this.implementation.clearNextBundleIfMatches(bundle.getId());
        this.notifyBundleSet(bundle);
        return true;
    }

    @PluginMethod
    public void set(final PluginCall call) {
        final String id = trimmedOrNull(call.getString("id"));
        if (id == null || id.isEmpty()) {
            logger.error("Set called without id");
            call.reject("Set called without id");
            return;
        }
        startNewThread(() -> {
            try {
                logger.info("Setting active bundle " + id);
                final boolean inPreviewSession;
                final StagedTransition transition;
                synchronized (this.previewSelectionLock) {
                    inPreviewSession = Boolean.TRUE.equals(this.previewSessionEnabled);
                    transition = this.stageTrackedTransition(
                        BundleInfo.ID_BUILTIN.equals(id),
                        inPreviewSession || BundleInfo.ID_BUILTIN.equals(id),
                        () -> this.implementation.set(id)
                    );
                    if (transition != null && inPreviewSession) {
                        this.previewSelections.incrementAndGet();
                    }
                }
                if (transition == null) {
                    final BundleInfo bundle = this.implementation.getBundleInfo(id);
                    if (!bundle.isBuiltin() && this.implementation.bundleExists(id)) {
                        try {
                            this.implementation.requireVersionNotBelowBuiltin(bundle.getVersionName());
                        } catch (IOException e) {
                            call.reject(e.getMessage(), "VERSION_BELOW_NATIVE", e);
                            return;
                        }
                    }
                    logger.info("No such bundle " + id);
                    call.reject("Update failed, id " + id + " does not exist.");
                    return;
                }
                final BundleInfo targetBundle = this.implementation.getBundleInfo(id);
                if (inPreviewSession) {
                    logger.info("Preview session set active bundle " + id + " without waiting for preview app readiness");
                    this.attachTransitionLifecycleCallbacks(
                        transition,
                        () -> {
                            // The bundle is now active: it must not stay reported as the pending next bundle.
                            this.implementation.clearNextBundleIfCurrent();
                            this.recordPreviewBundle(targetBundle);
                        },
                        () -> {
                            if (this.transitionStillOwnsCurrentStage(transition)) {
                                this.notifyBundleSet(targetBundle);
                                this.showPreviewSessionNoticeIfNeeded();
                            }
                        },
                        null
                    );
                    if (!this.reloadWithoutWaitingForAppReady(transition)) {
                        this.handleFailedImmediateReloadTransition(transition);
                        logger.error("Reload failed after setting bundle " + id);
                        call.reject("Reload failed after setting bundle " + id);
                        return;
                    }
                    this.commitStagedTransition(transition);
                    call.resolve();
                } else {
                    final boolean reloaded;
                    this.pendingReloadStagedTransition.set(transition);
                    try {
                        reloaded = this._reload();
                    } finally {
                        this.pendingReloadStagedTransition.remove();
                    }
                    if (!reloaded) {
                        if (this.reloadSupersededByPageReplacement.get()) {
                            this.handleSupersededStagedTransition(transition, this.reloadRetiredByDifferentStage.get());
                        } else if (
                            CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(
                                CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get(),
                                this.implementation.getCurrentBundle(),
                                false,
                                targetBundle,
                                false
                            )
                        ) {
                            this.failUnownedStagedTransition(transition);
                        } else {
                            this.delegateOrMarkFailedStagedTransition(transition);
                        }
                        if (this.requestReloadSupersededByNewerReload()) {
                            logger.info("Reload after setting bundle " + id + " superseded by a newer reload");
                            call.resolve();
                            return;
                        }
                        logger.error("Reload failed after setting bundle " + id);
                        call.reject("Reload failed after setting bundle " + id);
                    } else {
                        this.commitStagedTransition(transition);
                        // The bundle is now active: it must not stay reported as the pending next bundle.
                        this.implementation.clearNextBundleIfCurrent();
                        logger.info("Bundle successfully set to " + id);
                        this.notifyBundleSetAfterReload(this.implementation.getBundleInfo(id));
                        this.showPreviewSessionNoticeIfNeeded();
                        call.resolve();
                    }
                }
            } catch (final Exception e) {
                logger.error("Could not set id " + id + " " + e.getMessage());
                call.reject("Could not set id " + id, e);
            }
        });
    }

    private static final class PreviewFallbackSnapshot {

        final boolean alreadyInPreviewSession;
        final String fallbackBundleId;
        final String previousAppId;
        final boolean hadDefaultChannel;
        final String previousDefaultChannel;
        final boolean previousShakeMenuEnabled;
        final boolean previousShakeChannelSelectorEnabled;

        PreviewFallbackSnapshot(
            final boolean alreadyInPreviewSession,
            final String fallbackBundleId,
            final String previousAppId,
            final boolean hadDefaultChannel,
            final String previousDefaultChannel,
            final boolean previousShakeMenuEnabled,
            final boolean previousShakeChannelSelectorEnabled
        ) {
            this.alreadyInPreviewSession = alreadyInPreviewSession;
            this.fallbackBundleId = fallbackBundleId;
            this.previousAppId = previousAppId;
            this.hadDefaultChannel = hadDefaultChannel;
            this.previousDefaultChannel = previousDefaultChannel;
            this.previousShakeMenuEnabled = previousShakeMenuEnabled;
            this.previousShakeChannelSelectorEnabled = previousShakeChannelSelectorEnabled;
        }
    }

    private String capturePreviewNextBundleId() {
        final String captured = this.implementation.captureNextBundleId();
        if (captured != null) {
            if (!captured.isEmpty()) {
                return captured;
            }
        } else {
            final BundleInfo previousNext = this.implementation.getNextBundle();
            final String rawNextId = previousNext == null ? null : previousNext.getId();
            if (rawNextId != null && !rawNextId.isEmpty()) {
                return rawNextId;
            }
        }
        if (this.prefs != null && this.prefs.getBoolean(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY, false)) {
            final String pendingRecoveryId = this.prefs.getString(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY, null);
            return pendingRecoveryId == null || pendingRecoveryId.isEmpty() ? null : pendingRecoveryId;
        }
        return null;
    }

    private PreviewFallbackSnapshot capturePreviewFallbackIfNeeded() {
        if (Boolean.TRUE.equals(this.previewSessionEnabled)) {
            return new PreviewFallbackSnapshot(true, null, null, false, null, false, false);
        }

        final BundleInfo current = this.implementation.getCurrentBundle();
        if (current == null || current.isErrorStatus() || (!current.isBuiltin() && !this.implementation.bundleExists(current.getId()))) {
            logger.error("Could not save current bundle as preview fallback");
            return null;
        }

        final boolean hadDefaultChannel = this.prefs != null && this.prefs.contains(DEFAULT_CHANNEL_PREF_KEY);
        final String previousDefaultChannel = hadDefaultChannel ? this.prefs.getString(DEFAULT_CHANNEL_PREF_KEY, "") : null;

        return new PreviewFallbackSnapshot(
            false,
            current.getId(),
            this.implementation.appId,
            hadDefaultChannel,
            previousDefaultChannel,
            Boolean.TRUE.equals(this.shakeMenuEnabled),
            Boolean.TRUE.equals(this.shakeChannelSelectorEnabled)
        );
    }

    private int beginPreviewFallbackEntry(final SharedPreferences.Editor targetEditor) {
        return this.beginPreviewFallbackEntry(targetEditor, false, null);
    }

    private int beginPreviewFallbackEntry(
        final SharedPreferences.Editor targetEditor,
        final boolean captureStagedNextBundle,
        final String[] stagedNextBundleOut
    ) {
        synchronized (this.previewFallbackLock) {
            if (Boolean.TRUE.equals(this.previewSessionEnabled)) {
                if (stagedNextBundleOut != null && stagedNextBundleOut.length > 0) {
                    stagedNextBundleOut[0] = null;
                }
                return 0;
            }
            if (this.activePreviewFallbackEntries == 0) {
                final PreviewFallbackSnapshot snapshot = this.capturePreviewFallbackIfNeeded();
                if (snapshot == null) {
                    return -1;
                }
                if (snapshot.alreadyInPreviewSession) {
                    return 0;
                }
                if (!this.applyPreviewFallbackSnapshot(snapshot, targetEditor)) {
                    return -1;
                }
                this.pendingPreviewFallbackSnapshot = snapshot;
            } else if (this.pendingPreviewFallbackSnapshot != null) {
                this.writePreviewFallbackPreferences(this.pendingPreviewFallbackSnapshot, targetEditor);
            }
            if (captureStagedNextBundle) {
                if (!this.hasPendingStagedPreviewNextBundle) {
                    synchronized (CapgoUpdater.nextBundleLock) {
                        this.pendingStagedPreviewNextBundleId = this.capturePreviewNextBundleId();
                    }
                    this.hasPendingStagedPreviewNextBundle = true;
                }
                if (stagedNextBundleOut != null && stagedNextBundleOut.length > 0) {
                    stagedNextBundleOut[0] = this.pendingStagedPreviewNextBundleId;
                }
                this.activeStagedPreviewNextEntries++;
            }
            this.activePreviewFallbackEntries++;
            return 1;
        }
    }

    private void releasePreviewFallbackOnFailure(final boolean ownsPendingFallback) {
        this.releasePreviewFallbackOnFailure(ownsPendingFallback, false);
    }

    private void releasePreviewFallbackOnFailure(final boolean ownsPendingFallback, final boolean ownsPendingStagedNext) {
        if (!ownsPendingFallback && !ownsPendingStagedNext) {
            return;
        }
        synchronized (this.previewFallbackLock) {
            if (ownsPendingStagedNext) {
                this.activeStagedPreviewNextEntries = Math.max(0, this.activeStagedPreviewNextEntries - 1);
                if (this.activeStagedPreviewNextEntries == 0) {
                    this.hasPendingStagedPreviewNextBundle = false;
                    this.pendingStagedPreviewNextBundleId = null;
                }
            }
            if (ownsPendingFallback) {
                this.activePreviewFallbackEntries = Math.max(0, this.activePreviewFallbackEntries - 1);
                if (this.activePreviewFallbackEntries == 0) {
                    this.pendingPreviewFallbackSnapshot = null;
                    if (!Boolean.TRUE.equals(this.previewSessionEnabled)) {
                        this.implementation.setPreviewFallbackBundle(null);
                    }
                }
            }
        }
    }

    private void writePreviewFallbackPreferences(final PreviewFallbackSnapshot snapshot, final SharedPreferences.Editor targetEditor) {
        if (targetEditor != null) {
            targetEditor.putString(PREVIEW_PREVIOUS_APP_ID_PREF_KEY, snapshot.previousAppId);
            if (snapshot.hadDefaultChannel) {
                targetEditor.putString(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_PREF_KEY, snapshot.previousDefaultChannel);
                targetEditor.putBoolean(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_WAS_SET_PREF_KEY, true);
            } else {
                targetEditor.remove(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_PREF_KEY);
                targetEditor.putBoolean(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_WAS_SET_PREF_KEY, false);
            }
            targetEditor.putBoolean(PREVIEW_PREVIOUS_SHAKE_MENU_PREF_KEY, snapshot.previousShakeMenuEnabled);
            targetEditor.putBoolean(PREVIEW_PREVIOUS_SHAKE_CHANNEL_SELECTOR_PREF_KEY, snapshot.previousShakeChannelSelectorEnabled);
        }
    }

    private boolean applyPreviewFallbackSnapshot(final PreviewFallbackSnapshot snapshot, final SharedPreferences.Editor targetEditor) {
        if (snapshot == null) {
            return false;
        }
        if (snapshot.alreadyInPreviewSession) {
            return true;
        }
        if (!this.implementation.setPreviewFallbackBundle(snapshot.fallbackBundleId)) {
            logger.error("Could not save current bundle as preview fallback");
            return false;
        }
        this.writePreviewFallbackPreferences(snapshot, targetEditor);
        logger.info("Preview session started with fallback bundle: " + snapshot.fallbackBundleId);
        return true;
    }

    private boolean preparePreviewFallbackIfNeeded() {
        synchronized (this.previewFallbackLock) {
            if (Boolean.TRUE.equals(this.previewSessionEnabled)) {
                return true;
            }
            final BundleInfo current = this.implementation.getCurrentBundle();
            if (current == null || current.isErrorStatus() || !this.implementation.setPreviewFallbackBundle(current.getId())) {
                logger.error("Could not save current bundle as preview fallback");
                return false;
            }
            final SharedPreferences.Editor localEditor = this.editPrefs();
            final String previousNextId = this.hasPendingStagedPreviewNextBundle
                ? this.pendingStagedPreviewNextBundleId
                : this.capturePreviewNextBundleId();
            if (localEditor != null) {
                if (previousNextId == null) {
                    localEditor.remove(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY);
                } else {
                    localEditor.putString(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY, previousNextId);
                }
                localEditor.putString(PREVIEW_PREVIOUS_APP_ID_PREF_KEY, this.implementation.appId);
                if (this.prefs != null && this.prefs.contains(DEFAULT_CHANNEL_PREF_KEY)) {
                    localEditor.putString(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_PREF_KEY, this.prefs.getString(DEFAULT_CHANNEL_PREF_KEY, ""));
                    localEditor.putBoolean(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_WAS_SET_PREF_KEY, true);
                } else {
                    localEditor.remove(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_PREF_KEY);
                    localEditor.putBoolean(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_WAS_SET_PREF_KEY, false);
                }
                localEditor.putBoolean(PREVIEW_PREVIOUS_SHAKE_MENU_PREF_KEY, Boolean.TRUE.equals(this.shakeMenuEnabled));
                localEditor.putBoolean(
                    PREVIEW_PREVIOUS_SHAKE_CHANNEL_SELECTOR_PREF_KEY,
                    Boolean.TRUE.equals(this.shakeChannelSelectorEnabled)
                );
                localEditor.apply();
            }
            logger.info("Preview session started with fallback bundle: " + current);
            return true;
        }
    }

    private void activatePreviewSessionState() {
        this.activatePreviewSessionState(this.editPrefs(), false);
    }

    private void activatePreviewSessionState(final SharedPreferences.Editor targetEditor) {
        this.activatePreviewSessionState(targetEditor, false);
    }

    private void activatePreviewSessionState(final SharedPreferences.Editor targetEditor, final boolean ownsPendingFallback) {
        synchronized (this.previewSelectionLock) {
            // Advance previewSessionGeneration on every newly activated preview session so a session
            // started via startPreviewSession() without an intervening bundle selection receives a fresh
            // ownership token distinct from any finalized prior session without perturbing previewSelections.
            this.previewSessionGeneration.incrementAndGet();
            this.activatePreviewSessionStateLocked(targetEditor, ownsPendingFallback);
        }
        this.syncShakeMenuLifecycle();
    }

    private void activatePreviewSessionStateLocked(final SharedPreferences.Editor targetEditor, final boolean ownsPendingFallback) {
        this.activatePreviewSessionStateLocked(targetEditor, ownsPendingFallback, false, true, null);
    }

    private void activatePreviewSessionStateLocked(
        final SharedPreferences.Editor targetEditor,
        final boolean ownsPendingFallback,
        final boolean ownsPendingStagedNext,
        final boolean recaptureNextBundle,
        final String stagedPreviousNextBundleId
    ) {
        synchronized (this.previewFallbackLock) {
            final boolean wasActive = Boolean.TRUE.equals(this.previewSessionEnabled);
            this.clearIncomingPreviewTransition();
            this.hidePreviewTransitionLoader("preview-session-started");
            synchronized (CapgoUpdater.nextBundleLock) {
                if (!wasActive && targetEditor != null) {
                    final String currentNextId;
                    if (!recaptureNextBundle) {
                        currentNextId = stagedPreviousNextBundleId;
                    } else if (this.hasPendingStagedPreviewNextBundle) {
                        currentNextId = this.pendingStagedPreviewNextBundleId;
                    } else {
                        currentNextId = this.capturePreviewNextBundleId();
                    }
                    if (currentNextId == null) {
                        targetEditor.remove(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY);
                    } else {
                        targetEditor.putString(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY, currentNextId);
                    }
                    targetEditor.remove(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY);
                }
                this.previewSessionEnabled = true;
                this.previewSessionAlertPending = true;
                this.implementation.previewSession = true;
            }
            this.hasPendingStagedPreviewNextBundle = false;
            this.pendingStagedPreviewNextBundleId = null;
            if (ownsPendingStagedNext) {
                this.activeStagedPreviewNextEntries = Math.max(0, this.activeStagedPreviewNextEntries - 1);
            }
            this.shakeMenuEnabled = ShakeMenuFactory.isSupported();
            if (ownsPendingFallback) {
                this.activePreviewFallbackEntries = Math.max(0, this.activePreviewFallbackEntries - 1);
                if (this.activePreviewFallbackEntries == 0) {
                    this.pendingPreviewFallbackSnapshot = null;
                }
            }
            if (targetEditor != null) {
                targetEditor.putBoolean(PREVIEW_SESSION_PREF_KEY, true);
                targetEditor.putBoolean(PREVIEW_SESSION_ALERT_PENDING_PREF_KEY, true);
                targetEditor.apply();
            }
        }
    }

    @PluginMethod
    public void startPreviewSession(final PluginCall call) {
        if (!Boolean.TRUE.equals(this.allowPreview)) {
            this.hidePreviewTransitionLoader("preview-session-not-allowed");
            logger.error("startPreviewSession not allowed set allowPreview in your config to true to enable it");
            call.reject("startPreviewSession not allowed");
            return;
        }
        final String previewAppId = this.normalizePreviewAppId(call.getString("appId"));
        final String rawPayloadUrl = call.getString("payloadUrl");
        final String previewPayloadUrl = this.normalizePreviewPayloadUrl(rawPayloadUrl);
        if (this.hasPreviewPayloadUrl(rawPayloadUrl) && previewPayloadUrl == null) {
            this.hidePreviewTransitionLoader("preview-session-invalid-payload");
            logger.error("startPreviewSession called with invalid payloadUrl");
            call.reject("Invalid preview payloadUrl");
            return;
        }
        startNewThread(() -> {
            boolean ownsPendingFallback = false;
            try {
                final SharedPreferences.Editor localEditor = this.editPrefs();
                final int fallbackState = this.beginPreviewFallbackEntry(localEditor);
                if (fallbackState < 0) {
                    this.hidePreviewTransitionLoader("preview-session-fallback-failed");
                    call.reject("Could not save current bundle as preview fallback");
                    return;
                }
                ownsPendingFallback = fallbackState > 0;

                if (previewAppId != null) {
                    this.setActiveAppId(previewAppId);
                    if (localEditor != null) {
                        localEditor.putString(PREVIEW_APP_ID_PREF_KEY, previewAppId);
                    }
                    logger.info("Preview session using appId: " + previewAppId);
                }

                if (localEditor != null) {
                    if (previewPayloadUrl != null) {
                        localEditor.putString(PREVIEW_PAYLOAD_URL_PREF_KEY, previewPayloadUrl);
                        logger.info("Preview session using payload URL");
                    } else {
                        localEditor.remove(PREVIEW_PAYLOAD_URL_PREF_KEY);
                    }

                    final String previewName = this.normalizedPreviewMetadataValue(call.getString("name"));
                    if (previewName == null) {
                        localEditor.remove(PREVIEW_NAME_PREF_KEY);
                    } else {
                        localEditor.putString(PREVIEW_NAME_PREF_KEY, previewName);
                    }

                    final String previewSource = this.normalizedPreviewMetadataValue(call.getString("source"));
                    if (previewSource == null) {
                        localEditor.remove(PREVIEW_SOURCE_PREF_KEY);
                    } else {
                        localEditor.putString(PREVIEW_SOURCE_PREF_KEY, previewSource);
                    }
                }

                this.activatePreviewSessionState(localEditor, ownsPendingFallback);
                ownsPendingFallback = false;
                call.resolve();
            } catch (final Exception e) {
                this.releasePreviewFallbackOnFailure(ownsPendingFallback);
                this.hidePreviewTransitionLoader("preview-session-failed");
                logger.error("Could not start preview session " + e.getMessage());
                call.reject("Could not start preview session", e);
            }
        });
    }

    @PluginMethod
    public void listPreviews(final PluginCall call) {
        if (!Boolean.TRUE.equals(this.allowPreview)) {
            call.reject("listPreviews not allowed");
            return;
        }

        final JSArray previews = this.listPreviewInfos(true);
        final JSObject ret = new JSObject();
        ret.put("previews", previews);
        ret.put("currentBundle", InternalUtils.mapToJSObject(this.implementation.getCurrentBundle().toJSONMap()));

        for (int i = 0; i < previews.length(); i++) {
            final JSONObject preview = previews.optJSONObject(i);
            if (preview != null && preview.optBoolean("isActive", false)) {
                ret.put("current", preview);
                break;
            }
        }

        final BundleInfo liveBundle = this.implementation.getPreviewFallbackBundle();
        if (liveBundle != null) {
            ret.put("liveBundle", InternalUtils.mapToJSObject(liveBundle.toJSONMap()));
        }

        call.resolve(ret);
    }

    @PluginMethod
    public void setPreview(final PluginCall call) {
        if (!Boolean.TRUE.equals(this.allowPreview)) {
            call.reject("setPreview not allowed");
            return;
        }
        final String id = trimmedOrNull(call.getString("id"));
        if (id == null || id.isEmpty()) {
            call.reject("setPreview called without id");
            return;
        }
        final JSObject preview = this.storedPreviewInfo(id);
        if (preview == null) {
            call.reject("Preview " + id + " is not available locally");
            return;
        }

        this.showPreviewTransitionLoader("set-preview");
        startNewThread(() -> {
            boolean ownsPendingFallback = false;
            try {
                final SharedPreferences.Editor localEditor = this.editPrefs();
                final StagedTransition transition;
                final String stagedPreviousNextBundleId;
                synchronized (this.previewSelectionLock) {
                    final String[] stagedNextBundleOut = new String[1];
                    final int fallbackState = this.beginPreviewFallbackEntry(localEditor, true, stagedNextBundleOut);
                    if (fallbackState < 0) {
                        this.hidePreviewTransitionLoader("set-preview-fallback-failed");
                        call.reject("Could not save current bundle as preview fallback");
                        return;
                    }
                    ownsPendingFallback = fallbackState > 0;
                    stagedPreviousNextBundleId = stagedNextBundleOut[0];

                    transition = this.stageTrackedTransition(BundleInfo.ID_BUILTIN.equals(id), true, () -> this.implementation.set(id));
                    if (transition == null) {
                        this.releasePreviewFallbackOnFailure(ownsPendingFallback, ownsPendingFallback);
                        ownsPendingFallback = false;
                        this.hidePreviewTransitionLoader("set-preview-failed");
                        call.reject("Preview " + id + " cannot be applied");
                        return;
                    }
                    this.previewSelections.incrementAndGet();
                }

                final boolean ownsPendingFallbackForStage = ownsPendingFallback;
                ownsPendingFallback = false;
                this.attachTransitionLifecycleCallbacks(
                    transition,
                    () -> {
                        final BundleInfo bundle = this.implementation.getBundleInfo(id);
                        this.updateCurrentPreviewSessionMetadataFrom(preview, localEditor);
                        this.activatePreviewSessionStateLocked(
                            localEditor,
                            ownsPendingFallbackForStage,
                            ownsPendingFallbackForStage,
                            false,
                            stagedPreviousNextBundleId
                        );
                        this.recordPreviewBundle(bundle);
                    },
                    () -> {
                        this.syncShakeMenuLifecycle();
                        if (this.transitionStillOwnsCurrentStage(transition)) {
                            this.notifyBundleSet(this.implementation.getBundleInfo(id));
                            this.showPreviewSessionNoticeIfNeeded();
                        }
                    },
                    ownsPendingFallbackForStage ? () -> this.releasePreviewFallbackOnFailure(true, true) : null
                );

                if (!this.reloadWithoutWaitingForAppReady(transition)) {
                    this.handleFailedImmediateReloadTransition(transition);
                    this.hidePreviewTransitionLoader("set-preview-reload-failed");
                    call.reject("Reload failed after setting preview " + id);
                    return;
                }

                this.commitStagedTransition(transition);
                call.resolve();
            } catch (final Exception e) {
                this.releasePreviewFallbackOnFailure(ownsPendingFallback, ownsPendingFallback);
                this.hidePreviewTransitionLoader("set-preview-error");
                logger.error("Could not set preview " + id + ": " + e.getMessage());
                call.reject("Could not set preview " + id, e);
            }
        });
    }

    public JSArray previewMenuPreviews() {
        return this.listPreviewInfos(true);
    }

    public boolean setPreviewFromShakeMenu(final String rawId) {
        final String id = trimmedOrNull(rawId);
        final JSObject preview = id == null || id.isEmpty() ? null : this.storedPreviewInfo(id);
        if (!Boolean.TRUE.equals(this.allowPreview) || preview == null) {
            return false;
        }

        this.showPreviewTransitionLoader("set-preview-menu");
        boolean ownsPendingFallback = false;
        try {
            final SharedPreferences.Editor localEditor = this.editPrefs();
            final StagedTransition transition;
            final String stagedPreviousNextBundleId;
            synchronized (this.previewSelectionLock) {
                final String[] stagedNextBundleOut = new String[1];
                final int fallbackState = this.beginPreviewFallbackEntry(localEditor, true, stagedNextBundleOut);
                if (fallbackState < 0) {
                    this.hidePreviewTransitionLoader("set-preview-menu-fallback-failed");
                    return false;
                }
                ownsPendingFallback = fallbackState > 0;
                stagedPreviousNextBundleId = stagedNextBundleOut[0];

                transition = this.stageTrackedTransition(BundleInfo.ID_BUILTIN.equals(id), true, () -> this.implementation.set(id));
                if (transition == null) {
                    this.releasePreviewFallbackOnFailure(ownsPendingFallback, ownsPendingFallback);
                    ownsPendingFallback = false;
                    this.hidePreviewTransitionLoader("set-preview-menu-failed");
                    return false;
                }
                this.previewSelections.incrementAndGet();
            }

            final boolean ownsPendingFallbackForStage = ownsPendingFallback;
            ownsPendingFallback = false;
            this.attachTransitionLifecycleCallbacks(
                transition,
                () -> {
                    final BundleInfo bundle = this.implementation.getBundleInfo(id);
                    this.updateCurrentPreviewSessionMetadataFrom(preview, localEditor);
                    this.activatePreviewSessionStateLocked(
                        localEditor,
                        ownsPendingFallbackForStage,
                        ownsPendingFallbackForStage,
                        false,
                        stagedPreviousNextBundleId
                    );
                    this.recordPreviewBundle(bundle);
                },
                () -> {
                    this.syncShakeMenuLifecycle();
                    if (this.transitionStillOwnsCurrentStage(transition)) {
                        this.notifyBundleSet(this.implementation.getBundleInfo(id));
                        this.showPreviewSessionNoticeIfNeeded();
                    }
                },
                ownsPendingFallbackForStage ? () -> this.releasePreviewFallbackOnFailure(true, true) : null
            );

            if (!this.reloadWithoutWaitingForAppReady(transition)) {
                this.handleFailedImmediateReloadTransition(transition);
                this.hidePreviewTransitionLoader("set-preview-menu-reload-failed");
                return false;
            }

            this.commitStagedTransition(transition);
            return true;
        } catch (final RuntimeException e) {
            this.releasePreviewFallbackOnFailure(ownsPendingFallback, ownsPendingFallback);
            this.hidePreviewTransitionLoader("set-preview-menu-error");
            throw e;
        }
    }

    @PluginMethod
    public void resetPreview(final PluginCall call) {
        if (!Boolean.TRUE.equals(this.previewSessionEnabled)) {
            call.resolve();
            return;
        }
        startNewThread(() -> {
            try {
                if (this.leavePreviewSessionFromShakeMenu()) {
                    call.resolve();
                } else {
                    call.reject("Could not leave preview session");
                }
            } catch (final Exception e) {
                this.hidePreviewTransitionLoader("reset-preview-error");
                logger.error("Could not leave preview session: " + e.getMessage());
                call.reject("Could not leave preview session", e);
            }
        });
    }

    @PluginMethod
    public void deletePreview(final PluginCall call) {
        if (!Boolean.TRUE.equals(this.allowPreview)) {
            call.reject("deletePreview not allowed");
            return;
        }
        final String id = trimmedOrNull(call.getString("id"));
        if (id == null || id.isEmpty()) {
            call.reject("deletePreview called without id");
            return;
        }
        if (Boolean.TRUE.equals(this.previewSessionEnabled) && this.implementation.getCurrentBundle().getId().equals(id)) {
            call.reject("Cannot delete the active preview");
            return;
        }

        final boolean removed;
        synchronized (this.previewSessionsLock) {
            final JSONObject sessions = this.previewSessionsJson();
            removed = sessions.has(id);
            sessions.remove(id);
            this.savePreviewSessionsJson(sessions);
        }

        boolean deleted = false;
        final BundleInfo fallback = this.implementation.getPreviewFallbackBundle();
        final BundleInfo next = this.implementation.getNextBundle();
        if (
            removed &&
            !BundleInfo.ID_BUILTIN.equals(id) &&
            (fallback == null || !id.equals(fallback.getId())) &&
            (next == null || !id.equals(next.getId()))
        ) {
            try {
                deleted = this.implementation.delete(id, false);
            } catch (final Exception err) {
                logger.warn("Could not delete preview bundle " + id + ": " + err.getMessage());
            }
        }

        final JSObject ret = new JSObject();
        ret.put("removed", removed);
        ret.put("deleted", deleted);
        call.resolve(ret);
    }

    @PluginMethod
    public void checkPreviewUpdate(final PluginCall call) {
        this.handlePreviewUpdate(call, false);
    }

    @PluginMethod
    public void updatePreview(final PluginCall call) {
        this.handlePreviewUpdate(call, true);
    }

    private void handlePreviewUpdate(final PluginCall call, final boolean shouldDownload) {
        if (!Boolean.TRUE.equals(this.allowPreview)) {
            call.reject("Preview updates not allowed");
            return;
        }
        final String id = trimmedOrNull(call.getString("id"));
        if (id == null || id.isEmpty()) {
            call.reject("Preview update called without id");
            return;
        }
        final JSObject preview = this.storedPreviewInfo(id);
        final String payloadUrl = preview == null ? null : this.normalizePreviewPayloadUrl(preview.optString("payloadUrl", null));
        if (payloadUrl == null) {
            call.reject("Preview " + id + " has no payloadUrl to update from");
            return;
        }

        startNewThread(() -> {
            try {
                final JSONObject payload = this.fetchPreviewPayload(payloadUrl);
                final String version = payload.optString("version", "").trim();
                if (version.isEmpty()) {
                    throw new IOException("Preview payload is missing a version");
                }

                final BundleInfo currentPreviewBundle = this.implementation.getBundleInfo(id);
                final boolean upToDate = version.equals(currentPreviewBundle.getVersionName());
                if (upToDate || !shouldDownload) {
                    final JSObject ret = new JSObject();
                    ret.put("preview", preview);
                    ret.put("latestVersion", version);
                    ret.put("upToDate", upToDate);
                    ret.put("updated", false);
                    ret.put("bundle", InternalUtils.mapToJSObject(currentPreviewBundle.toJSONMap()));
                    call.resolve(ret);
                    return;
                }

                final BundleInfo next = this.downloadPreviewPayloadBundle(payload);
                if (next.isErrorStatus()) {
                    throw new IOException("Download failed: " + next.getStatus());
                }

                // Only an update of the active preview selects it again; saving an update for an inactive
                // preview changes no session, so it must not keep a pending preview exit from finalizing.
                // The switch and its mark share the lock, so a rejected switch is not counted either.
                final boolean wasActive;
                final StagedTransition transition;
                synchronized (this.previewSelectionLock) {
                    wasActive =
                        Boolean.TRUE.equals(this.previewSessionEnabled) && this.implementation.getCurrentBundle().getId().equals(id);
                    if (wasActive) {
                        transition = this.stageTrackedTransition(next.isBuiltin(), true, () -> this.implementation.set(next.getId()));
                        if (transition == null) {
                            throw new IOException("Downloaded preview bundle cannot be applied");
                        }
                        this.previewSelections.incrementAndGet();
                    } else {
                        transition = null;
                    }
                }
                final JSObject savedPreview;
                if (wasActive) {
                    final java.util.concurrent.atomic.AtomicReference<JSObject> savedPreviewHolder =
                        new java.util.concurrent.atomic.AtomicReference<>();
                    this.attachTransitionLifecycleCallbacks(
                        transition,
                        () -> savedPreviewHolder.set(this.recordPreviewBundle(next, id)),
                        () -> {
                            if (this.transitionStillOwnsCurrentStage(transition)) {
                                this.notifyBundleSetAfterReload(next);
                                this.showPreviewSessionNoticeIfNeeded();
                            }
                        },
                        null
                    );
                    if (!this.reloadWithoutWaitingForAppReady(transition)) {
                        this.handleFailedImmediateReloadTransition(transition);
                        throw new IOException("Reload failed after updating preview");
                    }
                    this.commitStagedTransition(transition);
                    final JSObject recordedPreview = savedPreviewHolder.get();
                    if (recordedPreview == null) {
                        throw new IOException("Preview update was superseded before it was recorded");
                    }
                    savedPreview = recordedPreview;
                } else {
                    savedPreview = this.recordPreviewBundle(next, id);
                }

                final JSObject ret = new JSObject();
                ret.put("preview", savedPreview);
                ret.put("latestVersion", version);
                ret.put("upToDate", false);
                ret.put("updated", true);
                ret.put("bundle", InternalUtils.mapToJSObject(next.toJSONMap()));
                call.resolve(ret);
            } catch (final Exception err) {
                logger.error("Could not update preview: " + err.getMessage());
                call.reject("Could not update preview: " + err.getMessage());
            }
        });
    }

    public boolean leavePreviewSessionFromShakeMenu() {
        this.showPreviewTransitionLoader("leave-preview-session");
        // The session ends with the reset's finalization, under the same lock as its ownership check.
        final boolean didReset = this.resetToPreviewFallbackBundle(() -> this.endPreviewSession(true));
        if (!didReset) {
            this.hidePreviewTransitionLoader("leave-preview-session-failed");
            return false;
        }
        // The reset ended the session, unless a newer request loaded another bundle or selected a preview.
        return true;
    }

    private boolean finishPreviewExitOnStageCommit(
        final long stagedSequence,
        final StagedTransition exitTransition,
        final String stagedPath,
        final long previewSelectionsAtStart,
        final long previewSessionGenerationAtStart,
        final Runnable finish
    ) {
        synchronized (this.previewSelectionLock) {
            synchronized (this) {
                final long expectedSequence = exitTransition != null ? exitTransition.activeSequence : stagedSequence;
                if (
                    this.previewSelections.get() != previewSelectionsAtStart ||
                    this.previewSessionGeneration.get() != previewSessionGenerationAtStart ||
                    (this.lastFinalizedPreviewSelectionToken == previewSelectionsAtStart &&
                        this.lastFinalizedPreviewSessionGeneration == previewSessionGenerationAtStart) ||
                    this.bundleStagingSequence != expectedSequence
                ) {
                    return false;
                }
                final boolean committedViaRollback = exitTransition != null && exitTransition.committedViaRollbackRecovery;
                if (stagedPath != null) {
                    if (committedViaRollback) {
                        // A deferred exit commit firing during rollback of a failed contender runs before the
                        // recovery reload replaces the contender's liveReadyPage (e.g. "public"). Verify
                        // against the already-restored bundle path instead of the contender's stale page.
                        final String currentPath = this.implementation == null ? null : this.implementation.getCurrentBundlePath();
                        final String normalizedCurrent = currentPath == null || currentPath.trim().isEmpty() ? "public" : currentPath;
                        if (currentPath != null && !stagedPath.equals(normalizedCurrent)) {
                            return false;
                        }
                    } else {
                        final ReadyPageState livePage;
                        synchronized (this.readyGuardLock) {
                            livePage = this.currentNavigationReadyPageLocked();
                        }
                        if (livePage != null && !stagedPath.equals(livePage.bundlePath)) {
                            return false;
                        }
                    }
                }
                if (!committedViaRollback) {
                    this.adoptNewerLoadOfTheSameBundle(stagedPath, previewSelectionsAtStart);
                    if (this.lastReloadWasSuperseded()) {
                        return false;
                    }
                }
                this.lastFinalizedPreviewSelectionToken = previewSelectionsAtStart;
                this.lastFinalizedPreviewSessionGeneration = previewSessionGenerationAtStart;
                if (committedViaRollback) {
                    final boolean savedSuperseded = this.lastReloadSuperseded.get();
                    this.lastReloadSuperseded.set(false);
                    try {
                        finish.run();
                    } finally {
                        this.lastReloadSuperseded.set(savedSuperseded);
                    }
                } else {
                    finish.run();
                }
                return true;
            }
        }
    }

    private StagedTransition attachPreviewExitFinalization(
        final Long stagedSequence,
        final String stagedPath,
        final long previewSelectionsAtStart,
        final long previewSessionGenerationAtStart,
        final Runnable runFinalizeOnce
    ) {
        if (stagedSequence == null) {
            return null;
        }
        final StagedTransition exitTransition;
        synchronized (this) {
            exitTransition = this.findStagedTransitionByTokenLocked(stagedSequence);
        }
        this.attachTransitionLifecycleCallbacks(
            exitTransition,
            null,
            () ->
                this.finishPreviewExitOnStageCommit(
                    stagedSequence.longValue(),
                    exitTransition,
                    stagedPath,
                    previewSelectionsAtStart,
                    previewSessionGenerationAtStart,
                    runFinalizeOnce
                ),
            null
        );
        return exitTransition;
    }

    private boolean isPreviewExitCarriedBySameStage(
        final long stagedSequence,
        final StagedTransition exitTransition,
        final boolean rolledBack,
        final AtomicBoolean exitFinalized
    ) {
        if (rolledBack) {
            return false;
        }
        if (exitFinalized.get()) {
            return true;
        }
        synchronized (this) {
            final long expectedSequence = exitTransition != null ? exitTransition.activeSequence : stagedSequence;
            if (this.reloadRetiredByDifferentStage.get() || this.bundleStagingSequence != expectedSequence || exitTransition == null) {
                return false;
            }
            if (exitTransition.committed) {
                return true;
            }
            if (this.activeStagedTransition != exitTransition) {
                return false;
            }
            synchronized (this.bundleDispatchLock) {
                synchronized (this.readyGuardLock) {
                    return this.hasActiveSameStageReloadLocked(exitTransition) || exitTransition.dispatched;
                }
            }
        }
    }

    private boolean leavePreviewSessionForIncomingPreviewLink() {
        this.showPreviewTransitionLoader("incoming-preview-deeplink");
        boolean didReload = false;

        try {
            final BundleInfo previewFallbackBundle;
            final CapgoUpdater.ResetState previousState;
            final long previewSelectionsAtStart;
            final long previewSessionGenerationAtStart;
            final String[] stagedPathOut = new String[1];
            final Long stagedSequence;
            synchronized (this.previewSelectionLock) {
                previewSelectionsAtStart = this.previewSelections.get();
                previewSessionGenerationAtStart = this.previewSessionGeneration.get();
                previewFallbackBundle = this.resolvePreviewFallbackBundle("incoming preview deeplink");
                if (previewFallbackBundle == null) {
                    return false;
                }
                synchronized (this) {
                    previousState = this.implementation.captureResetState();
                    stagedSequence = this.stageBundleForReloadCapturingSequence(
                        () -> {
                            final String staged = this.implementation.stagePreviewFallbackReloadPath(previewFallbackBundle);
                            stagedPathOut[0] = staged;
                            return staged != null;
                        },
                        previousState,
                        false,
                        true,
                        false
                    );
                }
            }
            if (stagedSequence == null) {
                logger.error("Could not stage preview fallback bundle");
                return false;
            }
            // The page a newer load must show to carry this exit: the fallback staged, not whatever the
            // current bundle preference reads by then.
            final String stagedPath = stagedPathOut[0];
            final AtomicBoolean exitFinalized = new AtomicBoolean(false);
            final Runnable runFinalizeOnce = () -> {
                if (exitFinalized.compareAndSet(false, true)) {
                    this.endPreviewSession(true);
                }
            };
            final StagedTransition exitTransition = this.attachPreviewExitFinalization(
                stagedSequence,
                stagedPath,
                previewSelectionsAtStart,
                previewSessionGenerationAtStart,
                runFinalizeOnce
            );

            if (!this.reloadWithoutWaitingForAppReadyForUntrackedStage(stagedSequence)) {
                if (this.lastReloadWasSuperseded()) {
                    final boolean adopted = this.finishPreviewExit(
                        stagedPath,
                        previewSelectionsAtStart,
                        previewSessionGenerationAtStart,
                        runFinalizeOnce,
                        exitFinalized
                    );
                    if (adopted) {
                        this.clearPendingUntrackedRollback(stagedSequence);
                    } else {
                        this.finishSupersededUntrackedStage(stagedSequence);
                    }
                    didReload = adopted;
                    return adopted;
                }
                if (this.lastDispatchSkippedSuperseded.get()) {
                    final boolean rolledBack = this.finishSupersededUntrackedStage(stagedSequence);
                    if (this.isPreviewExitCarriedBySameStage(stagedSequence, exitTransition, rolledBack, exitFinalized)) {
                        didReload = true;
                        return true;
                    }
                } else {
                    this.restoreUntrackedStagingFailure(stagedSequence, () ->
                        this.implementation.restoreResetStatePreservingNextBundle(previousState)
                    );
                }
                return false;
            }
            // Unless a newer request staged/loaded another bundle or selected a preview: then leave its
            // preview and session state as they are.
            this.finishPreviewExitOnStageCommit(
                stagedSequence,
                exitTransition,
                stagedPath,
                previewSelectionsAtStart,
                previewSessionGenerationAtStart,
                runFinalizeOnce
            );
            this.clearPendingUntrackedRollback(stagedSequence);
            didReload = true;
            return true;
        } finally {
            this.clearIncomingPreviewTransition();
            if (!didReload) {
                this.hidePreviewTransitionLoader("incoming-preview-deeplink-failed");
            }
        }
    }

    private void leavePreviewSessionForLaunchIntentIfNeeded() {
        final Bridge bridge = getBridge();
        final Activity launchActivity = bridge == null ? null : bridge.getActivity();
        final Intent intent = launchActivity == null ? null : launchActivity.getIntent();
        if (
            intent == null ||
            !Intent.ACTION_VIEW.equals(intent.getAction()) ||
            intent.getData() == null ||
            !Boolean.TRUE.equals(this.previewSessionEnabled) ||
            !isPreviewDeepLink(intent.getData()) ||
            Boolean.TRUE.equals(this.isLeavingPreviewForIncomingLink)
        ) {
            return;
        }

        this.isLeavingPreviewForIncomingLink = true;
        this.showPreviewTransitionLoader("preview-launch-deeplink");
        logger.info("Preview deeplink launch detected while preview session is active; restoring fallback before initial load");
        if (!this.leavePreviewSessionWithoutReload()) {
            logger.error("Could not leave preview session before initial preview deeplink routing");
            this.isLeavingPreviewForIncomingLink = false;
            this.hidePreviewTransitionLoader("preview-launch-deeplink-failed");
        }
    }

    private boolean leavePreviewSessionWithoutReload() {
        return this.leavePreviewSessionWithoutReload(false);
    }

    private boolean leavePreviewSessionWithoutReload(final boolean keepPreviewGuard) {
        // Launch-time routing: the startup version floor runs afterwards and reports a below-native fallback.
        final BundleInfo previewFallbackBundle = this.resolvePreviewFallbackBundle("preview deeplink launch", false);
        if (previewFallbackBundle == null) {
            return false;
        }
        if (!this.implementation.stagePreviewFallbackReload(previewFallbackBundle)) {
            logger.error("Could not stage preview fallback bundle");
            return false;
        }

        this.endPreviewSession(keepPreviewGuard);
        return true;
    }

    public boolean reloadPreviewSessionFromShakeMenu() {
        this.showPreviewTransitionLoader("reload-preview-session");
        final boolean didReload;
        final String payloadUrl = this.storedPreviewPayloadUrl();
        if (payloadUrl != null) {
            didReload = this.refreshPreviewSessionFromPayloadUrl(payloadUrl);
        } else {
            didReload = this.reloadWithoutWaitingForAppReady();
        }

        if (!didReload) {
            this.hidePreviewTransitionLoader("reload-preview-session-failed");
        }
        return didReload;
    }

    public boolean hasActivePreviewSession() {
        return Boolean.TRUE.equals(this.previewSessionEnabled);
    }

    private boolean resetToPreviewFallbackBundle() {
        return this.resetToPreviewFallbackBundle(null);
    }

    /** Resets to the preview fallback; {@code alsoOnFinish} runs with the reset's finalization. */
    private boolean resetToPreviewFallbackBundle(final Runnable alsoOnFinish) {
        final BundleInfo fallback;
        final CapgoUpdater.ResetState previousState;
        final String previousBundleName;
        final long previewSelectionsAtStart;
        final long previewSessionGenerationAtStart;
        final String[] stagedPathOut = new String[1];
        final Long stagedSequence;
        synchronized (this.previewSelectionLock) {
            previewSelectionsAtStart = this.previewSelections.get();
            previewSessionGenerationAtStart = this.previewSessionGeneration.get();
            fallback = this.resolvePreviewFallbackBundle("leave preview");
            if (fallback == null) {
                return false;
            }
            synchronized (this) {
                previousState = this.implementation.captureResetState();
                previousBundleName = this.implementation.getCurrentBundle().getVersionName();
                logger.info("Resetting to preview fallback bundle: " + fallback.getVersionName());
                stagedSequence = this.stageBundleForReloadCapturingSequence(
                    () -> {
                        final String staged = this.implementation.stagePreviewFallbackReloadPath(fallback);
                        stagedPathOut[0] = staged;
                        return staged != null;
                    },
                    previousState,
                    false,
                    true,
                    false
                );
            }
        }
        final String stagedPath = stagedPathOut[0];
        final Runnable finalizeExit = () -> {
            this.implementation.finalizeResetTransition(previousBundleName, false);
            this.notifyBundleSetAfterReload(fallback);
            if (alsoOnFinish != null) {
                alsoOnFinish.run();
            }
        };
        final AtomicBoolean exitFinalized = new AtomicBoolean(false);
        final Runnable runFinalizeOnce = () -> {
            if (exitFinalized.compareAndSet(false, true)) {
                finalizeExit.run();
            }
        };
        final StagedTransition exitTransition = this.attachPreviewExitFinalization(
            stagedSequence,
            stagedPath,
            previewSelectionsAtStart,
            previewSessionGenerationAtStart,
            runFinalizeOnce
        );
        if (stagedSequence != null && this.reloadWithoutWaitingForAppReadyForUntrackedStage(stagedSequence)) {
            // Unless a newer request staged/loaded another bundle or selected a preview: then no reset to
            // finalize and no session to end. The session ends under the same lock as the check.
            this.finishPreviewExitOnStageCommit(
                stagedSequence,
                exitTransition,
                stagedPath,
                previewSelectionsAtStart,
                previewSessionGenerationAtStart,
                runFinalizeOnce
            );
            this.clearPendingUntrackedRollback(stagedSequence);
            return true;
        }
        if (stagedSequence != null) {
            if (this.lastReloadWasSuperseded()) {
                final boolean adopted = this.finishPreviewExit(
                    stagedPath,
                    previewSelectionsAtStart,
                    previewSessionGenerationAtStart,
                    runFinalizeOnce,
                    exitFinalized
                );
                if (adopted) {
                    this.clearPendingUntrackedRollback(stagedSequence);
                } else {
                    this.finishSupersededUntrackedStage(stagedSequence);
                }
                return adopted;
            }
            if (this.lastDispatchSkippedSuperseded.get()) {
                final boolean rolledBack = this.finishSupersededUntrackedStage(stagedSequence);
                if (this.isPreviewExitCarriedBySameStage(stagedSequence, exitTransition, rolledBack, exitFinalized)) {
                    return true;
                }
            } else {
                this.restoreUntrackedStagingFailure(stagedSequence, () ->
                    this.implementation.restoreResetStatePreservingNextBundle(previousState)
                );
            }
        } else {
            this.implementation.restoreResetStatePreservingNextBundle(previousState);
        }
        return false;
    }

    private BundleInfo resolvePreviewFallbackBundle(final String reason) {
        return this.resolvePreviewFallbackBundle(reason, true);
    }

    private BundleInfo resolvePreviewFallbackBundle(final String reason, final boolean enforceVersionFloor) {
        final BundleInfo fallback = this.implementation.getPreviewFallbackBundle();
        final boolean usable = fallback != null && !fallback.isErrorStatus() && this.implementation.canSet(fallback);
        // A native upgrade during preview can leave the fallback below the version floor; never reactivate it.
        final boolean meetsFloor = usable && (!enforceVersionFloor || this.fallbackMeetsVersionFloor(fallback));
        if (meetsFloor) {
            return fallback;
        }

        if (fallback == null) {
            logger.warn("No preview fallback bundle available for " + reason + ". Falling back to builtin bundle.");
        } else if (fallback.isErrorStatus()) {
            logger.warn("Preview fallback bundle is in error state for " + reason + ". Falling back to builtin bundle.");
        } else if (usable) {
            logger.warn("Preview fallback bundle is below the native version for " + reason + ". Falling back to builtin bundle.");
        } else {
            logger.warn("Preview fallback bundle is not installable for " + reason + ". Falling back to builtin bundle.");
        }

        final BundleInfo builtin = this.implementation.getBundleInfo(BundleInfo.ID_BUILTIN);
        if (builtin != null && !builtin.isErrorStatus() && this.implementation.canSet(builtin)) {
            return builtin;
        }

        logger.error("Builtin bundle is not available to leave preview for " + reason);
        return null;
    }

    boolean fallbackMeetsVersionFloor(final BundleInfo fallback) {
        if (fallback.isBuiltin()) {
            return true;
        }
        try {
            this.implementation.requireVersionNotBelowBuiltin(fallback.getVersionName());
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void endPreviewSession() {
        this.endPreviewSession(false);
    }

    private void endPreviewSession(final boolean keepPreviewGuard) {
        final boolean previousShakeMenuEnabled = this.prefs.getBoolean(
            PREVIEW_PREVIOUS_SHAKE_MENU_PREF_KEY,
            this.getConfig().getBoolean("shakeMenu", false)
        );
        final boolean previousShakeChannelSelectorEnabled = this.prefs.getBoolean(
            PREVIEW_PREVIOUS_SHAKE_CHANNEL_SELECTOR_PREF_KEY,
            this.getConfig().getBoolean("allowShakeChannelSelector", false)
        );
        final boolean nextBundleRestored = this.restorePreviewPreviousNextBundle();
        this.restorePreviewPreviousAppId();
        this.restorePreviewPreviousDefaultChannel();

        this.previewSessionEnabled = false;
        this.previewSessionAlertPending = false;
        boolean keptPreviewGuard = false;
        if (keepPreviewGuard) {
            // Auto-updates stay blocked until the fallback page reports ready, unless the live page already
            // did: that report found the session still active and kept the guard, and no later one would
            // clear it. With notifyAppReady recording its report under the same lock, a report either
            // comes first (no guard kept) or clears this guard afterwards (the session has ended).
            synchronized (this.readyGuardLock) {
                final ReadyPageState navigationPage = this.currentNavigationReadyPageLocked();
                if (this.readyReportedPage == null || this.readyReportedPage != navigationPage) {
                    this.implementation.previewSession = true;
                    keptPreviewGuard = true;
                }
            }
        }
        if (!keptPreviewGuard) {
            this.clearIncomingPreviewTransition();
        }
        this.shakeMenuEnabled = ShakeMenuFactory.isSupported() && previousShakeMenuEnabled;
        this.shakeChannelSelectorEnabled = ShakeMenuFactory.isSupported() && previousShakeChannelSelectorEnabled;
        this.syncShakeMenuLifecycle();
        this.implementation.setPreviewFallbackBundle(null);
        this.clearPreviewSessionPreferences(!nextBundleRestored);
        logger.info("Preview session ended");
    }

    private void clearPreviewSessionBecauseDisabled() {
        logger.info("Preview session disabled by config; restoring preview fallback");
        final BundleInfo bundleToRestore = this.resolvePreviewFallbackBundle("preview disabled");
        if (bundleToRestore != null) {
            this.implementation.stagePreviewFallbackReload(bundleToRestore);
        } else {
            logger.warn("Could not restore preview fallback while disabling preview");
        }

        final boolean nextBundleRestored = this.restorePreviewPreviousNextBundle();
        this.restorePreviewPreviousAppId();
        this.restorePreviewPreviousDefaultChannel();
        this.previewSessionEnabled = false;
        this.previewSessionAlertPending = false;
        this.isLeavingPreviewForIncomingLink = false;
        this.implementation.previewSession = false;
        this.hidePreviewTransitionLoader("preview-session-disabled");
        this.shakeMenuEnabled = ShakeMenuFactory.isSupported() && this.getConfig().getBoolean("shakeMenu", false);
        this.shakeChannelSelectorEnabled =
            ShakeMenuFactory.isSupported() && this.getConfig().getBoolean("allowShakeChannelSelector", false);
        this.shakeMenuGesture = normalizedShakeMenuGesture(this.getConfig().getString("shakeMenuGesture", SHAKE_MENU_GESTURE_SHAKE));
        this.syncShakeMenuLifecycle();
        this.clearPreviewSessionPreferences(!nextBundleRestored);
    }

    private void clearPreviewSessionPreferences() {
        this.clearPreviewSessionPreferences(false);
    }

    private void clearPreviewSessionPreferences(final boolean keepPendingNextBundleRestore) {
        if (this.implementation != null) {
            this.implementation.setPreviewFallbackBundle(null);
        }
        final SharedPreferences.Editor localEditor = this.editPrefs();
        if (localEditor == null) {
            return;
        }
        localEditor.remove(PREVIEW_SESSION_PREF_KEY);
        localEditor.remove(PREVIEW_PREVIOUS_SHAKE_MENU_PREF_KEY);
        localEditor.remove(PREVIEW_PREVIOUS_SHAKE_CHANNEL_SELECTOR_PREF_KEY);
        if (keepPendingNextBundleRestore) {
            localEditor.putBoolean(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY, true);
        } else {
            localEditor.remove(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY);
            localEditor.remove(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY);
        }
        localEditor.remove(PREVIEW_PREVIOUS_APP_ID_PREF_KEY);
        localEditor.remove(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_PREF_KEY);
        localEditor.remove(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_WAS_SET_PREF_KEY);
        localEditor.remove(PREVIEW_APP_ID_PREF_KEY);
        localEditor.remove(PREVIEW_PAYLOAD_URL_PREF_KEY);
        localEditor.remove(PREVIEW_NAME_PREF_KEY);
        localEditor.remove(PREVIEW_SOURCE_PREF_KEY);
        localEditor.remove(PREVIEW_SESSION_ALERT_PENDING_PREF_KEY);
        if (keepPendingNextBundleRestore) {
            localEditor.commit();
        } else {
            localEditor.apply();
        }
    }

    private void setActiveAppId(final String appId) {
        this.implementation.appId = appId;
        if (this.implementation.versionOs != null) {
            DownloadService.updateUserAgent(this.implementation.appId, this.pluginVersion, this.implementation.versionOs);
        }
    }

    private void restorePreviewPreviousAppId() {
        final String previousAppId = this.prefs.getString(PREVIEW_PREVIOUS_APP_ID_PREF_KEY, "");
        if (previousAppId == null || previousAppId.isEmpty()) {
            return;
        }
        this.setActiveAppId(previousAppId);
        logger.info("Restored appId after preview: " + previousAppId);
    }

    private void restorePreviewPreviousDefaultChannel() {
        final String configDefaultChannel = trimmedOrEmpty(this.getConfig().getString("defaultChannel", ""));
        final SharedPreferences.Editor localEditor = this.editPrefs();
        if (this.prefs.getBoolean(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_WAS_SET_PREF_KEY, false)) {
            final String previousDefaultChannel = this.prefs.getString(PREVIEW_PREVIOUS_DEFAULT_CHANNEL_PREF_KEY, "");
            this.implementation.defaultChannel = previousDefaultChannel;
            if (localEditor != null) {
                localEditor.putString(DEFAULT_CHANNEL_PREF_KEY, previousDefaultChannel);
                localEditor.apply();
            }
            logger.info("Restored defaultChannel after preview");
            return;
        }

        this.implementation.defaultChannel = configDefaultChannel;
        if (localEditor != null) {
            localEditor.remove(DEFAULT_CHANNEL_PREF_KEY);
            localEditor.remove(DEFAULT_CHANNEL_FROM_SET_CHANNEL_PREF_KEY);
            localEditor.apply();
        }
        logger.info("Restored defaultChannel after preview to config value");
    }

    private String normalizePreviewAppId(final String rawAppId) {
        if (rawAppId == null) {
            return null;
        }

        final String appId = rawAppId.trim();
        if (appId.isEmpty()) {
            return null;
        }

        final String lowercasedAppId = appId.toLowerCase(java.util.Locale.ROOT);
        if ("undefined".equals(lowercasedAppId) || "null".equals(lowercasedAppId)) {
            return null;
        }

        return appId;
    }

    private boolean hasPreviewPayloadUrl(final String rawPayloadUrl) {
        if (rawPayloadUrl == null) {
            return false;
        }

        final String payloadUrl = rawPayloadUrl.trim();
        if (payloadUrl.isEmpty()) {
            return false;
        }

        final String lowercasedPayloadUrl = payloadUrl.toLowerCase(java.util.Locale.ROOT);
        return !"undefined".equals(lowercasedPayloadUrl) && !"null".equals(lowercasedPayloadUrl);
    }

    private String normalizePreviewPayloadUrl(final String rawPayloadUrl) {
        if (!this.hasPreviewPayloadUrl(rawPayloadUrl)) {
            return null;
        }

        final String payloadUrl = rawPayloadUrl.trim();
        try {
            final URL parsedUrl = new URL(payloadUrl);
            final String protocol = parsedUrl.getProtocol();
            if (!"https".equals(protocol) && !"http".equals(protocol)) {
                return null;
            }
            return parsedUrl.toString();
        } catch (final MalformedURLException ignored) {
            return null;
        }
    }

    private String storedPreviewPayloadUrl() {
        return this.normalizePreviewPayloadUrl(this.prefs.getString(PREVIEW_PAYLOAD_URL_PREF_KEY, null));
    }

    private String previewPathFromUri(final Uri uri) {
        if ("capgo".equals(uri.getScheme())) {
            final String host = uri.getHost();
            final String path = uri.getPath();
            return ("/" + (host == null ? "" : host) + (path == null ? "" : path)).replaceAll("/+", "/");
        }

        return uri.getPath();
    }

    private boolean isPreviewDeepLink(final Uri uri) {
        final String path = this.previewPathFromUri(uri);
        return "/preview/channel".equals(path) || "/preview/bundle".equals(path);
    }

    String readResponseBody(final InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }

        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            final byte[] buffer = new byte[8192];
            int totalRead = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                totalRead += read;
                if (totalRead > MAX_PREVIEW_PAYLOAD_BYTES) {
                    throw new IOException("Response body exceeds maximum allowed size of " + MAX_PREVIEW_PAYLOAD_BYTES + " bytes");
                }
                output.write(buffer, 0, read);
            }
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    static JSONObject parsePreviewPayloadResponse(final int statusCode, final String body) throws IOException, JSONException {
        if (statusCode < 200 || statusCode >= 300) {
            String errorMessage = "Preview payload request failed with HTTP " + statusCode;
            if (body != null && !body.trim().isEmpty()) {
                try {
                    final JSONObject errorPayload = new JSONObject(body);
                    errorMessage = errorPayload.optString("message", errorPayload.optString("error", errorMessage));
                } catch (final JSONException ignored) {
                    // Non-JSON error body (e.g. HTML 502/503 proxy page): keep HTTP status message.
                }
            }
            throw new IOException(errorMessage);
        }
        return new JSONObject(body != null ? body : "");
    }

    private JSONObject fetchPreviewPayload(final String payloadUrl) throws IOException, JSONException {
        final HttpUrl url = payloadUrl != null ? HttpUrl.parse(payloadUrl) : null;
        if (url == null) {
            throw new MalformedURLException("Expected an http or https preview payload URL");
        }
        // Shared client: no cookies, Capgo User-Agent.
        final OkHttpClient client = DownloadService.sharedClient
            .newBuilder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build();
        final Request request = new Request.Builder().url(url).get().header("Accept", "application/json").build();

        try (Response response = client.newCall(request).execute()) {
            final int statusCode = response.code();
            final ResponseBody responseBody = response.body();
            final String body = this.readResponseBody(responseBody != null ? responseBody.byteStream() : null);
            return parsePreviewPayloadResponse(statusCode, body);
        }
    }

    private BundleInfo downloadPreviewPayloadBundle(final JSONObject payload) throws IOException, JSONException {
        final String version = payload.optString("version", "").trim();
        if (version.isEmpty()) {
            throw new IOException("Preview payload is missing a version");
        }

        final JSONArray manifest = payload.optJSONArray("manifest");
        final String url = payload.optString("url", "");
        if ((url == null || url.isEmpty()) && (manifest == null || manifest.length() == 0)) {
            throw new IOException("Preview payload is missing download information");
        }

        return this.downloadBundle(
            url == null || url.isEmpty() ? "https://404.capgo.app/no.zip" : url,
            version,
            payload.optString("sessionKey", ""),
            payload.optString("checksum", ""),
            manifest,
            true
        );
    }

    private boolean refreshPreviewSessionFromPayloadUrl(final String payloadUrl) {
        try {
            final JSONObject payload = this.fetchPreviewPayload(payloadUrl);
            final String version = payload.optString("version", "").trim();
            if (version.isEmpty()) {
                throw new IOException("Preview payload is missing a version");
            }

            final BundleInfo current = this.implementation.getCurrentBundle();
            if (version.equals(current.getVersionName())) {
                logger.info("Preview payload unchanged, reloading current bundle");
                return this.reloadWithoutWaitingForAppReady();
            }

            final BundleInfo next = this.downloadPreviewPayloadBundle(payload);
            if (next.isErrorStatus()) {
                throw new IOException("Download failed: " + next.getStatus());
            }
            final StagedTransition transition;
            synchronized (this.previewSelectionLock) {
                transition = this.stageTrackedTransition(next.isBuiltin(), true, () -> this.implementation.set(next.getId()));
                if (transition != null && Boolean.TRUE.equals(this.previewSessionEnabled)) {
                    this.previewSelections.incrementAndGet();
                }
            }
            if (transition == null) {
                throw new IOException("Downloaded preview bundle cannot be applied");
            }

            this.attachTransitionLifecycleCallbacks(
                transition,
                () -> this.recordPreviewBundle(next, current.getId()),
                () -> {
                    if (this.transitionStillOwnsCurrentStage(transition)) {
                        this.notifyBundleSet(next);
                    }
                },
                null
            );
            if (!this.reloadWithoutWaitingForAppReady(transition)) {
                this.handleFailedImmediateReloadTransition(transition);
                return false;
            }
            this.commitStagedTransition(transition);
            return true;
        } catch (final Exception err) {
            logger.error("Could not refresh preview session: " + err.getMessage());
            return false;
        }
    }

    private void clearPreviewSessionForNativeBuildChange() {
        if (
            !Boolean.TRUE.equals(this.previewSessionEnabled) &&
            this.implementation.getPreviewFallbackBundle() == null &&
            !this.hasSavedPreviewSessions()
        ) {
            return;
        }
        logger.info("Native build changed; clearing preview session state");
        this.previewSessionEnabled = false;
        this.previewSessionAlertPending = false;
        this.isLeavingPreviewForIncomingLink = false;
        this.implementation.previewSession = false;
        this.shakeMenuEnabled = ShakeMenuFactory.isSupported() && this.getConfig().getBoolean("shakeMenu", false);
        this.shakeChannelSelectorEnabled =
            ShakeMenuFactory.isSupported() && this.getConfig().getBoolean("allowShakeChannelSelector", false);
        this.shakeMenuGesture = normalizedShakeMenuGesture(this.getConfig().getString("shakeMenuGesture", SHAKE_MENU_GESTURE_SHAKE));
        this.syncShakeMenuLifecycle();
        this.restorePreviewPreviousAppId();
        this.restorePreviewPreviousDefaultChannel();
        this.implementation.setPreviewFallbackBundle(null);
        this.implementation.setNextBundle(null);
        this.clearPreviewSessionPreferences();
        synchronized (this.previewSessionsLock) {
            final SharedPreferences.Editor localEditor = this.editPrefs();
            if (localEditor != null) {
                localEditor.remove(PREVIEW_SESSIONS_PREF_KEY);
                localEditor.apply();
            }
        }
    }

    private void recoverPendingPreviewNextBundleRestore() {
        if (
            Boolean.TRUE.equals(this.previewSessionEnabled) ||
            this.prefs == null ||
            !this.prefs.getBoolean(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY, false)
        ) {
            return;
        }
        if (!this.restorePreviewPreviousNextBundle()) {
            return;
        }
        synchronized (CapgoUpdater.nextBundleLock) {
            if (
                Boolean.TRUE.equals(this.previewSessionEnabled) ||
                this.prefs == null ||
                !this.prefs.getBoolean(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY, false)
            ) {
                return;
            }
            final SharedPreferences.Editor localEditor = this.editPrefs();
            if (localEditor != null) {
                localEditor.remove(PREVIEW_NEXT_BUNDLE_RESTORE_PENDING_PREF_KEY);
                localEditor.remove(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY);
                localEditor.commit();
            }
        }
    }

    private boolean restorePreviewPreviousNextBundle() {
        final String previousNextBundleId = this.prefs != null ? this.prefs.getString(PREVIEW_PREVIOUS_NEXT_BUNDLE_PREF_KEY, null) : null;
        final boolean restored = this.implementation.restoreNextBundleSnapshot(previousNextBundleId);
        if (!restored) {
            logger.warn("Failed to commit pre-preview next bundle restoration");
        }
        return restored;
    }

    private void runOnMainThreadForShakeMenu(final Runnable action) {
        final Looper mainLooper = Looper.getMainLooper();
        if (Looper.myLooper() == mainLooper) {
            action.run();
            return;
        }
        if (this.mainHandler != null) {
            try {
                if (this.mainHandler.post(action)) {
                    return;
                }
            } catch (final RuntimeException ignored) {
                // In JVM unit tests without Robolectric, unmocked Handler.post throws.
            }
        }
        if (mainLooper == null || mainLooper.getThread() == null) {
            action.run();
        }
    }

    private void ensureShakeMenuStartedOnMainThread(final Activity currentActivity) {
        if (shakeMenu != null && !shakeMenu.usesGesture(this.shakeMenuGesture)) {
            try {
                shakeMenu.stop();
                shakeMenu = null;
                logger.info("Shake menu restarted for " + this.shakeMenuGesture + " gesture");
            } catch (Exception e) {
                logger.error("Failed to restart shake menu: " + e.getMessage());
                return;
            }
        }

        if (
            currentActivity instanceof com.getcapacitor.BridgeActivity &&
            !currentActivity.isFinishing() &&
            !currentActivity.isDestroyed() &&
            shakeMenu == null
        ) {
            try {
                shakeMenu = ShakeMenuFactory.create(this, (com.getcapacitor.BridgeActivity) currentActivity, logger, this.shakeMenuGesture);
                logger.info("Shake menu initialized with " + this.shakeMenuGesture + " gesture");
            } catch (Exception e) {
                logger.error("Failed to initialize shake menu: " + e.getMessage());
            }
        }
    }

    private void pauseShakeMenuOnMainThread() {
        if (shakeMenu != null) {
            try {
                shakeMenu.pause();
            } catch (Exception e) {
                logger.error("Failed to pause shake menu: " + e.getMessage());
            }
        }
    }

    private void stopShakeMenuOnMainThread() {
        if (shakeMenu != null) {
            try {
                shakeMenu.stop();
                shakeMenu = null;
                if (logger != null) {
                    logger.info("Shake menu stopped");
                }
            } catch (Exception e) {
                if (logger != null) {
                    logger.error("Failed to stop shake menu: " + e.getMessage());
                }
            }
        }
    }

    private void pauseShakeMenu() {
        this.runOnMainThreadForShakeMenu(this::pauseShakeMenuOnMainThread);
    }

    private void stopShakeMenu() {
        this.runOnMainThreadForShakeMenu(this::stopShakeMenuOnMainThread);
    }

    private void syncShakeMenuLifecycle() {
        this.runOnMainThreadForShakeMenu(this::syncShakeMenuLifecycleOnMainThread);
    }

    private void syncShakeMenuLifecycleOnMainThread() {
        if (this.destroyed || !this.shouldListenForShake()) {
            this.stopShakeMenuOnMainThread();
            return;
        }
        final Activity currentActivity = getActivity();
        if (
            this.activityPaused ||
            this.appInBackground ||
            (currentActivity != null && (currentActivity.isFinishing() || currentActivity.isDestroyed()))
        ) {
            this.pauseShakeMenuOnMainThread();
            return;
        }
        this.ensureShakeMenuStartedOnMainThread(currentActivity);
        if (shakeMenu != null) {
            try {
                shakeMenu.resume();
            } catch (Exception e) {
                logger.error("Failed to resume shake menu: " + e.getMessage());
            }
        }
    }

    private boolean shouldListenForShake() {
        return Boolean.TRUE.equals(this.shakeMenuEnabled) || Boolean.TRUE.equals(this.shakeChannelSelectorEnabled);
    }

    private void showPreviewSessionNoticeIfNeeded() {
        if (!Boolean.TRUE.equals(this.previewSessionEnabled) || !Boolean.TRUE.equals(this.previewSessionAlertPending)) {
            return;
        }
        this.previewSessionAlertPending = false;
        final SharedPreferences.Editor clearEditor = this.editPrefs();
        if (clearEditor != null) {
            clearEditor.putBoolean(PREVIEW_SESSION_ALERT_PENDING_PREF_KEY, false);
            clearEditor.apply();
        }

        this.mainHandler.postDelayed(() -> {
            try {
                if (!Boolean.TRUE.equals(this.previewSessionEnabled)) {
                    return;
                }
                final Activity currentActivity = getActivity();
                if (currentActivity == null || currentActivity.isFinishing() || currentActivity.isDestroyed()) {
                    this.previewSessionAlertPending = true;
                    final SharedPreferences.Editor restoreEditor = this.editPrefs();
                    if (restoreEditor != null) {
                        restoreEditor.putBoolean(PREVIEW_SESSION_ALERT_PENDING_PREF_KEY, true);
                        restoreEditor.apply();
                    }
                    return;
                }

                new AlertDialog.Builder(currentActivity)
                    .setTitle("Preview started")
                    .setMessage("shake".equals(this.shakeMenuGesture) ? "Shake to open menu." : "Three-finger pinch to open menu.")
                    .setPositiveButton("Got it", (dialog, which) -> dialog.dismiss())
                    .show();
            } catch (final Exception e) {
                this.previewSessionAlertPending = true;
                final SharedPreferences.Editor restoreEditor = this.editPrefs();
                if (restoreEditor != null) {
                    restoreEditor.putBoolean(PREVIEW_SESSION_ALERT_PENDING_PREF_KEY, true);
                    restoreEditor.apply();
                }
                logger.warn("Could not show preview session notice: " + e.getMessage());
            }
        }, 600);
    }

    @PluginMethod
    public void delete(final PluginCall call) {
        final String id = trimmedOrNull(call.getString("id"));
        if (id == null || id.isEmpty()) {
            logger.error("missing id");
            call.reject("missing id");
            return;
        }
        logger.info("Deleting id " + id);
        try {
            final Boolean res = this.implementation.delete(id);
            if (res) {
                call.resolve();
            } else {
                logger.error("Delete failed, id " + id + " does not exist");
                call.reject("Delete failed, id " + id + " does not exist or it cannot be deleted (perhaps it is the 'next' bundle)");
            }
        } catch (final Exception e) {
            logger.error("Could not delete id " + id + " " + e.getMessage());
            call.reject("Could not delete id " + id, e);
        }
    }

    @PluginMethod
    public void setBundleError(final PluginCall call) {
        if (!Boolean.TRUE.equals(this.allowManualBundleError)) {
            logger.error("setBundleError called without allowManualBundleError");
            call.reject("setBundleError not allowed. Set allowManualBundleError to true in your config to enable it.");
            return;
        }
        final String id = trimmedOrNull(call.getString("id"));
        if (id == null || id.isEmpty()) {
            logger.error("setBundleError called without id");
            call.reject("setBundleError called without id");
            return;
        }
        try {
            final BundleInfo bundle = this.implementation.getBundleInfo(id);
            if (bundle == null || bundle.isUnknown()) {
                logger.error("setBundleError called with unknown bundle " + id);
                call.reject("Bundle " + id + " does not exist");
                return;
            }
            if (bundle.isBuiltin()) {
                logger.error("setBundleError called on builtin bundle");
                call.reject("Cannot set builtin bundle to error state");
                return;
            }
            if (Boolean.TRUE.equals(this.autoUpdate)) {
                logger.warn("setBundleError used while autoUpdate is enabled; this method is intended for manual mode");
            }
            this.implementation.setError(bundle);
            final JSObject ret = new JSObject();
            ret.put("bundle", InternalUtils.mapToJSObject(this.implementation.getBundleInfo(id).toJSONMap()));
            call.resolve(ret);
        } catch (final Exception e) {
            logger.error("Could not set bundle error for id " + id + " " + e.getMessage());
            call.reject("Could not set bundle error for id " + id, e);
        }
    }

    @PluginMethod
    public void list(final PluginCall call) {
        try {
            final List<BundleInfo> res = this.implementation.list(call.getBoolean("raw", false));
            final JSObject ret = new JSObject();
            final JSArray values = new JSArray();
            for (final BundleInfo bundle : res) {
                values.put(InternalUtils.mapToJSObject(bundle.toJSONMap()));
            }
            ret.put("bundles", values);
            call.resolve(ret);
        } catch (final Exception e) {
            logger.error("Could not list bundles " + e.getMessage());
            call.reject("Could not list bundles", e);
        }
    }

    @PluginMethod
    public void getLatest(final PluginCall call) {
        final String rawChannel = trimmedOrNull(call.getString("channel"));
        final String channel = rawChannel != null && rawChannel.isEmpty() ? null : rawChannel;
        final boolean includeBundleSize = call.getBoolean("includeBundleSize", false);
        final String previewAppId = this.normalizePreviewAppId(call.getString("appId"));
        final boolean hasPreviewAppId = previewAppId != null;
        if (hasPreviewAppId && !Boolean.TRUE.equals(this.allowPreview)) {
            logger.error("getLatest preview override not allowed set allowPreview in your config to true to enable it");
            call.reject("getLatest preview override not allowed");
            return;
        }

        final Callback latestCallback = (res) -> {
            JSObject jsRes = InternalUtils.mapToJSObject(res);
            if (jsRes.has("error") || jsRes.has("kind")) {
                String error = jsRes.has("error") ? jsRes.getString("error") : "";
                String errorMessage = jsRes.has("message") ? jsRes.getString("message") : "server did not provide a message";
                String kind = CapacitorUpdaterPlugin.this.getUpdateResponseKind(jsRes.has("kind") ? jsRes.getString("kind") : null);
                String latestVersion = jsRes.has("version") ? jsRes.getString("version") : "";
                jsRes.put("kind", kind);
                CapacitorUpdaterPlugin.this.notifyBreakingEventsIfNeeded(jsRes, latestVersion);
                if ("failed".equals(kind)) {
                    logger.error("getLatest failed with error: " + error + ", message: " + errorMessage);
                    call.reject(error.isEmpty() ? errorMessage : error);
                } else {
                    if (!jsRes.has("version") || jsRes.getString("version").isEmpty()) {
                        jsRes.put("version", CapacitorUpdaterPlugin.this.implementation.getCurrentBundle().getVersionName());
                    }
                    logger.info("getLatest returned " + kind + ": " + errorMessage);
                    call.resolve(jsRes);
                }
                return;
            } else if (jsRes.has("message")) {
                String latestVersion = jsRes.has("version") ? jsRes.getString("version") : "";
                CapacitorUpdaterPlugin.this.notifyBreakingEventsIfNeeded(jsRes, latestVersion);
                call.reject(jsRes.getString("message"));
                return;
            } else {
                if (includeBundleSize) {
                    CapacitorUpdaterPlugin.this.attachBundleSize(jsRes);
                }
                call.resolve(jsRes);
            }
        };

        startNewThread(() -> {
            try {
                if (hasPreviewAppId) {
                    CapacitorUpdaterPlugin.this.implementation.getLatest(
                        CapacitorUpdaterPlugin.this.updateUrl,
                        channel,
                        previewAppId,
                        latestCallback
                    );
                    return;
                }
                CapacitorUpdaterPlugin.this.implementation.getLatest(CapacitorUpdaterPlugin.this.updateUrl, channel, latestCallback);
            } catch (final Exception e) {
                logger.error("Failed to getLatest: " + e.getMessage());
                call.reject("Failed to getLatest", e);
            }
        });
    }

    private void attachBundleSize(final JSObject latest) {
        try {
            final JSONArray manifest = latest.optJSONArray("manifest");
            if (manifest == null || manifest.length() == 0) {
                return;
            }
            final String sessionKey = latest.optString("sessionKey", "");
            final JSONObject missing = this.implementation.missingBundleFilesResult(manifest, sessionKey);
            final JSONArray missingManifest = missing.getJSONArray("missing");
            final JSONObject size = this.implementation.getBundleDownloadSize(
                this.updateUrl,
                latest.optString("version", ""),
                missingManifest
            );
            latest.put("missing", missing);
            latest.put("downloadSize", size);
        } catch (Exception e) {
            logger.error("Failed to attach bundle size to getLatest result");
            logger.debug("Error: " + e.getMessage());
        }
    }

    @PluginMethod
    public void getMissingBundleFiles(final PluginCall call) {
        final JSONArray manifest = call.getData().optJSONArray("manifest");
        if (manifest == null) {
            call.reject("getMissingBundleFiles called without manifest");
            return;
        }
        String sessionKey = call.getString("sessionKey");
        if (sessionKey == null) {
            sessionKey = "";
        }
        final String finalSessionKey = sessionKey;
        startNewThread(() -> {
            try {
                call.resolve(jsonObjectToJSObject(this.implementation.missingBundleFilesResult(manifest, finalSessionKey)));
            } catch (Exception e) {
                call.reject("Could not get missing bundle files", e);
            }
        });
    }

    @PluginMethod
    public void getBundleDownloadSize(final PluginCall call) {
        final JSONArray manifest = call.getData().optJSONArray("manifest");
        if (manifest == null) {
            call.reject("getBundleDownloadSize called without manifest");
            return;
        }
        final String version = call.getData().optString("version", "");
        startNewThread(() -> {
            try {
                final JSONObject size = this.implementation.getBundleDownloadSize(this.updateUrl, version, manifest);
                call.resolve(jsonObjectToJSObject(size));
            } catch (Exception e) {
                call.reject("Could not get bundle download size", e);
            }
        });
    }

    public String triggerBackgroundUpdateCheck() {
        if (this.updateUrl == null || this.updateUrl.isEmpty() || !this.isValidURL(this.updateUrl)) {
            logger.error("Error no url or wrong format");
            return "unavailable";
        }
        // The TS contract only knows queued / already_running / unavailable.
        if (this.shouldBlockAutoUpdateForPreviewSession()) {
            return "unavailable";
        }
        if (!this._isAutoUpdateEnabled()) {
            logger.info("Auto update is disabled, update check not triggered");
            return "unavailable";
        }
        synchronized (this) {
            final Thread previousTask = this.backgroundDownloadTask;
            final Thread task = this.backgroundDownload();
            if (task == null) {
                return "unavailable";
            }
            if (previousTask != null && previousTask == task) {
                logger.info("Download already in progress, skipping duplicate download request");
                return "already_running";
            }
            return "queued";
        }
    }

    @PluginMethod
    public void triggerUpdateCheck(final PluginCall call) {
        final String status = this.triggerBackgroundUpdateCheck();
        final JSObject ret = new JSObject();
        ret.put("status", status);
        ret.put("queued", "queued".equals(status));
        call.resolve(ret);
    }

    enum ResetOutcome {
        APPLIED,
        CANCELLATION_UNCONFIRMED,
        FAILED
    }

    private ResetOutcome _reset(final Boolean toLastSuccessful, final Boolean usePendingBundle) {
        return this.performResetBody(toLastSuccessful, usePendingBundle, false);
    }

    private boolean performReset(final Boolean toLastSuccessful, final Boolean usePendingBundle, final boolean internal) {
        return this.performResetBody(toLastSuccessful, usePendingBundle, internal) != ResetOutcome.FAILED;
    }

    private ResetOutcome performResetBody(final Boolean toLastSuccessful, final Boolean usePendingBundle, final boolean internal) {
        this.reloadSupersededByPageReplacement.set(false);
        final BundleInfo fallback = this.implementation.getFallbackBundle();
        final BundleInfo pending = this.implementation.getNextBundle();
        final CapgoUpdater.ResetState previousState = this.implementation.captureResetState();
        final String previousBundleName = this.implementation.getCurrentBundle().getVersionName();

        if (Boolean.TRUE.equals(usePendingBundle)) {
            if (pending == null || pending.isErrorStatus()) {
                logger.error("No pending bundle available to reset to");
                return ResetOutcome.FAILED;
            }
            if (!this.implementation.canSet(pending)) {
                logger.error("Pending bundle is not installable");
                return ResetOutcome.FAILED;
            }
            if (!pending.isBuiltin()) {
                try {
                    this.implementation.requireVersionNotBelowBuiltin(pending.getVersionName());
                } catch (IOException e) {
                    logger.error(e.getMessage());
                    return ResetOutcome.FAILED;
                }
            }
            final AtomicBoolean prepared = new AtomicBoolean();
            final java.util.function.BooleanSupplier stage = () -> {
                if (!this.implementation.prepareResetStateForTransition()) return false;
                prepared.set(true);
                logger.info("Resetting to pending bundle: " + pending.getVersionName());
                if (pending.isBuiltin()) return true;
                if (!this.implementation.set(pending)) return false;
                this.implementation.preserveFallbackForWatchdog(previousState);
                return true;
            };
            final Long stagedPendingSequence = internal
                ? this.stageBundleForReloadCapturingSequence(stage, null)
                : this.stageBundleForReloadCapturingSequence(stage, previousState, true, pending.isBuiltin());
            // Preparation restores its own changes on failure. A newer next() may already own the queue.
            if (!prepared.get()) return ResetOutcome.FAILED;
            if (stagedPendingSequence != null && this.reloadForUntrackedStage(stagedPendingSequence)) {
                this.clearPendingUntrackedRollback(stagedPendingSequence);
                boolean markerSaved = this.implementation.finalizeResetTransition(previousBundleName, internal);
                this.notifyBundleSetAfterReload(pending);
                this.implementation.setNextBundle(null);
                return markerSaved ? ResetOutcome.APPLIED : ResetOutcome.CANCELLATION_UNCONFIRMED;
            }
            if (stagedPendingSequence == null) {
                this.implementation.restoreResetStatePreservingNextBundle(previousState, previousState.nextBundleId);
            } else if (this.reloadSupersededByPageReplacement.get()) {
                this.finishSupersededUntrackedStage(stagedPendingSequence);
            } else if (
                CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(
                    CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get(),
                    this.implementation.getCurrentBundle(),
                    internal,
                    pending,
                    this.isPreviewSessionStateActive()
                )
            ) {
                this.restoreUntrackedStagingFailure(stagedPendingSequence, () ->
                    this.implementation.restoreResetStatePreservingNextBundle(previousState)
                );
            } else if (CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get()) {
                this.delegateUntrackedStageToWatchdog(stagedPendingSequence);
                // prepareResetStateForTransition cleared fallback; checkRevert needs the previous target.
                this.implementation.preserveFallbackForWatchdog(previousState);
            } else {
                this.delegateUntrackedStageToWatchdog(stagedPendingSequence);
            }
            return ResetOutcome.FAILED;
        }

        if (Boolean.TRUE.equals(toLastSuccessful) && !fallback.isBuiltin()) {
            // A last successful bundle below the native version floor cannot be activated: use builtin instead.
            if (this.implementation.canSet(fallback) && this.fallbackMeetsVersionFloor(fallback)) {
                final AtomicBoolean fallbackSelected = new AtomicBoolean();
                final AtomicBoolean prepared = new AtomicBoolean();
                final java.util.function.BooleanSupplier stage = () -> {
                    if (!this.implementation.prepareResetStateForTransition()) return false;
                    prepared.set(true);
                    // Preparation already selected builtin. A watchdog can reload it
                    // under this same stage if the fallback disappeared.
                    if (!this.implementation.set(fallback)) {
                        if (internal) logger.warn("Fallback unavailable, reloading the prepared builtin bundle");
                        return internal;
                    }
                    logger.info("Resetting to: " + fallback);
                    fallbackSelected.set(true);
                    this.implementation.preserveFallbackForWatchdog(previousState);
                    return true;
                };
                final Long stagedFallbackSequence = internal
                    ? this.stageBundleForReloadCapturingSequence(stage, null)
                    : this.stageBundleForReloadCapturingSequence(stage, previousState, true, false);
                // Preparation restores its own changes on failure. A newer next() may already own the queue.
                if (!prepared.get()) return ResetOutcome.FAILED;
                if (stagedFallbackSequence != null) {
                    if (this.reloadForUntrackedStage(stagedFallbackSequence)) {
                        this.clearPendingUntrackedRollback(stagedFallbackSequence);
                        boolean markerSaved = this.implementation.finalizeResetTransition(previousBundleName, internal);
                        if (fallbackSelected.get()) this.notifyBundleSetAfterReload(fallback);
                        return markerSaved ? ResetOutcome.APPLIED : ResetOutcome.CANCELLATION_UNCONFIRMED;
                    }
                    if (!internal && this.reloadSupersededByPageReplacement.get()) {
                        this.finishSupersededUntrackedStage(stagedFallbackSequence);
                        return ResetOutcome.FAILED;
                    }
                    if (
                        !internal &&
                        CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(
                            CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get(),
                            this.implementation.getCurrentBundle(),
                            internal,
                            fallback,
                            this.isPreviewSessionStateActive()
                        )
                    ) {
                        this.restoreUntrackedStagingFailure(stagedFallbackSequence, () ->
                            this.implementation.restoreResetStatePreservingNextBundle(previousState)
                        );
                        return ResetOutcome.FAILED;
                    }
                    this.delegateUntrackedStageToWatchdog(stagedFallbackSequence);
                    if (
                        this.reloadSupersededByPageReplacement.get() ||
                        (!internal && CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get())
                    ) {
                        return ResetOutcome.FAILED;
                    }
                } else if (!internal) {
                    this.implementation.restoreResetStatePreservingNextBundle(previousState, previousState.nextBundleId);
                    return ResetOutcome.FAILED;
                }
                logger.warn("Fallback reload failed during internal reset, resetting to native instead");
            } else {
                logger.warn("Fallback bundle is not installable, resetting to native instead");
            }
        }

        final java.util.function.BooleanSupplier stageNative = () -> {
            if (!this.implementation.prepareResetStateForTransition()) return false;
            logger.info("Resetting to native.");
            return true;
        };
        final Long stagedNativeSequence = internal
            ? this.stageBundleForReloadCapturingSequence(stageNative, null)
            : this.stageBundleForReloadCapturingSequence(stageNative, previousState, true, true);
        if (stagedNativeSequence == null) return ResetOutcome.FAILED;
        if (this.reloadForUntrackedStage(stagedNativeSequence)) {
            this.clearPendingUntrackedRollback(stagedNativeSequence);
            boolean markerSaved = this.implementation.finalizeResetTransition(previousBundleName, internal);
            return markerSaved ? ResetOutcome.APPLIED : ResetOutcome.CANCELLATION_UNCONFIRMED;
        }
        if (!internal && this.reloadSupersededByPageReplacement.get()) {
            this.finishSupersededUntrackedStage(stagedNativeSequence);
        } else if (
            !internal &&
            CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(
                CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get(),
                this.implementation.getCurrentBundle(),
                internal,
                null,
                this.isPreviewSessionStateActive()
            )
        ) {
            this.restoreUntrackedStagingFailure(stagedNativeSequence, () ->
                this.implementation.restoreResetStatePreservingNextBundle(previousState)
            );
        } else {
            this.delegateUntrackedStageToWatchdog(stagedNativeSequence);
        }
        return ResetOutcome.FAILED;
    }

    @PluginMethod
    public void reset(final PluginCall call) {
        startNewThread(() -> {
            try {
                final Boolean toLastSuccessful = call.getBoolean("toLastSuccessful", false);
                final Boolean usePendingBundle = call.getBoolean("usePendingBundle", false);
                final ResetOutcome outcome = this._reset(toLastSuccessful, usePendingBundle);
                if (outcome == ResetOutcome.CANCELLATION_UNCONFIRMED) {
                    call.reject(CapgoUpdater.RESET_MARKER_WARNING, "RESET_CANCELLATION_UNCONFIRMED");
                    return;
                }
                if (outcome == ResetOutcome.APPLIED) {
                    call.resolve();
                    return;
                }
                if (this.requestReloadSupersededByNewerReload()) {
                    logger.info("Reset reload superseded by a newer reload");
                    call.resolve();
                    return;
                }
                logger.error("Reset failed");
                call.reject("Reset failed");
            } catch (final Exception e) {
                logger.error("Reset failed " + e.getMessage());
                call.reject("Reset failed", e);
            }
        });
    }

    @PluginMethod
    public void current(final PluginCall call) {
        ensureBridgeSet();
        try {
            final JSObject ret = new JSObject();
            final BundleInfo bundle = this.implementation.getCurrentBundle();
            ret.put("bundle", InternalUtils.mapToJSObject(bundle.toJSONMap()));
            ret.put("native", this.currentVersionNative);
            call.resolve(ret);
        } catch (final Exception e) {
            logger.error("Could not get current bundle " + e.getMessage());
            call.reject("Could not get current bundle", e);
        }
    }

    @PluginMethod
    public void getNextBundle(final PluginCall call) {
        try {
            // Heals a next bundle left stored after it was activated (set() did not clear it before).
            synchronized (this.automaticInstallLock) {
                if (!this.automaticInstallInProgress) {
                    this.implementation.clearNextBundleIfCurrent();
                }
            }
            final BundleInfo bundle = this.implementation.getNextBundle();
            if (bundle == null) {
                call.resolve(null);
                return;
            }

            call.resolve(InternalUtils.mapToJSObject(bundle.toJSONMap()));
        } catch (final Exception e) {
            logger.error("Could not get next bundle " + e.getMessage());
            call.reject("Could not get next bundle", e);
        }
    }

    @PluginMethod
    public void getFailedUpdate(final PluginCall call) {
        try {
            final BundleInfo bundle = this.readLastFailedBundle();
            if (bundle == null || bundle.isUnknown()) {
                call.resolve(null);
                return;
            }

            this.persistLastFailedBundle(null);

            final JSObject ret = new JSObject();
            ret.put("bundle", InternalUtils.mapToJSObject(bundle.toJSONMap()));
            call.resolve(ret);
        } catch (final Exception e) {
            logger.error("Could not get failed update " + e.getMessage());
            call.reject("Could not get failed update", e);
        }
    }

    public synchronized void checkForUpdateAfterDelay() {
        if (this.periodicCheckTimer != null) {
            this.periodicCheckTimer.cancel();
            this.periodicCheckTimer = null;
        }
        if (this.periodCheckDelay == 0 || !this._isAutoUpdateEnabled()) {
            return;
        }
        final Timer timer = new Timer("CapgoPeriodicUpdateCheck", true);
        this.periodicCheckTimer = timer;
        timer.schedule(
            new TimerTask() {
                @Override
                public void run() {
                    CapacitorUpdaterPlugin.this.runPeriodicUpdateCheck();
                }
            },
            this.periodCheckDelay,
            this.periodCheckDelay
        );
    }

    void runPeriodicUpdateCheck() {
        try {
            if (this.destroyed || this.shouldBlockAutoUpdateForPreviewSession()) {
                return;
            }
            this.implementation.getLatest(this.updateUrl, null, (res) -> {
                if (this.destroyed || this.shouldBlockAutoUpdateForPreviewSession()) {
                    return;
                }
                JSObject jsRes = InternalUtils.mapToJSObject(res);
                if (jsRes.has("error") || jsRes.has("kind")) {
                    final BundleInfo current = this.implementation.getCurrentBundle();
                    String error = jsRes.has("error") ? jsRes.getString("error") : "";
                    String errorMessage = jsRes.has("message") ? jsRes.getString("message") : "server did not provide a message";
                    int statusCode = jsRes.has("statusCode") ? jsRes.optInt("statusCode", 0) : 0;
                    String kind = this.getUpdateResponseKind(jsRes.has("kind") ? jsRes.getString("kind") : null);
                    String latestVersion = jsRes.has("version") ? jsRes.getString("version") : current.getVersionName();
                    this.notifyUpdateCheckResult(kind, error, errorMessage, statusCode, latestVersion, current);

                    if ("failed".equals(kind)) {
                        logger.error("getLatest failed with error: " + error + ", message: " + errorMessage);
                    } else if ("blocked".equals(kind)) {
                        logger.info("Update check blocked with error: " + error);
                    } else {
                        logger.info("No new version available");
                    }
                } else if (jsRes.has("version")) {
                    String newVersion = jsRes.getString("version");
                    String currentVersion = this.implementation.getCurrentBundle().getVersionName();
                    if (!Objects.equals(newVersion, currentVersion)) {
                        logger.info("New version found: " + newVersion);
                        // Check if download is already in progress (with timeout protection)
                        if (!this.isDownloadStuckOrTimedOut()) {
                            this.backgroundDownload();
                        } else {
                            logger.info("Download already in progress, skipping duplicate download request");
                        }
                    }
                }
            });
        } catch (final Exception e) {
            logger.error("Failed to check for update " + e.getMessage());
        }
    }

    static boolean shouldAcceptReadyCall(
        final boolean guardArmed,
        final int expectedGeneration,
        final boolean hasGeneration,
        final int reportedGeneration
    ) {
        if (hasGeneration) {
            return reportedGeneration == expectedGeneration;
        }
        return !guardArmed;
    }

    static String readyGenerationScript(final int generation) {
        // Wrap Capacitor.nativePromise, not the plugin proxy. registerPlugin's get trap
        // ignores assignments to notifyAppReady. Each document keeps its own generation.
        return (
            "(function(){window.__CAPGO_READY_GEN=" +
            generation +
            ";if(window.__capgoReadyBridge)return;" +
            "var t=null;" +
            "function stop(){if(t){clearInterval(t);t=null;}}" +
            "function arm(){var cap=window.Capacitor;if(!cap)return false;" +
            "if(cap.__capgoNativePromise){window.__capgoReadyBridge=true;stop();return true;}" +
            "if(typeof cap.nativePromise!=='function')return false;" +
            "var orig=cap.nativePromise.bind(cap);" +
            "cap.nativePromise=function(pluginName,methodName,options){if(pluginName==='CapacitorUpdater'&&methodName==='notifyAppReady'){" +
            "var next={};if(options&&typeof options==='object'){for(var k in options){if(Object.prototype.hasOwnProperty.call(options,k))next[k]=options[k];}}" +
            "next.loadGeneration=window.__CAPGO_READY_GEN;options=next;}return orig(pluginName,methodName,options);};" +
            "cap.__capgoNativePromise=true;window.__capgoReadyBridge=true;stop();return true;}" +
            "function watchNp(cap){if(!cap||typeof cap!=='object'||cap.__capgoNativePromise||cap.__capgoWatchNp)return;" +
            "try{var d=Object.getOwnPropertyDescriptor(cap,'nativePromise');if(d&&!d.configurable)return;" +
            "var _np=cap.nativePromise;cap.__capgoWatchNp=true;" +
            "Object.defineProperty(cap,'nativePromise',{configurable:true,enumerable:true,get:function(){return _np;}," +
            "set:function(fn){delete cap.nativePromise;cap.nativePromise=fn;arm();}});}catch(e){}}" +
            "if(!arm()){try{var _cap=window.Capacitor;if(_cap)watchNp(_cap);" +
            "var wd=Object.getOwnPropertyDescriptor(window,'Capacitor');if(!wd||wd.configurable){" +
            "Object.defineProperty(window,'Capacitor',{configurable:true,enumerable:true,get:function(){return _cap;}," +
            "set:function(v){_cap=v;if(!arm())watchNp(v);}});}}catch(e){}" +
            "var n=0;t=setInterval(function(){if(arm()||++n>100)stop();},20);}" +
            "})();"
        );
    }

    static String readyGenerationScriptIfUnstamped(final int generation) {
        // Legacy onPageStarted fallback without DOCUMENT_START_SCRIPT: never overwrite an outgoing
        // document's stale 0 marker if onPageStarted fires before navigation commits.
        return "if(window.__CAPGO_READY_GEN!==0){" + readyGenerationScript(generation) + "}";
    }

    private synchronized StagedTransition stageTrackedTransition(
        final boolean clearedNextBundle,
        final java.util.function.BooleanSupplier stage
    ) {
        return this.stageTrackedTransition(clearedNextBundle, clearedNextBundle, stage);
    }

    private synchronized StagedTransition stageTrackedTransition(
        final boolean clearedNextBundle,
        final boolean rollbackOnReadinessTimeout,
        final java.util.function.BooleanSupplier stage
    ) {
        final CapgoUpdater.ResetState previousState = this.implementation.captureResetState();
        final boolean trackClearedNext = clearedNextBundle && this.implementation.isTrackingClearedNextBundleSupported();
        if (trackClearedNext) {
            this.implementation.beginTrackingClearedNextBundle();
        }
        try {
            synchronized (this.bundleDispatchLock) {
                final int previousGeneration;
                final boolean previousGuardArmed;
                final long previousOwner;
                final long newestLoadingAtStart;
                final int stagedGeneration;
                // Snapshot and arm together: a loading reload cannot take readiness back in between.
                synchronized (this.readyGuardLock) {
                    previousGeneration = this.readyGeneration;
                    previousGuardArmed = this.readyGuardArmed;
                    previousOwner = this.readyGuardReloadOwner;
                    newestLoadingAtStart = this.newestLoadingReload.get();
                    stagedGeneration = this.armReadyGuard();
                }
                boolean staged = false;
                try {
                    staged = stage.getAsBoolean();
                    final String trackedClearedNextId = trackClearedNext ? this.implementation.finishTrackingClearedNextBundle() : null;
                    if (!staged) {
                        return null;
                    }
                    this.bundleStagingSequence++;
                    this.inFlightDispatchesForSequence = 0;
                    synchronized (this.readyGuardLock) {
                        this.dispatchGeneration++;
                    }
                    final String clearedNextBundleId;
                    if (!clearedNextBundle) {
                        clearedNextBundleId = null;
                    } else if (trackClearedNext) {
                        clearedNextBundleId = trackedClearedNextId;
                    } else {
                        clearedNextBundleId =
                            previousState != null && previousState.nextBundleId != null && !previousState.nextBundleId.isEmpty()
                                ? previousState.nextBundleId
                                : null;
                    }
                    return this.pushStagedTransitionLocked(previousState, clearedNextBundleId, null, rollbackOnReadinessTimeout, true);
                } finally {
                    if (!staged) {
                        // No document was dispatched. Restore the prior guard before releasing bundleDispatchLock.
                        synchronized (this.readyGuardLock) {
                            this.restoreFailedStageReadyGuardLocked(
                                stagedGeneration,
                                previousGeneration,
                                previousGuardArmed,
                                previousOwner,
                                newestLoadingAtStart
                            );
                        }
                    }
                }
            }
        } finally {
            if (trackClearedNext) {
                this.implementation.clearTrackingClearedNextBundle();
            }
        }
    }

    private StagedTransition pushStagedTransitionLocked(
        final CapgoUpdater.ResetState previousState,
        final String clearedNextBundleId,
        final Runnable customRestoreState,
        final boolean rollbackOnReadinessTimeout,
        final boolean requirePageStartWithoutStatsListener
    ) {
        final StagedTransition transition = new StagedTransition(
            this.bundleStagingSequence,
            previousState,
            clearedNextBundleId,
            customRestoreState,
            rollbackOnReadinessTimeout,
            requirePageStartWithoutStatsListener,
            this.activeStagedTransition
        );
        this.activeStagedTransition = transition;
        return transition;
    }

    private StagedTransition findStagedTransitionByTokenLocked(final long token) {
        for (StagedTransition transition = this.activeStagedTransition; transition != null; transition = transition.previous) {
            if (transition.token == token) {
                return transition;
            }
        }
        return null;
    }

    private boolean isTransitionInActiveChainLocked(final StagedTransition target) {
        for (StagedTransition transition = this.activeStagedTransition; transition != null; transition = transition.previous) {
            if (transition == target) {
                return true;
            }
        }
        return false;
    }

    private boolean transitionStillOwnsCurrentStageLocked(final StagedTransition transition) {
        return transition != null && (this.activeStagedTransition == transition || this.bundleStagingSequence == transition.activeSequence);
    }

    private synchronized boolean transitionStillOwnsCurrentStage(final StagedTransition transition) {
        return this.transitionStillOwnsCurrentStageLocked(transition);
    }

    private void attachTransitionLifecycleCallbacks(
        final StagedTransition transition,
        final Runnable onCommitStateLocked,
        final Runnable onCommitSideEffects,
        final Runnable onRollback
    ) {
        if (transition == null) {
            return;
        }
        final Runnable immediateAction;
        synchronized (this) {
            if (transition.commitActionExecuted) {
                if (this.transitionStillOwnsCurrentStageLocked(transition)) {
                    if (onCommitStateLocked != null) {
                        onCommitStateLocked.run();
                    }
                    immediateAction = onCommitSideEffects;
                } else {
                    immediateAction = onRollback;
                }
            } else if (transition.rollbackActionExecuted) {
                immediateAction = onRollback;
            } else {
                transition.onCommitStateLocked = onCommitStateLocked;
                transition.onCommitSideEffects = onCommitSideEffects;
                transition.onRollback = onRollback;
                immediateAction = null;
            }
        }
        if (immediateAction != null) {
            immediateAction.run();
        }
    }

    private Runnable consumeTransitionOnCommitLocked(final StagedTransition transition) {
        if (transition == null || transition.commitActionExecuted || transition.rollbackActionExecuted || transition.failed) {
            return null;
        }
        transition.commitActionExecuted = true;
        final Runnable stateAction = transition.onCommitStateLocked;
        final Runnable sideEffects = transition.onCommitSideEffects;
        transition.onCommitStateLocked = null;
        transition.onCommitSideEffects = null;
        transition.onRollback = null;
        if (stateAction != null) {
            stateAction.run();
        }
        return sideEffects;
    }

    private Runnable consumeTransitionOnRollbackLocked(final StagedTransition transition) {
        if (transition == null || transition.commitActionExecuted || transition.rollbackActionExecuted) {
            return null;
        }
        transition.rollbackActionExecuted = true;
        final Runnable action = transition.onRollback;
        transition.onCommitStateLocked = null;
        transition.onCommitSideEffects = null;
        transition.onRollback = null;
        return action;
    }

    private void discardPredecessorChainLocked(final StagedTransition committedTransition) {
        if (committedTransition == null) {
            return;
        }
        StagedTransition predecessor = committedTransition.previous;
        committedTransition.previous = null;
        while (predecessor != null) {
            final StagedTransition nextPredecessor = predecessor.previous;
            predecessor.previous = null;
            predecessor.deferredCommitOnRegainOwnership = false;
            final Runnable rollbackAction = this.consumeTransitionOnRollbackLocked(predecessor);
            if (rollbackAction != null) {
                // Release discarded fallback entries in the same locked step that detaches the predecessor
                // so a subsequent preview exit + re-entry cannot observe a stale nonzero claim count.
                rollbackAction.run();
            }
            predecessor = nextPredecessor;
        }
    }

    private static void runCallbacks(final java.util.List<Runnable> callbacks) {
        for (final Runnable callback : callbacks) {
            if (callback != null) {
                callback.run();
            }
        }
    }

    private void commitStagedTransition(final StagedTransition transition) {
        if (transition == null) {
            return;
        }
        final Runnable commitAction;
        synchronized (this) {
            final boolean stillCurrentStage = this.transitionStillOwnsCurrentStageLocked(transition);
            if (!stillCurrentStage && this.isTransitionInActiveChainLocked(transition)) {
                // A newer uncommitted stage sits above this navigated transition and may still roll back
                // to it: retain its activation callback and fallback claim until that newer stage settles.
                transition.failed = false;
                transition.deferredCommitOnRegainOwnership = true;
                return;
            }
            // Once a transition commits, older pending failures must not unwind past it.
            transition.committed = true;
            transition.failed = false;
            transition.deferredCommitOnRegainOwnership = false;
            if (this.activeStagedTransition == transition) {
                this.activeStagedTransition = null;
            }
            if (stillCurrentStage) {
                commitAction = this.consumeTransitionOnCommitLocked(transition);
            } else {
                commitAction = null;
                final Runnable rollbackAction = this.consumeTransitionOnRollbackLocked(transition);
                if (rollbackAction != null) {
                    rollbackAction.run();
                }
            }
            this.discardPredecessorChainLocked(transition);
        }
        if (commitAction != null) {
            commitAction.run();
        }
    }

    private void commitActiveStagedTransitionOnReady(
        final boolean guardWasArmed,
        final boolean hasGeneration,
        final int acceptedGeneration
    ) {
        final Runnable commitAction;
        synchronized (this) {
            commitAction = this.commitActiveStagedTransitionOnReadyLocked(guardWasArmed, hasGeneration, acceptedGeneration);
        }
        if (commitAction != null) {
            commitAction.run();
        }
    }

    private Runnable commitActiveStagedTransitionOnReadyLocked(
        final boolean guardWasArmed,
        final boolean hasGeneration,
        final int acceptedGeneration
    ) {
        final StagedTransition active = this.activeStagedTransition;
        if (active == null) {
            return null;
        }
        synchronized (this.readyGuardLock) {
            final boolean matchesLiveStageGeneration =
                hasGeneration &&
                this.liveReadyPage != null &&
                this.liveReadyPage.stageOwner == active &&
                this.liveReadyPage.generation == acceptedGeneration;
            if (!active.dispatched && !matchesLiveStageGeneration) {
                return null;
            }
            if (hasGeneration) {
                if (!matchesLiveStageGeneration && active.dispatchedGeneration != acceptedGeneration) {
                    return null;
                }
            } else if (guardWasArmed || !active.navigationCommitted) {
                return null;
            }
        }
        active.committed = true;
        active.failed = false;
        active.deferredCommitOnRegainOwnership = false;
        active.rollbackPendingOnNextFailure = false;
        this.activeStagedTransition = null;
        final Runnable commitAction = this.consumeTransitionOnCommitLocked(active);
        this.discardPredecessorChainLocked(active);
        return commitAction;
    }

    private boolean hasActiveSameStageReloadLocked(final StagedTransition transition) {
        if (this.inFlightDispatchesForSequence > 0) {
            return true;
        }
        if (
            this.activeBackgroundReloadOwner != null &&
            this.activeBackgroundReloadOwner.active &&
            this.activeBackgroundReloadOwner.stagedTransition == transition
        ) {
            return true;
        }
        final int currentPhase = this.pendingNotifyAppReadyPhase;
        if (currentPhase >= 0) {
            final ReloadReadyWait currentWait = this.reloadReadyWaits.get(currentPhase);
            if (
                (currentWait == null && this.pendingNotifyAppReadyWait) ||
                (currentWait != null && !currentWait.retired && !currentWait.notified && currentWait.stagedTransition == transition)
            ) {
                return true;
            }
        }
        return false;
    }

    private boolean handleSupersededStagedTransition(final StagedTransition transition, final boolean retiredByDifferentStage) {
        if (transition == null) {
            return false;
        }
        final long rollbackSequence;
        final java.util.List<Runnable> rollbackCallbacks = new java.util.ArrayList<>();
        final Integer ownGen = this.lastReloadReadyGeneration.get();
        final int callerDispatchedGen = ownGen != null ? ownGen.intValue() : -1;
        synchronized (this) {
            if (transition.committed) {
                // A replacement document already acknowledged this same stage via notifyAppReady().
                return false;
            }
            synchronized (this.bundleDispatchLock) {
                final boolean canUnwind;
                final boolean ownedByDifferentHealthyUserDispatch;
                synchronized (this.readyGuardLock) {
                    ownedByDifferentHealthyUserDispatch =
                        transition.lastUserDispatchedGeneration >= 0 &&
                        transition.lastUserDispatchedGeneration != callerDispatchedGen &&
                        !this.isExpiredRollbackMatchingLastUserDispatchLocked(transition);
                    final boolean callerDispatchedBuiltinUnacknowledged =
                        callerDispatchedGen >= 0 &&
                        transition.rollbackOnReadinessTimeout &&
                        transition.lastUserDispatchedGeneration == callerDispatchedGen;
                    canUnwind =
                        this.activeStagedTransition == transition &&
                        !ownedByDifferentHealthyUserDispatch &&
                        !this.hasActiveSameStageReloadLocked(transition) &&
                        (retiredByDifferentStage ||
                            (!transition.dispatched && this.bundleStagingSequence == transition.token) ||
                            callerDispatchedBuiltinUnacknowledged ||
                            this.isExpiredRollbackMatchingLastUserDispatchLocked(transition));
                }
                if (canUnwind) {
                    // Another stage retired our readiness wait and then rolled back, returning staging ownership to us,
                    // or a same-stage replacement dispatch already failed without navigating (or its deadline already expired)
                    // and no newer wait owns the stage.
                    rollbackSequence = this.unwindStagedTransitionLocked(transition, rollbackCallbacks);
                } else {
                    // Only preserve this stage when a different healthy same-stage user dispatch owns it; the retired
                    // caller's own unacknowledged dispatch must record its pending rollback deadline so either a rejected
                    // same-stage replacement or a failing newer stage unwinds past it cleanly.
                    if (!ownedByDifferentHealthyUserDispatch) {
                        this.recordPendingRollbackDeadlineLocked(transition, callerDispatchedGen);
                        if (this.activeStagedTransition != transition) {
                            final Runnable cb = this.consumeTransitionOnRollbackLocked(transition);
                            if (cb != null) {
                                rollbackCallbacks.add(cb);
                            }
                        }
                    }
                    rollbackSequence = -1L;
                }
            }
        }
        runCallbacks(rollbackCallbacks);
        if (rollbackSequence < 0L) {
            return false;
        }
        this.runRecoveryReloadForSequence(rollbackSequence);
        return true;
    }

    private void delegateOrMarkFailedStagedTransition(final StagedTransition transition) {
        if (transition == null) {
            return;
        }
        synchronized (this) {
            if (transition.committed) {
                return;
            }
            if (this.activeStagedTransition == transition) {
                // Watchdog owns rollback for the still-active transition; release any discarded predecessors' fallback entries.
                this.discardPredecessorChainLocked(transition);
                this.activeStagedTransition = null;
            } else {
                // Another transition already superseded this unacknowledged stage.
                transition.failed = true;
            }
        }
    }

    private void restoreStateAfterStagingFailure(final CapgoUpdater.ResetState previousState, final String clearedNextBundleId) {
        if (clearedNextBundleId != null && !clearedNextBundleId.isEmpty()) {
            this.implementation.restoreResetStatePreservingNextBundle(previousState, clearedNextBundleId);
        } else {
            this.implementation.restoreResetStatePreservingNextBundle(previousState);
        }
    }

    private boolean isExpiredRollbackMatchingLastUserDispatchLocked(final StagedTransition transition) {
        return (
            transition.rollbackPendingOnNextFailure &&
            transition.lastUserDispatchedGeneration == transition.pendingRollbackDispatchedGeneration
        );
    }

    private boolean isObsoleteTimedOutGenerationLocked(final StagedTransition transition, final int expectedGeneration) {
        return !transition.dispatched || transition.lastUserDispatchedGeneration != expectedGeneration;
    }

    private boolean isCurrentTimedOutGenerationBlockedLocked(final StagedTransition transition, final int expectedGeneration) {
        return (
            this.hasActiveSameStageReloadLocked(transition) ||
            (!transition.dispatchedByRecovery && this.readyGeneration != expectedGeneration)
        );
    }

    private void recordPendingRollbackDeadlineLocked(final StagedTransition transition, final int expiredGeneration) {
        transition.failed = true;
        if (!transition.rollbackOnReadinessTimeout) {
            return;
        }
        transition.rollbackPendingOnNextFailure = true;
        if (expiredGeneration > transition.pendingRollbackDispatchedGeneration) {
            transition.pendingRollbackDispatchedGeneration = expiredGeneration;
        }
    }

    private boolean failTimedOutActiveStagedTransition(final StagedTransition expectedTransition, final int expectedGeneration) {
        if (expectedTransition == null) {
            return false;
        }
        final long rollbackSequence;
        final java.util.List<Runnable> rollbackCallbacks = new java.util.ArrayList<>();
        synchronized (this) {
            if (
                this.activeStagedTransition != expectedTransition ||
                expectedTransition.committed ||
                !expectedTransition.rollbackOnReadinessTimeout
            ) {
                return false;
            }
            synchronized (this.bundleDispatchLock) {
                final boolean obsoleteTimeout;
                final boolean blockedByActiveReload;
                synchronized (this.readyGuardLock) {
                    obsoleteTimeout = this.isObsoleteTimedOutGenerationLocked(expectedTransition, expectedGeneration);
                    blockedByActiveReload =
                        !obsoleteTimeout && this.isCurrentTimedOutGenerationBlockedLocked(expectedTransition, expectedGeneration);
                }
                if (obsoleteTimeout) {
                    // A newer user dispatch already replaced expectedGeneration on this stage; ignore without
                    // marking the stage failed so a later failing stage does not unwind past the newer user reload.
                    return false;
                }
                if (blockedByActiveReload) {
                    // Defer rollback while a newer same-stage reload can still succeed, keeping the highest
                    // timed-out dispatch generation so an older timeout never downgrades a newer deadline.
                    this.recordPendingRollbackDeadlineLocked(expectedTransition, expectedGeneration);
                    return false;
                }
                rollbackSequence = this.unwindStagedTransitionLocked(expectedTransition, rollbackCallbacks);
            }
        }
        runCallbacks(rollbackCallbacks);
        this.runRecoveryReloadForSequence(rollbackSequence);
        return true;
    }

    private boolean retryPendingStagedTransitionRollbackIfUnowned(final StagedTransition candidate) {
        if (candidate == null) {
            return false;
        }
        final long rollbackSequence;
        final java.util.List<Runnable> rollbackCallbacks = new java.util.ArrayList<>();
        synchronized (this) {
            synchronized (this.bundleDispatchLock) {
                synchronized (this.readyGuardLock) {
                    if (
                        this.activeStagedTransition != candidate ||
                        candidate.committed ||
                        !candidate.failed ||
                        (candidate.dispatched && !this.isExpiredRollbackMatchingLastUserDispatchLocked(candidate)) ||
                        this.hasActiveSameStageReloadLocked(candidate)
                    ) {
                        return false;
                    }
                }
                rollbackSequence = this.unwindStagedTransitionLocked(candidate, rollbackCallbacks);
            }
        }
        runCallbacks(rollbackCallbacks);
        this.runRecoveryReloadForSequence(rollbackSequence);
        return true;
    }

    private boolean failUnownedStagedTransition(final StagedTransition transition) {
        if (transition == null) {
            return false;
        }
        final long rollbackSequence;
        boolean skipUnchangedLivePageRecovery = false;
        final java.util.List<Runnable> rollbackCallbacks = new java.util.ArrayList<>();
        final boolean timedOut = CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get();
        final Integer ownGen = this.lastReloadReadyGeneration.get();
        synchronized (this) {
            if (transition.committed) {
                return false;
            }
            if (this.activeStagedTransition != transition) {
                final boolean obsoleteFailure;
                synchronized (this.readyGuardLock) {
                    if (!timedOut) {
                        obsoleteFailure =
                            transition.lastUserDispatchedGeneration >= 0 &&
                            !this.isExpiredRollbackMatchingLastUserDispatchLocked(transition);
                    } else if (ownGen != null && ownGen.intValue() >= 0) {
                        obsoleteFailure = this.isObsoleteTimedOutGenerationLocked(transition, ownGen.intValue());
                    } else {
                        obsoleteFailure = false;
                    }
                }
                if (!obsoleteFailure) {
                    transition.failed = true;
                    final Runnable cb = this.consumeTransitionOnRollbackLocked(transition);
                    if (cb != null) {
                        rollbackCallbacks.add(cb);
                    }
                }
                rollbackSequence = -1L;
            } else {
                synchronized (this.bundleDispatchLock) {
                    final boolean obsoleteFailure;
                    final boolean blockedByActiveReload;
                    synchronized (this.readyGuardLock) {
                        if (!timedOut) {
                            obsoleteFailure =
                                transition.lastUserDispatchedGeneration >= 0 &&
                                !this.isExpiredRollbackMatchingLastUserDispatchLocked(transition);
                            blockedByActiveReload = !obsoleteFailure && this.hasActiveSameStageReloadLocked(transition);
                        } else if (ownGen != null && ownGen.intValue() >= 0) {
                            obsoleteFailure = this.isObsoleteTimedOutGenerationLocked(transition, ownGen.intValue());
                            blockedByActiveReload =
                                !obsoleteFailure && this.isCurrentTimedOutGenerationBlockedLocked(transition, ownGen.intValue());
                        } else {
                            obsoleteFailure = false;
                            blockedByActiveReload = this.hasActiveSameStageReloadLocked(transition);
                        }
                    }
                    if (obsoleteFailure) {
                        return false;
                    }
                    if (blockedByActiveReload) {
                        this.recordPendingRollbackDeadlineLocked(transition, ownGen != null ? ownGen.intValue() : -1);
                        return false;
                    }
                    final boolean stageWasDispatched = transition.dispatched;
                    rollbackSequence = this.unwindStagedTransitionLocked(transition, rollbackCallbacks);
                    if (!stageWasDispatched) {
                        final String restoredPath = this.implementation == null ? null : this.implementation.getCurrentBundlePath();
                        synchronized (this.readyGuardLock) {
                            final ReadyPageState livePage = this.liveReadyPage;
                            if (
                                restoredPath != null &&
                                livePage != null &&
                                restoredPath.equals(livePage.bundlePath) &&
                                restoredPath.equals(this.lastHostedBundlePath)
                            ) {
                                this.readyGeneration = livePage.generation;
                                this.readyGuardArmed = livePage.guardArmed;
                                this.readyGuardReloadOwner = 0L;
                                skipUnchangedLivePageRecovery = true;
                            }
                        }
                    }
                }
            }
        }
        runCallbacks(rollbackCallbacks);
        if (rollbackSequence < 0L) {
            return false;
        }
        if (!skipUnchangedLivePageRecovery) {
            this.runRecoveryReloadForSequence(rollbackSequence);
        }
        return true;
    }

    private boolean handleFailedImmediateReloadTransition(final StagedTransition transition) {
        if (transition == null) {
            return false;
        }
        if (this.lastDispatchSkippedSuperseded.get()) {
            final boolean retiredByDifferentStage;
            synchronized (this) {
                retiredByDifferentStage =
                    this.activeStagedTransition != transition || this.bundleStagingSequence != transition.activeSequence;
            }
            return this.handleSupersededStagedTransition(transition, retiredByDifferentStage);
        }
        return this.failUnownedStagedTransition(transition);
    }

    private boolean failStagedTransition(final StagedTransition transition) {
        if (transition == null) {
            return false;
        }
        final long rollbackSequence;
        final java.util.List<Runnable> rollbackCallbacks = new java.util.ArrayList<>();
        synchronized (this) {
            if (transition.committed) {
                return false;
            }
            transition.failed = true;
            if (this.activeStagedTransition != transition) {
                final Runnable cb = this.consumeTransitionOnRollbackLocked(transition);
                if (cb != null) {
                    rollbackCallbacks.add(cb);
                }
                rollbackSequence = -1L;
            } else {
                synchronized (this.bundleDispatchLock) {
                    rollbackSequence = this.unwindStagedTransitionLocked(transition, rollbackCallbacks);
                }
            }
        }
        runCallbacks(rollbackCallbacks);
        if (rollbackSequence < 0L) {
            return false;
        }
        this.runRecoveryReloadForSequence(rollbackSequence);
        return true;
    }

    private long unwindStagedTransitionLocked(final StagedTransition transition, final java.util.List<Runnable> rollbackCallbacks) {
        transition.failed = true;
        transition.rollbackPendingOnNextFailure = false;
        // Pop all contiguous failed transitions so failing B then A (or A then B) unwinds cleanly to the last surviving state.
        // Track cleared queue ownership from the newest clearing stage so an independent next() is not reverted to an older queue.
        StagedTransition oldestFailed = transition;
        String clearedNextBundleId = transition.clearedNextBundleId;
        while (oldestFailed.previous != null && oldestFailed.previous.failed) {
            oldestFailed = oldestFailed.previous;
            if (clearedNextBundleId == null) {
                clearedNextBundleId = oldestFailed.clearedNextBundleId;
            }
        }
        for (StagedTransition unwound = transition; unwound != null; unwound = unwound.previous) {
            final Runnable cb = this.consumeTransitionOnRollbackLocked(unwound);
            if (cb != null) {
                rollbackCallbacks.add(cb);
            }
            if (unwound == oldestFailed) {
                break;
            }
        }
        final StagedTransition restored = oldestFailed.previous;
        this.activeStagedTransition = restored;
        if (oldestFailed.customRestoreState != null) {
            oldestFailed.customRestoreState.run();
            if (clearedNextBundleId != null && !clearedNextBundleId.isEmpty()) {
                this.implementation.setNextBundleIfEmpty(clearedNextBundleId);
            }
        } else {
            this.restoreStateAfterStagingFailure(oldestFailed.previousState, clearedNextBundleId);
        }
        final long rollbackSequence = ++this.bundleStagingSequence;
        if (restored != null && !restored.failed) {
            final String expectedPath = oldestFailed.previousState != null ? oldestFailed.previousState.currentBundlePath : null;
            final String actualPath = this.implementation != null ? this.implementation.getCurrentBundlePath() : null;
            final String normalizedExpected = expectedPath == null || expectedPath.trim().isEmpty() ? "public" : expectedPath;
            final String normalizedActual = actualPath == null || actualPath.trim().isEmpty() ? "public" : actualPath;
            final boolean restoredMatchesExpected =
                oldestFailed.previousState == null || actualPath == null || normalizedExpected.equals(normalizedActual);
            if (!restoredMatchesExpected) {
                // Rollback substituted builtin because the predecessor bundle's files are no longer available:
                // discard its callbacks and release its fallback claim instead of letting builtin readiness activate it.
                restored.deferredCommitOnRegainOwnership = false;
                restored.failed = true;
                this.activeStagedTransition = null;
                final Runnable restoredRollback = this.consumeTransitionOnRollbackLocked(restored);
                if (restoredRollback != null) {
                    rollbackCallbacks.add(restoredRollback);
                }
                this.discardPredecessorChainLocked(restored);
            } else {
                // Preserve ownership identity for the restored predecessor across the rollback sequence advance.
                restored.activeSequence = rollbackSequence;
                if (restored.deferredCommitOnRegainOwnership) {
                    restored.deferredCommitOnRegainOwnership = false;
                    this.activeStagedTransition = null;
                    restored.committed = true;
                    restored.committedViaRollbackRecovery = true;
                    final Runnable restoredSideEffects = this.consumeTransitionOnCommitLocked(restored);
                    if (restoredSideEffects != null) {
                        rollbackCallbacks.add(restoredSideEffects);
                    }
                    this.discardPredecessorChainLocked(restored);
                }
            }
        }
        this.inFlightDispatchesForSequence = 0;
        synchronized (this.readyGuardLock) {
            this.dispatchGeneration++;
        }
        return rollbackSequence;
    }

    private void runRecoveryReloadForSequence(final long rollbackSequence) {
        final Long previousRecoverySequence = this.pendingRecoveryStagingSequence.get();
        this.pendingRecoveryStagingSequence.set(rollbackSequence);
        try {
            this.restoreLiveBundleStateAfterFailedReload();
        } finally {
            if (previousRecoverySequence != null) {
                this.pendingRecoveryStagingSequence.set(previousRecoverySequence);
            } else {
                this.pendingRecoveryStagingSequence.remove();
            }
        }
    }

    private void clearPendingUntrackedRollback(final long expectedStagingSequence) {
        final StagedTransition transition;
        synchronized (this) {
            transition = this.findStagedTransitionByTokenLocked(expectedStagingSequence);
        }
        if (transition != null) {
            this.commitStagedTransition(transition);
        }
    }

    private void delegateUntrackedStageToWatchdog(final long expectedStagingSequence) {
        final StagedTransition transition;
        synchronized (this) {
            transition = this.findStagedTransitionByTokenLocked(expectedStagingSequence);
        }
        if (transition != null) {
            this.delegateOrMarkFailedStagedTransition(transition);
        }
    }

    private boolean finishSupersededUntrackedStage(final long expectedStagingSequence) {
        final StagedTransition transition;
        final boolean retiredByDifferentStage;
        synchronized (this) {
            transition = this.findStagedTransitionByTokenLocked(expectedStagingSequence);
            retiredByDifferentStage = this.reloadRetiredByDifferentStage.get() || this.bundleStagingSequence != expectedStagingSequence;
        }
        if (transition == null) {
            return false;
        }
        return this.handleSupersededStagedTransition(transition, retiredByDifferentStage);
    }

    private boolean restoreUntrackedStagingFailure(final long expectedStagingSequence, final Runnable restoreState) {
        final StagedTransition transition;
        synchronized (this) {
            transition = this.findStagedTransitionByTokenLocked(expectedStagingSequence);
        }
        return this.failUnownedStagedTransition(transition);
    }

    private synchronized Long stageBundleForReloadCapturingSequence(final java.util.function.BooleanSupplier stage) {
        return this.stageBundleForReloadCapturingSequence(stage, null);
    }

    private synchronized Long stageBundleForReloadCapturingSequence(
        final java.util.function.BooleanSupplier stage,
        final Runnable restoreStateOnFailure
    ) {
        if (!this.stageBundleForReloadInternal(stage, restoreStateOnFailure == null)) {
            return null;
        }
        final long sequence = this.bundleStagingSequence;
        if (restoreStateOnFailure != null) {
            this.pushStagedTransitionLocked(null, null, restoreStateOnFailure, false, false);
        }
        return Long.valueOf(sequence);
    }

    private synchronized Long stageBundleForReloadCapturingSequence(
        final java.util.function.BooleanSupplier stage,
        final CapgoUpdater.ResetState previousState,
        final boolean clearedNextBundle,
        final boolean rollbackOnReadinessTimeout
    ) {
        return this.stageBundleForReloadCapturingSequence(stage, previousState, clearedNextBundle, rollbackOnReadinessTimeout, true);
    }

    private synchronized Long stageBundleForReloadCapturingSequence(
        final java.util.function.BooleanSupplier stage,
        final CapgoUpdater.ResetState previousState,
        final boolean clearedNextBundle,
        final boolean rollbackOnReadinessTimeout,
        final boolean armReadinessGuard
    ) {
        final boolean trackClearedNext = clearedNextBundle && this.implementation.isTrackingClearedNextBundleSupported();
        if (trackClearedNext) {
            this.implementation.beginTrackingClearedNextBundle();
        }
        try {
            if (!this.stageBundleForReloadInternal(stage, false, armReadinessGuard)) {
                return null;
            }
            final String trackedClearedNextId = trackClearedNext ? this.implementation.finishTrackingClearedNextBundle() : null;
            final String clearedNextBundleId;
            if (!clearedNextBundle) {
                clearedNextBundleId = null;
            } else if (trackClearedNext) {
                clearedNextBundleId = trackedClearedNextId;
            } else {
                clearedNextBundleId =
                    previousState != null && previousState.nextBundleId != null && !previousState.nextBundleId.isEmpty()
                        ? previousState.nextBundleId
                        : null;
            }
            this.pushStagedTransitionLocked(previousState, clearedNextBundleId, null, rollbackOnReadinessTimeout, false);
            return Long.valueOf(this.bundleStagingSequence);
        } finally {
            if (trackClearedNext) {
                this.implementation.clearTrackingClearedNextBundle();
            }
        }
    }

    private synchronized boolean stageBundleForReload(final java.util.function.BooleanSupplier stage) {
        return this.stageBundleForReloadInternal(stage, true, true);
    }

    private synchronized boolean stageBundleForReloadInternal(final java.util.function.BooleanSupplier stage) {
        return this.stageBundleForReloadInternal(stage, false, true);
    }

    private synchronized boolean stageBundleForReloadInternal(
        final java.util.function.BooleanSupplier stage,
        final boolean clearActiveTransition
    ) {
        return this.stageBundleForReloadInternal(stage, clearActiveTransition, true);
    }

    private synchronized boolean stageBundleForReloadInternal(
        final java.util.function.BooleanSupplier stage,
        final boolean clearActiveTransition,
        final boolean armReadinessGuard
    ) {
        synchronized (this.bundleDispatchLock) {
            final int previousGeneration;
            final boolean previousGuardArmed;
            final long previousOwner;
            final long newestLoadingAtStart;
            final int stagedGeneration;
            // Snapshot and arm together: a loading reload cannot take readiness back in between.
            synchronized (this.readyGuardLock) {
                previousGeneration = this.readyGeneration;
                previousGuardArmed = this.readyGuardArmed;
                previousOwner = this.readyGuardReloadOwner;
                newestLoadingAtStart = this.newestLoadingReload.get();
                stagedGeneration = armReadinessGuard ? this.armReadyGuard() : this.readyGeneration;
            }
            boolean staged = false;
            try {
                staged = stage.getAsBoolean();
                if (staged) {
                    this.bundleStagingSequence++;
                    this.inFlightDispatchesForSequence = 0;
                    synchronized (this.readyGuardLock) {
                        this.dispatchGeneration++;
                    }
                    if (clearActiveTransition) {
                        // Internal/unowned transitions (e.g. watchdog reset) take ownership over any older pending transition.
                        this.activeStagedTransition = null;
                    }
                }
                return staged;
            } finally {
                if (!staged && armReadinessGuard) {
                    // No document was dispatched. Restore the prior guard before releasing bundleDispatchLock.
                    synchronized (this.readyGuardLock) {
                        this.restoreFailedStageReadyGuardLocked(
                            stagedGeneration,
                            previousGeneration,
                            previousGuardArmed,
                            previousOwner,
                            newestLoadingAtStart
                        );
                    }
                }
            }
        }
    }

    private void restoreFailedStageReadyGuardLocked(
        final int stagedGeneration,
        final int previousGeneration,
        final boolean previousGuardArmed,
        final long previousOwner,
        final long newestLoadingAtStart
    ) {
        if (this.readyGeneration == stagedGeneration) {
            final long newestLoading = this.newestLoadingReload.get();
            final boolean ownerLoadedOrSuperseded =
                previousOwner != 0L && previousOwner != READY_GUARD_NOT_A_RELOAD && previousOwner <= newestLoading;
            if ((ownerLoadedOrSuperseded || newestLoading > newestLoadingAtStart) && this.newestLoadingGeneration != NO_READY_GENERATION) {
                // A document began loading while this stage ran (it could not take readiness
                // from the staged guard), or the reload that owned the guard began loading or
                // was superseded by one that did: that page owns readiness, as its stamp left
                // it, even when the guard belonged to the live page before.
                this.readyGeneration = this.newestLoadingGeneration;
                // As that page's stamp left it. Not known yet: armed, and its dispatch
                // disarms it if the stamp fails (see recordLoadingStamp).
                this.readyGuardArmed = this.newestLoadingGuardArmed == null || this.newestLoadingGuardArmed;
                this.readyGuardReloadOwner = this.newestLoadingReload.get();
            } else {
                this.readyGeneration = previousGeneration;
                this.readyGuardArmed = previousGuardArmed;
                this.readyGuardReloadOwner = previousOwner;
                if (
                    previousOwner != 0L &&
                    (previousOwner == this.lastUndispatchedReload ||
                        (previousOwner != READY_GUARD_NOT_A_RELOAD && previousOwner < newestLoading))
                ) {
                    // That reload's dispatch failed before loadUrl, or it is superseded by a load
                    // that failed before loadUrl (so it will skip its own): either way it never
                    // loads, and the live page still shows. Give readiness back to it now rather
                    // than when the superseded reload's skipped dispatch gets to it.
                    this.restoreUndispatchedReadyGuardLocked(previousOwner, previousGeneration);
                }
            }
        }
    }

    private synchronized int armReloadReadyGuard(final long reloadNumber) {
        final int generation;
        synchronized (this.readyGuardLock) {
            if (this.newestLoadingReload.get() > reloadNumber) {
                // A newer reload already loaded its page and owns readiness: this one will not load.
                return NO_READY_GENERATION;
            }
            generation = this.armReadyGuard();
            if (reloadNumber >= this.highestDispatchGenerationReload) {
                this.dispatchGeneration++;
                this.highestDispatchGenerationReload = reloadNumber;
            }
            this.readyGuardReloadOwner = reloadNumber;
            // Published with the guard: a newer reload that takes readiness back (markReloadLoading)
            // cannot run between them, so this stale arm cannot publish its generation after that
            // reclaim. Lock order: readyGuardLock, then automaticInstallLock (never the reverse).
            synchronized (this.automaticInstallLock) {
                if (this.automaticInstallInProgress && !this.watchdogRollbackInProgress) {
                    this.automaticInstallPageGeneration = generation;
                }
            }
        }
        return generation;
    }

    private int armReadyGuard() {
        synchronized (this.readyGuardLock) {
            this.captureInitialReadyPage();
            this.lastIssuedReadyGeneration = Math.max(this.lastIssuedReadyGeneration, this.readyGeneration) + 1;
            this.readyGeneration = this.lastIssuedReadyGeneration;
            this.readyGuardArmed = true;
            this.readyGuardReloadOwner = READY_GUARD_NOT_A_RELOAD;
            return this.readyGeneration;
        }
    }

    private void captureInitialReadyPage() {
        synchronized (this.readyGuardLock) {
            if (this.liveReadyPage == null && this.implementation != null) {
                try {
                    final String path = this.implementation.getCurrentBundlePath();
                    if (path != null) {
                        this.liveReadyPage = new ReadyPageState(path, this.readyGeneration, this.readyGuardArmed);
                    }
                } catch (final RuntimeException e) {
                    // Without a known live path, a failed dispatch must keep rejecting stale readiness.
                    logger.warn("Cannot capture live page readiness: " + e.getMessage());
                }
            }
        }
    }

    private synchronized void restoreUndispatchedReadyGuard(
        final long reloadNumber,
        final int generation,
        final String dispatchedPath,
        final long expectedStagingSequence
    ) {
        // Coordinate with bundleDispatchLock so a timed-out replacement reload waits for any in-flight
        // host/loadUrl publication to update liveReadyPage before restoring readyGeneration/readyGuardArmed.
        synchronized (this.bundleDispatchLock) {
            synchronized (this.readyGuardLock) {
                final StagedTransition active = this.activeStagedTransition;
                if (active != null && !active.dispatched) {
                    return;
                }
                final ReadyPageState livePage = this.liveReadyPage;
                if (
                    this.readyGeneration == generation &&
                    this.readyGuardReloadOwner == reloadNumber &&
                    this.bundleStagingSequence == expectedStagingSequence &&
                    livePage != null &&
                    livePage.bundlePath.equals(dispatchedPath) &&
                    livePage.bundlePath.equals(this.implementation.getCurrentBundlePath())
                ) {
                    // A staged replacement must be restored before its predecessor can report ready.
                    this.readyGeneration = livePage.generation;
                    this.readyGuardArmed = livePage.guardArmed;
                    this.readyGuardReloadOwner = 0L;
                }
            }
        }
    }

    /**
     * Records that reload {@code reloadNumber} begins loading its page (main thread, in its dispatch).
     * Atomic with the arm of an older reload: either that reload sees this one and arms nothing, or it
     * armed first and this page takes readiness back, so its notifyAppReady is never rejected for a
     * reload that will not load. The automatic-install watchdog follows the same page.
     */
    private void markReloadLoading(final long reloadNumber, final int generation) {
        int replaced = NO_READY_GENERATION;
        synchronized (this.readyGuardLock) {
            if (this.newestLoadingReload.accumulateAndGet(reloadNumber, Math::max) == reloadNumber) {
                this.newestLoadingGeneration = generation;
                this.newestLoadingGuardArmed = null;
            }
            if (generation != NO_READY_GENERATION && this.readyGuardReloadOwner < reloadNumber && this.readyGeneration != generation) {
                replaced = this.readyGeneration;
                this.readyGeneration = generation;
                this.readyGuardArmed = true;
                this.readyGuardReloadOwner = reloadNumber;
            }
        }
        if (replaced != NO_READY_GENERATION) {
            synchronized (this.automaticInstallLock) {
                if (this.automaticInstallPageGeneration == replaced) {
                    this.automaticInstallPageGeneration = generation;
                }
            }
        }
    }

    /**
     * Records whether the stamp of the newest loading page armed the guard, for a stage that gives
     * readiness to that page, and applies a failed stamp to the guard if a stage gave it back meanwhile.
     */
    private void recordLoadingStampLocked(final long reloadNumber, final int generation, final boolean guardArmed) {
        if (this.newestLoadingReload.get() == reloadNumber) {
            this.newestLoadingGuardArmed = guardArmed;
        }
        if (!guardArmed && this.readyGeneration == generation) {
            this.readyGuardArmed = false;
        }
    }

    /** A dispatch that failed before loadUrl: its page never loads, so it holds no readiness. */
    private void forgetUndispatchedLoad(final long reloadNumber, final int generation) {
        synchronized (this.readyGuardLock) {
            if (this.newestLoadingReload.get() == reloadNumber && this.newestLoadingGeneration == generation) {
                this.newestLoadingGeneration = NO_READY_GENERATION;
                this.newestLoadingGuardArmed = null;
            }
            this.lastUndispatchedReload = Math.max(this.lastUndispatchedReload, reloadNumber);
            this.restoreUndispatchedReadyGuardLocked(reloadNumber, generation);
        }
    }

    private synchronized void restoreUndispatchedReadyGuard(final long reloadNumber, final int generation) {
        synchronized (this.readyGuardLock) {
            this.restoreUndispatchedReadyGuardLocked(reloadNumber, generation);
        }
    }

    private void restoreUndispatchedReadyGuardLocked(final long reloadNumber, final int generation) {
        final ReadyPageState livePage = this.liveReadyPage;
        if (
            this.readyGeneration == generation &&
            // Only while this reload still owns the guard: a loading reload may have taken it back,
            // and a newer reload armed again since.
            this.readyGuardReloadOwner == reloadNumber &&
            livePage != null &&
            livePage.bundlePath.equals(this.implementation.getCurrentBundlePath())
        ) {
            // A staged replacement must be restored before its predecessor can report ready.
            this.readyGeneration = livePage.generation;
            this.readyGuardArmed = livePage.guardArmed;
            this.readyGuardReloadOwner = 0L;
        }
    }

    private boolean installReadyGenerationScript(final android.webkit.WebView webView, final int generation) {
        try {
            if (!isDocumentStartScriptSupported()) {
                return false;
            }
            if (this.bridge == null || this.bridge.getAppUrl() == null) {
                return false;
            }
            final String allowedOrigin = Uri.parse(this.bridge.getAppUrl())
                .buildUpon()
                .path(null)
                .fragment(null)
                .clearQuery()
                .build()
                .toString();
            final Object previousHandler = this.readyGenerationScriptHandler;
            this.readyGenerationScriptHandler = null;
            this.removeScriptHandler(previousHandler);
            this.readyGenerationScriptHandler = this.addDocumentStartJavaScript(webView, readyGenerationScript(generation), allowedOrigin);
            return true;
        } catch (final Exception e) {
            logger.warn("Unable to stamp notifyAppReady generation: " + e.getMessage());
            return false;
        }
    }

    private void handleWebViewPageStarted(final android.webkit.WebView view) {
        if (view != null && this.bridge != null) {
            final android.webkit.WebView currentWebView = this.bridge.getWebView();
            if (currentWebView != null && currentWebView != view) {
                return;
            }
        }
        this.webViewPageStartedAtMs = System.currentTimeMillis();
        final ReadyPageState livePage;
        final int unstampedGeneration;
        synchronized (this.readyGuardLock) {
            // Note: Capacitor's WebViewListener.onPageStarted(WebView) provides no navigation ID, and
            // counting callbacks would starve a replacement reload whenever stopLoading()/WebView
            // cancels the superseded load before commit. Modern WebViews (88+) use DOCUMENT_START_SCRIPT
            // so each document carries its exact generation; this fallback stamps outgoing pages with
            // stale generation 0 before loadUrl, rejects stale tagged readiness in shouldAcceptReadyCall,
            // and disarms the guard via bridge.execute() on Capacitor's FIFO CapacitorPlugins thread so
            // any untagged notifyAppReady() already queued by the outgoing page runs first and is rejected.
            livePage = this.currentNavigationReadyPageLocked();
            if (livePage != null && livePage.awaitingPageStart && !livePage.pageStartDisarmScheduled) {
                livePage.pageStartDisarmScheduled = true;
                unstampedGeneration = livePage.generation;
            } else {
                unstampedGeneration = -1;
            }
        }
        if (unstampedGeneration >= 0) {
            final Runnable disarmOnPluginQueue = () -> {
                synchronized (this.readyGuardLock) {
                    if (this.currentNavigationReadyPageLocked() == livePage && livePage.awaitingPageStart) {
                        livePage.awaitingPageStart = false;
                        livePage.guardArmed = false;
                        if (livePage.stageOwner != null && livePage.stageOwner.dispatchedGeneration == unstampedGeneration) {
                            livePage.stageOwner.navigationCommitted = true;
                        }
                        if (this.readyGeneration == unstampedGeneration) {
                            this.readyGuardArmed = false;
                        }
                    }
                }
            };
            if (this.bridge != null) {
                try {
                    this.bridge.execute(disarmOnPluginQueue);
                } catch (final RuntimeException e) {
                    disarmOnPluginQueue.run();
                }
            } else {
                disarmOnPluginQueue.run();
            }
            if (view != null) {
                try {
                    view.evaluateJavascript(readyGenerationScriptIfUnstamped(unstampedGeneration), null);
                } catch (final RuntimeException e) {
                    logger.warn("Unable to stamp notifyAppReady on page start: " + e.getMessage());
                }
            }
        }
    }

    @PluginMethod
    public void notifyAppReady(final PluginCall call) {
        ensureBridgeSet();
        try {
            final BundleInfo bundle;
            final Runnable commitAction;
            final ReloadReadyWait acknowledgedWait;
            final boolean hasGeneration;
            final int acceptedGeneration;
            synchronized (this) {
                final boolean guardWasArmed;
                synchronized (this.readyGuardLock) {
                    guardWasArmed = this.readyGuardArmed;
                    final JSObject data = call.getData();
                    hasGeneration = data != null && data.has("loadGeneration");
                    acceptedGeneration = hasGeneration ? data.optInt("loadGeneration", -1) : -1;
                    if (!shouldAcceptReadyCall(guardWasArmed, this.readyGeneration, hasGeneration, acceptedGeneration)) {
                        logger.info("Ignoring notifyAppReady from a page that is no longer current");
                        final BundleInfo current = this.implementation.getCurrentBundle();
                        final JSObject ignored = new JSObject();
                        if (current != null) {
                            ignored.put("bundle", InternalUtils.mapToJSObject(current.toJSONMap()));
                        }
                        call.resolve(ignored);
                        return;
                    }
                }
                bundle = this.implementation.getCurrentBundle();
                final ReadyPageState livePage;
                synchronized (this.readyGuardLock) {
                    livePage = this.liveReadyPage;
                    this.readyReportedPage = livePage;
                }
                final int reportedGeneration = hasGeneration ? acceptedGeneration : this.readyGeneration;
                if (
                    livePage != null &&
                    livePage.generation == reportedGeneration &&
                    !livePage.bundlePath.equals(this.implementation.getCurrentBundlePath())
                ) {
                    // The reporting page is the live one, and it shows another bundle than the selected one:
                    // the selected bundle's page never loaded (its reload failed before loading, or still
                    // waits), so it is not marked successful. Its own page reports once it loads. A newer
                    // page whose dispatch has not recorded it yet carries a newer generation.
                    // The pending readiness wait belongs to the selected bundle's reload either way: it is
                    // not released here, so that reload does not report ready before its page does. A reload
                    // that fails before loading retires its own wait.
                    logger.info("notifyAppReady from a page that does not show the selected bundle " + bundle.getId() + "; not marking it");
                    commitAction = null;
                    acknowledgedWait = null;
                } else {
                    this.implementation.setSuccess(bundle, this.autoDeletePrevious);
                    commitAction = this.commitActiveStagedTransitionOnReadyLocked(guardWasArmed, hasGeneration, acceptedGeneration);
                    this.reportAppLaunchReady(bundle);
                    logger.info("Current bundle loaded successfully. ['notifyAppReady()' was called] " + bundle);
                    // Record readiness acceptance and release semaphoreReady inside this locked section so
                    // an already-acknowledged reload cannot time out while side effects run, and a delayed
                    // callback cannot release a newer wait phase.
                    ReloadReadyWait waitWithSideEffects = null;
                    if (this.semaphoreReady.getRegisteredParties() > 0) {
                        final int phase = this.semaphoreReady.getPhase();
                        final ReloadReadyWait currentWait = this.reloadReadyWaits.get(phase);
                        if (
                            commitAction != null &&
                            currentWait != null &&
                            currentWait.expectedGeneration >= 0 &&
                            (!hasGeneration || acceptedGeneration == currentWait.expectedGeneration)
                        ) {
                            currentWait.hasSideEffects = true;
                            waitWithSideEffects = currentWait;
                        }
                        // The phase semaphoreDown releases below: its completions name this page's bundle.
                        this.acknowledgedReadyPhase = phase;
                        // Read back after setSuccess: the bundle as committed (SUCCESS), kept by its id even
                        // if another bundle is selected before a completion emits it.
                        final BundleInfo committed = this.implementation.getBundleInfo(bundle.getId());
                        this.acknowledgedReadyBundle = committed != null ? committed : bundle;
                    }
                    acknowledgedWait = waitWithSideEffects;
                    logger.info("semaphoreReady countDown");
                    this.semaphoreDown(hasGeneration, acceptedGeneration);
                    logger.info("semaphoreReady countDown done");
                }
            }
            // Run staged-transition side effects outside synchronized (this) so preview-exit finalization
            // can acquire previewSelectionLock without violating previewSelectionLock -> this lock order.
            if (commitAction != null) {
                try {
                    commitAction.run();
                } finally {
                    if (acknowledgedWait != null) {
                        acknowledgedWait.sideEffectsDone.countDown();
                    }
                }
            }
            this.clearIncomingPreviewTransition();
            this.hidePreviewTransitionLoader("notify-app-ready");
            final JSObject ret = new JSObject();
            ret.put("bundle", InternalUtils.mapToJSObject(bundle.toJSONMap()));
            call.resolve(ret);
        } catch (final Exception e) {
            logger.error("Failed to notify app ready state. [Error calling 'notifyAppReady()'] " + e.getMessage());
            call.reject("Failed to commit app ready state.", e);
        }
    }

    @PluginMethod
    public void setMultiDelay(final PluginCall call) {
        try {
            final JSONArray delayConditions = call.getData().optJSONArray("delayConditions");
            if (delayConditions == null) {
                logger.error("setMultiDelay called without delayCondition");
                call.reject("setMultiDelay called without delayCondition");
                return;
            }
            for (int i = 0; i < delayConditions.length(); i++) {
                final JSONObject object = delayConditions.optJSONObject(i);
                if (object != null && object.optString("kind").equals("background") && object.optString("value").isEmpty()) {
                    object.put("value", "0");
                    delayConditions.put(i, object);
                }
            }

            final String conditionMode = call.getData().optString("conditionMode", DelayUpdateUtils.DELAY_CONDITION_MODE_AND);
            final String previousConditions = prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]");
            final String previousMode = this.delayUpdateUtils.getConditionMode();
            if (!this.delayUpdateUtils.setMultiDelay(delayConditions.toString())) {
                if (!this.delayUpdateUtils.setMultiDelay(previousConditions)) {
                    logger.error("Failed to restore previous delay conditions after setMultiDelay failure");
                }
                call.reject("Failed to delay update");
                return;
            }
            if (!this.delayUpdateUtils.setConditionMode(conditionMode)) {
                if (!this.delayUpdateUtils.setMultiDelay(previousConditions)) {
                    logger.error("Failed to restore previous delay conditions after setConditionMode failure");
                }
                if (!this.delayUpdateUtils.setConditionMode(previousMode)) {
                    logger.error("Failed to restore previous delay condition mode after setConditionMode failure");
                }
                call.reject("Failed to delay update");
                return;
            }
            call.resolve();
        } catch (final Exception e) {
            logger.error("Failed to delay update, [Error calling 'setMultiDelay()'] " + e.getMessage());
            call.reject("Failed to delay update", e);
        }
    }

    @PluginMethod
    public void cancelDelay(final PluginCall call) {
        if (this.delayUpdateUtils.cancelDelay("JS")) {
            call.resolve();
        } else {
            call.reject("Failed to cancel delay");
        }
    }

    private Boolean _isAutoUpdateEnabled() {
        if (this.isPreviewSessionStateActive()) {
            return false;
        }
        final CapConfig config = this.resolveCapConfig();
        final String serverUrl = config != null ? config.getServerUrl() : null;
        if (serverUrl != null && !serverUrl.isEmpty()) {
            // log warning autoupdate disabled when serverUrl is set
            logger.warn("AutoUpdate is automatic disabled when serverUrl is set.");
        }
        return (
            CapacitorUpdaterPlugin.this.autoUpdate &&
            !"".equals(CapacitorUpdaterPlugin.this.updateUrl) &&
            (serverUrl == null || serverUrl.isEmpty())
        );
    }

    @PluginMethod
    public void isAutoUpdateEnabled(final PluginCall call) {
        try {
            final JSObject ret = new JSObject();
            ret.put("enabled", this._isAutoUpdateEnabled());
            call.resolve(ret);
        } catch (final Exception e) {
            logger.error("Could not get autoUpdate status " + e.getMessage());
            call.reject("Could not get autoUpdate status", e);
        }
    }

    @PluginMethod
    public void isAutoUpdateAvailable(final PluginCall call) {
        try {
            final CapConfig config = this.resolveCapConfig();
            final String serverUrl = config != null ? config.getServerUrl() : null;
            final JSObject ret = new JSObject();
            ret.put("available", serverUrl == null || serverUrl.isEmpty());
            call.resolve(ret);
        } catch (final Exception e) {
            logger.error("Could not get autoUpdate availability " + e.getMessage());
            call.reject("Could not get autoUpdate availability", e);
        }
    }

    private void checkAppReady() {
        this.checkAppReady(this.resolveAppReadyCheckTimeoutMs());
    }

    synchronized boolean shouldInterruptAppReadyCheck(final Thread existingCheck, final Thread currentThread) {
        return existingCheck != null && existingCheck != currentThread;
    }

    synchronized void clearAppReadyCheckIfCurrent(final Thread expectedThread) {
        if (this.appReadyCheck == expectedThread) {
            this.appReadyCheck = null;
        }
    }

    private void checkAppReadyForDispatchedReload(
        final long waitTimeMs,
        final long dispatchedSequence,
        final long dispatchedDispatchGeneration,
        final int dispatchedReadyGeneration
    ) {
        synchronized (this) {
            if (dispatchedSequence < 0L || dispatchedReadyGeneration < 0) {
                this.checkAppReady(waitTimeMs);
                return;
            }
            if (this.bundleStagingSequence != dispatchedSequence) {
                return;
            }
            final boolean newerReloadNavigated;
            final boolean readyGenerationStillMatches;
            synchronized (this.readyGuardLock) {
                newerReloadNavigated =
                    this.lastNavigatedStagingSequence == dispatchedSequence &&
                    this.lastNavigatedDispatchGeneration > dispatchedDispatchGeneration;
                readyGenerationStillMatches = this.readyGeneration == dispatchedReadyGeneration;
            }
            if (newerReloadNavigated) {
                return;
            }
            if (!readyGenerationStillMatches && this.inFlightDispatchesForSequence > 0) {
                // Another same-stage reload armed a transient generation before this reload registered its
                // watchdog; keep validation pending so if it fails and restores our guard, our page gets checked.
                this.pendingRecoveryReadinessCheckSequence = dispatchedSequence;
                this.pendingRecoveryReadinessDispatchGeneration = dispatchedDispatchGeneration;
                return;
            }
            final BundleInfo current = this.implementation == null ? null : this.implementation.getCurrentBundle();
            final String bundleId = current == null ? null : current.getId();
            this.checkAppReadyForPage(waitTimeMs, bundleId, dispatchedReadyGeneration);
        }
    }

    private void checkAppReady(final long waitTimeMs) {
        synchronized (this) {
            final BundleInfo current = this.implementation == null ? null : this.implementation.getCurrentBundle();
            final String bundleId = current == null ? null : current.getId();
            final int generation;
            synchronized (this.readyGuardLock) {
                generation = this.readyGeneration;
            }
            this.checkAppReadyForPage(waitTimeMs, bundleId, generation);
        }
    }

    private synchronized void checkAppReadyForPage(final long waitTimeMs, final String bundleId, final int generation) {
        try {
            final BundleInfo current = this.implementation == null ? null : this.implementation.getCurrentBundle();
            final String currentId = current == null ? null : current.getId();
            final int currentGeneration;
            synchronized (this.readyGuardLock) {
                currentGeneration = this.readyGeneration;
            }
            if (!java.util.Objects.equals(currentId, bundleId) || currentGeneration != generation) {
                logger.info("Skipping stale notifyAppReady watchdog registration");
                return;
            }
            final Thread currentThread = Thread.currentThread();
            final Thread existingCheck = this.appReadyCheck;
            if (this.shouldInterruptAppReadyCheck(existingCheck, currentThread)) {
                existingCheck.interrupt();
            }
            this.appReadyCheck = startNewThread(new DeferredNotifyAppReadyCheck(waitTimeMs, bundleId, generation));
        } catch (final Exception e) {
            logger.error("Failed to start " + DeferredNotifyAppReadyCheck.class.getName() + " " + e.getMessage());
        }
    }

    private boolean isValidURL(String urlStr) {
        try {
            new URL(urlStr);
        } catch (MalformedURLException e) {
            return false;
        }
        if (this.implementation.httpsOnly && !CapgoUpdater.isHttpsUrl(urlStr)) {
            logger.error(CapgoUpdater.httpsOnlyMessage(urlStr));
            return false;
        }
        return true;
    }

    private void warnIfNotHttps(final String name, final String url) {
        if (this.implementation.httpsOnly && url != null && !url.isEmpty() && !CapgoUpdater.isHttpsUrl(url)) {
            logger.error(CapgoUpdater.httpsOnlyMessage(url) + " (" + name + ")");
        }
    }

    /** httpsOnly check for setUpdateUrl / setStatsUrl / setChannelUrl: rejects the call and returns true. */
    private boolean rejectIfNotHttps(final PluginCall call, final String url) {
        if (this.implementation.httpsOnly && !CapgoUpdater.isHttpsUrl(url)) {
            final String message = CapgoUpdater.httpsOnlyMessage(url);
            logger.error(message);
            call.reject(message);
            return true;
        }
        return false;
    }

    static String normalizedUpdateResponseKind(final String kind) {
        if ("up_to_date".equals(kind) || "blocked".equals(kind) || "failed".equals(kind)) {
            return kind;
        }
        return "failed";
    }

    private String getUpdateResponseKind(final String kind) {
        return normalizedUpdateResponseKind(kind);
    }

    private void notifyUpdateCheckResult(
        final String kind,
        final String error,
        final String message,
        final int statusCode,
        final String version,
        final BundleInfo current
    ) {
        JSObject ret = new JSObject();
        ret.put("kind", kind);
        ret.put("error", error);
        ret.put("message", message);
        ret.put("statusCode", statusCode);
        ret.put("version", version);
        ret.put("bundle", InternalUtils.mapToJSObject(current.toJSONMap()));
        this.notifyListeners("updateCheckResult", ret, false);
    }

    private void ensureBridgeSet() {
        if (this.bridge != null && this.bridge.getWebView() != null && !this.getConfig().getBoolean("disableJSLogging", false)) {
            logger.setBridge(this.bridge);
        }
    }

    private void endBackGroundTaskWithNotif(String msg, String latestVersionName, BundleInfo current, Boolean error) {
        endBackGroundTaskWithNotif(msg, latestVersionName, current, error, false, "download_fail", "downloadFailed", true);
    }

    private void endBackGroundTaskWithNotif(
        String msg,
        String latestVersionName,
        BundleInfo current,
        Boolean error,
        Boolean isDirectUpdate
    ) {
        endBackGroundTaskWithNotif(msg, latestVersionName, current, error, isDirectUpdate, "download_fail", "downloadFailed", true);
    }

    private void endBackGroundTaskWithNotif(
        String msg,
        String latestVersionName,
        BundleInfo current,
        Boolean error,
        Boolean isDirectUpdate,
        String failureAction,
        String failureEvent
    ) {
        endBackGroundTaskWithNotif(msg, latestVersionName, current, error, isDirectUpdate, failureAction, failureEvent, true);
    }

    private void endBackGroundTaskWithNotif(
        String msg,
        String latestVersionName,
        BundleInfo current,
        Boolean error,
        Boolean plannedDirectUpdate,
        String failureAction,
        String failureEvent,
        boolean shouldSendStats
    ) {
        endBackGroundTaskWithNotif(
            msg,
            latestVersionName,
            current,
            error,
            plannedDirectUpdate,
            failureAction,
            failureEvent,
            shouldSendStats,
            true
        );
    }

    private void endBackGroundTaskWithNotif(
        String msg,
        String latestVersionName,
        BundleInfo current,
        Boolean error,
        Boolean plannedDirectUpdate,
        String failureAction,
        String failureEvent,
        boolean shouldSendStats,
        boolean shouldNotifyNoNeedUpdate
    ) {
        endBackGroundTaskWithNotif(
            msg,
            latestVersionName,
            current,
            error,
            plannedDirectUpdate,
            failureAction,
            failureEvent,
            shouldSendStats,
            shouldNotifyNoNeedUpdate,
            null
        );
    }

    private void endBackGroundTaskWithNotif(
        String msg,
        String latestVersionName,
        BundleInfo current,
        Boolean error,
        Boolean plannedDirectUpdate,
        CapgoUpdater.BackgroundDownloadContext downloadContext
    ) {
        endBackGroundTaskWithNotif(
            msg,
            latestVersionName,
            current,
            error,
            plannedDirectUpdate,
            "download_fail",
            "downloadFailed",
            true,
            true,
            downloadContext
        );
    }

    private void endBackGroundTaskWithNotif(
        String msg,
        String latestVersionName,
        BundleInfo current,
        Boolean error,
        Boolean plannedDirectUpdate,
        String failureAction,
        String failureEvent,
        boolean shouldSendStats,
        CapgoUpdater.BackgroundDownloadContext downloadContext
    ) {
        endBackGroundTaskWithNotif(
            msg,
            latestVersionName,
            current,
            error,
            plannedDirectUpdate,
            failureAction,
            failureEvent,
            shouldSendStats,
            true,
            downloadContext
        );
    }

    private void endBackGroundTaskWithNotif(
        String msg,
        String latestVersionName,
        BundleInfo current,
        Boolean error,
        Boolean plannedDirectUpdate,
        String failureAction,
        String failureEvent,
        boolean shouldSendStats,
        boolean shouldNotifyNoNeedUpdate,
        CapgoUpdater.BackgroundDownloadContext downloadContext
    ) {
        synchronized (this) {
            if (!this.ownsBackgroundDownload(downloadContext)) {
                return;
            }
            this.consumeOnLaunchDirectUpdateAttempt(Boolean.TRUE.equals(plannedDirectUpdate));
            this.clearBackgroundDownloadState();
        }
        if (error) {
            logger.info(
                "endBackGroundTaskWithNotif error: " +
                    error +
                    " current: " +
                    current.getVersionName() +
                    "latestVersionName: " +
                    latestVersionName
            );
            if (shouldSendStats) {
                this.implementation.sendStats(failureAction, current.getVersionName());
            }
            final JSObject ret = new JSObject();
            ret.put("version", latestVersionName);
            if (!this.notifyBackgroundDownloadListeners(failureEvent, ret, downloadContext)) {
                return;
            }
        }
        if (shouldNotifyNoNeedUpdate) {
            final JSObject ret = new JSObject();
            ret.put("bundle", InternalUtils.mapToJSObject(current.toJSONMap()));
            if (!this.notifyBackgroundDownloadListeners("noNeedUpdate", ret, downloadContext)) {
                return;
            }
        }
        this.sendReadyToJs(current, msg, plannedDirectUpdate, downloadContext);
        logger.info("endBackGroundTaskWithNotif " + msg);
    }

    private synchronized boolean notifyBackgroundDownloadListeners(
        final String event,
        final JSObject data,
        final CapgoUpdater.BackgroundDownloadContext downloadContext
    ) {
        if (!this.ownsBackgroundDownload(downloadContext)) {
            return false;
        }
        // Admit delivery before another thread can replace this check's ownership. noNeedUpdate is retained like
        // updateAvailable/appReady: the check can finish before the JS listener attaches.
        this.notifyListeners(event, data, "noNeedUpdate".equals(event));
        return true;
    }

    private synchronized boolean queueBackgroundUpdateResponse(
        final String bundleId,
        final boolean plannedDirectUpdate,
        final CapgoUpdater.BackgroundDownloadContext downloadContext
    ) {
        if (!this.ownsBackgroundDownload(downloadContext)) {
            return false;
        }
        this.consumeOnLaunchDirectUpdateAttempt(plannedDirectUpdate);
        this.clearBackgroundDownloadState();
        this.acceptBackgroundUpdate(downloadContext);
        this.implementation.setNextBundle(bundleId);
        // A current response still completes readiness if the bundle is no longer queueable.
        return true;
    }

    /** Returns false when the current response must defer for its deadline or an active install. */
    private boolean tryInstallBackgroundUpdateResponse(
        final BundleInfo bundle,
        final CapgoUpdater.BackgroundDownloadContext downloadContext
    ) {
        boolean installAdmitted = false;
        boolean installed = false;
        try {
            final CapgoUpdater.ResetState previousState;
            final String previousBundleName;
            final Long stagedSequence;
            synchronized (this) {
                if (!this.ownsBackgroundDownload(downloadContext)) {
                    return true;
                }
                if (!this.claimDirectUpdateInstall(downloadContext.timeoutGeneration, bundle)) {
                    return false;
                }
                installAdmitted = true;
                this.acceptBackgroundUpdate(downloadContext);
                previousState = this.implementation.captureResetState();
                previousBundleName = this.implementation.getCurrentBundle().getVersionName();
                this.consumeOnLaunchDirectUpdateAttempt(true);
                this.clearBackgroundDownloadState();
                stagedSequence = this.stageBundleForReloadCapturingSequence(
                    () -> {
                        if (bundle.isBuiltin()) {
                            this.implementation.prepareBuiltinTransition();
                            return true;
                        }
                        return this.implementation.set(bundle);
                    },
                    previousState,
                    false,
                    bundle.isBuiltin()
                );
            }
            // Reload can wait for the bridge; it must not hold the ownership monitor.
            installed = stagedSequence != null && this.reloadAutomaticBundle(bundle, previousState, stagedSequence);
            if (installed) {
                if (bundle.isBuiltin()) {
                    this.implementation.finalizeBuiltinUpdate(previousBundleName);
                } else {
                    this.implementation.clearNextBundleIfMatches(bundle.getId());
                    this.notifyBundleSetAfterReload(bundle);
                }
            } else if (stagedSequence != null && this.reloadSupersededByPageReplacement.get()) {
                // A newer reload or page replaced this one and owns its readiness: not an install failure.
                // (Set by this install's own _reload; its recovery reload does not change it.) The task still
                // ends with a ready completion, without failure stats or events, so the splash is hidden once
                // the newer page is ready.
                logger.info("Cached update superseded by a newer reload: " + bundle.getVersionName());
                this.endBackGroundTaskWithNotif(
                    "Update superseded by a newer reload",
                    bundle.getVersionName(),
                    // Read when appReady is emitted: the bundle of the page whose readiness ended the wait.
                    null,
                    false,
                    true,
                    "download_fail",
                    "downloadFailed",
                    false,
                    false,
                    downloadContext
                );
                return true;
            }
            this.endBackGroundTaskWithNotif(
                installed ? (bundle.isBuiltin() ? "Updated to builtin version" : "Update installed") : "Update install failed",
                bundle.getVersionName(),
                bundle.isBuiltin() ? this.implementation.getCurrentBundle() : bundle,
                !installed,
                true,
                downloadContext
            );
            return true;
        } finally {
            if (installAdmitted) {
                this.releaseAutomaticInstall();
                this.installNextIfInBackground(installed ? null : bundle.getId());
            }
        }
    }

    private boolean reloadAutomaticBundle(final BundleInfo bundle, final CapgoUpdater.ResetState previousState) {
        return this.reloadAutomaticBundleInternal(bundle, previousState, null);
    }

    private boolean reloadAutomaticBundle(final BundleInfo bundle, final CapgoUpdater.ResetState previousState, final long stagedSequence) {
        return this.reloadAutomaticBundleInternal(bundle, previousState, Long.valueOf(stagedSequence));
    }

    private boolean reloadAutomaticBundleInternal(
        final BundleInfo bundle,
        final CapgoUpdater.ResetState previousState,
        final Long stagedSequence
    ) {
        boolean reloaded = false;
        try {
            reloaded = stagedSequence != null ? this.reloadForUntrackedStage(stagedSequence.longValue()) : this._reload();
            return reloaded;
        } finally {
            if (reloaded) {
                if (stagedSequence != null) {
                    this.clearPendingUntrackedRollback(stagedSequence.longValue());
                }
            } else if (this.reloadSupersededByPageReplacement.get()) {
                if (stagedSequence != null) {
                    this.finishSupersededUntrackedStage(stagedSequence.longValue());
                }
            } else if (
                CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(
                    CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get(),
                    this.implementation.getCurrentBundle(),
                    false,
                    bundle,
                    this.isPreviewSessionStateActive()
                )
            ) {
                if (stagedSequence != null) {
                    this.restoreUntrackedStagingFailure(stagedSequence.longValue(), () ->
                        this.implementation.restoreResetStatePreservingNextBundle(previousState)
                    );
                } else {
                    this.implementation.restoreResetStatePreservingNextBundle(previousState);
                    this.restoreLiveBundleStateAfterFailedReload();
                }
            } else if (stagedSequence != null) {
                this.delegateUntrackedStageToWatchdog(stagedSequence.longValue());
            }
        }
    }

    private void endFailedBackgroundDownload(
        final String latestVersionName,
        final boolean plannedDirectUpdate,
        final CapgoUpdater.BackgroundDownloadContext downloadContext
    ) {
        final BundleInfo current;
        synchronized (this) {
            if (!this.ownsBackgroundDownload(downloadContext)) {
                return;
            }
            current = this.implementation.getCurrentBundle();
            this.consumeOnLaunchDirectUpdateAttempt(plannedDirectUpdate);
            this.implementation.directUpdate = false;
            this.clearBackgroundDownloadState();
        }
        this.implementation.sendStats("download_fail", current.getVersionName());
        final JSObject failure = new JSObject();
        failure.put("version", latestVersionName);
        if (!this.notifyBackgroundDownloadListeners("downloadFailed", failure, downloadContext)) {
            return;
        }
        final JSObject noUpdate = new JSObject();
        noUpdate.put("bundle", InternalUtils.mapToJSObject(current.toJSONMap()));
        if (!this.notifyBackgroundDownloadListeners("noNeedUpdate", noUpdate, downloadContext)) {
            return;
        }
        this.sendReadyToJs(current, "Error downloading file", plannedDirectUpdate, downloadContext);
    }

    private synchronized boolean queueDeferredDirectUpdate(
        final BundleInfo latest,
        final Thread downloadTask,
        final CapgoUpdater.BackgroundDownloadContext downloadContext
    ) {
        if (!this.ownsBackgroundDownload(downloadContext)) {
            // A pending or failed check does not supersede accepted work. Preserve its result,
            // without changing that check's readiness, timer, direct-install plan, or newer queue.
            return (
                downloadContext != null &&
                this.backgroundUpdateContext == downloadContext &&
                this.implementation.setNextBundleIfEmpty(latest.getId())
            );
        }
        if (!this.clearDirectUpdateDownloadState(downloadTask, downloadContext)) {
            return false;
        }
        this.implementation.setNextBundle(latest.getId());
        return true;
    }

    private synchronized boolean clearDirectUpdateDownloadState(
        final Thread downloadTask,
        final CapgoUpdater.BackgroundDownloadContext downloadContext
    ) {
        if (!this.ownsBackgroundDownload(downloadContext) || this.backgroundDownloadTask != downloadTask) {
            // The newer cycle owns direct-update state and will emit appReady/hide its splash.
            logger.info("Preserving background download state owned by a newer update check");
            return false;
        }
        this.implementation.directUpdate = false;
        this.clearBackgroundDownloadState();
        return true;
    }

    private synchronized void clearBackgroundDownloadState() {
        this.backgroundDownloadTask = null;
        this.downloadStartTimeMs = 0;
    }

    private synchronized void clearBackgroundDownloadState(final CapgoUpdater.BackgroundDownloadContext downloadContext) {
        if (this.ownsBackgroundDownload(downloadContext)) {
            this.clearBackgroundDownloadState();
        }
    }

    private synchronized boolean isDownloadStuckOrTimedOut() {
        final Thread task = this.backgroundDownloadTask;
        final boolean hasActiveDownload = this.backgroundDownloadContext != null && this.downloadStartTimeMs > 0;
        if (!hasActiveDownload && (task == null || !task.isAlive())) {
            return false;
        }

        // Check if download has timed out
        if (this.downloadStartTimeMs > 0) {
            final long elapsed = System.currentTimeMillis() - this.downloadStartTimeMs;
            if (elapsed > DOWNLOAD_TIMEOUT_MS) {
                logger.warn(
                    "Download has been in progress for " +
                        elapsed +
                        " ms, exceeding timeout of " +
                        DOWNLOAD_TIMEOUT_MS +
                        " ms. Clearing stuck state."
                );
                this.clearBackgroundDownloadState();
                return false; // Now it's not stuck anymore, caller can proceed
            }
        }

        return true;
    }

    /**
     * The checksum a ZIP offer expects of the bundle, decrypted the way the download path does; null for a manifest
     * offer or when it cannot be resolved (then no same-version substitute is accepted on checksum grounds).
     */
    String offeredZipChecksum(final JSObject latest) {
        if (latest == null || latest.optJSONArray("manifest") != null) {
            return null;
        }
        final String checksum = latest.optString("checksum", "");
        if (checksum.isEmpty()) {
            return "";
        }
        final String sessionKey = latest.optString("sessionKey", "");
        if (!CryptoCipher.isValidSessionKey(sessionKey)) {
            return checksum;
        }
        try {
            return CryptoCipher.decryptChecksum(checksum, this.implementation.publicKey);
        } catch (final Exception e) {
            return "";
        }
    }

    /**
     * A same-version bundle substituted for a failed row is reused only when its stored checksum is the one the ZIP
     * offer expects; a manifest offer (null) leaves the decision to the manifest and session gates.
     */
    static boolean matchesOfferedChecksum(final BundleInfo candidate, final String offeredZipChecksum) {
        if (offeredZipChecksum == null) {
            return true;
        }
        final String stored = candidate.getChecksum();
        return !offeredZipChecksum.isEmpty() && stored != null && stored.equalsIgnoreCase(offeredZipChecksum);
    }

    /**
     * Session/checksum checks before reusing an on-device bundle (does not re-run transport gates).
     */
    private String autoUpdateReuseBlockedReason(final JSObject latest, final String latestVersionName) {
        final String sessionKey = latest.getString("sessionKey", "");
        if (!this.implementation.publicKey.isEmpty() && !CryptoCipher.isValidSessionKey(sessionKey)) {
            logger.error("Public key present but no valid session key provided");
            this.implementation.sendStats("session_key_required", latestVersionName);
            return "Session key required when public key is present";
        }
        final String checksum = latest.getString("checksum", "");
        if (latest.optJSONArray("manifest") == null && (checksum == null || checksum.isEmpty())) {
            logger.error("No checksum provided");
            this.implementation.sendStats("checksum_required", latestVersionName);
            return "Checksum required";
        }
        return null;
    }

    /**
     * Security gates of an auto-update download, checked before it starts. Returns the cycle status
     * when the download must not start (after sending its stat), or null.
     */
    private String autoUpdateDownloadBlockedReason(final JSObject latest, final String latestVersionName) {
        final String reuseBlockedReason = this.autoUpdateReuseBlockedReason(latest, latestVersionName);
        if (reuseBlockedReason != null) {
            return reuseBlockedReason;
        }
        try {
            this.implementation.runPreDownloadSecurityGates(
                latest.getString("url", ""),
                latestVersionName,
                latest.optJSONArray("manifest")
            );
        } catch (final IOException e) {
            return e.getMessage() == null ? "Download blocked" : e.getMessage();
        }
        return null;
    }

    private synchronized Thread backgroundDownload() {
        if (this.destroyed || this.shouldBlockAutoUpdateForPreviewSession()) {
            return null;
        }
        if (this.isDownloadStuckOrTimedOut()) {
            logger.info("Download already in progress, skipping duplicate download request");
            return this.backgroundDownloadTask;
        }
        final long timeoutGeneration = this.getSplashscreenTimeoutGeneration();
        final boolean plannedDirectUpdate = this.shouldUseDirectUpdate();
        final boolean initialDirectUpdateAllowed = this.isDirectUpdateCurrentlyAllowed(plannedDirectUpdate, timeoutGeneration);
        final CapgoUpdater.BackgroundDownloadContext downloadContext = new CapgoUpdater.BackgroundDownloadContext(
            timeoutGeneration,
            initialDirectUpdateAllowed,
            ++this.backgroundCheckSequence
        );
        this.backgroundDownloadContext = downloadContext;
        this.downloadStartTimeMs = System.currentTimeMillis();
        // Download identity survives reuse; readiness belongs to each individual check.
        this.backgroundReadyState = new BackgroundReadyState(this.backgroundReadyState.waitPhase);
        final String messageUpdate = initialDirectUpdateAllowed
            ? "Update will occur now."
            : this.shouldAutoSetNextBundle()
              ? "Update will occur next time app moves to background."
              : "Update will be downloaded and made available.";
        Thread newTask = startNewThread(() -> {
            if (CapacitorUpdaterPlugin.this.shouldBlockAutoUpdateForPreviewSession()) {
                CapacitorUpdaterPlugin.this.clearBackgroundDownloadState(downloadContext);
                return;
            }
            logger.info("Check for update via: " + CapacitorUpdaterPlugin.this.updateUrl);
            try {
                CapacitorUpdaterPlugin.this.implementation.getLatest(CapacitorUpdaterPlugin.this.updateUrl, null, (res) -> {
                    if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                        return;
                    }
                    if (CapacitorUpdaterPlugin.this.shouldBlockAutoUpdateForPreviewSession()) {
                        CapacitorUpdaterPlugin.this.clearBackgroundDownloadState(downloadContext);
                        return;
                    }
                    JSObject jsRes = InternalUtils.mapToJSObject(res);
                    final BundleInfo currentBeforeCleanup = CapacitorUpdaterPlugin.this.implementation.getCurrentBundle();
                    if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                        return;
                    }

                    // Handle network errors and other failures first
                    if (jsRes.has("error") || jsRes.has("kind")) {
                        String error = jsRes.has("error") ? jsRes.getString("error") : "";
                        String errorMessage = jsRes.has("message") ? jsRes.getString("message") : "server did not provide a message";
                        int statusCode = jsRes.has("statusCode") ? jsRes.optInt("statusCode", 0) : 0;
                        String kind = CapacitorUpdaterPlugin.this.getUpdateResponseKind(jsRes.has("kind") ? jsRes.getString("kind") : null);
                        String latestVersion = jsRes.has("version") ? jsRes.getString("version") : currentBeforeCleanup.getVersionName();
                        CapacitorUpdaterPlugin.this.notifyUpdateCheckResult(
                            kind,
                            error,
                            errorMessage,
                            statusCode,
                            latestVersion,
                            currentBeforeCleanup
                        );
                        if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                            return;
                        }
                        CapacitorUpdaterPlugin.this.notifyBreakingEventsIfNeeded(
                            jsRes,
                            jsRes.has("version") ? jsRes.getString("version") : ""
                        );

                        if ("up_to_date".equals(kind)) {
                            logger.info("No new version available");
                        } else if ("blocked".equals(kind)) {
                            logger.info("Update check blocked with error: " + error);
                        } else {
                            logger.error(
                                "getLatest failed with error: " + error + ", message: " + errorMessage + ", statusCode: " + statusCode
                            );
                        }

                        boolean isFailure = "failed".equals(kind);
                        if (isFailure) {
                            // The check itself failed (offline, timeout, unreadable response, 429 block):
                            // nothing was downloaded, so report it apart from download_fail.
                            CapacitorUpdaterPlugin.this.implementation.sendStats(
                                UPDATE_CHECK_ERROR_ACTION,
                                currentBeforeCleanup.getVersionName(),
                                "",
                                updateCheckErrorMetadata(error, statusCode)
                            );
                        }
                        CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                            errorMessage,
                            latestVersion,
                            currentBeforeCleanup,
                            isFailure,
                            plannedDirectUpdate,
                            "download_fail",
                            "downloadFailed",
                            false,
                            downloadContext
                        );
                        return;
                    }
                    try {
                        // File mutations wait here. getLatest already ran in parallel with cleanup.
                        waitForCleanupIfNeeded();
                        if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                            return;
                        }
                        final BundleInfo current = CapacitorUpdaterPlugin.this.implementation.getCurrentBundle();
                        final String latestVersionName = jsRes.getString("version");

                        if ("builtin".equals(latestVersionName)) {
                            logger.info("Latest version is builtin");
                            if (
                                plannedDirectUpdate &&
                                CapacitorUpdaterPlugin.this.delayUpdateUtils
                                    .parseDelayConditions(prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]"))
                                    .isEmpty() &&
                                CapacitorUpdaterPlugin.this.tryInstallBackgroundUpdateResponse(
                                    CapacitorUpdaterPlugin.this.implementation.getBundleInfo(BundleInfo.ID_BUILTIN),
                                    downloadContext
                                )
                            ) {
                                return;
                            }
                            if (CapacitorUpdaterPlugin.this.shouldAutoSetNextBundle()) {
                                if (plannedDirectUpdate) {
                                    logger.info("Direct installation is unavailable. Update will be applied later.");
                                }
                                logger.info("Setting next bundle to builtin");
                                if (
                                    !CapacitorUpdaterPlugin.this.queueBackgroundUpdateResponse(
                                        BundleInfo.ID_BUILTIN,
                                        plannedDirectUpdate,
                                        downloadContext
                                    )
                                ) {
                                    return;
                                }
                                CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                    "Next update will be to builtin version",
                                    latestVersionName,
                                    current,
                                    false,
                                    plannedDirectUpdate,
                                    downloadContext
                                );
                                CapacitorUpdaterPlugin.this.installNextIfInBackground();
                            } else {
                                logger.info("autoUpdate is set to onlyDownload, builtin version will not be set as next bundle");
                                final boolean builtinUpdateAvailable = !current.isBuiltin();
                                if (builtinUpdateAvailable) {
                                    final JSObject ret = new JSObject();
                                    final BundleInfo builtinBundle = CapacitorUpdaterPlugin.this.implementation.getBundleInfo(
                                        BundleInfo.ID_BUILTIN
                                    );
                                    ret.put("bundle", InternalUtils.mapToJSObject(builtinBundle.toJSONMap()));
                                    if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                                        return;
                                    }
                                    // Retained as on iOS: in onlyDownload mode the app applies this bundle itself, so a late listener must see it.
                                    CapacitorUpdaterPlugin.this.notifyListeners("updateAvailable", ret, true);
                                }
                                CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                    "Latest version is builtin, autoUpdate onlyDownload",
                                    latestVersionName,
                                    current,
                                    false,
                                    plannedDirectUpdate,
                                    "download_fail",
                                    "downloadFailed",
                                    true,
                                    !builtinUpdateAvailable,
                                    downloadContext
                                );
                            }
                            return;
                        }

                        if (!jsRes.has("url") || !CapacitorUpdaterPlugin.this.isValidURL(jsRes.getString("url"))) {
                            CapacitorUpdaterPlugin.this.notifyBreakingEventsIfNeeded(jsRes, latestVersionName);
                            logger.error("Error no url or wrong format");
                            CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                "Error no url or wrong format",
                                current.getVersionName(),
                                current,
                                true,
                                plannedDirectUpdate,
                                downloadContext
                            );
                            return;
                        }

                        if (
                            latestVersionName != null && !latestVersionName.isEmpty() && !current.getVersionName().equals(latestVersionName)
                        ) {
                            // builtinMinimum also covers an already-downloaded bundle reused without a new download.
                            try {
                                CapacitorUpdaterPlugin.this.implementation.requireVersionNotBelowBuiltin(latestVersionName);
                            } catch (final IOException e) {
                                CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                    e.getMessage() == null ? "Download blocked" : e.getMessage(),
                                    latestVersionName,
                                    current,
                                    true,
                                    plannedDirectUpdate,
                                    downloadContext
                                );
                                return;
                            }
                            // Reuse the observer and original deadline of work already admitted through the download gates.
                            if (CapacitorUpdaterPlugin.this.implementation.reuseBackgroundDownload(latestVersionName, downloadContext)) {
                                logger.info("Reusing automatic download for version: " + latestVersionName);
                                return;
                            }
                            BundleInfo latest = CapacitorUpdaterPlugin.this.implementation.getBundleInfoByName(latestVersionName);
                            if (latest == null) {
                                latest = CapacitorUpdaterPlugin.this.implementation.findRegistryBundleByVersionName(latestVersionName);
                            } else if (latest.isDeleted() || latest.isDeleting()) {
                                final BundleInfo liveSameVersion =
                                    CapacitorUpdaterPlugin.this.implementation.findRegistryBundleByVersionName(latestVersionName);
                                if (liveSameVersion != null && !liveSameVersion.isDeleted() && !liveSameVersion.isDeleting()) {
                                    latest = liveSameVersion;
                                }
                            }
                            boolean retryDownloadSlot = false;
                            boolean substitutedCandidate = false;
                            final String offeredZipChecksum = CapacitorUpdaterPlugin.this.offeredZipChecksum(jsRes);
                            if (latest != null) {
                                if (latest.isDeleted() || latest.isDeleting() || latest.isErrorStatus()) {
                                    final BundleInfo preferredBeforeRetry = CapacitorUpdaterPlugin.this.preferredAutoUpdateBundle(
                                        latest,
                                        latestVersionName
                                    );
                                    if (
                                        preferredBeforeRetry != null &&
                                        (preferredBeforeRetry.getId() == null ||
                                            preferredBeforeRetry.getId().equals(latest.getId()) ||
                                            CapacitorUpdaterPlugin.matchesOfferedChecksum(preferredBeforeRetry, offeredZipChecksum))
                                    ) {
                                        substitutedCandidate =
                                            preferredBeforeRetry.getId() != null && !preferredBeforeRetry.getId().equals(latest.getId());
                                        latest = preferredBeforeRetry;
                                    }
                                }
                                if (
                                    latest != null &&
                                    (!latest.isDownloaded() ||
                                        latest.isErrorStatus() ||
                                        latest.isDeleted() ||
                                        latest.isDeleting() ||
                                        BundleStatus.DOWNLOADING == latest.getStatus() ||
                                        !CapacitorUpdaterPlugin.this.implementation.isBundleOnDisk(latest.getId()))
                                ) {
                                    // The disk lookup returns the first matching directory: prefer an installable same-version
                                    // bundle over a failed one so it goes through the reuse gates instead of a charged retry.
                                    final String failedId = latest.getId();
                                    // Examine every installable same-version bundle: the first one whose checksum
                                    // matches the offer is reused, a non-matching one does not end the search.
                                    final BundleInfo reusable = CapacitorUpdaterPlugin.this.implementation.findReusableBundleByVersionName(
                                        latestVersionName,
                                        (candidate) ->
                                            candidate.getId() != null &&
                                            !candidate.getId().equals(failedId) &&
                                            CapacitorUpdaterPlugin.matchesOfferedChecksum(candidate, offeredZipChecksum)
                                    );
                                    if (
                                        reusable != null &&
                                        reusable.getId() != null &&
                                        !reusable.getId().equals(latest.getId()) &&
                                        CapacitorUpdaterPlugin.matchesOfferedChecksum(reusable, offeredZipChecksum)
                                    ) {
                                        latest = reusable;
                                        substitutedCandidate = true;
                                    }
                                }
                                if (
                                    latest != null &&
                                    latest.isErrorStatus() &&
                                    !CapacitorUpdaterPlugin.this.shouldRetryIncompleteDownload(latest, latestVersionName, current)
                                ) {
                                    logger.error("Latest bundle is in error state after incomplete retries. Aborting update.");
                                    // No transfer starts here, so no new download_fail is reported.
                                    CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                        "Latest version is in error state. Aborting update.",
                                        latestVersionName,
                                        current,
                                        true,
                                        plannedDirectUpdate,
                                        "download_fail",
                                        "downloadFailed",
                                        false,
                                        downloadContext
                                    );
                                    return;
                                }
                                final JSObject ret = new JSObject();
                                ret.put("bundle", InternalUtils.mapToJSObject(latest.toJSONMap()));
                                final String latestSessionKey = jsRes.has("sessionKey") ? jsRes.getString("sessionKey") : "";
                                final boolean reusableOnDisk =
                                    latest.isDownloaded() &&
                                    !latest.isErrorStatus() &&
                                    BundleStatus.DOWNLOADING != latest.getStatus() &&
                                    CapacitorUpdaterPlugin.this.implementation.isBundleOnDisk(latest.getId());
                                if (reusableOnDisk && substitutedCandidate) {
                                    // A queued bundle substituted for a failed row must pass the session/checksum gates
                                    // before reuse; previously the failed row aborted this check.
                                    final String reuseBlockedReason = CapacitorUpdaterPlugin.this.autoUpdateReuseBlockedReason(
                                        jsRes,
                                        latestVersionName
                                    );
                                    if (reuseBlockedReason != null) {
                                        CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                            reuseBlockedReason,
                                            latestVersionName,
                                            current,
                                            true,
                                            plannedDirectUpdate,
                                            downloadContext
                                        );
                                        return;
                                    }
                                }
                                if (
                                    latest.isDownloaded() &&
                                    !latest.isErrorStatus() &&
                                    BundleStatus.DOWNLOADING != latest.getStatus() &&
                                    CapacitorUpdaterPlugin.this.implementation.isBundleOnDisk(latest.getId()) &&
                                    (CapacitorUpdaterPlugin.this.implementation.publicKey.isEmpty() ||
                                        CryptoCipher.isValidSessionKey(latestSessionKey))
                                ) {
                                    logger.info("Latest bundle already exists and download is NOT required. " + messageUpdate);
                                    final boolean directUpdateAllowedNow = CapacitorUpdaterPlugin.this.isDirectUpdateCurrentlyAllowed(
                                        plannedDirectUpdate,
                                        timeoutGeneration
                                    );
                                    if (directUpdateAllowedNow) {
                                        String delayUpdatePreferences = prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]");
                                        ArrayList<DelayCondition> delayConditionList = delayUpdateUtils.parseDelayConditions(
                                            delayUpdatePreferences
                                        );
                                        if (!delayConditionList.isEmpty()) {
                                            logger.info("Update delayed until delay conditions met");
                                            if (
                                                CapacitorUpdaterPlugin.this.shouldAutoSetNextBundle() &&
                                                CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)
                                            ) {
                                                CapacitorUpdaterPlugin.this.queueBackgroundUpdateResponse(
                                                    latest.getId(),
                                                    plannedDirectUpdate,
                                                    downloadContext
                                                );
                                            }
                                            CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                                "Update delayed until delay conditions met",
                                                latestVersionName,
                                                latest,
                                                false,
                                                plannedDirectUpdate,
                                                downloadContext
                                            );
                                            return;
                                        }
                                        if (CapacitorUpdaterPlugin.this.tryInstallBackgroundUpdateResponse(latest, downloadContext)) {
                                            return;
                                        }
                                    }
                                    if (CapacitorUpdaterPlugin.this.shouldAutoSetNextBundle()) {
                                        if (plannedDirectUpdate) {
                                            logger.info("Direct installation is unavailable. Update will install on next background.");
                                        }
                                        if (
                                            !CapacitorUpdaterPlugin.this.queueBackgroundUpdateResponse(
                                                latest.getId(),
                                                plannedDirectUpdate,
                                                downloadContext
                                            )
                                        ) {
                                            return;
                                        }
                                        if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                                            return;
                                        }
                                        CapacitorUpdaterPlugin.this.notifyListeners("updateAvailable", ret, false);
                                        CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                            "update downloaded, will install next background",
                                            latestVersionName,
                                            latest,
                                            false,
                                            plannedDirectUpdate,
                                            downloadContext
                                        );
                                        CapacitorUpdaterPlugin.this.installNextIfInBackground();
                                    } else {
                                        logger.info("autoUpdate is set to onlyDownload, downloaded update will not be set as next bundle");
                                        if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                                            return;
                                        }
                                        // Retained as on iOS: in onlyDownload mode the app applies this bundle itself, so a late listener must see it.
                                        CapacitorUpdaterPlugin.this.notifyListeners("updateAvailable", ret, true);
                                        CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                            "update downloaded, autoUpdate onlyDownload",
                                            latestVersionName,
                                            current,
                                            false,
                                            plannedDirectUpdate,
                                            "download_fail",
                                            "downloadFailed",
                                            true,
                                            false,
                                            downloadContext
                                        );
                                    }
                                    return;
                                }
                                if (latest.isDeleted()) {
                                    logger.info("Latest bundle already exists and will be deleted, download will overwrite it.");
                                    if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                                        return;
                                    }
                                    // An interrupted tombstone can be the only record linking this version to a failed
                                    // download: persist the retry before removing it. A plain retired tombstone has no
                                    // retry history, so the next transfer stays an uncharged first download.
                                    if (
                                        CapacitorUpdaterPlugin.this.implementation.isInterruptedDownloadBundle(latest.getId()) ||
                                        CapacitorUpdaterPlugin.this.implementation.incompleteDownloadRetryCount(latestVersionName) > 0 ||
                                        CapacitorUpdaterPlugin.this.implementation.isIntegrityBlockedVersion(latestVersionName)
                                    ) {
                                        CapacitorUpdaterPlugin.this.implementation.reserveIncompleteDownloadRetry(latestVersionName);
                                        retryDownloadSlot = true;
                                    }
                                    try {
                                        final boolean deleted = CapacitorUpdaterPlugin.this.implementation.deleteDeletedBundle(
                                            latest.getId()
                                        );
                                        if (deleted) {
                                            logger.info("Failed bundle deleted: " + latest.getVersionName());
                                        }
                                    } catch (final IOException e) {
                                        logger.error("Failed to delete failed bundle: " + latest.getVersionName() + " " + e.getMessage());
                                    }
                                    if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                                        return;
                                    }
                                }
                                if (
                                    latest != null &&
                                    (!latest.isDownloaded() ||
                                        !CapacitorUpdaterPlugin.this.implementation.isBundleOnDisk(latest.getId()) ||
                                        BundleStatus.DOWNLOADING == latest.getStatus() ||
                                        latest.isErrorStatus() ||
                                        latest.isDeleted() ||
                                        latest.isDeleting()) &&
                                    CapacitorUpdaterPlugin.this.shouldRetryIncompleteDownload(latest, latestVersionName, current)
                                ) {
                                    logger.info(
                                        "Latest bundle already exists in incomplete state (" +
                                            latest.getStatus() +
                                            ") and will be deleted, download will overwrite it."
                                    );
                                    // Every replacement of a stored record for this version consumes a retry slot.
                                    retryDownloadSlot = true;
                                    synchronized (CapacitorUpdaterPlugin.this) {
                                        if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                                            return;
                                        }
                                        // Compare and clear under nextBundleLock so a concurrent next(B) is preserved.
                                        if (latest.getId() != null) {
                                            CapacitorUpdaterPlugin.this.implementation.clearNextBundleIfMatches(latest.getId());
                                        }
                                    }
                                    if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                                        return;
                                    }
                                    // Persist the retry before deleting the record that proves it, so process death
                                    // between the delete and the download start cannot hand out a free retry.
                                    CapacitorUpdaterPlugin.this.implementation.reserveIncompleteDownloadRetry(latestVersionName);
                                    boolean incompleteDeleted = false;
                                    try {
                                        incompleteDeleted = Boolean.TRUE.equals(
                                            CapacitorUpdaterPlugin.this.implementation.delete(latest.getId(), true)
                                        );
                                        if (incompleteDeleted) {
                                            logger.info("Incomplete bundle deleted: " + latest.toString());
                                        } else {
                                            logger.error("Failed to delete incomplete bundle: " + latest.toString());
                                        }
                                    } catch (final IOException e) {
                                        logger.error(
                                            "Failed to delete incomplete bundle: " + latest.getVersionName() + " " + e.getMessage()
                                        );
                                    }
                                    if (
                                        !incompleteDeleted &&
                                        !CapacitorUpdaterPlugin.this.implementation.hasStoredBundleInfoForRetry(latest.getId())
                                    ) {
                                        // Already removed in this check (e.g. a DELETED tombstone cleaned just above).
                                        incompleteDeleted = true;
                                    }
                                    if (!incompleteDeleted) {
                                        // A pending deletion resumes with a version-wide cancel and would kill the
                                        // replacement. End this cycle; the reservation keeps the retry charged.
                                        CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                            "Incomplete bundle deletion is still pending. Retrying later.",
                                            latestVersionName,
                                            current,
                                            true,
                                            plannedDirectUpdate,
                                            "download_fail",
                                            "downloadFailed",
                                            false,
                                            downloadContext
                                        );
                                        return;
                                    }
                                    if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                                        return;
                                    }
                                    latest = CapacitorUpdaterPlugin.this.implementation.getBundleInfoByName(latestVersionName);
                                    if (latest == null) {
                                        latest = CapacitorUpdaterPlugin.this.implementation.findRegistryBundleByVersionName(
                                            latestVersionName
                                        );
                                    }
                                }
                            }
                            // The store refuses these downloads without a callback, so end the cycle here
                            // (appReady, splash hide) like iOS does.
                            final String downloadBlockedReason = CapacitorUpdaterPlugin.this.autoUpdateDownloadBlockedReason(
                                jsRes,
                                latestVersionName
                            );
                            if (downloadBlockedReason != null) {
                                CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                    downloadBlockedReason,
                                    latestVersionName,
                                    current,
                                    true,
                                    plannedDirectUpdate,
                                    downloadContext
                                );
                                return;
                            }
                            if (
                                CapacitorUpdaterPlugin.this.implementation.incompleteDownloadRetryCount(latestVersionName) >=
                                CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES
                            ) {
                                logger.error("Latest bundle exceeded incomplete download retries. Aborting update.");
                                // No transfer starts here, so no new download_fail is reported.
                                CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                    "Latest version is in error state. Aborting update.",
                                    latestVersionName,
                                    current,
                                    true,
                                    plannedDirectUpdate,
                                    "download_fail",
                                    "downloadFailed",
                                    false,
                                    downloadContext
                                );
                                return;
                            }
                            final boolean retryingInFlightDownload =
                                latest != null &&
                                BundleStatus.DOWNLOADING == latest.getStatus() &&
                                CapacitorUpdaterPlugin.this.isVersionDownloadInProgress(latest.getVersionName());
                            synchronized (CapacitorUpdaterPlugin.this) {
                                if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                                    return;
                                }
                                CapacitorUpdaterPlugin.this.consumeOnLaunchDirectUpdateAttempt(plannedDirectUpdate);
                                final boolean directUpdateStillAllowed = CapacitorUpdaterPlugin.this.isDirectUpdateCurrentlyAllowed(
                                    initialDirectUpdateAllowed,
                                    timeoutGeneration
                                );
                                CapacitorUpdaterPlugin.this.implementation.directUpdate = retryingInFlightDownload
                                    ? Boolean.TRUE.equals(CapacitorUpdaterPlugin.this.implementation.directUpdate) ||
                                      directUpdateStillAllowed
                                    : directUpdateStillAllowed;
                            }
                            // Any download after an earlier failed attempt of this version is a charged retry,
                            // whether or not a stored row was left behind.
                            if (
                                CapacitorUpdaterPlugin.this.implementation.incompleteDownloadRetryCount(latestVersionName) > 0 ||
                                CapacitorUpdaterPlugin.this.implementation.isIntegrityBlockedVersion(latestVersionName)
                            ) {
                                retryDownloadSlot = true;
                            }
                            final boolean consumeRetrySlotOnStart = retryDownloadSlot;
                            startNewThread(() -> {
                                boolean retryCharged = false;
                                try {
                                    if (!CapacitorUpdaterPlugin.this.ownsBackgroundDownload(downloadContext)) {
                                        return;
                                    }
                                    if (CapacitorUpdaterPlugin.this.shouldBlockAutoUpdateForPreviewSession()) {
                                        CapacitorUpdaterPlugin.this.clearBackgroundDownloadState(downloadContext);
                                        return;
                                    }
                                    logger.info(
                                        "New bundle: " +
                                            latestVersionName +
                                            " found. Current is: " +
                                            current.getVersionName() +
                                            ". " +
                                            messageUpdate
                                    );

                                    final String url = jsRes.getString("url");
                                    final String sessionKey = jsRes.has("sessionKey") ? jsRes.getString("sessionKey") : "";
                                    final String checksum = jsRes.has("checksum") ? jsRes.getString("checksum") : "";

                                    final JSONArray manifest = jsRes.has("manifest") ? jsRes.getJSONArray("manifest") : null;
                                    if (
                                        manifest == null &&
                                        (consumeRetrySlotOnStart ||
                                            CapacitorUpdaterPlugin.this.implementation.hasIncompleteDownloadRetryReservation(
                                                latestVersionName
                                            )) &&
                                        !CapacitorUpdaterPlugin.this.implementation.hasDiskSpaceForZipDownload()
                                    ) {
                                        // The ZIP worker would refuse before any request: do not spend a retry slot on it.
                                        logger.error("Insufficient disk space for retry download of " + latestVersionName);
                                        CapacitorUpdaterPlugin.this.implementation.sendStats("insufficient_disk_space", latestVersionName);
                                        CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                            "Insufficient disk space. Retrying later.",
                                            latestVersionName,
                                            current,
                                            true,
                                            plannedDirectUpdate,
                                            "download_fail",
                                            "downloadFailed",
                                            false,
                                            downloadContext
                                        );
                                        return;
                                    }
                                    final int retryCharge = CapacitorUpdaterPlugin.this.implementation.chargeIncompleteDownloadRetry(
                                        latestVersionName,
                                        consumeRetrySlotOnStart
                                    );
                                    if (retryCharge == CapgoUpdater.RETRY_REFUSED) {
                                        logger.error("Latest bundle exceeded incomplete download retries. Aborting update.");
                                        CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                            "Latest version is in error state. Aborting update.",
                                            latestVersionName,
                                            current,
                                            true,
                                            plannedDirectUpdate,
                                            "download_fail",
                                            "downloadFailed",
                                            false,
                                            downloadContext
                                        );
                                        return;
                                    }
                                    retryCharged = retryCharge == CapgoUpdater.RETRY_CHARGED;
                                    final CapgoUpdater.BackgroundDownloadResult result =
                                        CapacitorUpdaterPlugin.this.implementation.downloadBackground(
                                            url,
                                            latestVersionName,
                                            sessionKey,
                                            checksum,
                                            manifest,
                                            CapacitorUpdaterPlugin.this.shouldAutoSetNextBundle(),
                                            downloadContext
                                        );
                                    CapacitorUpdaterPlugin.this.implementation.settleIncompleteDownloadRetry(
                                        latestVersionName,
                                        retryCharged,
                                        result.status == CapgoUpdater.BackgroundDownloadResult.Status.STARTED,
                                        result.status == CapgoUpdater.BackgroundDownloadResult.Status.REUSED
                                    );
                                    retryCharged = false;
                                    if (result.status == CapgoUpdater.BackgroundDownloadResult.Status.NOT_STARTED) {
                                        CapacitorUpdaterPlugin.this.endFailedBackgroundDownload(
                                            latestVersionName,
                                            plannedDirectUpdate,
                                            downloadContext
                                        );
                                    }
                                } catch (final Exception e) {
                                    logger.error("error downloading file " + e.getMessage());
                                    CapacitorUpdaterPlugin.this.implementation.settleIncompleteDownloadRetry(
                                        latestVersionName,
                                        retryCharged,
                                        false,
                                        false
                                    );
                                    CapacitorUpdaterPlugin.this.endFailedBackgroundDownload(
                                        latestVersionName,
                                        plannedDirectUpdate,
                                        downloadContext
                                    );
                                }
                            });
                        } else {
                            logger.info("No need to update, " + current.getId() + " is the latest bundle.");
                            CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                                "No need to update",
                                latestVersionName,
                                current,
                                false,
                                plannedDirectUpdate,
                                downloadContext
                            );
                        }
                    } catch (final Exception e) {
                        logger.error("error in update check " + e.getMessage());
                        CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                            "Error in update check",
                            currentBeforeCleanup.getVersionName(),
                            currentBeforeCleanup,
                            true,
                            plannedDirectUpdate,
                            downloadContext
                        );
                    }
                });
            } catch (final Exception e) {
                logger.error("getLatest call failed: " + e.getMessage());
                final BundleInfo current = CapacitorUpdaterPlugin.this.implementation.getCurrentBundle();
                CapacitorUpdaterPlugin.this.endBackGroundTaskWithNotif(
                    "Network connection failed",
                    current.getVersionName(),
                    current,
                    true,
                    plannedDirectUpdate,
                    downloadContext
                );
            }
        });
        if (this.backgroundDownloadContext == downloadContext && this.downloadStartTimeMs > 0) {
            this.backgroundDownloadTask = newTask;
        }
        return newTask;
    }

    /**
     * A download that finished while the app is in the background (for example after an
     * update-check push) would otherwise wait for the next foreground/background cycle, so the
     * user would open the old version once more. Install it now, like a background transition.
     */
    void installNextIfInBackground() {
        this.installNextIfInBackground(null);
    }

    private void installNextIfInBackground(final String excludedBundleId) {
        if (!this.appInBackground) {
            return;
        }
        logger.info("Next bundle downloaded while in background, installing it now");
        this.installNext(excludedBundleId);
    }

    private BundleInfo claimNextBundleInstall(final String excludedBundleId) {
        synchronized (this.automaticInstallLock) {
            if (this.automaticInstallInProgress || this.watchdogRollbackInProgress || this.shouldBlockAutoUpdateForPreviewSession()) {
                return null;
            }
            final String delayUpdatePreferences = this.prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]");
            final ArrayList<DelayCondition> delayConditions = this.delayUpdateUtils.parseDelayConditions(delayUpdatePreferences);
            if (!delayConditions.isEmpty()) {
                logger.info("Update delayed until delay conditions met");
                return null;
            }
            final BundleInfo current = this.implementation.getCurrentBundle();
            final BundleInfo next = this.implementation.getNextBundle();
            if (next == null || next.isErrorStatus() || next.getId().equals(current.getId()) || next.getId().equals(excludedBundleId)) {
                return null;
            }
            if (
                next.isBuiltin() &&
                !this.implementation.admitBuiltinInstall(() -> {
                    final BundleInfo queued = this.implementation.getNextBundle();
                    return queued != null && queued.isBuiltin();
                })
            ) {
                return null;
            }
            this.automaticInstallInProgress = true;
            this.automaticInstallPageGeneration = -1;
            return next;
        }
    }

    private void releaseAutomaticInstall() {
        synchronized (this.automaticInstallLock) {
            this.automaticInstallInProgress = false;
            this.automaticInstallPageGeneration = -1;
        }
    }

    private void installNext() {
        this.installNext(null);
    }

    private void installNext(final String excludedBundleId) {
        try {
            final BundleInfo next = this.claimNextBundleInstall(excludedBundleId);
            if (next == null) {
                return;
            }
            boolean dispatched = false;
            try {
                logger.debug("Next bundle is: " + next.getVersionName());
                startNewThread(() -> {
                    boolean installed = false;
                    boolean deferredForForeground = false;
                    try {
                        if (!this.appInBackground) {
                            deferredForForeground = true;
                            logger.info("App returned to foreground before deferred install, keeping bundle queued");
                            return;
                        }
                        final CapgoUpdater.ResetState previousState;
                        final String previousBundleName;
                        final Long stagedSequence;
                        synchronized (this) {
                            previousState = this.implementation.captureResetState();
                            previousBundleName = this.implementation.getCurrentBundle().getVersionName();
                            stagedSequence = this.stageBundleForReloadCapturingSequence(
                                () -> this.implementation.setQueuedBundle(next),
                                previousState,
                                false,
                                next.isBuiltin()
                            );
                        }
                        if (stagedSequence != null && this.reloadAutomaticBundle(next, previousState, stagedSequence)) {
                            if (next.isBuiltin()) {
                                this.implementation.finalizeBuiltinUpdate(previousBundleName);
                            }
                            logger.info("Updated to bundle: " + next.getVersionName());
                            this.notifyBundleSetAfterReload(next);
                            this.implementation.clearNextBundleIfMatches(next.getId());
                            installed = true;
                        } else {
                            logger.error("Update to bundle: " + next.getVersionName() + " Failed!");
                        }
                    } catch (final Exception e) {
                        logger.error("Error during installNext " + e);
                    } finally {
                        this.releaseAutomaticInstall();
                        // A download or background transition may have arrived while admission was held.
                        this.installNextIfInBackground(installed || deferredForForeground ? null : next.getId());
                    }
                });
                dispatched = true;
            } finally {
                if (!dispatched) {
                    this.releaseAutomaticInstall();
                    this.installNextIfInBackground(next.getId());
                }
            }
        } catch (final Exception e) {
            logger.error("Error during installNext " + e);
        }
    }

    private void checkRevert(final BundleInfo current) {
        this.checkRevert(current.getId(), this.readyGeneration);
    }

    private void checkRevert(final String expectedBundleId, final int expectedGeneration) {
        final BundleInfo current;
        synchronized (this) {
            if (this.appInBackground) {
                logger.info("App is in background, notifyAppReady check deferred to the next foreground");
                return;
            }
            current = this.implementation.getCurrentBundle();
            if (current == null || !current.getId().equals(expectedBundleId) || this.readyGeneration != expectedGeneration) {
                logger.info("Skipping notifyAppReady check for a bundle or page that is no longer current");
                return;
            }
            final ReadyPageState livePage;
            synchronized (this.readyGuardLock) {
                livePage = this.liveReadyPage;
            }
            if (livePage != null && !livePage.bundlePath.equals(this.implementation.getCurrentBundlePath())) {
                // The current bundle was selected but its page never loaded (its reload failed or is
                // still waiting behind an earlier load): it never ran, so it cannot have failed to
                // report ready. Its own reload's watchdog checks it once its page loads.
                logger.info("Skipping notifyAppReady check for a bundle whose page has not loaded");
                return;
            }
            if (current.isBuiltin() || current.getStatus() == BundleStatus.SUCCESS || this.isPreviewSessionStateActive()) {
                return;
            }
            synchronized (this.automaticInstallLock) {
                if (
                    this.watchdogRollbackInProgress ||
                    (this.automaticInstallInProgress && this.automaticInstallPageGeneration != expectedGeneration)
                ) {
                    // An admitted replacement has not dispatched its page yet. Its own watchdog
                    // will check readiness; the previous page must not reset that installation.
                    return;
                }
                this.watchdogRollbackInProgress = true;
            }
            // Reject readiness from the failed page throughout rollback staging and dispatch.
            this.armReadyGuard();
        }
        try {
            logger.error("notifyAppReady was not called, roll back current bundle: " + current.getId());
            logger.info("Did you forget to call 'notifyAppReady()' in your Capacitor App code?");
            final JSObject ret = new JSObject();
            ret.put("bundle", InternalUtils.mapToJSObject(current.toJSONMap()));
            this.persistLastFailedBundle(current);
            this.notifyListeners("updateFailed", ret, false);
            this.reportAppLaunchTimeout(current);
            this.implementation.sendStats("update_fail", current.getVersionName());
            this.implementation.setError(current);
            this.performReset(true, false, true);
            if (CapacitorUpdaterPlugin.this.autoDeleteFailed && !current.isBuiltin()) {
                final String failedId = current.getId();
                final BundleInfo latest = this.implementation.getBundleInfo(failedId);
                final boolean stillCurrent = failedId.equals(this.implementation.getCurrentBundle().getId());
                // performReset waits for notifyAppReady. Resetting onto this same bundle writes
                // SUCCESS before we get here, so the pre-reset snapshot must not become DELETING.
                if (latest == null || BundleStatus.ERROR != latest.getStatus() || stillCurrent) {
                    logger.info("Skip deleting bundle " + failedId + " after reset");
                } else {
                    final String failedVersion = latest.getVersionName();
                    logger.info("Deleting failing bundle: " + failedVersion);
                    // Mark before async work so kill/OOM still resumes via drainPendingDeletes.
                    CapacitorUpdaterPlugin.this.implementation.saveBundleInfo(failedId, latest.setStatus(BundleStatus.DELETING));
                    startNewThread(() -> {
                        try {
                            final Boolean res = CapacitorUpdaterPlugin.this.implementation.delete(failedId, false, false);
                            if (Boolean.TRUE.equals(res)) {
                                logger.info("Failed bundle deleted: " + failedVersion);
                            }
                        } catch (final IOException e) {
                            logger.error("Failed to delete failed bundle: " + failedVersion + " " + e.getMessage());
                        }
                    });
                }
            }
        } finally {
            synchronized (this.automaticInstallLock) {
                this.watchdogRollbackInProgress = false;
            }
            this.installNextIfInBackground();
        }
    }

    private void runDeferredAppReadyCheck(final String expectedBundleId, final int expectedGeneration) {
        // A frozen page gets a fresh deadline on foreground.
        if (this.appInBackground) {
            logger.info("App is in background, notifyAppReady check deferred to the next foreground");
            return;
        }
        this.checkRevert(expectedBundleId, expectedGeneration);
    }

    private class DeferredNotifyAppReadyCheck implements Runnable {

        private final long waitTimeMs;
        private final String bundleId;
        private final int generation;

        DeferredNotifyAppReadyCheck(final long waitTimeMs) {
            this(
                waitTimeMs,
                CapacitorUpdaterPlugin.this.implementation.getCurrentBundle() == null
                    ? null
                    : CapacitorUpdaterPlugin.this.implementation.getCurrentBundle().getId(),
                CapacitorUpdaterPlugin.this.readyGeneration
            );
        }

        DeferredNotifyAppReadyCheck(final long waitTimeMs, final String bundleId, final int generation) {
            this.waitTimeMs = waitTimeMs;
            this.bundleId = bundleId;
            this.generation = generation;
        }

        @Override
        public void run() {
            final Thread currentThread = Thread.currentThread();
            try {
                logger.info("Wait for " + this.waitTimeMs + "ms, then check for notifyAppReady");
                Thread.sleep(this.waitTimeMs);
                CapacitorUpdaterPlugin.this.runDeferredAppReadyCheck(this.bundleId, this.generation);
                CapacitorUpdaterPlugin.this.clearAppReadyCheckIfCurrent(currentThread);
            } catch (final InterruptedException e) {
                CapacitorUpdaterPlugin.this.clearAppReadyCheckIfCurrent(currentThread);
                logger.info(DeferredNotifyAppReadyCheck.class.getName() + " was interrupted.");
            }
        }
    }

    public void appMovedToForeground() {
        this.appInBackground = false;
        synchronized (this.splashscreenTimeoutLock) {
            if (!this.launchSplashAttemptActive) {
                this.autoSplashscreenTimedOut = false;
            }
        }
        // Ensure activity reference is up-to-date before proceeding
        // This is critical for callbacks that may be invoked during background operations
        try {
            Activity currentActivity = this.getActivity();
            if (currentActivity != null) {
                CapacitorUpdaterPlugin.this.implementation.activity = currentActivity;
            } else {
                logger.warn("appMovedToForeground: Activity is null, operations may be limited");
            }
        } catch (Exception e) {
            logger.error("appMovedToForeground: Failed to update activity reference: " + e.getMessage());
        }
        this.syncShakeMenuLifecycle();

        final BundleInfo current = CapacitorUpdaterPlugin.this.implementation.getCurrentBundle();
        CapacitorUpdaterPlugin.this.implementation.resetStatsBackoff();
        CapacitorUpdaterPlugin.this.implementation.sendStats("app_moved_to_foreground", current.getVersionName());
        this.delayUpdateUtils.checkCancelDelay(DelayUpdateUtils.CancelDelaySource.FOREGROUND);
        this.delayUpdateUtils.unsetBackgroundTimestamp();

        if (CapacitorUpdaterPlugin.this._isAutoUpdateEnabled()) {
            this.scheduleLaunchSplashscreenTimeoutIfNeeded();
            if (!this.isDownloadStuckOrTimedOut()) {
                this.backgroundDownload();
            } else {
                // The running cycle sends appReady when it ends.
                logger.info("Download already in progress, skipping duplicate download request");
            }
        } else {
            final CapConfig config = this.resolveCapConfig();
            final String serverUrl = config != null ? config.getServerUrl() : null;
            if (serverUrl != null && !serverUrl.isEmpty()) {
                CapacitorUpdaterPlugin.this.implementation.sendStats("blocked_by_server_url", current.getVersionName());
            }
            logger.info("Auto update is disabled");
            this.sendReadyToJs(current, "disabled");
        }
        this.checkAppReady();
    }

    public void appMovedToBackground() {
        this.appInBackground = true;
        this.pauseShakeMenu();
        // Pause any foreground splash timer while backgrounded, preserving an active launch attempt deadline
        // when a download or direct install is already in flight across a brief background transition.
        synchronized (this.splashscreenTimeoutLock) {
            final boolean attemptInFlight =
                this.launchSplashAttemptActive &&
                (this.downloadStartTimeMs > 0 || this.automaticInstallInProgress || this.launchSplashInstallStarted);
            if (attemptInFlight) {
                this.pauseSplashscreenTimeoutLocked();
            } else {
                this.cancelSplashscreenTimeout();
                this.autoSplashscreenTimedOut = false;
            }
        }

        // Ensure activity reference is up-to-date before proceeding
        try {
            Activity currentActivity = this.getActivity();
            if (currentActivity != null) {
                CapacitorUpdaterPlugin.this.implementation.activity = currentActivity;
            } else {
                logger.warn("appMovedToBackground: Activity is null, operations may be limited");
            }
        } catch (Exception e) {
            logger.error("appMovedToBackground: Failed to update activity reference: " + e.getMessage());
        }

        final BundleInfo current = CapacitorUpdaterPlugin.this.implementation.getCurrentBundle();

        // Show splashscreen FIRST, before any other background work to ensure launcher shows it
        if (this.autoSplashscreen) {
            boolean canShowSplashscreen = true;

            if (!this._isAutoUpdateEnabled()) {
                logger.warn(
                    "autoSplashscreen is enabled but autoUpdate is disabled. Splashscreen will not be shown. Enable autoUpdate or disable autoSplashscreen."
                );
                canShowSplashscreen = false;
            }

            if (!this.isDirectUpdateEligibleForLaunchSplashTimeout()) {
                if ("false".equals(this.directUpdateMode)) {
                    logger.warn(
                        "autoSplashscreen is enabled but autoUpdate is not configured for immediate updates. Set autoUpdate to 'always' or disable autoSplashscreen."
                    );
                } else if ("atInstall".equals(this.directUpdateMode) || "onLaunch".equals(this.directUpdateMode)) {
                    logger.info(
                        "autoSplashscreen is enabled but autoUpdate is set to \"" +
                            this.autoUpdateMode +
                            "\". This is normal. Skipping autoSplashscreen logic."
                    );
                }
                canShowSplashscreen = false;
            }

            if (canShowSplashscreen) {
                logger.info("Showing splashscreen for launcher/task switcher");
                this.showSplashscreen();
            }
        }

        // Do other background work after splashscreen is shown
        CapacitorUpdaterPlugin.this.implementation.sendStats("app_moved_to_background", current.getVersionName());
        CapacitorUpdaterPlugin.this.implementation.persistPendingStats();
        logger.info("Checking for pending update");

        try {
            // We need to set "backgrounded time"
            this.delayUpdateUtils.setBackgroundTimestamp(System.currentTimeMillis());
            this.delayUpdateUtils.checkCancelDelay(DelayUpdateUtils.CancelDelaySource.BACKGROUND);
            this.installNext();
        } catch (final Exception e) {
            logger.error("Error during onActivityStopped " + e.getMessage());
        }
    }

    /**
     * Check if the current activity is the main activity.
     * Used for activity-based foreground/background detection on Android < 14.
     * On Android 14+, topActivity returns null due to security restrictions, so we use
     * ProcessLifecycleOwner instead.
     */
    private boolean isMainActivity() {
        try {
            Context mContext = this.getContext();
            android.app.ActivityManager activityManager = (android.app.ActivityManager) mContext.getSystemService(Context.ACTIVITY_SERVICE);
            java.util.List<android.app.ActivityManager.AppTask> runningTasks = activityManager.getAppTasks();
            if (runningTasks.isEmpty()) {
                return false;
            }
            android.app.ActivityManager.RecentTaskInfo runningTask = runningTasks.get(0).getTaskInfo();
            String className = java.util.Objects.requireNonNull(runningTask.baseIntent.getComponent()).getClassName();
            if (runningTask.topActivity == null) {
                return false;
            }
            String runningActivity = runningTask.topActivity.getClassName();
            return className.equals(runningActivity);
        } catch (NullPointerException e) {
            return false;
        }
    }

    @Override
    protected void handleOnNewIntent(Intent intent) {
        super.handleOnNewIntent(intent);
        if (
            intent == null ||
            !Intent.ACTION_VIEW.equals(intent.getAction()) ||
            intent.getData() == null ||
            !Boolean.TRUE.equals(this.previewSessionEnabled) ||
            !isPreviewDeepLink(intent.getData()) ||
            Boolean.TRUE.equals(this.isLeavingPreviewForIncomingLink)
        ) {
            return;
        }

        this.isLeavingPreviewForIncomingLink = true;
        this.showPreviewTransitionLoader("incoming-preview-deeplink");
        if (getActivity() != null) {
            getActivity().setIntent(intent);
        }
        logger.info("Preview deeplink received while preview session is active; restoring fallback before routing");
        startNewThread(() -> {
            try {
                final boolean didLeave = this.leavePreviewSessionForIncomingPreviewLink();
                if (!didLeave) {
                    logger.error("Could not leave preview session before routing incoming preview deeplink");
                    this.isLeavingPreviewForIncomingLink = false;
                    this.hidePreviewTransitionLoader("incoming-preview-deeplink-failed");
                }
            } catch (final Exception e) {
                logger.error("Failed to leave preview session before routing incoming preview deeplink: " + e.getMessage());
                this.isLeavingPreviewForIncomingLink = false;
                this.hidePreviewTransitionLoader("incoming-preview-deeplink-failed");
            }
        });
    }

    @Override
    public void handleOnStart() {
        try {
            final Activity currentActivity = getActivity();
            logger.info("handleOnStart: onActivityStarted " + (currentActivity != null ? currentActivity.getClass().getName() : "null"));

            // On Android < 14, use activity lifecycle for foreground detection
            // On Android 14+, ProcessLifecycleOwner handles this via AppLifecycleObserver
            if (!this.isProcessLifecycleObserverActive()) {
                if (isPreviousMainActivity || Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    logger.info("handleOnStart: appMovedToForeground");
                    this.appMovedToForeground();
                }
                isPreviousMainActivity = true;
            }

            this.syncShakeMenuLifecycle();
        } catch (Exception e) {
            logger.error("Failed to run handleOnStart: " + e.getMessage());
        }
    }

    @Override
    public void handleOnStop() {
        try {
            logger.info("handleOnStop: onActivityStopped");

            // On Android < 14, use activity lifecycle for background detection
            // On Android 14+, ProcessLifecycleOwner handles this via AppLifecycleObserver
            if (!this.isProcessLifecycleObserverActive()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    logger.info("handleOnStop: appMovedToBackground");
                    this.appMovedToBackground();
                } else {
                    isPreviousMainActivity = isMainActivity();
                    if (isPreviousMainActivity) {
                        logger.info("handleOnStop: appMovedToBackground (Android <14 path)");
                        this.appMovedToBackground();
                    }
                }
            }
        } catch (Exception e) {
            logger.error("Failed to run handleOnStop: " + e.getMessage());
        }
    }

    @Override
    public void handleOnResume() {
        this.activityPaused = false;
        try {
            if (backgroundTask != null && taskRunning) {
                backgroundTask.interrupt();
            }
            if (this.implementation != null) {
                this.implementation.activity = getActivity();
            }
            this.syncShakeMenuLifecycle();
        } catch (Exception e) {
            logger.error("Failed to run handleOnResume: " + e.getMessage());
        }
    }

    @Override
    public void handleOnPause() {
        this.activityPaused = true;
        this.pauseShakeMenu();
        try {
            if (this.implementation != null) {
                this.implementation.activity = getActivity();
            }
        } catch (Exception e) {
            logger.error("Failed to run handleOnPause: " + e.getMessage());
        }
    }

    @PluginMethod
    public void setShakeMenu(final PluginCall call) {
        final Boolean enabled = call.getBoolean("enabled");
        if (enabled == null) {
            logger.error("setShakeMenu called without enabled parameter");
            call.reject("setShakeMenu called without enabled parameter");
            return;
        }
        if (!ShakeMenuFactory.isSupported()) {
            logger.warn(SHAKE_MENU_EXCLUDED);
            call.resolve();
            return;
        }

        this.shakeMenuEnabled = enabled;
        logger.info("Shake menu " + (enabled ? "enabled" : "disabled") + " with " + this.shakeMenuGesture + " gesture");
        this.syncShakeMenuLifecycle();

        call.resolve();
    }

    @PluginMethod
    public void isShakeMenuEnabled(final PluginCall call) {
        try {
            final JSObject ret = new JSObject();
            final boolean supported = ShakeMenuFactory.isSupported();
            if (!supported) {
                logger.warn(SHAKE_MENU_EXCLUDED);
            }
            ret.put("enabled", supported && this.shakeMenuEnabled);
            ret.put("gesture", this.shakeMenuGesture);
            call.resolve(ret);
        } catch (final Exception e) {
            logger.error("Could not get shake menu status " + e.getMessage());
            call.reject("Could not get shake menu status", e);
        }
    }

    @PluginMethod
    public void setShakeChannelSelector(final PluginCall call) {
        final Boolean enabled = call.getBoolean("enabled");
        if (enabled == null) {
            logger.error("setShakeChannelSelector called without enabled parameter");
            call.reject("setShakeChannelSelector called without enabled parameter");
            return;
        }
        if (!ShakeMenuFactory.isSupported()) {
            logger.warn(SHAKE_MENU_EXCLUDED);
            call.resolve();
            return;
        }

        this.shakeChannelSelectorEnabled = enabled;
        logger.info("Shake channel selector " + (enabled ? "enabled" : "disabled"));
        this.syncShakeMenuLifecycle();
        call.resolve();
    }

    @PluginMethod
    public void isShakeChannelSelectorEnabled(final PluginCall call) {
        try {
            final JSObject ret = new JSObject();
            ret.put("enabled", this.shakeChannelSelectorEnabled);
            call.resolve(ret);
        } catch (final Exception e) {
            logger.error("Could not get shake channel selector status " + e.getMessage());
            call.reject("Could not get shake channel selector status", e);
        }
    }

    @PluginMethod
    public void getAppId(final PluginCall call) {
        try {
            final JSObject ret = new JSObject();
            ret.put("appId", this.implementation.appId);
            call.resolve(ret);
        } catch (final Exception e) {
            logger.error("Could not get appId " + e.getMessage());
            call.reject("Could not get appId", e);
        }
    }

    @PluginMethod
    public void setAppId(final PluginCall call) {
        if (!this.getConfig().getBoolean("allowModifyAppId", false)) {
            logger.error("setAppId not allowed set allowModifyAppId in your config to true to allow it");
            call.reject("setAppId not allowed");
            return;
        }
        final String appId = trimmedOrNull(call.getString("appId"));
        if (appId == null || appId.isEmpty()) {
            logger.error("setAppId called without appId");
            call.reject("setAppId called without appId");
            return;
        }
        this.setActiveAppId(appId);
        call.resolve();
    }

    // ============================================================================
    // Play Store In-App Update Methods
    // ============================================================================

    // AppUpdateAvailability enum values matching TypeScript definitions
    private static final int UPDATE_AVAILABILITY_UNKNOWN = 0;
    private static final int UPDATE_AVAILABILITY_NOT_AVAILABLE = 1;
    private static final int UPDATE_AVAILABILITY_AVAILABLE = 2;
    private static final int UPDATE_AVAILABILITY_IN_PROGRESS = 3;

    // AppUpdateResultCode enum values matching TypeScript definitions
    private static final int RESULT_OK = 0;
    private static final int RESULT_CANCELED = 1;
    private static final int RESULT_FAILED = 2;
    private static final int RESULT_NOT_AVAILABLE = 3;
    private static final int RESULT_NOT_ALLOWED = 4;
    private static final int RESULT_INFO_MISSING = 5;

    private AppUpdateManager getAppUpdateManager() {
        if (appUpdateManager == null) {
            final Context context = getContext();
            if (context == null) {
                throw new IllegalStateException("Context not available");
            }
            appUpdateManager = AppUpdateManagerFactory.create(context);
        }
        return appUpdateManager;
    }

    private void unregisterFlexibleInstallListener(final AppUpdateManager manager) {
        final InstallStateUpdatedListener listenerToUnregister;
        final AppUpdateManager targetManager;
        synchronized (this.appUpdateFlowLock) {
            targetManager = manager != null ? manager : this.appUpdateManager;
            listenerToUnregister = this.installStateUpdatedListener;
            if (listenerToUnregister != null && targetManager != null) {
                this.installStateUpdatedListener = null;
            }
        }
        if (listenerToUnregister != null && targetManager != null) {
            try {
                targetManager.unregisterListener(listenerToUnregister);
            } catch (final Exception e) {
                if (logger != null) {
                    logger.error("Failed to unregister install state listener: " + e.getMessage());
                }
            }
        }
    }

    private int mapUpdateAvailability(int playStoreAvailability) {
        switch (playStoreAvailability) {
            case UpdateAvailability.UPDATE_AVAILABLE:
                return UPDATE_AVAILABILITY_AVAILABLE;
            case UpdateAvailability.UPDATE_NOT_AVAILABLE:
                return UPDATE_AVAILABILITY_NOT_AVAILABLE;
            case UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS:
                return UPDATE_AVAILABILITY_IN_PROGRESS;
            default:
                return UPDATE_AVAILABILITY_UNKNOWN;
        }
    }

    @PluginMethod
    public void getAppUpdateInfo(final PluginCall call) {
        logger.info("Getting Play Store update info");

        try {
            AppUpdateManager manager = getAppUpdateManager();
            Task<AppUpdateInfo> appUpdateInfoTask = manager.getAppUpdateInfo();

            appUpdateInfoTask
                .addOnSuccessListener((appUpdateInfo) -> {
                    cachedAppUpdateInfo = appUpdateInfo;

                    JSObject result = new JSObject();
                    try {
                        if (getContext() != null) {
                            PackageInfo pInfo = getCurrentPackageInfo();
                            result.put("currentVersionName", pInfo.versionName);
                            result.put("currentVersionCode", getVersionCode(pInfo));
                        } else {
                            result.put("currentVersionName", "0.0.0");
                            result.put("currentVersionCode", "0");
                        }
                    } catch (PackageManager.NameNotFoundException | RuntimeException e) {
                        result.put("currentVersionName", "0.0.0");
                        result.put("currentVersionCode", "0");
                    }

                    result.put("updateAvailability", mapUpdateAvailability(appUpdateInfo.updateAvailability()));

                    if (appUpdateInfo.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE) {
                        result.put("availableVersionCode", String.valueOf(appUpdateInfo.availableVersionCode()));
                        // Play Store doesn't provide version name, only version code
                        result.put("availableVersionName", String.valueOf(appUpdateInfo.availableVersionCode()));
                        result.put("updatePriority", appUpdateInfo.updatePriority());
                        result.put("immediateUpdateAllowed", appUpdateInfo.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE));
                        result.put("flexibleUpdateAllowed", appUpdateInfo.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE));

                        Integer stalenessDays = appUpdateInfo.clientVersionStalenessDays();
                        if (stalenessDays != null) {
                            result.put("clientVersionStalenessDays", stalenessDays);
                        }
                    } else {
                        result.put("immediateUpdateAllowed", false);
                        result.put("flexibleUpdateAllowed", false);
                    }

                    result.put("installStatus", appUpdateInfo.installStatus());

                    call.resolve(result);
                    if (
                        appUpdateInfo.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                        CapacitorUpdaterPlugin.this.nativeUpdatePrompt != null
                    ) {
                        CapacitorUpdaterPlugin.this.nativeUpdatePrompt.maybeShowForStoreUpdateAvailable();
                    }
                })
                .addOnFailureListener((e) -> {
                    logger.error("Failed to get app update info: " + e.getMessage());
                    call.reject("Failed to get app update info: " + e.getMessage());
                });
        } catch (Exception e) {
            logger.error("Error getting app update info: " + e.getMessage());
            call.reject("Error getting app update info: " + e.getMessage());
        }
    }

    @PluginMethod
    public void openAppStore(final PluginCall call) {
        final Context context = getContext();
        if (context == null) {
            call.reject("Context not available");
            return;
        }
        String packageName = trimmedOrNull(call.getString("packageName"));
        if (packageName == null || packageName.isEmpty()) {
            packageName = context.getPackageName();
        }
        final String encodedPackageName = Uri.encode(packageName);

        try {
            // Try to open Play Store app first
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + encodedPackageName));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            call.resolve();
        } catch (Exception e) {
            // Fall back to browser
            try {
                Intent intent = new Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=" + encodedPackageName)
                );
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
                call.resolve();
            } catch (Exception ex) {
                logger.error("Failed to open Play Store: " + ex.getMessage());
                call.reject("Failed to open Play Store: " + ex.getMessage());
            }
        }
    }

    @PluginMethod
    public void performImmediateUpdate(final PluginCall call) {
        final AppUpdateInfo updateInfo = cachedAppUpdateInfo;
        if (updateInfo == null) {
            logger.error("No update info available. Call getAppUpdateInfo first.");
            JSObject result = new JSObject();
            result.put("code", RESULT_INFO_MISSING);
            call.resolve(result);
            return;
        }

        if (updateInfo.updateAvailability() != UpdateAvailability.UPDATE_AVAILABLE) {
            logger.info("No update available");
            JSObject result = new JSObject();
            result.put("code", RESULT_NOT_AVAILABLE);
            call.resolve(result);
            return;
        }

        if (!updateInfo.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE)) {
            logger.info("Immediate update not allowed");
            JSObject result = new JSObject();
            result.put("code", RESULT_NOT_ALLOWED);
            call.resolve(result);
            return;
        }

        boolean callRegistered = false;
        try {
            Activity activity = getActivity();
            if (activity == null) {
                call.reject("Activity not available");
                return;
            }

            synchronized (this.appUpdateFlowLock) {
                if (this.destroyed) {
                    call.reject("Activity destroyed");
                    return;
                }
                if (this.pendingAppUpdateCall != null) {
                    call.reject("An app update flow is already in progress");
                    return;
                }
                call.setKeepAlive(true);
                this.pendingAppUpdateCall = call;
                callRegistered = true;
            }

            AppUpdateManager manager = getAppUpdateManager();
            final boolean started = manager.startUpdateFlowForResult(
                updateInfo,
                activity,
                AppUpdateOptions.newBuilder(AppUpdateType.IMMEDIATE).build(),
                APP_UPDATE_REQUEST_CODE
            );
            boolean destroyedWhileStarting = false;
            boolean stillOwned = false;
            synchronized (this.appUpdateFlowLock) {
                stillOwned = this.pendingAppUpdateCall == call;
                destroyedWhileStarting = this.destroyed;
                if (stillOwned && (destroyedWhileStarting || !started)) {
                    this.pendingAppUpdateCall = null;
                }
            }
            if (destroyedWhileStarting) {
                if (stillOwned) {
                    call.setKeepAlive(false);
                    call.reject("Activity destroyed while app update flow was in progress");
                }
                return;
            }
            if (!started && stillOwned) {
                call.setKeepAlive(false);
                JSObject result = new JSObject();
                result.put("code", RESULT_FAILED);
                call.resolve(result);
            }
        } catch (Exception e) {
            final boolean stillOwned;
            synchronized (this.appUpdateFlowLock) {
                stillOwned = callRegistered && this.pendingAppUpdateCall == call;
                if (stillOwned) {
                    this.pendingAppUpdateCall = null;
                }
            }
            if (!callRegistered || stillOwned) {
                call.setKeepAlive(false);
                logger.error("Failed to start immediate update: " + e.getMessage());
                JSObject result = new JSObject();
                result.put("code", RESULT_FAILED);
                call.resolve(result);
            }
        }
    }

    @PluginMethod
    public void startFlexibleUpdate(final PluginCall call) {
        final AppUpdateInfo updateInfo = cachedAppUpdateInfo;
        if (updateInfo == null) {
            logger.error("No update info available. Call getAppUpdateInfo first.");
            JSObject result = new JSObject();
            result.put("code", RESULT_INFO_MISSING);
            call.resolve(result);
            return;
        }

        if (updateInfo.updateAvailability() != UpdateAvailability.UPDATE_AVAILABLE) {
            logger.info("No update available");
            JSObject result = new JSObject();
            result.put("code", RESULT_NOT_AVAILABLE);
            call.resolve(result);
            return;
        }

        if (!updateInfo.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)) {
            logger.info("Flexible update not allowed");
            JSObject result = new JSObject();
            result.put("code", RESULT_NOT_ALLOWED);
            call.resolve(result);
            return;
        }

        boolean callRegistered = false;
        AppUpdateManager manager = null;
        try {
            Activity activity = getActivity();
            if (activity == null) {
                call.reject("Activity not available");
                return;
            }

            synchronized (this.appUpdateFlowLock) {
                if (this.destroyed) {
                    call.reject("Activity destroyed");
                    return;
                }
                if (this.pendingAppUpdateCall != null) {
                    call.reject("An app update flow is already in progress");
                    return;
                }
                call.setKeepAlive(true);
                this.pendingAppUpdateCall = call;
                callRegistered = true;
            }

            // Do not detach an existing accepted download's listener until Play accepts the new flow.
            manager = getAppUpdateManager();
            final boolean started = manager.startUpdateFlowForResult(
                updateInfo,
                activity,
                AppUpdateOptions.newBuilder(AppUpdateType.FLEXIBLE).build(),
                APP_UPDATE_REQUEST_CODE
            );

            final boolean destroyedWhileStarting;
            final boolean stillOwned;
            InstallStateUpdatedListener previousListener = null;
            InstallStateUpdatedListener newListener = null;
            synchronized (this.appUpdateFlowLock) {
                destroyedWhileStarting = this.destroyed;
                stillOwned = this.pendingAppUpdateCall == call;
                if (destroyedWhileStarting) {
                    if (stillOwned) {
                        this.pendingAppUpdateCall = null;
                    }
                    previousListener = this.installStateUpdatedListener;
                    this.installStateUpdatedListener = null;
                } else if (!started) {
                    if (stillOwned) {
                        this.pendingAppUpdateCall = null;
                    }
                } else {
                    previousListener = this.installStateUpdatedListener;
                    newListener = (state) -> {
                        JSObject eventData = new JSObject();
                        eventData.put("installStatus", state.installStatus());

                        if (state.installStatus() == InstallStatus.DOWNLOADING) {
                            eventData.put("bytesDownloaded", state.bytesDownloaded());
                            eventData.put("totalBytesToDownload", state.totalBytesToDownload());
                        }

                        notifyListeners("onFlexibleUpdateStateChange", eventData, false);
                    };
                    manager.registerListener(newListener);
                    this.installStateUpdatedListener = newListener;
                }
            }
            if (previousListener != null) {
                try {
                    manager.unregisterListener(previousListener);
                } catch (final Exception e) {
                    if (logger != null) {
                        logger.error("Failed to unregister previous install state listener: " + e.getMessage());
                    }
                }
            }
            if (destroyedWhileStarting) {
                if (stillOwned) {
                    call.setKeepAlive(false);
                    call.reject("Activity destroyed while app update flow was in progress");
                }
                return;
            }
            if (!started && stillOwned) {
                call.setKeepAlive(false);
                JSObject result = new JSObject();
                result.put("code", RESULT_FAILED);
                call.resolve(result);
            }
        } catch (Exception e) {
            final boolean stillOwned;
            synchronized (this.appUpdateFlowLock) {
                stillOwned = callRegistered && this.pendingAppUpdateCall == call;
                if (stillOwned) {
                    this.pendingAppUpdateCall = null;
                }
            }
            if (!callRegistered || stillOwned) {
                call.setKeepAlive(false);
                logger.error("Failed to start flexible update: " + e.getMessage());
                JSObject result = new JSObject();
                result.put("code", RESULT_FAILED);
                call.resolve(result);
            }
        }
    }

    @PluginMethod
    public void completeFlexibleUpdate(final PluginCall call) {
        try {
            AppUpdateManager manager = getAppUpdateManager();
            manager
                .completeUpdate()
                .addOnSuccessListener((aVoid) -> {
                    // The app will restart, so this may not be called
                    call.resolve();
                })
                .addOnFailureListener((e) -> {
                    logger.error("Failed to complete flexible update: " + e.getMessage());
                    call.reject("Failed to complete flexible update: " + e.getMessage());
                });
        } catch (Exception e) {
            logger.error("Error completing flexible update: " + e.getMessage());
            call.reject("Error completing flexible update: " + e.getMessage());
        }
    }

    @Override
    protected void handleOnActivityResult(int requestCode, int resultCode, Intent data) {
        super.handleOnActivityResult(requestCode, resultCode, data);

        if (requestCode == APP_UPDATE_REQUEST_CODE) {
            final PluginCall savedCall;
            synchronized (this.appUpdateFlowLock) {
                savedCall = this.pendingAppUpdateCall;
                this.pendingAppUpdateCall = null;
            }
            if (savedCall == null) {
                return;
            }

            JSObject result = new JSObject();
            if (resultCode == Activity.RESULT_OK) {
                result.put("code", RESULT_OK);
            } else if (resultCode == Activity.RESULT_CANCELED) {
                result.put("code", RESULT_CANCELED);
            } else {
                result.put("code", RESULT_FAILED);
            }
            savedCall.setKeepAlive(false);
            savedCall.resolve(result);
        }
    }

    @Override
    protected void handleOnDestroy() {
        handleOnDestroyInternal();
    }

    private void handleOnDestroyInternal() {
        final PluginCall savedCall;
        synchronized (INSTANCE_LOADED_LOCK) {
            this.destroyed = true;
            if (loadedPlugin.get() == this) registerLoadedPlugin(null);
        }
        synchronized (this.appUpdateFlowLock) {
            savedCall = this.pendingAppUpdateCall;
            this.pendingAppUpdateCall = null;
        }
        unregisterFlexibleInstallListener(this.appUpdateManager);

        try {
            final Activity currentActivity = getActivity();
            if (logger != null) {
                logger.info("onActivityDestroyed " + (currentActivity != null ? currentActivity.getClass().getName() : "null"));
            }
        } catch (Exception e) {
            if (logger != null) {
                logger.error("Failed to log activity destroy: " + e.getMessage());
            }
        }

        try {
            if (savedCall != null) {
                savedCall.setKeepAlive(false);
                savedCall.reject("Activity destroyed while app update flow was in progress");
            }
        } catch (Exception e) {
            if (logger != null) {
                logger.error("Failed to release pending app update call: " + e.getMessage());
            }
        }

        try {
            synchronized (this) {
                if (this.periodicCheckTimer != null) {
                    this.periodicCheckTimer.cancel();
                    this.periodicCheckTimer = null;
                }
            }
        } catch (Exception e) {
            if (logger != null) {
                logger.error("Failed to cancel periodic update timer: " + e.getMessage());
            }
        }

        try {
            this.cancelSplashscreenTimeout();
            this.cancelPreviewTransitionLoaderTimeout();
            this.mainHandler.removeCallbacksAndMessages(null);
        } catch (Exception e) {
            if (logger != null) {
                logger.error("Failed to clear main handler callbacks: " + e.getMessage());
            }
        }

        // Check for 'kill' delay condition on activity destroy
        // Note: onDestroy is not reliably called - also check on next app launch
        try {
            if (this.delayUpdateUtils != null) {
                this.delayUpdateUtils.checkCancelDelay(DelayUpdateUtils.CancelDelaySource.KILLED);
                this.delayUpdateUtils.setBackgroundTimestamp(0);
            }
        } catch (Exception e) {
            if (logger != null) {
                logger.error("Failed to run kill delay cleanup: " + e.getMessage());
            }
        }

        // Clean up shake menu
        this.stopShakeMenu();

        // Clean up app lifecycle observer
        if (appLifecycleObserver != null) {
            try {
                appLifecycleObserver.unregister();
                appLifecycleObserver = null;
                if (logger != null) {
                    logger.info("AppLifecycleObserver cleaned up");
                }
            } catch (Exception e) {
                if (logger != null) {
                    logger.error("Failed to clean up AppLifecycleObserver: " + e.getMessage());
                }
            }
        }

        try {
            final Object readyHandler = this.readyGenerationScriptHandler;
            this.readyGenerationScriptHandler = null;
            this.removeScriptHandler(readyHandler);
        } catch (Exception e) {
            if (logger != null) {
                logger.error("Failed to remove ready generation script handler: " + e.getMessage());
            }
        }

        try {
            final Object statsHandler = this.webViewStatsScriptHandler;
            this.webViewStatsScriptHandler = null;
            this.webViewStatsScriptWebView = null;
            this.webViewStatsScriptAllowedOrigins = null;
            this.removeScriptHandler(statsHandler);
        } catch (Exception e) {
            if (logger != null) {
                logger.error("Failed to remove WebView stats script handler: " + e.getMessage());
            }
        }

        try {
            if (pageTransitionListener != null && bridge != null) {
                bridge.removeWebViewListener(pageTransitionListener);
                pageTransitionListener = null;
                pageTransitionListenerInstalled = false;
            }
        } catch (Exception e) {
            if (logger != null) {
                logger.error("Failed to remove page transition listener: " + e.getMessage());
            }
        }

        try {
            if (webViewStatsListener != null && bridge != null) {
                bridge.removeWebViewListener(webViewStatsListener);
                webViewStatsListener = null;
            }
        } catch (Exception e) {
            if (logger != null) {
                logger.error("Failed to remove WebView stats listener: " + e.getMessage());
            }
        }

        try {
            if (webViewRenderProcessGoneListener != null && bridge != null) {
                bridge.removeWebViewListener(webViewRenderProcessGoneListener);
                webViewRenderProcessGoneListener = null;
            }
        } catch (Exception e) {
            if (logger != null) {
                logger.error("Failed to remove WebView render process gone listener: " + e.getMessage());
            }
        }

        try {
            if (logger != null) {
                logger.setBridge(null);
            }
        } catch (Exception ignored) {}

        if (this.implementation != null) {
            try {
                this.implementation.shutdown();
            } catch (Exception e) {
                if (logger != null) {
                    logger.error("Failed to shutdown implementation: " + e.getMessage());
                }
            }
            try {
                this.implementation.releaseStatsOwnership();
            } catch (Exception e) {
                if (logger != null) {
                    logger.error("Failed to release stats ownership: " + e.getMessage());
                }
            }
            this.implementation.activity = null;
        }
    }
}
