package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import android.app.ApplicationExitInfo;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;
import androidx.appcompat.app.AppCompatActivity;
import com.getcapacitor.Bridge;
import com.getcapacitor.CapConfig;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginConfig;
import com.getcapacitor.PluginHandle;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

public class CapacitorUpdaterUnitTest {

    @After
    public void tearDownReloadTimeoutThreadLocal() {
        CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.remove();
    }

    private static class TestableCapacitorUpdaterPlugin extends CapacitorUpdaterPlugin {

        private final List<String> notifiedEventNames = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final Map<String, JSObject> notifiedEventPayloads = new java.util.concurrent.ConcurrentHashMap<>();
        private final List<String> retainedEventNames = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public void notifyListeners(String eventName, JSObject data) {
            this.notifiedEventNames.add(eventName);
            this.notifiedEventPayloads.put(eventName, data);
        }

        @Override
        public void notifyListeners(String eventName, JSObject data, boolean retainUntilConsumed) {
            this.notifiedEventNames.add(eventName);
            this.notifiedEventPayloads.put(eventName, data);
            if (retainUntilConsumed) {
                this.retainedEventNames.add(eventName);
            }
        }

        boolean hasNotifiedEvent(final String eventName) {
            return this.notifiedEventNames.contains(eventName);
        }

        long countNotifiedEvent(final String eventName) {
            return this.notifiedEventNames.stream().filter(eventName::equals).count();
        }

        boolean hasRetainedEvent(final String eventName) {
            return this.retainedEventNames.contains(eventName);
        }

        JSObject getNotifiedEventPayload(final String eventName) {
            return this.notifiedEventPayloads.get(eventName);
        }
    }

    private static final class ImmediateThreadCapacitorUpdaterPlugin extends TestableCapacitorUpdaterPlugin {

        private boolean versionDownloadInProgress = false;

        @Override
        public Thread startNewThread(final Runnable function, Number waitTime) {
            function.run();
            return new Thread();
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            function.run();
            return new Thread();
        }

        @Override
        boolean isVersionDownloadInProgress(final String version) {
            return this.versionDownloadInProgress;
        }

        void setVersionDownloadInProgressForTesting(final boolean inProgress) {
            this.versionDownloadInProgress = inProgress;
        }
    }

    private static final class DirectUpdateDispatchPlugin extends TestableCapacitorUpdaterPlugin {

        private final AppCompatActivity activity = mock(AppCompatActivity.class);
        private boolean startNewThreadCalled = false;
        private boolean reloadCalled = false;
        private boolean deferDispatch = false;
        private Runnable dispatchedWork;
        private Runnable beforeReload;

        @Override
        public AppCompatActivity getActivity() {
            return this.activity;
        }

        @Override
        public Thread startNewThread(final Runnable function, Number waitTime) {
            this.startNewThreadCalled = true;
            function.run();
            return new Thread();
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            this.startNewThreadCalled = true;
            if (this.deferDispatch) {
                this.dispatchedWork = function;
            } else {
                function.run();
            }
            return new Thread();
        }

        @Override
        protected boolean _reload() {
            if (this.beforeReload != null) {
                this.beforeReload.run();
            }
            this.reloadCalled = true;
            return true;
        }
    }

    private static final class InstallNextDispatchPlugin extends TestableCapacitorUpdaterPlugin {

        private boolean startNewThreadCalled = false;
        private boolean reloadCalled = false;

        @Override
        public Thread startNewThread(final Runnable function, Number waitTime) {
            return this.startNewThread(function);
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            this.startNewThreadCalled = true;
            function.run();
            return new Thread();
        }

        @Override
        protected boolean _reload() {
            this.reloadCalled = true;
            return true;
        }
    }

    private static final class QueuedInstallPlugin extends TestableCapacitorUpdaterPlugin {

        private final AppCompatActivity activity = mock(AppCompatActivity.class);
        private final List<Runnable> workers = new ArrayList<>();
        private final List<Runnable> readinessWatchdogs = new ArrayList<>();
        private Runnable onReady;
        private Runnable onDownloadFailed;
        private java.util.function.Consumer<String> beforeNotification;
        private Runnable beforeDispatch;
        private Runnable beforeReload;
        private int reloadCalls;
        private boolean reloadResult = true;
        private boolean useRealReload;
        private boolean failDispatch;

        @Override
        public AppCompatActivity getActivity() {
            return this.activity;
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            if (this.beforeDispatch != null) {
                this.beforeDispatch.run();
            }
            if (this.failDispatch) {
                throw new IllegalStateException("Test dispatch failure");
            }
            if (function.getClass().getSimpleName().equals("DeferredNotifyAppReadyCheck")) {
                this.readinessWatchdogs.add(function);
            } else {
                this.workers.add(function);
            }
            return new Thread();
        }

        @Override
        public void notifyListeners(String eventName, JSObject data, boolean retainUntilConsumed) {
            if (this.beforeNotification != null) {
                this.beforeNotification.accept(eventName);
            }
            super.notifyListeners(eventName, data, retainUntilConsumed);
            if ("appReady".equals(eventName) && this.onReady != null) {
                this.onReady.run();
            }
            if ("downloadFailed".equals(eventName) && this.onDownloadFailed != null) {
                this.onDownloadFailed.run();
            }
        }

        @Override
        protected boolean _reload() {
            this.reloadCalls++;
            if (this.beforeReload != null) {
                this.beforeReload.run();
            }
            return this.useRealReload ? super._reload() : this.reloadResult;
        }
    }

    /** Runs work inline; its _reload reports a page replaced before it reported ready. */
    private static final class PageReplacedReloadPlugin extends TestableCapacitorUpdaterPlugin {

        private boolean replaced = true;

        @Override
        public Thread startNewThread(final Runnable function, Number waitTime) {
            return this.startNewThread(function);
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            function.run();
            return new Thread();
        }

        @Override
        protected boolean _reload() {
            try {
                @SuppressWarnings("unchecked")
                final ThreadLocal<Boolean> flag = (ThreadLocal<Boolean>) getPrivateField(this, "reloadSupersededByPageReplacement");
                flag.set(this.replaced);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            return false;
        }
    }

    private static final class ReloadDispatchPlugin extends TestableCapacitorUpdaterPlugin {

        private boolean startNewThreadCalled = false;
        private boolean reloadCalled = false;

        @Override
        public Thread startNewThread(final Runnable function, Number waitTime) {
            return this.startNewThread(function);
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            this.startNewThreadCalled = true;
            function.run();
            return new Thread();
        }

        @Override
        protected boolean _reload() {
            this.reloadCalled = true;
            return true;
        }
    }

    private static final class InstallNextCapgoUpdater extends CapgoUpdater {

        private BundleInfo currentBundle = new BundleInfo(
            BundleInfo.ID_BUILTIN,
            "builtin",
            BundleStatus.SUCCESS,
            BundleInfo.DOWNLOADED_BUILTIN,
            "builtin"
        );
        private BundleInfo nextBundle = new BundleInfo("next-bundle-id", "2.0.0", BundleStatus.PENDING, new Date(), "abc123");
        private int setCalls = 0;
        private String lastSetNextBundleId = "next-bundle-id";

        InstallNextCapgoUpdater() {
            super(null);
        }

        @Override
        ResetState captureResetState() {
            return new ResetState("public", BundleInfo.ID_BUILTIN, this.nextBundle == null ? null : this.nextBundle.getId());
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.currentBundle;
        }

        @Override
        public BundleInfo getNextBundle() {
            return this.nextBundle;
        }

        @Override
        public Boolean set(final BundleInfo bundle) {
            this.setCalls++;
            this.currentBundle = bundle;
            return true;
        }

        @Override
        public boolean setNextBundle(final String next) {
            this.lastSetNextBundleId = next;
            this.nextBundle = next == null ? null : this.nextBundle;
            return true;
        }
    }

    private static final class ReloadCapgoUpdater extends CapgoUpdater {

        private final BundleInfo currentBundle = new BundleInfo("current-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");

        ReloadCapgoUpdater() {
            super(null);
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.currentBundle;
        }

        @Override
        public BundleInfo getNextBundle() {
            return null;
        }
    }

    private static final class StatsIgnoringCapgoUpdater extends CapgoUpdater {

        StatsIgnoringCapgoUpdater() {
            super(mock(Logger.class));
        }

        @Override
        public void sendStats(final String action) {}
    }

    private static final class FreshDownloadCapgoUpdater extends CapgoUpdater {

        private final BundleInfo currentBundle = new BundleInfo("current-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");
        private BundleInfo existingLatestBundle;
        private BooleanSupplier consumedStateSupplier = () -> false;
        private BooleanSupplier directUpdateStateSupplier = () -> false;
        private boolean downloadBackgroundCalled = false;
        private boolean downloadBackgroundSetNext = true;
        private boolean consumedWhenDownloadStarted = false;
        private boolean directUpdateWhenDownloadStarted = false;
        private boolean setNextBundleCalled = false;
        private String lastSetNextBundleId;
        private java.util.function.Consumer<String> updateAvailableNotifier = (version) -> {};

        FreshDownloadCapgoUpdater() {
            // builtinMinimum is on by default since 9.0.0 and logs when it skips an unparseable native version.
            super(mock(Logger.class));
        }

        @Override
        public void getLatest(final String updateUrl, final String channel, final Callback callback) {
            final Map<String, Object> response = new HashMap<>();
            response.put("version", "2.0.0");
            response.put("url", "https://example.com/update.zip");
            response.put("checksum", "abc123");
            callback.callback(response);
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.currentBundle;
        }

        @Override
        public BundleInfo getBundleInfoByName(final String version) {
            return this.existingLatestBundle;
        }

        @Override
        public BundleInfo findRegistryBundleByVersionName(final String versionName) {
            return null;
        }

        @Override
        public boolean canSet(final BundleInfo bundle) {
            if (bundle != null && bundle.isErrorStatus()) {
                return false;
            }
            if (
                this.existingLatestBundle != null &&
                bundle != null &&
                this.existingLatestBundle.getId().equals(bundle.getId()) &&
                this.existingLatestBundle.isDownloaded()
            ) {
                return true;
            }
            return super.canSet(bundle);
        }

        @Override
        boolean isBundleOnDisk(final String id) {
            if (this.existingLatestBundle != null && this.existingLatestBundle.getId().equals(id)) {
                return this.existingLatestBundle.isDownloaded();
            }
            return super.isBundleOnDisk(id);
        }

        @Override
        public void downloadBackground(
            final String url,
            final String version,
            final String sessionKey,
            final String checksum,
            final JSONArray manifest
        ) {
            this.downloadBackground(url, version, sessionKey, checksum, manifest, true);
        }

        @Override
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

        @Override
        BackgroundDownloadResult downloadBackground(
            final String url,
            final String version,
            final String sessionKey,
            final String checksum,
            final JSONArray manifest,
            final boolean setNext,
            final BackgroundDownloadContext downloadContext
        ) {
            this.downloadBackgroundCalled = true;
            this.downloadBackgroundSetNext = setNext;
            this.consumedWhenDownloadStarted = this.consumedStateSupplier.getAsBoolean();
            this.directUpdateWhenDownloadStarted = this.directUpdateStateSupplier.getAsBoolean();
            this.updateAvailableNotifier.accept(version);
            return BackgroundDownloadResult.started("test-download-id");
        }

        @Override
        public boolean setNextBundle(final String next) {
            this.setNextBundleCalled = true;
            this.lastSetNextBundleId = next;
            return true;
        }
    }

    private static final class BuiltinLatestCapgoUpdater extends CapgoUpdater {

        private final BundleInfo currentBundle;
        private final BundleInfo builtinBundle = new BundleInfo(
            BundleInfo.ID_BUILTIN,
            "builtin",
            BundleStatus.SUCCESS,
            BundleInfo.DOWNLOADED_BUILTIN,
            "builtin"
        );
        private boolean setNextBundleCalled = false;
        private String lastSetNextBundleId;

        BuiltinLatestCapgoUpdater() {
            this(new BundleInfo("current-id", "2.0.0", BundleStatus.SUCCESS, new Date(), "abc123"));
        }

        BuiltinLatestCapgoUpdater(final BundleInfo currentBundle) {
            super(null);
            this.currentBundle = currentBundle;
        }

        @Override
        public void getLatest(final String updateUrl, final String channel, final Callback callback) {
            final Map<String, Object> response = new HashMap<>();
            response.put("version", "builtin");
            callback.callback(response);
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.currentBundle;
        }

        @Override
        public BundleInfo getBundleInfo(final String id) {
            if (BundleInfo.ID_BUILTIN.equals(id)) {
                return this.builtinBundle;
            }
            return this.currentBundle;
        }

        @Override
        public boolean setNextBundle(final String next) {
            this.setNextBundleCalled = true;
            this.lastSetNextBundleId = next;
            return true;
        }
    }

    private static final class NoNewVersionCapgoUpdater extends CapgoUpdater {

        private final BundleInfo currentBundle = new BundleInfo("current-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");
        private boolean sendStatsCalled = false;
        private final boolean includeKind;

        NoNewVersionCapgoUpdater() {
            this(true);
        }

        NoNewVersionCapgoUpdater(final boolean includeKind) {
            super(null);
            this.includeKind = includeKind;
        }

        @Override
        public void getLatest(final String updateUrl, final String channel, final Callback callback) {
            final Map<String, Object> response = new HashMap<>();
            response.put("error", "no_new_version_available");
            if (this.includeKind) {
                response.put("kind", "up_to_date");
            }
            response.put("message", "No new version available");
            response.put("statusCode", 200);
            callback.callback(response);
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.currentBundle;
        }

        @Override
        public void sendStats(final String action, final String versionName, final String oldVersionName) {
            this.sendStatsCalled = true;
        }
    }

    private static final class BlockedUpdateCapgoUpdater extends CapgoUpdater {

        private final BundleInfo currentBundle = new BundleInfo("current-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");
        private boolean sendStatsCalled = false;

        BlockedUpdateCapgoUpdater() {
            super(null);
        }

        @Override
        public void getLatest(final String updateUrl, final String channel, final Callback callback) {
            final Map<String, Object> response = new HashMap<>();
            response.put("error", "disable_auto_update_to_major");
            response.put("kind", "blocked");
            response.put("message", "Cannot upgrade major version");
            response.put("statusCode", 200);
            callback.callback(response);
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.currentBundle;
        }

        @Override
        public void sendStats(final String action, final String versionName, final String oldVersionName) {
            this.sendStatsCalled = true;
        }
    }

    private static final class BreakingNoUrlCapgoUpdater extends CapgoUpdater {

        private final BundleInfo currentBundle = new BundleInfo("current-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");
        private boolean downloadFailStatsCalled = false;

        BreakingNoUrlCapgoUpdater() {
            super(null);
        }

        @Override
        public void getLatest(final String updateUrl, final String channel, final Callback callback) {
            final Map<String, Object> response = new HashMap<>();
            response.put("version", "1.0.17");
            response.put("breaking", true);
            response.put("message", "store_update_required");
            response.put("statusCode", 200);
            callback.callback(response);
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.currentBundle;
        }

        @Override
        public void sendStats(final String action, final String versionName, final String oldVersionName) {
            this.downloadFailStatsCalled = "download_fail".equals(action);
        }
    }

    private static final class FailedUpdateCapgoUpdater extends CapgoUpdater {

        private final BundleInfo currentBundle = new BundleInfo("current-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");
        private boolean downloadFailStatsCalled = false;
        private int updateCheckErrorStatsCount = 0;
        private String updateCheckErrorVersionName;
        private Map<String, String> updateCheckErrorMetadata;

        FailedUpdateCapgoUpdater() {
            super(null);
        }

        @Override
        public void getLatest(final String updateUrl, final String channel, final Callback callback) {
            final Map<String, Object> response = new HashMap<>();
            response.put("error", "response_error");
            response.put("kind", "failed");
            response.put("message", "Error getting Latest");
            response.put("statusCode", 500);
            callback.callback(response);
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.currentBundle;
        }

        @Override
        public void sendStats(final String action, final String versionName, final String oldVersionName) {
            this.downloadFailStatsCalled = "download_fail".equals(action);
        }

        @Override
        public void sendStats(
            final String action,
            final String versionName,
            final String oldVersionName,
            final Map<String, String> metadata
        ) {
            if ("update_check_error".equals(action)) {
                this.updateCheckErrorStatsCount++;
                this.updateCheckErrorVersionName = versionName;
                this.updateCheckErrorMetadata = metadata;
            }
        }
    }

    private static class ResetTrackingCapgoUpdater extends CapgoUpdater {

        private BundleInfo currentBundle = new BundleInfo("current-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");
        private final List<BundleInfo> listedBundles = new ArrayList<>();
        private BundleInfo fallbackBundle = new BundleInfo(
            BundleInfo.ID_BUILTIN,
            "builtin",
            BundleStatus.SUCCESS,
            BundleInfo.DOWNLOADED_BUILTIN,
            "builtin"
        );
        private BundleInfo nextBundle;
        private BundleInfo previewFallbackBundle;
        private BundleInfo stagedPreviewFallbackBundle;
        private boolean resetCalled = false;
        private boolean prepareResetStateForTransitionCalled = false;
        private int prepareResetStateForTransitionCalls = 0;
        private boolean cancellationConfirmed = true;
        private boolean finalizeResetTransitionCalled = false;
        private int finalizeResetTransitionCalls = 0;
        private String finalizeResetTransitionPreviousBundleName;
        private boolean finalizeResetTransitionInternal = true;
        // Runs while a preview exit finalizes (the reset transition, or the session's fallback cleared).
        private Runnable duringPreviewExitFinish;
        // When set, answers set(id) (a preview switch) instead of the real bundle switch.
        private java.util.function.Predicate<String> setById;
        private int setSuccessCalls = 0;
        private boolean canSetResult = true;
        private boolean setResult = true;
        private boolean simulatePendingActiveBundleOnSet = false;
        private int canSetCalls = 0;
        private int setCalls = 0;
        private boolean stagePendingReloadResult = true;
        private int stagePendingReloadCalls = 0;
        private boolean stagePreviewFallbackReloadResult = true;
        private int stagePreviewFallbackReloadCalls = 0;
        private int finalizePendingReloadCalls = 0;
        private BundleInfo finalizedPendingReloadBundle;
        private String finalizePendingReloadPreviousBundleName;
        private int setPreviewFallbackBundleCalls = 0;
        private String lastPreviewFallbackBundle;
        private int restoreResetStateCalls = 0;
        private int restoreResetStateRollbackTargetsCalls = 0;
        private int preserveFallbackForWatchdogCalls = 0;
        private ResetState preservedFallbackState;
        private final ResetState capturedState = new ResetState("/stored/current", "fallback-id", "next-id");
        private ResetState restoredState;
        private ResetState restoredRollbackTargets;

        /** Provides a logger for shared validation while transition side effects remain stubbed. */
        ResetTrackingCapgoUpdater() {
            super(mock(Logger.class));
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.currentBundle;
        }

        @Override
        public BundleInfo getFallbackBundle() {
            return this.fallbackBundle;
        }

        @Override
        public BundleInfo getNextBundle() {
            return this.nextBundle;
        }

        @Override
        public List<BundleInfo> list(final boolean rawList) {
            return this.listedBundles;
        }

        @Override
        public BundleInfo getPreviewFallbackBundle() {
            return this.previewFallbackBundle;
        }

        @Override
        public String getCurrentBundlePath() {
            return this.currentBundle == null ? "public" : "versions/" + this.currentBundle.getId();
        }

        @Override
        public BundleInfo getBundleInfo(final String id) {
            if (BundleInfo.ID_BUILTIN.equals(id)) {
                return new BundleInfo(BundleInfo.ID_BUILTIN, "builtin", BundleStatus.SUCCESS, BundleInfo.DOWNLOADED_BUILTIN, "builtin");
            }
            if (this.currentBundle != null && this.currentBundle.getId().equals(id)) {
                return this.currentBundle;
            }
            if (this.fallbackBundle != null && this.fallbackBundle.getId().equals(id)) {
                return this.fallbackBundle;
            }
            if (this.previewFallbackBundle != null && this.previewFallbackBundle.getId().equals(id)) {
                return this.previewFallbackBundle;
            }
            return new BundleInfo(id, id, BundleStatus.PENDING, new Date(), "");
        }

        @Override
        boolean canSet(final BundleInfo bundle) {
            this.canSetCalls++;
            return this.canSetResult;
        }

        @Override
        ResetState captureResetState() {
            return this.capturedState;
        }

        @Override
        void restoreResetState(final ResetState state) {
            this.restoreResetStateCalls++;
            this.restoredState = state;
        }

        @Override
        void restoreResetStatePreservingNextBundle(final ResetState state, final String fallbackNextBundleId) {
            this.restoreResetState(state);
        }

        @Override
        void restoreResetStateRollbackTargets(final ResetState state) {
            this.restoreResetStateRollbackTargetsCalls++;
            this.restoredRollbackTargets = state;
        }

        @Override
        void preserveFallbackForWatchdog(final ResetState state) {
            this.preserveFallbackForWatchdogCalls++;
            this.preservedFallbackState = state;
        }

        @Override
        public Boolean set(final BundleInfo bundle) {
            this.setCalls++;
            if (this.setResult && this.simulatePendingActiveBundleOnSet && bundle != null && !bundle.isBuiltin()) {
                this.currentBundle = new BundleInfo(
                    bundle.getId(),
                    bundle.getVersionName(),
                    BundleStatus.PENDING,
                    bundle.getDownloaded(),
                    bundle.getChecksum()
                );
            }
            return this.setResult;
        }

        private int setNextBundleCalls = 0;
        private String lastSetNextBundleId;

        @Override
        public boolean setNextBundle(final String next) {
            this.setNextBundleCalls++;
            this.lastSetNextBundleId = next;
            this.nextBundle = next == null ? null : getBundleInfo(next);
            return true;
        }

        @Override
        boolean stagePendingReload(final BundleInfo bundle) {
            this.stagePendingReloadCalls++;
            if (this.stagePendingReloadResult && bundle != null) {
                this.currentBundle = bundle;
            }
            return this.stagePendingReloadResult;
        }

        @Override
        public Boolean set(final String id) {
            return this.setById != null ? this.setById.test(id) : super.set(id);
        }

        @Override
        public void setSuccess(final BundleInfo bundle, final Boolean autoDeletePrevious) {
            this.setSuccessCalls++;
        }

        @Override
        String stagePreviewFallbackReloadPath(final BundleInfo bundle) {
            this.stagePreviewFallbackReloadCalls++;
            this.stagedPreviewFallbackBundle = bundle;
            if (!this.stagePreviewFallbackReloadResult || bundle == null) {
                return null;
            }
            return bundle.isBuiltin() ? "public" : "versions/" + bundle.getId();
        }

        @Override
        public boolean setPreviewFallbackBundle(final String fallback) {
            this.setPreviewFallbackBundleCalls++;
            this.lastPreviewFallbackBundle = fallback;
            if (fallback != null) {
                this.previewFallbackBundle =
                    this.currentBundle != null && fallback.equals(this.currentBundle.getId())
                        ? this.currentBundle
                        : new BundleInfo(fallback, fallback, BundleStatus.SUCCESS, new Date(), fallback);
            } else {
                this.previewFallbackBundle = null;
                if (this.duringPreviewExitFinish != null) {
                    this.duringPreviewExitFinish.run();
                }
            }
            return true;
        }

        @Override
        public Boolean delete(final String id, final Boolean removeInfo) {
            return true;
        }

        @Override
        void finalizePendingReload(final BundleInfo bundle, final String previousBundleName) {
            this.finalizePendingReloadCalls++;
            this.finalizedPendingReloadBundle = bundle;
            this.finalizePendingReloadPreviousBundleName = previousBundleName;
        }

        @Override
        public void reset(final boolean internal) {
            this.resetCalled = true;
        }

        @Override
        boolean prepareResetStateForTransition() {
            this.prepareResetStateForTransitionCalled = true;
            this.prepareResetStateForTransitionCalls++;
            return true;
        }

        @Override
        void prepareBuiltinTransition() {
            this.prepareResetStateForTransition();
        }

        @Override
        boolean finalizeResetTransition(final String previousBundleName, final boolean internal) {
            this.finalizeResetTransitionCalled = true;
            this.finalizeResetTransitionCalls++;
            this.finalizeResetTransitionPreviousBundleName = previousBundleName;
            this.finalizeResetTransitionInternal = internal;
            if (this.duringPreviewExitFinish != null) {
                this.duringPreviewExitFinish.run();
            }
            return cancellationConfirmed;
        }
    }

    private static final class ReloadBypassCapacitorUpdaterPlugin extends TestableCapacitorUpdaterPlugin {

        private Runnable duringReloadWithoutWaiting;

        @Override
        public Thread startNewThread(final Runnable function, Number waitTime) {
            return this.startNewThread(function);
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            function.run();
            return new Thread();
        }

        @Override
        protected boolean _reload() {
            return true;
        }

        @Override
        protected boolean reloadWithoutWaitingForAppReady() {
            if (this.duringReloadWithoutWaiting != null) {
                this.duringReloadWithoutWaiting.run();
            }
            return true;
        }
    }

    private static final class RevertStatusCapgoUpdater extends CapgoUpdater {

        BundleInfo active;
        BundleInfo fallbackBundle;
        boolean promoteCurrentToSuccessOnReload = false;
        final Map<String, BundleInfo> bundles = new HashMap<>();
        final List<BundleStatus> savedStatuses = new ArrayList<>();

        RevertStatusCapgoUpdater() {
            // Reset now checks the version floor, which logs unparseable native versions.
            super(mock(Logger.class));
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.active;
        }

        @Override
        public BundleInfo getFallbackBundle() {
            return this.fallbackBundle;
        }

        @Override
        public BundleInfo getNextBundle() {
            return null;
        }

        @Override
        public BundleInfo getBundleInfo(final String id) {
            final BundleInfo stored = this.bundles.get(id);
            if (stored != null) {
                return stored;
            }
            if (this.fallbackBundle != null && this.fallbackBundle.getId().equals(id)) {
                return this.fallbackBundle;
            }
            return new BundleInfo(id, id, BundleStatus.PENDING, new Date(), "");
        }

        @Override
        ResetState captureResetState() {
            return new ResetState("public", BundleInfo.ID_BUILTIN, null);
        }

        @Override
        boolean canSet(final BundleInfo bundle) {
            return true;
        }

        @Override
        boolean prepareResetStateForTransition() {
            return true;
        }

        @Override
        public void setError(final BundleInfo bundle) {
            final BundleInfo errored = bundle.setStatus(BundleStatus.ERROR);
            this.bundles.put(bundle.getId(), errored);
            if (this.active != null && this.active.getId().equals(bundle.getId())) {
                this.active = errored;
            }
        }

        @Override
        public boolean saveBundleInfo(final String id, final BundleInfo info) {
            if (info != null) {
                this.savedStatuses.add(info.getStatus());
                this.bundles.put(id, info);
                if (this.active != null && this.active.getId().equals(id)) {
                    this.active = info;
                }
            }
            return true;
        }

        @Override
        public Boolean set(final BundleInfo bundle) {
            if (bundle == null) {
                return false;
            }
            final BundleInfo stored = this.bundles.get(bundle.getId());
            this.active = stored != null ? stored : bundle;
            return true;
        }

        @Override
        void preserveFallbackForWatchdog(final ResetState state) {}

        @Override
        public Boolean delete(final String id, final Boolean removeInfo, final boolean cancelActiveDownload) {
            return true;
        }
    }

    private static final class SuccessOnReloadPlugin extends TestableCapacitorUpdaterPlugin {

        @Override
        public Thread startNewThread(final Runnable function, Number waitTime) {
            return this.startNewThread(function);
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            function.run();
            return new Thread();
        }

        @Override
        protected boolean _reload() {
            if (this.implementation instanceof RevertStatusCapgoUpdater) {
                final RevertStatusCapgoUpdater updater = (RevertStatusCapgoUpdater) this.implementation;
                if (updater.promoteCurrentToSuccessOnReload && updater.active != null) {
                    final BundleInfo success = updater.active.setStatus(BundleStatus.SUCCESS);
                    updater.bundles.put(success.getId(), success);
                    updater.active = success;
                }
            }
            return true;
        }
    }

    private static class ReloadAppReadyTimeoutCapacitorUpdaterPlugin extends TestableCapacitorUpdaterPlugin {

        int restoreLiveBundleStateAfterFailedReloadCalls = 0;

        @Override
        public Thread startNewThread(final Runnable function, Number waitTime) {
            return this.startNewThread(function);
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            function.run();
            return new Thread();
        }

        @Override
        protected boolean _reload() {
            CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(true);
            return false;
        }

        @Override
        protected void restoreLiveBundleStateAfterFailedReload() {
            this.restoreLiveBundleStateAfterFailedReloadCalls++;
        }
    }

    private static class ReloadFailureCapacitorUpdaterPlugin extends TestableCapacitorUpdaterPlugin {

        int restoreLiveBundleStateAfterFailedReloadCalls = 0;

        @Override
        public Thread startNewThread(final Runnable function, Number waitTime) {
            return this.startNewThread(function);
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            function.run();
            return new Thread();
        }

        @Override
        protected boolean _reload() {
            CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(false);
            return false;
        }

        @Override
        protected boolean reloadWithoutWaitingForAppReady() {
            return false;
        }

        @Override
        protected void restoreLiveBundleStateAfterFailedReload() {
            this.restoreLiveBundleStateAfterFailedReloadCalls++;
        }
    }

    private static final class SequenceReloadCapacitorUpdaterPlugin extends TestableCapacitorUpdaterPlugin {

        private final boolean[] reloadResults;
        private int reloadCallCount = 0;
        private int restoreLiveBundleStateAfterFailedReloadCalls = 0;

        SequenceReloadCapacitorUpdaterPlugin(final boolean... reloadResults) {
            this.reloadResults = reloadResults;
        }

        @Override
        protected boolean _reload() {
            final int resultIndex = Math.min(this.reloadCallCount, this.reloadResults.length - 1);
            this.reloadCallCount++;
            return this.reloadResults[resultIndex];
        }

        @Override
        protected boolean reloadWithoutWaitingForAppReady() {
            final int resultIndex = Math.min(this.reloadCallCount, this.reloadResults.length - 1);
            this.reloadCallCount++;
            return this.reloadResults[resultIndex];
        }

        @Override
        protected void restoreLiveBundleStateAfterFailedReload() {
            this.restoreLiveBundleStateAfterFailedReloadCalls++;
        }
    }

    private static final class PendingReloadFinalizeCapgoUpdater extends CapgoUpdater {

        private final Map<String, BundleInfo> bundleInfos = new HashMap<>();
        private final BundleInfo currentBundle = new BundleInfo("current-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");
        private String lastStatsAction;
        private String lastStatsVersionName;
        private final List<String> sentStatsActions = new ArrayList<>();
        private final List<Map<String, String>> sentStatsMetadata = new ArrayList<>();
        private String lastStatsOldVersionName;
        private Map<String, String> lastStatsMetadata;
        private boolean acknowledgeStats = true;

        PendingReloadFinalizeCapgoUpdater() {
            super(null);
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.currentBundle;
        }

        @Override
        public BundleInfo getBundleInfo(final String id) {
            return this.bundleInfos.get(id);
        }

        @Override
        public boolean saveBundleInfo(final String id, final BundleInfo info) {
            this.bundleInfos.put(id, info);
            return true;
        }

        @Override
        public void sendStats(final String action, final String versionName, final String oldVersionName) {
            this.sentStatsActions.add(action);
            this.sentStatsMetadata.add(null);
            this.lastStatsAction = action;
            this.lastStatsVersionName = versionName;
            this.lastStatsOldVersionName = oldVersionName;
            this.lastStatsMetadata = null;
        }

        @Override
        public void sendStats(
            final String action,
            final String versionName,
            final String oldVersionName,
            final Map<String, String> metadata
        ) {
            this.sentStatsActions.add(action);
            this.sentStatsMetadata.add(metadata);
            this.lastStatsAction = action;
            this.lastStatsVersionName = versionName;
            this.lastStatsOldVersionName = oldVersionName;
            this.lastStatsMetadata = metadata;
        }

        @Override
        public void sendStats(
            final String action,
            final String versionName,
            final String oldVersionName,
            final Map<String, String> metadata,
            final Runnable onSent
        ) {
            this.sendStats(action, versionName, oldVersionName, metadata);
            if (this.acknowledgeStats && onSent != null) {
                onSent.run();
            }
        }
    }

    private static final class NoOpThreadCapacitorUpdaterPlugin extends TestableCapacitorUpdaterPlugin {

        @Override
        public Thread startNewThread(final Runnable function, Number waitTime) {
            return this.startNewThread(function);
        }

        @Override
        public Thread startNewThread(final Runnable function) {
            return new Thread();
        }
    }

    private static final class AutoResetNativeVersionCapgoUpdater extends CapgoUpdater {

        private boolean resetCalled = false;

        AutoResetNativeVersionCapgoUpdater() {
            super(mock(Logger.class));
        }

        @Override
        public void reset() {
            this.resetCalled = true;
        }

        @Override
        public void reset(final boolean internal) {
            this.resetCalled = true;
        }
    }

    private static final class LaunchStartAfterNativeResetCapgoUpdater extends CapgoUpdater {

        private BundleInfo currentBundle = new BundleInfo("legacy-bundle-id", "2.8.35", BundleStatus.SUCCESS, new Date(), "checksum");
        private String lastStatsAction;
        private String lastStatsVersionName;
        private Map<String, String> lastStatsMetadata;

        LaunchStartAfterNativeResetCapgoUpdater() {
            super(mock(Logger.class));
            this.statsUrl = "https://example.com/stats";
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.currentBundle;
        }

        @Override
        public void reset() {
            this.reset(false);
        }

        @Override
        public void reset(final boolean internal) {
            this.currentBundle = new BundleInfo(
                BundleInfo.ID_BUILTIN,
                "builtin",
                BundleStatus.SUCCESS,
                BundleInfo.DOWNLOADED_BUILTIN,
                "builtin"
            );
        }

        @Override
        public void sendStats(
            final String action,
            final String versionName,
            final String oldVersionName,
            final Map<String, String> metadata
        ) {
            this.lastStatsAction = action;
            this.lastStatsVersionName = versionName;
            this.lastStatsMetadata = metadata;
        }
    }

    private static final class FixedPathCapgoUpdater extends CapgoUpdater {

        private final String currentBundlePath;
        private final boolean usingBuiltin;
        private final BundleInfo currentBundle;

        FixedPathCapgoUpdater(final String currentBundlePath, final boolean usingBuiltin) {
            this(
                currentBundlePath,
                usingBuiltin,
                usingBuiltin
                    ? new BundleInfo(BundleInfo.ID_BUILTIN, "builtin", BundleStatus.SUCCESS, BundleInfo.DOWNLOADED_BUILTIN, "builtin")
                    : new BundleInfo("current-bundle-id", "current-bundle", BundleStatus.SUCCESS, new Date(), "current-bundle-checksum")
            );
        }

        FixedPathCapgoUpdater(final String currentBundlePath, final boolean usingBuiltin, final BundleInfo currentBundle) {
            super(null);
            this.currentBundlePath = currentBundlePath;
            this.usingBuiltin = usingBuiltin;
            this.currentBundle = currentBundle;
        }

        @Override
        public String getCurrentBundlePath() {
            return this.currentBundlePath;
        }

        @Override
        public Boolean isUsingBuiltin() {
            return this.usingBuiltin;
        }

        @Override
        public BundleInfo getCurrentBundle() {
            return this.currentBundle;
        }
    }

    private static Path createExistingBundleDirectory(final String prefix, final String bundleId) throws Exception {
        final Path tempDir = Files.createTempDirectory(prefix);
        tempDir.toFile().deleteOnExit();
        final Path versionsDir = tempDir.resolve("versions");
        final Path bundleDir = versionsDir.resolve(bundleId);
        Files.createDirectories(bundleDir);
        versionsDir.toFile().deleteOnExit();
        bundleDir.toFile().deleteOnExit();
        final Path indexFile = bundleDir.resolve("index.html");
        Files.createFile(indexFile);
        indexFile.toFile().deleteOnExit();
        return tempDir;
    }

    private static Path createZipWithEntry(final String entryName) throws Exception {
        final Path zipPath = Files.createTempFile("capgo-zip-path", ".zip");
        zipPath.toFile().deleteOnExit();
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zip.putNextEntry(new ZipEntry(entryName));
            zip.write("owned".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return zipPath;
    }

    /** Builds a zip whose entries named in {@code symlinks} carry the unix symlink mode, with the target as content. */
    private static Path createZipWithSymlinkEntries(final String[][] entries, final Set<String> symlinks) throws Exception {
        final Path zipPath = Files.createTempFile("capgo-zip-symlink", ".zip");
        zipPath.toFile().deleteOnExit();
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            for (final String[] entry : entries) {
                zip.putNextEntry(new ZipEntry(entry[0]));
                zip.write(entry[1].getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        // ZipOutputStream cannot set external attributes: patch the central directory (version made by = unix,
        // external attributes = S_IFLNK | 0777 in the high 16 bits).
        final byte[] bytes = Files.readAllBytes(zipPath);
        for (int i = 0; i + 46 <= bytes.length; i++) {
            if (bytes[i] != 0x50 || bytes[i + 1] != 0x4b || bytes[i + 2] != 0x01 || bytes[i + 3] != 0x02) {
                continue;
            }
            final int nameLength = (bytes[i + 28] & 0xff) | ((bytes[i + 29] & 0xff) << 8);
            final String name = new String(bytes, i + 46, nameLength, StandardCharsets.UTF_8);
            if (symlinks.contains(name)) {
                bytes[i + 5] = 3;
                final int attributes = 0120777 << 16;
                bytes[i + 38] = (byte) attributes;
                bytes[i + 39] = (byte) (attributes >>> 8);
                bytes[i + 40] = (byte) (attributes >>> 16);
                bytes[i + 41] = (byte) (attributes >>> 24);
            }
        }
        Files.write(zipPath, bytes);
        return zipPath;
    }

    private static File invokeUnzip(final CapgoUpdater updater, final String id, final Path zipPath, final String dest) throws Exception {
        final Method method = CapgoUpdater.class.getDeclaredMethod("unzip", String.class, File.class, String.class);
        method.setAccessible(true);
        try {
            return (File) method.invoke(updater, id, zipPath.toFile(), dest);
        } catch (InvocationTargetException e) {
            final Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw e;
        }
    }

    private static void invokeBackgroundDownload(final CapacitorUpdaterPlugin plugin) throws Exception {
        final Method backgroundDownload = CapacitorUpdaterPlugin.class.getDeclaredMethod("backgroundDownload");
        backgroundDownload.setAccessible(true);
        backgroundDownload.invoke(plugin);
    }

    private static void invokeSupersedingBackgroundDownload(final CapacitorUpdaterPlugin plugin) throws Exception {
        setPrivateField(plugin, "downloadStartTimeMs", System.currentTimeMillis() - 600_001L);
        invokeBackgroundDownload(plugin);
    }

    private static FreshDownloadCapgoUpdater configureOnlyDownloadBackgroundDownload(final ImmediateThreadCapacitorUpdaterPlugin plugin) {
        final FreshDownloadCapgoUpdater updater = new FreshDownloadCapgoUpdater();

        plugin.implementation = updater;
        plugin.setAutoUpdateModeForTesting("onlyDownload");
        plugin.setLoggerForTesting(mock(Logger.class));
        updater.updateAvailableNotifier = (version) -> {
            final JSObject ret = new JSObject();
            final BundleInfo downloaded = new BundleInfo("downloaded-id", version, BundleStatus.PENDING, new Date(), "checksum");
            ret.put("bundle", InternalUtils.mapToJSObject(downloaded.toJSONMap()));
            plugin.notifyListeners("updateAvailable", ret);
        };

        return updater;
    }

    private static void invokeSendReadyToJs(
        final CapacitorUpdaterPlugin plugin,
        final BundleInfo bundle,
        final String msg
    ) throws Exception {
        final Method method = CapacitorUpdaterPlugin.class.getDeclaredMethod(
            "sendReadyToJs",
            BundleInfo.class,
            String.class,
            boolean.class
        );
        method.setAccessible(true);
        method.invoke(plugin, bundle, msg, false);
    }

    @SuppressWarnings("deprecation")
    private static void assertBlockedOnMonitor(final Thread contender, final Object monitor, final Thread owner) throws Exception {
        // Host JVM unit tests have management APIs at runtime, but Android's compile stubs omit them.
        final Object threads = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null);
        final Method getThreadInfo = Class.forName("java.lang.management.ThreadMXBean").getMethod("getThreadInfo", long.class);
        final Class<?> threadInfo = Class.forName("java.lang.management.ThreadInfo");
        final Method getState = threadInfo.getMethod("getThreadState");
        final Method getOwner = threadInfo.getMethod("getLockOwnerId");
        final Method getLock = threadInfo.getMethod("getLockName");
        final String expectedLock = monitor.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(monitor));
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            final Object info = getThreadInfo.invoke(threads, contender.getId());
            if (info == null) {
                fail("Competing operation finished without blocking on the expected monitor");
            }
            if (
                getState.invoke(info) == Thread.State.BLOCKED &&
                (long) getOwner.invoke(info) == owner.getId() &&
                expectedLock.equals(getLock.invoke(info))
            ) {
                return;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        fail("Competing operation did not block on the expected monitor");
    }

    /** Arms the readiness guard as reload {@code reloadNumber} does before its dispatch; returns its generation. */
    private static int armReloadReadyGuard(final CapacitorUpdaterPlugin plugin, final long reloadNumber) throws Exception {
        final Method method = CapacitorUpdaterPlugin.class.getDeclaredMethod("armReloadReadyGuard", long.class);
        method.setAccessible(true);
        return (int) method.invoke(plugin, reloadNumber);
    }

    /** As a newer reload whose dispatch began loading and reached loadUrl: it supersedes older reloads. */
    private static void setNewestNavigatedReload(final CapacitorUpdaterPlugin plugin, final long reloadNumber) throws Exception {
        ((java.util.concurrent.atomic.AtomicLong) getPrivateField(plugin, "newestLoadingReload")).set(reloadNumber);
        ((java.util.concurrent.atomic.AtomicLong) getPrivateField(plugin, "newestNavigatedReload")).set(reloadNumber);
    }

    private static void setLastReloadSupersededOnThisThread(
        final CapacitorUpdaterPlugin plugin,
        final boolean superseded
    ) throws Exception {
        @SuppressWarnings("unchecked")
        final ThreadLocal<Boolean> reloadSuperseded = (ThreadLocal<Boolean>) getPrivateField(plugin, "lastReloadSuperseded");
        reloadSuperseded.set(superseded);
    }

    /** Takes the next reload number, as a new reload does. */
    private static long nextReloadNumber(final CapacitorUpdaterPlugin plugin) throws Exception {
        return ((java.util.concurrent.atomic.AtomicLong) getPrivateField(plugin, "reloadSequence")).incrementAndGet();
    }

    private static void invokePrivateVoidMethod(final CapacitorUpdaterPlugin plugin, final String methodName) throws Exception {
        final Method method = CapacitorUpdaterPlugin.class.getDeclaredMethod(methodName);
        method.setAccessible(true);
        method.invoke(plugin);
    }

    private static boolean invokePrivateResetMethod(
        final CapacitorUpdaterPlugin plugin,
        final Boolean toLastSuccessful,
        final Boolean usePendingBundle
    ) throws Exception {
        final Method method = CapacitorUpdaterPlugin.class.getDeclaredMethod("_reset", Boolean.class, Boolean.class);
        method.setAccessible(true);
        return method.invoke(plugin, toLastSuccessful, usePendingBundle) == CapacitorUpdaterPlugin.ResetOutcome.APPLIED;
    }

    private static boolean invokePrivateInternalResetMethod(
        final CapacitorUpdaterPlugin plugin,
        final Boolean toLastSuccessful,
        final Boolean usePendingBundle,
        final boolean internal
    ) throws Exception {
        final Method method = CapacitorUpdaterPlugin.class.getDeclaredMethod("performReset", Boolean.class, Boolean.class, boolean.class);
        method.setAccessible(true);
        return (boolean) method.invoke(plugin, toLastSuccessful, usePendingBundle, internal);
    }

    private static boolean invokePrivatePreviewFallbackResetMethod(final CapacitorUpdaterPlugin plugin) throws Exception {
        final Method method = CapacitorUpdaterPlugin.class.getDeclaredMethod("resetToPreviewFallbackBundle");
        method.setAccessible(true);
        return (boolean) method.invoke(plugin);
    }

    private static void invokePrivateSplashMethod(
        final CapacitorUpdaterPlugin plugin,
        final String methodName,
        final JSObject options,
        final int retriesRemaining,
        final int requestToken
    ) throws Exception {
        final Method method = CapacitorUpdaterPlugin.class.getDeclaredMethod(
            "invokeSplashScreenPluginMethod",
            String.class,
            JSObject.class,
            Integer.TYPE,
            Integer.TYPE
        );
        method.setAccessible(true);
        method.invoke(plugin, methodName, options, retriesRemaining, requestToken);
    }

    private static void setPrivateField(final Object target, final String fieldName, final Object value) throws Exception {
        Class<?> current = target.getClass();
        while (current != null) {
            try {
                final Field field = current.getDeclaredField(fieldName);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (final NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(fieldName);
    }

    private static Object getPrivateField(final Object target, final String fieldName) throws Exception {
        Class<?> current = target.getClass();
        while (current != null) {
            try {
                final Field field = current.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(target);
            } catch (final NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(fieldName);
    }

    /** Clearing a session-only ID must also remove an ID saved before persistence was disabled. */
    @Test
    public void testSetCustomIdClearsStoredValueRegardlessOfPersistence() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            for (final boolean persistAfterSaving : new boolean[] { false, true }) {
                final CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
                plugin.implementation = new CapgoUpdater(mock(Logger.class));
                final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
                final Map<String, String> storedValues = new HashMap<>();
                when(editor.putString(anyString(), anyString())).thenAnswer((invocation) -> {
                    storedValues.put(invocation.getArgument(0), invocation.getArgument(1));
                    return editor;
                });
                when(editor.remove(anyString())).thenAnswer((invocation) -> {
                    storedValues.remove(invocation.getArgument(0));
                    return editor;
                });
                setPrivateField(plugin, "editor", editor);
                final PluginCall call = mock(PluginCall.class);
                when(call.getString("customId")).thenReturn("alice");
                plugin.setCustomId(call);
                assertEquals("alice", plugin.implementation.customId);
                assertEquals("alice", storedValues.get(CapacitorUpdaterPlugin.CUSTOM_ID_PREF_KEY));

                setPrivateField(plugin, "persistCustomId", persistAfterSaving);
                when(call.getString("customId")).thenReturn("bob");
                plugin.setCustomId(call);
                assertEquals("bob", plugin.implementation.customId);
                assertEquals(persistAfterSaving ? "bob" : "alice", storedValues.get(CapacitorUpdaterPlugin.CUSTOM_ID_PREF_KEY));

                when(call.getString("customId")).thenReturn("");
                plugin.setCustomId(call);
                setPrivateField(plugin, "persistCustomId", true);
                assertEquals("", plugin.implementation.customId);
                assertFalse(storedValues.containsKey(CapacitorUpdaterPlugin.CUSTOM_ID_PREF_KEY));
                verify(editor, times(persistAfterSaving ? 3 : 2)).apply();
                verify(call, times(3)).resolve();
            }
        }
    }

    @Test
    public void mapsHealthExitReasonsToStatsActions() {
        assertEquals("app_crash", CapacitorUpdaterPlugin.statsActionForApplicationExitReason(ApplicationExitInfo.REASON_CRASH));
        assertEquals(
            "app_crash_native",
            CapacitorUpdaterPlugin.statsActionForApplicationExitReason(ApplicationExitInfo.REASON_CRASH_NATIVE)
        );
        assertEquals("app_anr", CapacitorUpdaterPlugin.statsActionForApplicationExitReason(ApplicationExitInfo.REASON_ANR));
        assertEquals(
            "app_killed_low_memory",
            CapacitorUpdaterPlugin.statsActionForApplicationExitReason(ApplicationExitInfo.REASON_LOW_MEMORY)
        );
        assertEquals(
            "app_killed_excessive_resource_usage",
            CapacitorUpdaterPlugin.statsActionForApplicationExitReason(ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE)
        );
        assertEquals(
            "app_initialization_failure",
            CapacitorUpdaterPlugin.statsActionForApplicationExitReason(ApplicationExitInfo.REASON_INITIALIZATION_FAILURE)
        );
    }

    @Test
    public void pluginMethodsDoNotExposeApplicationExitInfoToReflection() {
        final String applicationExitInfoClassName = ApplicationExitInfo.class.getName();
        for (final Method method : CapacitorUpdaterPlugin.class.getDeclaredMethods()) {
            assertFalse(exposesApplicationExitInfoType(method.getReturnType(), applicationExitInfoClassName));
            for (final Class<?> parameterType : method.getParameterTypes()) {
                assertFalse(exposesApplicationExitInfoType(parameterType, applicationExitInfoClassName));
            }
        }
    }

    private static boolean exposesApplicationExitInfoType(final Class<?> type, final String applicationExitInfoClassName) {
        Class<?> currentType = type;
        while (currentType.isArray()) {
            currentType = currentType.getComponentType();
        }
        return applicationExitInfoClassName.equals(currentType.getName());
    }

    @Test
    public void listChannelsResponseKeepsNumericChannelIds() throws Exception {
        final Map<String, Object> result = CapgoUpdater.parseListChannelsResponse(
            "[{\"id\":123,\"name\":\"Production\",\"public\":true,\"allow_self_set\":true}]"
        );

        final Object channelsValue = result.get("channels");
        assertTrue(channelsValue instanceof List<?>);
        final Object channelValue = ((List<?>) channelsValue).get(0);
        assertTrue(channelValue instanceof Map<?, ?>);
        final Object id = ((Map<?, ?>) channelValue).get("id");
        assertTrue(id instanceof Number);
        assertEquals(123, ((Number) id).intValue());
    }

    @Test
    public void listChannelsResponseRejectsStringChannelIds() {
        assertThrows(JSONException.class, () ->
            CapgoUpdater.parseListChannelsResponse("[{\"id\":\"123\",\"name\":\"Production\",\"public\":true,\"allow_self_set\":true}]")
        );
    }

    @Test
    public void ignoresExpectedApplicationExitReasonsForStats() {
        assertNull(CapacitorUpdaterPlugin.statsActionForApplicationExitReason(ApplicationExitInfo.REASON_EXIT_SELF));
        assertNull(CapacitorUpdaterPlugin.statsActionForApplicationExitReason(ApplicationExitInfo.REASON_USER_REQUESTED));
        assertNull(CapacitorUpdaterPlugin.statsActionForApplicationExitReason(ApplicationExitInfo.REASON_UNKNOWN));
    }

    @Test
    public void mapsApplicationExitReasonNamesForMetadata() {
        assertEquals("crash", CapacitorUpdaterPlugin.applicationExitReasonName(ApplicationExitInfo.REASON_CRASH));
        assertEquals("anr", CapacitorUpdaterPlugin.applicationExitReasonName(ApplicationExitInfo.REASON_ANR));
        assertEquals("unknown", CapacitorUpdaterPlugin.applicationExitReasonName(-1));
    }

    @Test
    public void mapsWebViewErrorTypesToStatsActions() {
        assertEquals("webview_javascript_error", CapacitorUpdaterPlugin.statsActionForWebViewErrorType("javascript_error"));
        assertEquals("webview_unhandled_rejection", CapacitorUpdaterPlugin.statsActionForWebViewErrorType("unhandled_rejection"));
        assertEquals("webview_resource_error", CapacitorUpdaterPlugin.statsActionForWebViewErrorType("resource_error"));
        assertEquals(
            "webview_security_policy_violation",
            CapacitorUpdaterPlugin.statsActionForWebViewErrorType("security_policy_violation")
        );
        assertEquals("webview_unclean_restart", CapacitorUpdaterPlugin.statsActionForWebViewErrorType("webview_unclean_restart"));
        assertEquals("webview_render_process_gone", CapacitorUpdaterPlugin.statsActionForWebViewErrorType("render_process_gone"));
        assertEquals(
            "webview_content_process_terminated",
            CapacitorUpdaterPlugin.statsActionForWebViewErrorType("web_content_process_terminated")
        );
        assertEquals("webview_dom_content_loaded", CapacitorUpdaterPlugin.statsActionForWebViewErrorType("webview_dom_content_loaded"));
        assertEquals("webview_page_loaded", CapacitorUpdaterPlugin.statsActionForWebViewErrorType("webview_page_loaded"));
        assertEquals("webview_javascript_error", CapacitorUpdaterPlugin.statsActionForWebViewErrorType("unknown"));
    }

    @Test
    public void buildsWebViewErrorMetadataWithUsefulFields() throws Exception {
        final JSObject data = new JSObject();
        data.put("type", "javascript_error");
        data.put("message", "boom");
        data.put("source", "app.js");
        data.put("line", "10");
        data.put("column", "20");
        data.put("stack", "x".repeat(3000));
        data.put("href", "capacitor://localhost");
        data.put("session_id", "session-1");
        data.put("duration_ms", "123");
        data.put("page_started_at", "456");

        final Map<String, String> metadata = CapacitorUpdaterPlugin.buildWebViewErrorMetadata(data);

        assertEquals("javascript_error", metadata.get("error_type"));
        assertEquals("boom", metadata.get("message"));
        assertEquals("app.js", metadata.get("source"));
        assertEquals("10", metadata.get("line"));
        assertEquals("20", metadata.get("column"));
        assertEquals("capacitor://localhost", metadata.get("href"));
        assertEquals("session-1", metadata.get("session_id"));
        assertEquals("123", metadata.get("duration_ms"));
        assertEquals("456", metadata.get("page_started_at"));
        assertEquals(2048, metadata.get("stack").length());
    }

    @Test
    public void sanitizesUrlValuesInWebViewErrorMetadata() throws Exception {
        final String scheme = "https";
        final String host = "example.com";
        final String userInfo = String.join(":", "user", "value") + "@";
        final String sourceQuery = "cache=123";
        final String hrefQuery = "debug=true";
        final JSObject data = new JSObject();
        data.put("source", scheme + "://" + userInfo + host + ":8443/assets/app.js?" + sourceQuery + "#L10");
        data.put("href", scheme + "://" + host + "/users/123456/dashboard?" + hrefQuery + "#frag");
        data.put("previous_href", "app.js?" + sourceQuery + "#frag");

        final Map<String, String> metadata = CapacitorUpdaterPlugin.buildWebViewErrorMetadata(data);

        assertEquals(scheme + "://" + host + ":8443/assets/app.js", metadata.get("source"));
        assertEquals(scheme + "://" + host + "/users/redacted/dashboard", metadata.get("href"));
        assertEquals("app.js", metadata.get("previous_href"));
        assertFalse(metadata.get("source").contains(sourceQuery));
        assertFalse(metadata.get("href").contains(hrefQuery));
    }

    @Test
    public void webViewStatsReporterScriptCapturesRuntimeAndRestartSignals() {
        final String script = CapacitorUpdaterPlugin.buildWebViewStatsReporterScript();

        assertTrue(script.contains("unhandledrejection"));
        assertTrue(script.contains("resource_error"));
        assertTrue(script.contains("securitypolicyviolation"));
        assertTrue(script.contains("webview_unclean_restart"));
        assertTrue(script.contains("webview_dom_content_loaded"));
        assertTrue(script.contains("reportWebViewError"));
        assertTrue(script.contains("function c(value,limit){return value.length>limit?value.slice(0,limit):value;}"));
        assertTrue(script.contains("function h(parts){"));
        assertTrue(
            script.contains(
                "var key=h([payload.type,payload.message,payload.source,payload.line,payload.column,payload.tag_name,payload.stack]);"
            )
        );
        assertTrue(script.contains("payload.message=c(payload.message,2048)"));
        assertTrue(script.contains("payload.stack=c(payload.stack,4096)"));
        // Deduplication key must be computed before clipping payload.message/payload.stack
        assertTrue(script.indexOf("var key=h(") < script.indexOf("payload.message=c(payload.message,2048)"));
        assertTrue(script.contains("addEventListener('error',function(event){if(sentReports>=maxReports){return;}"));
        assertTrue(script.contains("addEventListener('unhandledrejection',function(event){if(sentReports>=maxReports){return;}"));
        assertTrue(script.contains("addEventListener('securitypolicyviolation',function(event){if(sentReports>=maxReports){return;}"));
    }

    @Test
    public void sensitiveUrlPathSegmentMatchesExactParityAndReusesUnchangedPaths() {
        assertFalse(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment(null));
        assertFalse(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment(""));
        assertFalse(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("users"));
        assertFalse(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("12345"));
        assertTrue(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("123456"));
        assertTrue(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("000000"));
        assertTrue(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("123456789012345"));
        assertFalse(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("12345a"));
        assertFalse(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("abcdef012345678"));
        assertTrue(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("abcdef0123456789"));
        assertTrue(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("ABCDEF0123456789"));
        assertTrue(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("abcdef01234567890abcdef"));
        assertFalse(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("abcdef012345678g"));
        assertTrue(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("550e8400-e29b-41d4-a716-446655440000"));
        assertTrue(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("550E8400-E29B-41D4-A716-446655440000"));
        assertFalse(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("550e8400-e29b-41d4-a716-44665544000g"));
        assertFalse(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("550e840-0e29b-41d4-a716-446655440000"));
        assertFalse(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("550e8400-e29b-41d4-a716-44665544000"));
        assertFalse(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("550e8400-e29b-41d4-a716-4466554400000"));
        assertTrue(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("0123456789abcdef0123456789abcdef0123"));
        assertFalse(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("\u0660\u0661\u0662\u0663\u0664\u0665"));
        assertFalse(CapacitorUpdaterPlugin.isSensitiveUrlPathSegment("app.bundle.js"));

        assertEquals("", CapacitorUpdaterPlugin.sanitizeStatsMetadataUrlPath(null));
        assertEquals("", CapacitorUpdaterPlugin.sanitizeStatsMetadataUrlPath(""));
        final String unchangedPath = "/assets/chunks/main.js";
        assertSame(unchangedPath, CapacitorUpdaterPlugin.sanitizeStatsMetadataUrlPath(unchangedPath));
        assertEquals("/redacted/", CapacitorUpdaterPlugin.sanitizeStatsMetadataUrlPath("/123456/"));
        assertEquals("redacted", CapacitorUpdaterPlugin.sanitizeStatsMetadataUrlPath("123456"));
        assertEquals(
            "/users/redacted/orders/redacted/tokens/redacted/view",
            CapacitorUpdaterPlugin.sanitizeStatsMetadataUrlPath(
                "/users/123456/orders/550e8400-e29b-41d4-a716-446655440000/tokens/ABCDEF0123456789/view"
            )
        );
    }

    @Test
    public void webViewStatsListenerSkipsRedundantEvaluateJavascriptOnlyForMatchingWebViewAndOrigin() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final Logger logger = mock(Logger.class);
            plugin.setLoggerForTesting(logger);
            final Handler immediateHandler = mock(Handler.class);
            when(immediateHandler.post(any(Runnable.class))).thenAnswer((invocation) -> {
                invocation.getArgument(0, Runnable.class).run();
                return true;
            });
            final Field mainHandlerField = CapacitorUpdaterPlugin.class.getDeclaredField("mainHandler");
            mainHandlerField.setAccessible(true);
            mainHandlerField.set(plugin, immediateHandler);

            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(webView.getUrl()).thenReturn("https://localhost/home");
            when(bridge.getWebView()).thenReturn(webView);
            final List<com.getcapacitor.WebViewListener> listeners = new ArrayList<>();
            doAnswer((invocation) -> {
                listeners.add(invocation.getArgument(0, com.getcapacitor.WebViewListener.class));
                return null;
            })
                .when(bridge)
                .addWebViewListener(any(com.getcapacitor.WebViewListener.class));
            plugin.setBridge(bridge);

            final Method installMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("installWebViewStatsReporter");
            installMethod.setAccessible(true);
            installMethod.invoke(plugin);

            assertFalse(listeners.isEmpty());
            final com.getcapacitor.WebViewListener statsListener = listeners.get(0);
            // Initial install evaluates once.
            verify(webView, times(1)).evaluateJavascript(anyString(), isNull());

            // Simulate active DOCUMENT_START_SCRIPT registration bound to webView + https://localhost.
            final Field handlerField = CapacitorUpdaterPlugin.class.getDeclaredField("webViewStatsScriptHandler");
            handlerField.setAccessible(true);
            handlerField.set(plugin, new Object());
            final Field webViewRefField = CapacitorUpdaterPlugin.class.getDeclaredField("webViewStatsScriptWebView");
            webViewRefField.setAccessible(true);
            webViewRefField.set(plugin, new java.lang.ref.WeakReference<>(webView));
            final Field originsField = CapacitorUpdaterPlugin.class.getDeclaredField("webViewStatsScriptAllowedOrigins");
            originsField.setAccessible(true);
            originsField.set(plugin, java.util.Collections.singleton("https://localhost"));

            // Matching WebView + matching origin skips redundant evaluateJavascript.
            statsListener.onPageStarted(webView);
            statsListener.onPageLoaded(webView);
            verify(webView, times(1)).evaluateJavascript(anyString(), isNull());

            // Different WebView instance (even on same origin) MUST fall back to evaluateJavascript.
            final WebView secondWebView = mock(WebView.class);
            when(secondWebView.getUrl()).thenReturn("https://localhost/home");
            statsListener.onPageStarted(secondWebView);
            statsListener.onPageLoaded(secondWebView);
            verify(secondWebView, times(2)).evaluateJavascript(anyString(), isNull());

            // Origin change on the registered WebView MUST fall back to evaluateJavascript.
            when(webView.getUrl()).thenReturn("https://other.example.com/page");
            statsListener.onPageStarted(webView);
            statsListener.onPageLoaded(webView);
            verify(webView, times(3)).evaluateJavascript(anyString(), isNull());

            // Port change on the registered WebView MUST fall back to evaluateJavascript.
            when(webView.getUrl()).thenReturn("https://localhost:8443/page");
            statsListener.onPageStarted(webView);
            verify(webView, times(4)).evaluateJavascript(anyString(), isNull());

            // Returning to allowed origin (case-insensitive scheme/host) skips again.
            when(webView.getUrl()).thenReturn("HTTPS://LOCALHOST/settings");
            statsListener.onPageStarted(webView);
            verify(webView, times(4)).evaluateJavascript(anyString(), isNull());

            // When DOCUMENT_START_SCRIPT handler is absent, fallback evaluation runs even for matching WebView + origin.
            handlerField.set(plugin, null);
            statsListener.onPageStarted(webView);
            statsListener.onPageLoaded(webView);
            verify(webView, times(6)).evaluateJavascript(anyString(), isNull());
        }
    }

    @Test
    public void cachedDocumentStartScriptReflectionCachesHandlesOnceAndFailsGracefullyWithoutWebViewGlue() throws Exception {
        final Class<?> holder = Class.forName("ee.forgr.capacitor_updater.CapacitorUpdaterPlugin$DocumentStartScriptReflection");
        final Field availableField = holder.getDeclaredField("AVAILABLE");
        final Field featureField = holder.getDeclaredField("DOCUMENT_START_SCRIPT_FEATURE");
        final Field isSupportedField = holder.getDeclaredField("IS_FEATURE_SUPPORTED");
        final Field addScriptField = holder.getDeclaredField("ADD_DOCUMENT_START_JAVASCRIPT");
        final Field removeField = holder.getDeclaredField("SCRIPT_HANDLER_REMOVE");
        availableField.setAccessible(true);
        featureField.setAccessible(true);
        isSupportedField.setAccessible(true);
        addScriptField.setAccessible(true);
        removeField.setAccessible(true);

        assertEquals(Boolean.TRUE, availableField.get(null));
        assertEquals("DOCUMENT_START_SCRIPT", featureField.get(null));
        final Object firstIsSupported = isSupportedField.get(null);
        final Object firstAddScript = addScriptField.get(null);
        assertNotNull(firstIsSupported);
        assertNotNull(firstAddScript);
        assertNotNull(removeField.get(null));
        assertSame(firstIsSupported, isSupportedField.get(null));
        assertSame(firstAddScript, addScriptField.get(null));

        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            plugin.setLoggerForTesting(mock(Logger.class));
            final Method installReady = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "installReadyGenerationScript",
                WebView.class,
                int.class
            );
            installReady.setAccessible(true);
            assertEquals(Boolean.FALSE, installReady.invoke(plugin, mock(WebView.class), 1));
        }
    }

    @Test
    public void shakeMenuPausesOnPauseAndBackgroundAndResumesOnForegroundAndResume() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final Logger logger = mock(Logger.class);
            plugin.setLoggerForTesting(logger);
            plugin.setBridge(mock(Bridge.class));

            final ShakeMenuController controller = mock(ShakeMenuController.class);
            when(controller.usesGesture(anyString())).thenReturn(true);
            plugin.shakeMenuEnabled = true;

            final Field shakeMenuField = CapacitorUpdaterPlugin.class.getDeclaredField("shakeMenu");
            shakeMenuField.setAccessible(true);
            shakeMenuField.set(plugin, controller);

            // Pause unregisters sensor via pause()
            plugin.handleOnPause();
            verify(controller, times(1)).pause();
            verify(controller, never()).resume();

            // Resume re-registers sensor via resume()
            plugin.handleOnResume();
            verify(controller, times(1)).resume();

            // Background pauses sensor via pause()
            final Field implField = CapacitorUpdaterPlugin.class.getDeclaredField("implementation");
            implField.setAccessible(true);
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            when(updater.getCurrentBundle()).thenReturn(new BundleInfo("builtin", "1.0.0", BundleStatus.SUCCESS, "", ""));
            implField.set(plugin, updater);
            final Field delayField = CapacitorUpdaterPlugin.class.getDeclaredField("delayUpdateUtils");
            delayField.setAccessible(true);
            delayField.set(plugin, mock(DelayUpdateUtils.class));

            plugin.appMovedToBackground();
            verify(controller, times(2)).pause();

            // Foreground resumes sensor via resume()
            plugin.appMovedToForeground();
            verify(controller, times(2)).resume();
        }
    }

    @Test
    public void shakeMenuToggleCrossingPauseAndDestroyDoesNotStartOrResumeDetector() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            final Looper mainLooper = mock(Looper.class);
            when(mainLooper.getThread()).thenReturn(Thread.currentThread());
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);

            final CapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final Logger logger = mock(Logger.class);
            plugin.setLoggerForTesting(logger);
            plugin.setBridge(mock(Bridge.class));

            final java.util.ArrayDeque<Runnable> mainQueue = new java.util.ArrayDeque<>();
            final Handler queuingHandler = mock(Handler.class);
            when(queuingHandler.post(any(Runnable.class))).thenAnswer((invocation) -> {
                mainQueue.add(invocation.getArgument(0, Runnable.class));
                return true;
            });
            final Field mainHandlerField = CapacitorUpdaterPlugin.class.getDeclaredField("mainHandler");
            mainHandlerField.setAccessible(true);
            mainHandlerField.set(plugin, queuingHandler);

            final ShakeMenuController controller = mock(ShakeMenuController.class);
            when(controller.usesGesture(anyString())).thenReturn(true);
            final Field shakeMenuField = CapacitorUpdaterPlugin.class.getDeclaredField("shakeMenu");
            shakeMenuField.setAccessible(true);
            shakeMenuField.set(plugin, controller);

            // Simulate plugin-thread toggle (myLooper() != mainLooper) enabling shake menu
            looperMock.when(Looper::myLooper).thenReturn(null);
            plugin.shakeMenuEnabled = true;
            final Method syncMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("syncShakeMenuLifecycle");
            syncMethod.setAccessible(true);
            syncMethod.invoke(plugin);
            assertEquals("Off-main toggle must post to mainHandler", 1, mainQueue.size());
            verify(controller, never()).resume();

            // Main thread pauses BEFORE the queued toggle executes
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            plugin.handleOnPause();
            verify(controller, times(1)).pause();

            // Drain queued toggle on main thread: must recheck activityPaused and NOT resume
            while (!mainQueue.isEmpty()) {
                mainQueue.poll().run();
            }
            verify(controller, never()).resume();
            verify(controller, times(2)).pause();

            // Now simulate another off-main toggle racing with destroy
            looperMock.when(Looper::myLooper).thenReturn(null);
            syncMethod.invoke(plugin);
            assertEquals(1, mainQueue.size());

            // Main thread destroys plugin BEFORE queued toggle executes
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            final Method destroyMethod = CapacitorUpdaterPlugin.class.getDeclaredMethod("handleOnDestroyInternal");
            destroyMethod.setAccessible(true);
            destroyMethod.invoke(plugin);
            verify(controller, times(1)).stop();
            assertNull(shakeMenuField.get(plugin));

            // Even if the stale queued runnable runs after destroy, it must NOT start or resume
            while (!mainQueue.isEmpty()) {
                mainQueue.poll().run();
            }
            verify(controller, never()).resume();
            assertNull(shakeMenuField.get(plugin));
        }
    }

    // BundleInfo Tests

    @Test
    public void testBundleInfoInitialization() {
        BundleInfo bundleInfo = new BundleInfo("test-id", "1.0.0", BundleStatus.PENDING, new Date(), "abc123");

        assertEquals("test-id", bundleInfo.getId());
        assertEquals("1.0.0", bundleInfo.getVersionName());
        assertEquals(BundleStatus.PENDING, bundleInfo.getStatus());
        assertEquals("abc123", bundleInfo.getChecksum());
    }

    @Test
    public void testBundleInfoBuiltin() {
        BundleInfo bundleInfo = new BundleInfo(
            BundleInfo.ID_BUILTIN,
            "1.0.0",
            BundleStatus.SUCCESS,
            BundleInfo.DOWNLOADED_BUILTIN,
            "abc123"
        );

        assertTrue(bundleInfo.isBuiltin());
        assertFalse(bundleInfo.isUnknown());
    }

    @Test
    public void testBundleInfoUnknown() {
        BundleInfo bundleInfo = new BundleInfo(
            BundleInfo.VERSION_UNKNOWN,
            "1.0.0",
            BundleStatus.SUCCESS,
            BundleInfo.DOWNLOADED_BUILTIN,
            "abc123"
        );

        assertTrue(bundleInfo.isUnknown());
        assertFalse(bundleInfo.isBuiltin());
    }

    @Test
    public void testBundleInfoErrorStatus() {
        BundleInfo bundleInfo = new BundleInfo("test-id", "1.0.0", BundleStatus.ERROR, new Date(), "abc123");

        assertTrue(bundleInfo.isErrorStatus());
        assertFalse(bundleInfo.isDeleted());
    }

    @Test
    public void testBundleInfoDeleted() {
        BundleInfo bundleInfo = new BundleInfo("test-id", "1.0.0", BundleStatus.DELETED, new Date(), "abc123");

        assertTrue(bundleInfo.isDeleted());
        assertFalse(bundleInfo.isErrorStatus());
    }

    @Test
    public void testBundleInfoIsDownloaded() {
        BundleInfo bundleInfo = new BundleInfo("test-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");

        assertTrue(bundleInfo.isDownloaded());

        BundleInfo builtinBundle = new BundleInfo(BundleInfo.ID_BUILTIN, "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");

        assertFalse(builtinBundle.isDownloaded());
    }

    @Test
    public void testBundleInfoSetters() {
        BundleInfo original = new BundleInfo("test-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");

        BundleInfo withNewChecksum = original.setChecksum("new-checksum");
        assertEquals("new-checksum", withNewChecksum.getChecksum());
        assertEquals("test-id", withNewChecksum.getId());

        BundleInfo withNewId = original.setId("new-id");
        assertEquals("new-id", withNewId.getId());
        assertEquals("abc123", withNewId.getChecksum());

        BundleInfo withNewStatus = original.setStatus(BundleStatus.ERROR);
        assertEquals(BundleStatus.ERROR, withNewStatus.getStatus());
    }

    @Test
    public void testBundleInfoCopyConstructor() {
        BundleInfo original = new BundleInfo("test-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");

        BundleInfo copy = new BundleInfo(original);

        assertEquals(original.getId(), copy.getId());
        assertEquals(original.getVersionName(), copy.getVersionName());
        assertEquals(original.getStatus(), copy.getStatus());
        assertEquals(original.getChecksum(), copy.getChecksum());
    }

    // BundleStatus Tests

    @Test
    public void testBundleStatusToString() {
        assertEquals("success", BundleStatus.SUCCESS.toString());
        assertEquals("error", BundleStatus.ERROR.toString());
        assertEquals("pending", BundleStatus.PENDING.toString());
        assertEquals("deleted", BundleStatus.DELETED.toString());
        assertEquals("deleting", BundleStatus.DELETING.toString());
        assertEquals("downloading", BundleStatus.DOWNLOADING.toString());
    }

    @Test
    public void testBundleStatusFromString() {
        assertEquals(BundleStatus.SUCCESS, BundleStatus.fromString("success"));
        assertEquals(BundleStatus.ERROR, BundleStatus.fromString("error"));
        assertEquals(BundleStatus.PENDING, BundleStatus.fromString("pending"));
        assertEquals(BundleStatus.DELETED, BundleStatus.fromString("deleted"));
        assertEquals(BundleStatus.DELETING, BundleStatus.fromString("deleting"));
        assertEquals(BundleStatus.DOWNLOADING, BundleStatus.fromString("downloading"));

        // Test null/empty string returns PENDING
        assertEquals(BundleStatus.PENDING, BundleStatus.fromString(null));
        assertEquals(BundleStatus.PENDING, BundleStatus.fromString(""));

        // Test invalid string returns null
        assertNull(BundleStatus.fromString("invalid"));
    }

    // Version Comparison Tests

    @Test
    public void testVersionComparison() {
        Version version1 = new Version("1.0.0");
        Version version2 = new Version("1.0.1");
        Version version3 = new Version("2.0.0");
        Version version4 = new Version("1.0.0");

        assertTrue(version1.isLowerThan(version2));
        assertTrue(version2.isLowerThan(version3));
        assertTrue(version1.isEqual(version4));
        assertFalse(version3.isLowerThan(version1));
    }

    @Test
    public void testVersionIsAtLeast() {
        Version version1 = new Version("1.0.0");
        Version version2 = new Version("1.0.1");

        assertTrue(version2.isAtLeast("1.0.0"));
        assertTrue(version2.isAtLeast("1.0.1"));
        assertFalse(version1.isAtLeast("1.0.1"));
    }

    // Edge Cases Tests

    @Test
    public void testBundleInfoWithNullValues() {
        BundleInfo bundleInfo = new BundleInfo(null, null, null, (String) null, null);

        assertNotNull(bundleInfo.getId());
        assertNotNull(bundleInfo.getStatus());
        assertNotNull(bundleInfo.getChecksum());
    }

    @Test
    public void testLargeDataHandling() {
        // Create a large string
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10000; i++) {
            sb.append("test-data-");
        }
        String largeData = sb.toString();

        BundleInfo bundleInfo = new BundleInfo("test-id", largeData, BundleStatus.SUCCESS, new Date(), largeData);

        assertNotNull(bundleInfo);
        assertEquals(largeData, bundleInfo.getVersionName());
        assertEquals(largeData, bundleInfo.getChecksum());
    }

    @Test
    public void testBuildUserAgentUsesUnknownForNullOrEmptyValues() {
        assertEquals("CapacitorUpdater/unknown (unknown) android/unknown", DownloadService.buildUserAgent("", null, ""));
    }

    @Test
    public void testBuildUserAgentMatchesExpectedAndroidFormat() {
        assertEquals(
            "CapacitorUpdater/8.43.9 (app.capgo.test) android/16",
            DownloadService.buildUserAgent("app.capgo.test", "8.43.9", "16")
        );
    }

    @Test
    public void testShouldResetForForeignBundleWhenPathIsSetButBundleIsNotStored() {
        assertTrue(CapgoUpdater.shouldResetForForeignBundle("/data/user/0/app/files/versions/abc123", false, false));
    }

    @Test
    public void testShouldNotResetForForeignBundleWhenBundleIsBuiltin() {
        assertFalse(CapgoUpdater.shouldResetForForeignBundle("public", true, false));
    }

    @Test
    public void testShouldNotResetForForeignBundleWhenBundleIsStored() {
        assertFalse(CapgoUpdater.shouldResetForForeignBundle("/data/user/0/app/files/versions/abc123", false, true));
    }

    @Test
    public void testGetBackgroundRunnerLabelFromConfigExtractsLabel() {
        final String config =
            "{\"plugins\":{\"BackgroundRunner\":{\"label\":\"com.example.runner\",\"src\":\"runner.js\",\"autoStart\":true}}}";

        assertEquals("com.example.runner", CapgoUpdater.getBackgroundRunnerLabelFromConfig(config));
    }

    @Test
    public void testGetBackgroundRunnerLabelFromConfigReturnsNullWhenMissing() {
        final String config = "{\"plugins\":{\"CapacitorUpdater\":{\"autoUpdate\":true}}}";

        assertNull(CapgoUpdater.getBackgroundRunnerLabelFromConfig(config));
    }

    @Test
    public void testGetBackgroundRunnerLabelFromConfigReturnsNullForBlankLabel() {
        final String config = "{\"plugins\":{\"BackgroundRunner\":{\"label\":\"  \",\"src\":\"runner.js\"}}}";

        assertNull(CapgoUpdater.getBackgroundRunnerLabelFromConfig(config));
    }

    @Test
    public void testGetBackgroundRunnerWorkConfigFromConfigParsesScheduleFields() {
        final String config =
            "{\"plugins\":{\"BackgroundRunner\":{\"label\":\"com.example.runner\",\"src\":\"runner.js\",\"event\":\"myEvent\",\"autoStart\":true,\"repeat\":true,\"interval\":15}}}";

        final CapgoUpdater.BackgroundRunnerWorkConfig parsed = CapgoUpdater.getBackgroundRunnerWorkConfigFromConfig(config);

        assertNotNull(parsed);
        assertEquals("com.example.runner", parsed.label);
        assertEquals("runner.js", parsed.src);
        assertEquals("myEvent", parsed.event);
        assertTrue(parsed.autoStart);
        assertTrue(parsed.repeat);
        assertEquals(15, parsed.interval);
    }

    @Test
    public void testGetBundleInfoBuiltinReturnsVersionBuildWhenPresent() {
        CapgoUpdater updater = new CapgoUpdater(null);
        updater.versionBuild = "1.2.3";

        BundleInfo bundleInfo = updater.getBundleInfo(BundleInfo.ID_BUILTIN);

        assertEquals(BundleInfo.ID_BUILTIN, bundleInfo.getId());
        assertEquals("1.2.3", bundleInfo.getVersionName());
        assertEquals(BundleStatus.SUCCESS, bundleInfo.getStatus());
    }

    @Test
    public void testGetBundleInfoBuiltinHandlesNullVersionBuild() {
        CapgoUpdater updater = new CapgoUpdater(null);
        updater.versionBuild = null;

        BundleInfo bundleInfo = updater.getBundleInfo(BundleInfo.ID_BUILTIN);

        assertEquals(BundleInfo.ID_BUILTIN, bundleInfo.getId());
        assertEquals(BundleInfo.ID_BUILTIN, bundleInfo.getVersionName());
        assertEquals(BundleStatus.SUCCESS, bundleInfo.getStatus());
    }

    @Test
    public void testGetStoredNativeBuildVersionFallsBackToLegacyKey() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final SharedPreferences prefs = mock(SharedPreferences.class);

            setPrivateField(plugin, "prefs", prefs);
            when(prefs.getString("LatestNativeBuildVersion", "")).thenReturn("");
            when(prefs.getString("LatestVersionNative", "")).thenReturn("7");

            assertEquals("7", plugin.getStoredNativeBuildVersion());
        }
    }

    @Test
    public void testPersistCurrentNativeBuildVersionWritesCurrentBuildKey() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);

            setPrivateField(plugin, "editor", editor);
            setPrivateField(plugin, "currentBuildVersion", "8");
            when(editor.putString("LatestNativeBuildVersion", "8")).thenReturn(editor);

            plugin.persistCurrentNativeBuildVersion();

            verify(editor).putString("LatestNativeBuildVersion", "8");
            verify(editor).apply();
        }
    }

    @Test
    public void testPersistCurrentNativeBuildVersionSkipsPendingDefaultChannelCleanup() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            plugin.setLoggerForTesting(mock(Logger.class));
            final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);

            setPrivateField(plugin, "editor", editor);
            setPrivateField(plugin, "currentBuildVersion", "8");
            setPrivateField(plugin, "defaultChannelCleanupMustRetry", true);

            plugin.persistCurrentNativeBuildVersion();

            verify(editor, never()).putString(anyString(), anyString());
            verify(editor, never()).apply();
        }
    }

    @Test
    public void testReportNativeVersionStatsPersistsFirstSnapshotWithoutEvent() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final PendingReloadFinalizeCapgoUpdater updater = new PendingReloadFinalizeCapgoUpdater();
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);

            plugin.implementation = updater;
            setPrivateField(plugin, "prefs", prefs);
            setPrivateField(plugin, "editor", editor);
            when(prefs.getString("CapacitorUpdater.lastVersionOs", "")).thenReturn("");
            when(prefs.getString("CapacitorUpdater.lastVersionBuild", "")).thenReturn("");
            when(prefs.getString("CapacitorUpdater.lastVersionCode", "")).thenReturn("");

            plugin.reportNativeVersionStatsIfChanged("1.0.0", "100", "14");

            assertTrue(updater.sentStatsActions.isEmpty());
            verify(editor).putString("CapacitorUpdater.lastVersionOs", "14");
            verify(editor).putString("CapacitorUpdater.lastVersionBuild", "1.0.0");
            verify(editor).putString("CapacitorUpdater.lastVersionCode", "100");
            verify(editor).apply();
        }
    }

    @Test
    public void testReportNativeVersionStatsSendsChangedOsAndNativeVersionEvents() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final PendingReloadFinalizeCapgoUpdater updater = new PendingReloadFinalizeCapgoUpdater();
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);

            plugin.implementation = updater;
            setPrivateField(plugin, "prefs", prefs);
            setPrivateField(plugin, "editor", editor);
            when(prefs.getString("CapacitorUpdater.lastVersionOs", "")).thenReturn("13");
            when(prefs.getString("CapacitorUpdater.lastVersionBuild", "")).thenReturn("1.0.0");
            when(prefs.getString("CapacitorUpdater.lastVersionCode", "")).thenReturn("100");

            plugin.reportNativeVersionStatsIfChanged("1.1.0", "101", "14");

            assertEquals(List.of("os_version_changed", "native_app_version_changed"), updater.sentStatsActions);
            assertEquals("13", updater.sentStatsMetadata.get(0).get("previous_version_os"));
            assertEquals("14", updater.sentStatsMetadata.get(0).get("current_version_os"));
            assertEquals("1.0.0", updater.sentStatsMetadata.get(1).get("previous_version_build"));
            assertEquals("1.1.0", updater.sentStatsMetadata.get(1).get("current_version_build"));
            assertEquals("100", updater.sentStatsMetadata.get(1).get("previous_version_code"));
            assertEquals("101", updater.sentStatsMetadata.get(1).get("current_version_code"));
            verify(editor).putString("CapacitorUpdater.lastVersionOs", "14");
            verify(editor).putString("CapacitorUpdater.lastVersionBuild", "1.1.0");
            verify(editor).putString("CapacitorUpdater.lastVersionCode", "101");
            verify(editor, times(2)).apply();
        }
    }

    @Test
    public void testReportNativeVersionStatsKeepsChangedSnapshotPendingUntilStatsAck() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final PendingReloadFinalizeCapgoUpdater updater = new PendingReloadFinalizeCapgoUpdater();
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
            updater.acknowledgeStats = false;

            plugin.implementation = updater;
            setPrivateField(plugin, "prefs", prefs);
            setPrivateField(plugin, "editor", editor);
            when(prefs.getString("CapacitorUpdater.lastVersionOs", "")).thenReturn("13");
            when(prefs.getString("CapacitorUpdater.lastVersionBuild", "")).thenReturn("1.0.0");
            when(prefs.getString("CapacitorUpdater.lastVersionCode", "")).thenReturn("100");

            plugin.reportNativeVersionStatsIfChanged("1.1.0", "101", "14");

            assertEquals(List.of("os_version_changed", "native_app_version_changed"), updater.sentStatsActions);
            verify(editor, never()).putString("CapacitorUpdater.lastVersionOs", "14");
            verify(editor, never()).putString("CapacitorUpdater.lastVersionBuild", "1.1.0");
            verify(editor, never()).putString("CapacitorUpdater.lastVersionCode", "101");
            verify(editor, never()).apply();
        }
    }

    @Test
    public void testAutoResetFallsBackToLegacyNativeBuildVersionKey() throws Exception {
        final String bundleId = "legacy-bundle-id";
        final Path tempDir = createExistingBundleDirectory("capgo-autoreset", bundleId);
        final Path bundleDir = tempDir.resolve("versions").resolve(bundleId);

        final AutoResetNativeVersionCapgoUpdater updater = new AutoResetNativeVersionCapgoUpdater();
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        final BundleInfo storedBundle = new BundleInfo(bundleId, "1.0.0", BundleStatus.SUCCESS, new Date(), "checksum");

        updater.documentsDir = tempDir.toFile();
        updater.CAP_SERVER_PATH = "server-path";
        updater.prefs = prefs;
        updater.editor = editor;

        when(prefs.getString("server-path", "public")).thenReturn(bundleDir.toString());
        when(prefs.getString("server-path", null)).thenReturn(bundleDir.toString());
        when(prefs.contains(bundleId + "_info")).thenReturn(true);
        when(prefs.getString(bundleId + "_info", "")).thenReturn(storedBundle.toString());
        when(prefs.getString("LatestNativeBuildVersion", "")).thenReturn("");
        when(prefs.getString("LatestVersionNative", "")).thenReturn("7");

        updater.autoReset("8");

        assertTrue(updater.resetCalled);
    }

    @Test
    public void testAutoResetSkipsNativeBuildVersionResetWhenDisabled() throws Exception {
        final String bundleId = "legacy-bundle-id";
        final Path tempDir = createExistingBundleDirectory("capgo-autoreset-disabled", bundleId);
        final Path bundleDir = tempDir.resolve("versions").resolve(bundleId);

        final AutoResetNativeVersionCapgoUpdater updater = new AutoResetNativeVersionCapgoUpdater();
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final BundleInfo storedBundle = new BundleInfo(bundleId, "1.0.0", BundleStatus.SUCCESS, new Date(), "checksum");

        updater.documentsDir = tempDir.toFile();
        updater.CAP_SERVER_PATH = "server-path";
        updater.prefs = prefs;

        when(prefs.getString("server-path", "public")).thenReturn(bundleDir.toString());
        when(prefs.getString("server-path", null)).thenReturn(bundleDir.toString());
        when(prefs.contains(bundleId + "_info")).thenReturn(true);
        when(prefs.getString(bundleId + "_info", "")).thenReturn(storedBundle.toString());
        when(prefs.getString("LatestNativeBuildVersion", "")).thenReturn("");
        when(prefs.getString("LatestVersionNative", "")).thenReturn("7");

        updater.autoReset("8", false);

        assertFalse(updater.resetCalled);
    }

    @Test
    public void testAppLaunchStartUsesPostResetBuiltinVersionAfterNativeBuildChange() throws Exception {
        final String bundleId = "legacy-bundle-id";
        final Path tempDir = createExistingBundleDirectory("capgo-launch-start", bundleId);
        final Path bundleDir = tempDir.resolve("versions").resolve(bundleId);

        final LaunchStartAfterNativeResetCapgoUpdater updater = new LaunchStartAfterNativeResetCapgoUpdater();
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final BundleInfo storedBundle = new BundleInfo(bundleId, "2.8.35", BundleStatus.SUCCESS, new Date(), "checksum");

        updater.documentsDir = tempDir.toFile();
        updater.CAP_SERVER_PATH = "server-path";
        updater.prefs = prefs;

        when(prefs.getString("server-path", "public")).thenReturn(bundleDir.toString());
        when(prefs.getString("server-path", null)).thenReturn(bundleDir.toString());
        when(prefs.contains(bundleId + "_info")).thenReturn(true);
        when(prefs.getString(bundleId + "_info", "")).thenReturn(storedBundle.toString());
        when(prefs.getString("LatestNativeBuildVersion", "")).thenReturn("9");
        when(prefs.getString("LatestVersionNative", "")).thenReturn("9");

        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            plugin.implementation = updater;
            plugin.setCurrentBuildVersionForTesting("15");
            plugin.resetStartupBundleAndReportAppLaunchStartForTesting(true, true);

            assertEquals("app_launch_start", updater.lastStatsAction);
            assertEquals("builtin", updater.lastStatsVersionName);
            assertEquals("plugin_load", updater.lastStatsMetadata.get("source"));
            assertNotNull(updater.lastStatsMetadata.get("launch_started_at"));
        }
    }

    @Test
    public void testShouldConsumeOnLaunchDirectUpdateForOnLaunchAttempt() {
        assertTrue(CapacitorUpdaterPlugin.shouldConsumeOnLaunchDirectUpdate("onLaunch", true));
    }

    @Test
    public void testShouldNotConsumeOnLaunchDirectUpdateForNonLaunchAttempt() {
        assertFalse(CapacitorUpdaterPlugin.shouldConsumeOnLaunchDirectUpdate("onLaunch", false));
    }

    @Test
    public void testShouldNotConsumeOnLaunchDirectUpdateForOtherModes() {
        assertFalse(CapacitorUpdaterPlugin.shouldConsumeOnLaunchDirectUpdate("always", true));
        assertFalse(CapacitorUpdaterPlugin.shouldConsumeOnLaunchDirectUpdate("atInstall", true));
        assertFalse(CapacitorUpdaterPlugin.shouldConsumeOnLaunchDirectUpdate("false", true));
    }

    @Test
    public void testEmitLaunchDownloadReadyNotifiesAppReady() {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            plugin.setLoggerForTesting(mock(Logger.class));
            final BundleInfo bundle = new BundleInfo("bundleB001", "2.0.0", BundleStatus.PENDING, new Date(), "checksum");

            plugin.emitLaunchDownloadReady(bundle, "update downloaded, will install next background");

            assertTrue(plugin.hasNotifiedEvent("appReady"));
            assertEquals("update downloaded, will install next background", plugin.getNotifiedEventPayload("appReady").getString("status"));
            assertFalse(plugin.hasNotifiedEvent("downloadFailed"));
        }
    }

    @Test
    public void testLaunchDownloadReadyIsEmittedWhenBackgroundDownloadSettles() {
        assertTrue(CapgoUpdater.shouldNotifyLaunchDownloadReady(false, true, false, false));
        assertEquals("update downloaded, will install next background", CapgoUpdater.launchDownloadReadyStatus(true, true));
        assertEquals("update downloaded, autoUpdate onlyDownload", CapgoUpdater.launchDownloadReadyStatus(true, false));
    }

    @Test
    public void testLaunchDownloadReadyIsEmittedWhenBackgroundDownloadFails() {
        assertTrue(CapgoUpdater.shouldNotifyLaunchDownloadReady(false, false, false, false));
        assertEquals("Error downloading file", CapgoUpdater.launchDownloadReadyStatus(false, true));
    }

    @Test
    public void testLaunchDownloadReadyIsSkippedForAwaitedDirectAndPreviewDownloads() {
        assertFalse(CapgoUpdater.shouldNotifyLaunchDownloadReady(true, true, false, false));
        assertFalse(CapgoUpdater.shouldNotifyLaunchDownloadReady(true, false, false, false));
        assertFalse(CapgoUpdater.shouldNotifyLaunchDownloadReady(false, true, true, false));
        assertFalse(CapgoUpdater.shouldNotifyLaunchDownloadReady(false, true, false, true));
    }

    @Test
    public void testDownloadOrphanedByAKilledProcessIsRestarted() {
        assertTrue(CapgoUpdater.shouldRestartOrphanedDownload(false));
        assertFalse(CapgoUpdater.shouldRestartOrphanedDownload(true));
    }

    @Test
    public void testShouldRetryDownloadForIncompleteExistingBundles() {
        final BundleInfo pendingQueued = new BundleInfo("pending-id", "2.0.0", BundleStatus.PENDING, new Date(), "abc123");
        final BundleInfo pendingStale = new BundleInfo("pending-stale", "2.0.0", BundleStatus.PENDING, new Date(), "abc123");
        final BundleInfo downloading = new BundleInfo("downloading-id", "2.0.0", BundleStatus.DOWNLOADING, new Date(), "");
        final BundleInfo deleting = new BundleInfo("deleting-id", "2.0.0", BundleStatus.DELETING, new Date(), "");
        final BundleInfo deleted = new BundleInfo("deleted-id", "2.0.0", BundleStatus.DELETED, new Date(), "");
        final BundleInfo interruptedError = new BundleInfo("error-id", "2.0.0", BundleStatus.ERROR, new Date(), "");

        assertFalse(CapgoUpdater.shouldRetryDownloadForExistingBundle(pendingQueued, true, 0, false, false, false, true));
        assertFalse(CapgoUpdater.shouldRetryDownloadForExistingBundle(pendingStale, true, 0, false, false, false, false));
        assertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(pendingStale, false, 0, false, false, false, false));
        assertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(downloading, false, 0, false, false, false, false));
        assertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(deleting, false, 0, false, false, false, false));
        assertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(deleted, false, 0, false, false, false, false));
        assertFalse(
            CapgoUpdater.shouldRetryDownloadForExistingBundle(
                downloading,
                false,
                CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES,
                false,
                false,
                false,
                false
            )
        );
        assertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(interruptedError, false, 0, false, false, false, false));
        assertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(interruptedError, false, 0, true, false, false, false));
        assertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(interruptedError, false, 0, false, true, false, false));
        assertFalse(
            CapgoUpdater.shouldRetryDownloadForExistingBundle(
                interruptedError,
                false,
                CapgoUpdater.MAX_INCOMPLETE_DOWNLOAD_RETRIES,
                false,
                true,
                false,
                false
            )
        );
        assertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(interruptedError, false, 0, true, true, false, false));
        // A later attempt interrupted after its files landed stays retryable despite an older integrity block,
        // while an on-disk ERROR row without an interruption marker stays blocked.
        assertTrue(CapgoUpdater.shouldRetryDownloadForExistingBundle(interruptedError, true, 1, true, true, false, false));
        assertFalse(CapgoUpdater.shouldRetryDownloadForExistingBundle(interruptedError, true, 1, true, false, false, false));
    }

    @Test
    public void testInterruptedDownloadingBundleRetriesDespiteVersionInProgress() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            plugin.setVersionDownloadInProgressForTesting(true);
            plugin.setLoggerForTesting(mock(Logger.class));

            final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class, RETURNS_SELF);
            final Map<String, Boolean> boolStore = new HashMap<>();
            updater.prefs = prefs;
            updater.editor = editor;
            when(prefs.getString(anyString(), nullable(String.class))).thenAnswer((inv) -> inv.getArgument(1));
            when(prefs.getInt(anyString(), anyInt())).thenAnswer((inv) -> inv.getArgument(1));
            when(prefs.getBoolean(anyString(), anyBoolean())).thenAnswer((inv) ->
                boolStore.getOrDefault(inv.getArgument(0), (Boolean) inv.getArgument(1))
            );
            when(editor.putBoolean(anyString(), anyBoolean())).thenAnswer((inv) -> {
                boolStore.put(inv.getArgument(0), inv.getArgument(1));
                return editor;
            });
            when(editor.commit()).thenReturn(true);

            final Field prefsField = CapacitorUpdaterPlugin.class.getDeclaredField("prefs");
            prefsField.setAccessible(true);
            prefsField.set(plugin, prefs);

            plugin.implementation = updater;
            final String bundleId = "downloading-id";
            updater.markInterruptedDownloadBundle(bundleId);

            final BundleInfo downloading = new BundleInfo(bundleId, "2.0.0", BundleStatus.DOWNLOADING, new Date(), "");
            final BundleInfo current = new BundleInfo("current-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");

            assertTrue(plugin.shouldRetryIncompleteDownloadForTesting(downloading, "2.0.0", current));

            final BundleInfo otherDownloading = new BundleInfo("other-id", "2.0.0", BundleStatus.DOWNLOADING, new Date(), "");
            assertFalse(plugin.shouldRetryIncompleteDownloadForTesting(otherDownloading, "2.0.0", current));
        }
    }

    @Test
    public void testRetryingDirectLaunchDownloadReleasesTheLaunch() {
        assertTrue(CapgoUpdater.shouldReleaseLaunchWhileRetrying(false, true, true, false));
    }

    @Test
    public void testRetryingDownloadKeepsWaitingOutsideDirectLaunchInstalls() {
        assertFalse(CapgoUpdater.shouldReleaseLaunchWhileRetrying(true, true, true, false));
        assertFalse(CapgoUpdater.shouldReleaseLaunchWhileRetrying(false, false, true, false));
        assertFalse(CapgoUpdater.shouldReleaseLaunchWhileRetrying(false, true, false, false));
        assertFalse(CapgoUpdater.shouldReleaseLaunchWhileRetrying(false, true, true, true));
    }

    @Test
    public void testPeriodCheckDelayZeroDisablesPeriodicChecks() {
        assertEquals(0, CapacitorUpdaterPlugin.normalizedPeriodCheckDelayMs(0));
    }

    @Test
    public void testPeriodCheckDelayNegativeDisablesPeriodicChecks() {
        assertEquals(0, CapacitorUpdaterPlugin.normalizedPeriodCheckDelayMs(-1));
    }

    @Test
    public void testPeriodCheckDelayBelowMinimumClampsToTenMinutes() {
        assertEquals(600_000, CapacitorUpdaterPlugin.normalizedPeriodCheckDelayMs(1));
        assertEquals(600_000, CapacitorUpdaterPlugin.normalizedPeriodCheckDelayMs(599));
    }

    @Test
    public void testPeriodCheckDelayAtMinimumIsAllowed() {
        assertEquals(600_000, CapacitorUpdaterPlugin.normalizedPeriodCheckDelayMs(600));
    }

    @Test
    public void testPeriodCheckDelayAboveMinimumIsPreserved() {
        assertEquals(3_600_000, CapacitorUpdaterPlugin.normalizedPeriodCheckDelayMs(3600));
    }

    @Test
    public void testPeriodCheckDelayOverflowClampsToMaxInt() {
        assertEquals(Integer.MAX_VALUE, CapacitorUpdaterPlugin.normalizedPeriodCheckDelayMs(Integer.MAX_VALUE));
    }

    @Test
    public void testCheckRevertSkipsRollbackDuringPreviewSession() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.currentBundle = new BundleInfo("preview-id", "preview", BundleStatus.PENDING, new Date(), "preview");

            plugin.implementation = updater;
            plugin.previewSessionEnabled = true;
            plugin.setLoggerForTesting(mock(Logger.class));

            invokeCheckRevert(plugin);

            assertFalse(updater.resetCalled);
            assertFalse(plugin.hasNotifiedEvent("updateFailed"));
        }
    }

    @Test
    public void testCheckRevertSkipsRollbackDuringPreviewTransition() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.currentBundle = new BundleInfo("preview-id", "preview", BundleStatus.PENDING, new Date(), "preview");
            updater.previewSession = true;

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            invokeCheckRevert(plugin);

            assertFalse(updater.resetCalled);
            assertFalse(plugin.hasNotifiedEvent("updateFailed"));
        }
    }

    private void runCheckRevert(final RevertStatusCapgoUpdater updater) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final SuccessOnReloadPlugin plugin = new SuccessOnReloadPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            invokeCheckRevert(plugin);
        }
    }

    private static void invokeCheckRevert(final CapacitorUpdaterPlugin plugin) throws Exception {
        final Method method = CapacitorUpdaterPlugin.class.getDeclaredMethod("checkRevert", BundleInfo.class);
        method.setAccessible(true);
        method.invoke(plugin, plugin.implementation.getCurrentBundle());
    }

    @Test
    public void testCheckRevertDoesNotOverwriteSuccessWhenResetTargetIsSameBundle() throws Exception {
        final BundleInfo pending = new BundleInfo("bundleB001", "2.0.0", BundleStatus.PENDING, new Date(), "checksum");
        final RevertStatusCapgoUpdater updater = new RevertStatusCapgoUpdater();
        updater.active = pending;
        updater.bundles.put(pending.getId(), pending);
        updater.fallbackBundle = pending;
        updater.promoteCurrentToSuccessOnReload = true;

        this.runCheckRevert(updater);

        assertEquals(BundleStatus.SUCCESS, updater.getBundleInfo(pending.getId()).getStatus());
        assertFalse(updater.savedStatuses.contains(BundleStatus.DELETING));
    }

    @Test
    public void testCheckRevertDoesNotMarkCurrentBundleDeletingWhenReadyTimesOut() throws Exception {
        final BundleInfo pending = new BundleInfo("bundleB001", "2.0.0", BundleStatus.PENDING, new Date(), "checksum");
        final RevertStatusCapgoUpdater updater = new RevertStatusCapgoUpdater();
        updater.active = pending;
        updater.bundles.put(pending.getId(), pending);
        updater.fallbackBundle = pending;

        this.runCheckRevert(updater);

        assertEquals(BundleStatus.ERROR, updater.getBundleInfo(pending.getId()).getStatus());
        assertFalse(updater.savedStatuses.contains(BundleStatus.DELETING));
    }

    @Test
    public void testCheckRevertStillDeletesADifferentFailedBundle() throws Exception {
        final BundleInfo pending = new BundleInfo("bundleB001", "2.0.0", BundleStatus.PENDING, new Date(), "checksum");
        final BundleInfo fallback = new BundleInfo("fallback01", "1.0.0", BundleStatus.SUCCESS, new Date(), "checksum");
        final RevertStatusCapgoUpdater updater = new RevertStatusCapgoUpdater();
        updater.active = pending;
        updater.bundles.put(pending.getId(), pending);
        updater.fallbackBundle = fallback;
        updater.promoteCurrentToSuccessOnReload = true;

        this.runCheckRevert(updater);

        assertEquals(BundleStatus.DELETING, updater.getBundleInfo(pending.getId()).getStatus());
        assertEquals(BundleStatus.SUCCESS, updater.getBundleInfo(fallback.getId()).getStatus());
        assertTrue(updater.savedStatuses.contains(BundleStatus.DELETING));
    }

    @Test
    public void testSetNextBundleOnCurrentSuccessIsNoOp() throws Exception {
        final String currentId = "bundleB001";
        final String otherId = "bundleC002";
        final Path tempDir = createExistingBundleDirectory("capgo-next-current", currentId);
        final Path otherDir = tempDir.resolve("versions").resolve(otherId);
        Files.createDirectories(otherDir);
        Files.write(otherDir.resolve("index.html"), "<html></html>".getBytes(StandardCharsets.UTF_8));
        otherDir.toFile().deleteOnExit();

        final Map<String, String> store = new HashMap<>();
        store.put("server-path", tempDir.resolve("versions").resolve(currentId).toString());
        store.put(currentId + "_info", new BundleInfo(currentId, "2.0.0", BundleStatus.SUCCESS, new Date(), "checksum").toString());
        store.put(otherId + "_info", new BundleInfo(otherId, "3.0.0", BundleStatus.SUCCESS, new Date(), "checksum").toString());

        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        updater.documentsDir = tempDir.toFile();
        updater.CAP_SERVER_PATH = "server-path";
        updater.prefs = prefs;
        updater.editor = editor;
        updater.statsUrl = "";

        when(prefs.getString(anyString(), any())).thenAnswer((inv) -> store.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        when(editor.putString(anyString(), anyString())).thenAnswer((inv) -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return editor;
        });
        when(editor.commit()).thenReturn(true);

        assertTrue(updater.setNextBundle(currentId));
        assertEquals(BundleStatus.SUCCESS, BundleInfo.fromJSON(store.get(currentId + "_info")).getStatus());
        assertFalse(store.containsKey("nextVersion"));

        assertTrue(updater.setNextBundle(otherId));
        assertEquals(otherId, store.get("nextVersion"));
        assertEquals(BundleStatus.PENDING, BundleInfo.fromJSON(store.get(otherId + "_info")).getStatus());
        assertEquals(BundleStatus.SUCCESS, BundleInfo.fromJSON(store.get(currentId + "_info")).getStatus());
    }

    @Test
    public void testClearingInstalledBundleCannotEraseConcurrentQueueWrite() throws Exception {
        assertClearingInstalledBundleCannotEraseConcurrentQueueWrite(false);
    }

    @Test
    public void testClearingInstalledBundleCannotEraseAnotherUpdatersQueueWrite() throws Exception {
        assertClearingInstalledBundleCannotEraseConcurrentQueueWrite(true);
    }

    private void assertClearingInstalledBundleCannotEraseConcurrentQueueWrite(final boolean separateUpdater) throws Exception {
        final String firstId = "bundleB001";
        final String newerId = "bundleC002";
        final Path tempDir = createExistingBundleDirectory("capgo-next-clear", firstId);
        final Path newerDir = tempDir.resolve("versions").resolve(newerId);
        Files.createDirectories(newerDir);
        final Path newerIndex = Files.write(newerDir.resolve("index.html"), "<html></html>".getBytes(StandardCharsets.UTF_8));
        newerDir.toFile().deleteOnExit();
        newerIndex.toFile().deleteOnExit();
        final Map<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
        for (String id : new String[] { firstId, newerId }) {
            store.put(id + "_info", new BundleInfo(id, id, BundleStatus.PENDING, new Date(), "checksum").toString());
        }
        final CountDownLatch clearReached = new CountDownLatch(1);
        final CountDownLatch finishClear = new CountDownLatch(1);
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            public BundleInfo getNextBundle() {
                final BundleInfo next = super.getNextBundle();
                if (next != null && firstId.equals(next.getId())) {
                    clearReached.countDown();
                    try {
                        assertTrue(finishClear.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(error);
                    }
                }
                return next;
            }
        };
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        updater.documentsDir = tempDir.toFile();
        updater.CAP_SERVER_PATH = "server-path";
        updater.prefs = prefs;
        updater.editor = editor;
        final CapgoUpdater writerUpdater = separateUpdater ? new CapgoUpdater(mock(Logger.class)) : updater;
        writerUpdater.documentsDir = tempDir.toFile();
        writerUpdater.CAP_SERVER_PATH = "server-path";
        writerUpdater.prefs = prefs;
        writerUpdater.editor = editor;
        when(prefs.getString(anyString(), any())).thenAnswer((inv) -> store.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        when(editor.putString(anyString(), anyString())).thenAnswer((inv) -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return editor;
        });
        when(editor.commit()).thenReturn(true);
        final CountDownLatch writerStarted = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        when(editor.remove("nextVersion")).thenAnswer((inv) -> {
            store.remove("nextVersion");
            return editor;
        });
        assertTrue(updater.setNextBundle(firstId));
        final Thread clearing = new Thread(() -> {
            try {
                assertTrue(updater.clearNextBundleIfMatches(firstId));
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        final Thread writer = new Thread(() -> {
            writerStarted.countDown();
            try {
                assertTrue(writerUpdater.setNextBundle(newerId));
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        try {
            clearing.start();
            assertTrue(clearReached.await(5, TimeUnit.SECONDS));
            writer.start();
            assertTrue(writerStarted.await(5, TimeUnit.SECONDS));
            assertBlockedOnMonitor(writer, getPrivateField(updater, "nextBundleLock"), clearing);
        } finally {
            finishClear.countDown();
            clearing.join(5000);
            writer.join(5000);
        }
        assertFalse(clearing.isAlive());
        assertFalse(writer.isAlive());
        assertNull(failure.get());
        assertEquals(newerId, updater.getNextBundle().getId());
        assertFalse(updater.clearNextBundleIfMatches(firstId));
        assertEquals(newerId, updater.getNextBundle().getId());
    }

    @Test
    public void testTriggerUpdateCheckSkipsDuringPreviewSession() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            plugin.implementation = new ResetTrackingCapgoUpdater();
            plugin.previewSessionEnabled = true;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "updateUrl", "https://example.com/updates");

            assertEquals("unavailable", plugin.triggerBackgroundUpdateCheck());
        }
    }

    @Test
    public void testResetToPendingWithoutPendingBundleDoesNotResetState() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateResetMethod(plugin, false, true);

            assertFalse(result);
            assertFalse(updater.resetCalled);
        }
    }

    @Test
    public void testResetToPendingWithoutInstallablePendingBundleDoesNotResetState() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.nextBundle = new BundleInfo("pending-id", "2.0.0", BundleStatus.PENDING, new Date(), "pending");
            updater.canSetResult = false;

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateResetMethod(plugin, false, true);

            assertFalse(result);
            assertEquals(1, updater.canSetCalls);
            assertEquals(0, updater.setCalls);
            assertFalse(updater.resetCalled);
            assertEquals(0, updater.restoreResetStateCalls);
        }
    }

    @Test
    public void failedResetPreparationNeverRestoresOverANewerQueue() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            for (String path : java.util.List.of("reload", "pending", "fallback", "native")) {
                var plugin = new ReloadFailureCapacitorUpdaterPlugin();
                var replacement = new BundleInfo("replacement", "3.0.0", BundleStatus.PENDING, new Date(), "");
                ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater() {
                    @Override
                    boolean prepareResetStateForTransition() {
                        super.prepareResetStateForTransition();
                        ((ResetTrackingCapgoUpdater) this).nextBundle = replacement;
                        return false;
                    }
                };
                updater.nextBundle = new BundleInfo(
                    BundleInfo.ID_BUILTIN,
                    "builtin",
                    BundleStatus.SUCCESS,
                    BundleInfo.DOWNLOADED_BUILTIN,
                    "builtin"
                );
                updater.fallbackBundle = new BundleInfo("fallback-id", "2.0.0", BundleStatus.SUCCESS, new Date(), "fallback");
                plugin.implementation = updater;
                plugin.setLoggerForTesting(mock(Logger.class));
                if (path.equals("reload")) {
                    PluginCall call = mock(PluginCall.class);
                    plugin.reload(call);
                    verify(call).reject("Reload failed after applying pending bundle: builtin");
                } else {
                    assertFalse(invokePrivateResetMethod(plugin, path.equals("fallback"), path.equals("pending")));
                }
                assertEquals(path, 1, updater.prepareResetStateForTransitionCalls);
                assertEquals(path, 0, updater.restoreResetStateCalls);
                assertSame(path, replacement, updater.nextBundle);
                assertFalse(updater.finalizeResetTransitionCalled);
            }
        }
    }

    @Test
    public void testResetToPendingRestoresStateWhenSwitchFails() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.nextBundle = new BundleInfo("pending-id", "2.0.0", BundleStatus.PENDING, new Date(), "pending");
            updater.setResult = false;

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateResetMethod(plugin, false, true);

            assertFalse(result);
            assertFalse(updater.resetCalled);
            assertTrue(updater.prepareResetStateForTransitionCalled);
            assertFalse(updater.finalizeResetTransitionCalled);
            assertEquals(1, updater.canSetCalls);
            assertEquals(1, updater.setCalls);
            assertEquals(1, updater.restoreResetStateCalls);
            assertSame(updater.capturedState, updater.restoredState);
        }
    }

    @Test
    public void testResetToPendingRestoresLiveStateWhenReloadFails() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadFailureCapacitorUpdaterPlugin plugin = new ReloadFailureCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.nextBundle = new BundleInfo("pending-id", "2.0.0", BundleStatus.PENDING, new Date(), "pending");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateResetMethod(plugin, false, true);

            assertFalse(result);
            assertFalse(updater.resetCalled);
            assertTrue(updater.prepareResetStateForTransitionCalled);
            assertFalse(updater.finalizeResetTransitionCalled);
            assertEquals(1, updater.canSetCalls);
            assertEquals(1, updater.setCalls);
            assertEquals(1, updater.restoreResetStateCalls);
            assertSame(updater.capturedState, updater.restoredState);
            assertEquals(1, plugin.restoreLiveBundleStateAfterFailedReloadCalls);
        }
    }

    @Test
    public void testResetToPendingRestoresStateWhenBuiltinPendingReloadFails() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadFailureCapacitorUpdaterPlugin plugin = new ReloadFailureCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.nextBundle = new BundleInfo(
                BundleInfo.ID_BUILTIN,
                "builtin",
                BundleStatus.SUCCESS,
                BundleInfo.DOWNLOADED_BUILTIN,
                "builtin"
            );

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateResetMethod(plugin, false, true);

            assertFalse(result);
            assertFalse(updater.resetCalled);
            assertTrue(updater.prepareResetStateForTransitionCalled);
            assertFalse(updater.finalizeResetTransitionCalled);
            assertEquals(1, updater.canSetCalls);
            assertEquals(0, updater.setCalls);
            assertEquals(1, updater.restoreResetStateCalls);
            assertSame(updater.capturedState, updater.restoredState);
            assertEquals(1, plugin.restoreLiveBundleStateAfterFailedReloadCalls);
        }
    }

    @Test
    public void testLeavePreviewUsesBuiltinWhenPreviewFallbackIsMissing() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.currentBundle = new BundleInfo("preview-id", "preview", BundleStatus.SUCCESS, new Date(), "preview");
            updater.previewFallbackBundle = null;

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivatePreviewFallbackResetMethod(plugin);

            assertTrue(result);
            assertEquals(1, updater.stagePreviewFallbackReloadCalls);
            assertEquals(BundleInfo.ID_BUILTIN, updater.stagedPreviewFallbackBundle.getId());
            assertTrue(updater.finalizeResetTransitionCalled);
            assertEquals("preview", updater.finalizeResetTransitionPreviousBundleName);
            assertFalse(updater.finalizeResetTransitionInternal);
            assertEquals(0, updater.restoreResetStateCalls);
        }
    }

    @Test
    public void testLeavePreviewFromShakeMenuKeepsPreviewGuardUntilAppReady() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
            final Bridge bridge = mock(Bridge.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final PluginConfig pluginConfig = mock(PluginConfig.class);
            final PluginHandle handle = mock(PluginHandle.class);

            updater.currentBundle = new BundleInfo("preview-id", "preview", BundleStatus.SUCCESS, new Date(), "preview");
            updater.previewFallbackBundle = new BundleInfo("fallback-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "fallback");
            updater.previewSession = true;
            plugin.implementation = updater;
            plugin.previewSessionEnabled = true;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "prefs", prefs);
            setPrivateField(plugin, "editor", editor);
            setPrivateField(plugin, "bridge", bridge);
            plugin.setPluginHandle(handle);

            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(pluginConfig);
            when(pluginConfig.getString(anyString(), nullable(String.class))).thenAnswer((invocation) -> invocation.getArgument(1));
            when(pluginConfig.getBoolean(anyString(), anyBoolean())).thenAnswer((invocation) -> invocation.getArgument(1));
            when(prefs.getString(anyString(), nullable(String.class))).thenAnswer((invocation) -> invocation.getArgument(1));
            when(prefs.getBoolean(anyString(), anyBoolean())).thenAnswer((invocation) -> invocation.getArgument(1));
            when(editor.remove(anyString())).thenReturn(editor);

            assertTrue(plugin.leavePreviewSessionFromShakeMenu());
            assertFalse(plugin.hasActivePreviewSession());
            assertTrue(updater.previewSession);
            assertEquals(1, updater.stagePreviewFallbackReloadCalls);
            assertEquals("fallback-id", updater.stagedPreviewFallbackBundle.getId());
            assertTrue(updater.finalizeResetTransitionCalled);
            assertEquals("preview", updater.finalizeResetTransitionPreviousBundleName);
            assertEquals(0, updater.restoreResetStateCalls);
            assertNull(updater.lastPreviewFallbackBundle);
            assertTrue(updater.setPreviewFallbackBundleCalls > 0);
        }
    }

    @Test
    public void testPreviewExitSupersededByANewerLoadOfTheSameFallbackStillEndsTheSession() throws Exception {
        assertSupersededPreviewExit("fallback");
    }

    @Test
    public void testPreviewExitSupersededByANewerRequestForAnotherBundleKeepsItsSession() throws Exception {
        assertSupersededPreviewExit("other");
    }

    @Test
    public void testPreviewExitSupersededWhileAnotherPreviewIsSelectedKeepsItsSession() throws Exception {
        assertSupersededPreviewExit("selected");
    }

    @Test
    public void testShakeMenuExitKeepsASessionSelectedAfterItBeganEvenWhenItsReloadLoaded() throws Exception {
        assertSupersededPreviewExit("selectedNotSuperseded", false);
    }

    @Test
    public void testIncomingLinkExitKeepsASessionSelectedAfterItBeganEvenWhenItsReloadLoaded() throws Exception {
        assertSupersededPreviewExit("selectedNotSuperseded", true);
    }

    @Test
    public void testSavingAPreviewUpdateDoesNotCountAsASelection() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
            updater.currentBundle = new BundleInfo("preview-p", "1.0.0", BundleStatus.SUCCESS, new Date(), "p");
            plugin.implementation = updater;
            plugin.previewSessionEnabled = true;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "prefs", prefs);
            setPrivateField(plugin, "editor", editor);
            when(prefs.getString(anyString(), nullable(String.class))).thenAnswer((invocation) -> invocation.getArgument(1));
            when(editor.putString(anyString(), anyString())).thenReturn(editor);
            when(editor.remove(anyString())).thenReturn(editor);
            final java.lang.reflect.Method record = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "recordPreviewBundle",
                BundleInfo.class,
                String.class
            );
            record.setAccessible(true);
            // An update downloaded for inactive preview Q is saved while P stays active: no selection, so a
            // pending preview exit can still finalize.
            record.invoke(plugin, new BundleInfo("preview-q2", "2.0.0", BundleStatus.SUCCESS, new Date(), "q2"), "preview-q");
            assertEquals(0L, ((java.util.concurrent.atomic.AtomicLong) getPrivateField(plugin, "previewSelections")).get());
        }
    }

    @Test
    public void testRejectedPreviewSwitchIsNotCountedAsASelection() throws Exception {
        assertPreviewSelectionAndExitStaging(false);
    }

    @Test
    public void testPreviewExitDoesNotStageItsFallbackOverANewerSelection() throws Exception {
        assertPreviewSelectionAndExitStaging(true);
    }

    /**
     * A preview switch is counted only when it succeeds ({@code switchSucceeds}), and an exit that began
     * before a counted selection stages nothing over it; an exit that began after it stages its fallback.
     */
    private void assertPreviewSelectionAndExitStaging(final boolean switchSucceeds) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.currentBundle = new BundleInfo("preview-p", "1.0.0", BundleStatus.SUCCESS, new Date(), "p");
            updater.previewFallbackBundle = new BundleInfo("fallback-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "fallback");
            updater.setById = (id) -> switchSucceeds;
            plugin.implementation = updater;
            plugin.previewSessionEnabled = true;
            plugin.setLoggerForTesting(mock(Logger.class));
            final java.util.concurrent.atomic.AtomicLong selections = (java.util.concurrent.atomic.AtomicLong) getPrivateField(
                plugin,
                "previewSelections"
            );
            final java.lang.reflect.Method select = CapacitorUpdaterPlugin.class.getDeclaredMethod("selectPreviewMarkingIt", String.class);
            select.setAccessible(true);
            final java.lang.reflect.Method stage = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stagePreviewFallbackForExit",
                BundleInfo.class,
                long.class,
                String[].class
            );
            stage.setAccessible(true);

            // An exit begins, then a preview is selected.
            final long exitStart = selections.get();
            final Object failure = select.invoke(plugin, "preview-q");
            if (!switchSucceeds) {
                assertEquals("SET", String.valueOf(failure));
                assertEquals("a rejected switch is not a selection", exitStart, selections.get());
                final String[] stagedPath = new String[1];
                assertEquals("STAGED", String.valueOf(stage.invoke(plugin, updater.previewFallbackBundle, exitStart, stagedPath)));
                assertEquals(1, updater.stagePreviewFallbackReloadCalls);
                assertEquals("the staging hands back the path it stored", "versions/fallback-id", stagedPath[0]);
                return;
            }
            assertNull(failure);
            assertEquals(exitStart + 1, selections.get());
            assertEquals(
                "the older exit does not stage its fallback over the newer selection",
                "SUPERSEDED",
                String.valueOf(stage.invoke(plugin, updater.previewFallbackBundle, exitStart, new String[1]))
            );
            assertEquals(0, updater.stagePreviewFallbackReloadCalls);
            assertEquals(
                "an exit that began after it stages",
                "STAGED",
                String.valueOf(stage.invoke(plugin, updater.previewFallbackBundle, selections.get(), new String[1]))
            );
            assertEquals(1, updater.stagePreviewFallbackReloadCalls);
        }
    }

    @Test
    public void testPreviewExitAdoptingAFallbackPageThatAlreadyReportedReadyDoesNotBlockUpdates() throws Exception {
        assertSupersededPreviewExit("fallbackReportedReady");
    }

    @Test
    public void testPreviewExitSupersededByANewerResetToBuiltinKeepsItsSession() throws Exception {
        assertSupersededPreviewExit("builtin");
    }

    @Test
    public void testPreviewSelectedWhileAShakeMenuExitFinalizesWaitsForIt() throws Exception {
        assertSupersededPreviewExit("selectedDuringFinish", false);
    }

    @Test
    public void testPreviewSelectedWhileAnIncomingLinkExitFinalizesWaitsForIt() throws Exception {
        assertSupersededPreviewExit("selectedDuringFinish", true);
    }

    /**
     * The exit's reload is superseded by a newer one. "fallback": it loaded the fallback the exit staged.
     * "fallbackReportedReady": as "fallback", and that page reported ready before the exit finalized
     * (auto-updates must not stay blocked waiting for a report that already came).
     * "other": it loaded another bundle, although the current bundle reads as the fallback again (a
     * newer preview staged it and has not loaded it yet). "selected": it loaded the fallback, but a
     * preview was selected meanwhile. "builtin": a concurrent reset staged builtin after the exit staged
     * its fallback, and loaded it (the preference and the loaded page both name builtin). "selectedNotSuperseded":
     * the exit's own reload loaded its fallback, but a preview was selected after the exit began: the exit
     * finalizes nothing and that selection keeps its session. "selectedDuringFinish": it loaded the fallback, and a preview
     * selection starts while the exit finalizes: the selection waits until the exit has finalized, so it
     * cannot be ended by it ({@code incomingLink}: the incoming preview link exit, else the Shake Menu's).
     */
    private void assertSupersededPreviewExit(final String newerLoad) throws Exception {
        assertSupersededPreviewExit(newerLoad, false);
    }

    private void assertSupersededPreviewExit(final String newerLoad, final boolean incomingLink) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
            final Bridge bridge = mock(Bridge.class);
            final CapConfig capConfig = mock(CapConfig.class);
            final PluginConfig pluginConfig = mock(PluginConfig.class);
            final PluginHandle handle = mock(PluginHandle.class);

            updater.currentBundle = new BundleInfo("preview-id", "preview", BundleStatus.SUCCESS, new Date(), "preview");
            updater.previewFallbackBundle = new BundleInfo("fallback-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "fallback");
            updater.previewSession = true;
            plugin.implementation = updater;
            plugin.previewSessionEnabled = true;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "prefs", prefs);
            setPrivateField(plugin, "editor", editor);
            setPrivateField(plugin, "bridge", bridge);
            plugin.setPluginHandle(handle);

            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(capConfig);
            when(capConfig.getPluginConfiguration("CapacitorUpdater")).thenReturn(pluginConfig);
            when(pluginConfig.getString(anyString(), nullable(String.class))).thenAnswer((invocation) -> invocation.getArgument(1));
            when(pluginConfig.getBoolean(anyString(), anyBoolean())).thenAnswer((invocation) -> invocation.getArgument(1));
            when(prefs.getString(anyString(), nullable(String.class))).thenAnswer((invocation) -> invocation.getArgument(1));
            when(prefs.getBoolean(anyString(), anyBoolean())).thenAnswer((invocation) -> invocation.getArgument(1));
            when(editor.remove(anyString())).thenReturn(editor);

            @SuppressWarnings("unchecked")
            final ThreadLocal<Boolean> superseded = (ThreadLocal<Boolean>) getPrivateField(plugin, "lastReloadSuperseded");
            final Class<?> readyPageClass = Class.forName("ee.forgr.capacitor_updater.CapacitorUpdaterPlugin$ReadyPageState");
            final java.lang.reflect.Constructor<?> readyPage = readyPageClass.getDeclaredConstructor(
                String.class,
                int.class,
                boolean.class
            );
            readyPage.setAccessible(true);
            // A preview switch succeeds; the current bundle is modeled by the hooks below.
            updater.setById = (id) -> true;
            final java.lang.reflect.Method selectPreview = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "selectPreviewMarkingIt",
                String.class
            );
            selectPreview.setAccessible(true);
            plugin.duringReloadWithoutWaiting = () -> {
                try {
                    // The exit staged the fallback; the page a newer load showed is modeled separately.
                    final String fallbackPath = "versions/" + updater.previewFallbackBundle.getId();
                    final String loadedPath;
                    if ("other".equals(newerLoad)) {
                        loadedPath = "versions/other-id";
                    } else if ("builtin".equals(newerLoad)) {
                        loadedPath = "public";
                    } else {
                        loadedPath = fallbackPath;
                    }
                    setPrivateField(plugin, "liveReadyPage", readyPage.newInstance(loadedPath, 1, true));
                    // "builtin": a concurrent reset staged builtin after this exit staged the fallback,
                    // and loaded it: the preference and the loaded page both name builtin.
                    updater.currentBundle = "builtin".equals(newerLoad) ? null : updater.previewFallbackBundle;
                    if ("selected".equals(newerLoad) || "selectedNotSuperseded".equals(newerLoad)) {
                        assertNull(selectPreview.invoke(plugin, "preview-q"));
                    }
                    if ("fallbackReportedReady".equals(newerLoad)) {
                        // The newer load's fallback page reports ready before the exit finalizes, while the
                        // session is still active.
                        final PluginCall ready = mock(PluginCall.class);
                        when(ready.getData()).thenReturn(new JSObject());
                        plugin.notifyAppReady(ready);
                        verify(ready).resolve(any(JSObject.class));
                        assertTrue("the session was active, so the report kept the guard", updater.previewSession);
                    }
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                // "selectedNotSuperseded": the exit's own reload loaded its fallback.
                superseded.set(!"selectedNotSuperseded".equals(newerLoad));
            };
            final boolean selectedDuringFinish = "selectedDuringFinish".equals(newerLoad);
            final boolean newerLoadsTheFallback =
                "fallback".equals(newerLoad) || "fallbackReportedReady".equals(newerLoad) || selectedDuringFinish;
            final java.util.concurrent.atomic.AtomicReference<Thread.State> selectionWhileFinishing =
                new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicLong selectionsWhileFinishing = new java.util.concurrent.atomic.AtomicLong(-1);
            final java.util.concurrent.atomic.AtomicReference<Throwable> selectionFailure =
                new java.util.concurrent.atomic.AtomicReference<>();
            final Thread selection = new Thread(() -> {
                // Static mocks are per thread.
                try (MockedStatic<Looper> threadLoopers = mockStatic(Looper.class)) {
                    threadLoopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
                    // A preview selection as setPreview runs it: its fallback saved, the switch, and its mark
                    // in one locked step, then the session activated.
                    assertNull(selectPreview.invoke(plugin, "preview-next"));
                    final java.lang.reflect.Method activate = CapacitorUpdaterPlugin.class.getDeclaredMethod("activatePreviewSessionState");
                    activate.setAccessible(true);
                    activate.invoke(plugin);
                } catch (Throwable e) {
                    selectionFailure.set(e);
                }
            });
            selection.setDaemon(true);
            final Object previewSelectionLock = getPrivateField(plugin, "previewSelectionLock");
            // Every finalization step (the reset transition and the fallback clear) runs under the lock,
            // whichever thread runs first after it.
            final java.util.concurrent.atomic.AtomicInteger finishSteps = new java.util.concurrent.atomic.AtomicInteger();
            final java.util.concurrent.atomic.AtomicInteger unlockedFinishSteps = new java.util.concurrent.atomic.AtomicInteger();
            if (selectedDuringFinish) {
                final Thread exitThread = Thread.currentThread();
                updater.duringPreviewExitFinish = () -> {
                    if (Thread.currentThread() != exitThread) {
                        return;
                    }
                    finishSteps.incrementAndGet();
                    if (!Thread.holdsLock(previewSelectionLock)) {
                        unlockedFinishSteps.incrementAndGet();
                    }
                    if (selection.getState() != Thread.State.NEW) {
                        return;
                    }
                    selection.start();
                    // The selection cannot be marked before the exit finalized: it blocks on the lock the
                    // exit holds.
                    try {
                        assertBlockedOnMonitor(selection, previewSelectionLock, exitThread);
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                    selectionWhileFinishing.set(selection.getState());
                    try {
                        selectionsWhileFinishing.set(
                            ((java.util.concurrent.atomic.AtomicLong) getPrivateField(plugin, "previewSelections")).get()
                        );
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                };
            }

            if (incomingLink) {
                final java.lang.reflect.Method leave = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                    "leavePreviewSessionForIncomingPreviewLink"
                );
                leave.setAccessible(true);
                assertEquals(Boolean.TRUE, leave.invoke(plugin));
            } else {
                assertTrue(plugin.leavePreviewSessionFromShakeMenu());
            }
            if (selectedDuringFinish) {
                assertEquals("the selection waited for the exit to finalize", Thread.State.BLOCKED, selectionWhileFinishing.get());
                selection.join(5_000);
                assertFalse(selection.isAlive());
                if (selectionFailure.get() != null) {
                    throw new AssertionError(selectionFailure.get());
                }
                assertEquals(
                    "marked only after the exit finalized",
                    selectionsWhileFinishing.get() + 1,
                    ((java.util.concurrent.atomic.AtomicLong) getPrivateField(plugin, "previewSelections")).get()
                );
                // The exit ended its own session first; the new selection's session and fallback survive it.
                assertTrue("the new selection's session survives the exit", plugin.hasActivePreviewSession());
                assertNotNull("its fallback survives too", updater.getPreviewFallbackBundle());
                assertEquals(updater.currentBundle.getId(), updater.getPreviewFallbackBundle().getId());
                assertTrue("the exit cleared its fallback", finishSteps.get() >= (incomingLink ? 1 : 2));
                assertEquals("every finalization step held the lock", 0, unlockedFinishSteps.get());
                return;
            }
            if (incomingLink) {
                // Only "selectedNotSuperseded" runs this exit path here: the newer selection keeps its session.
                assertTrue("the newer selection keeps its session", plugin.hasActivePreviewSession());
                assertEquals("its fallback is not cleared", 0, updater.setPreviewFallbackBundleCalls);
                assertEquals("fallback-id", updater.getPreviewFallbackBundle().getId());
                return;
            }
            assertEquals(newerLoadsTheFallback, updater.finalizeResetTransitionCalled);
            assertEquals(
                "the exit ends the session only when its fallback loaded",
                !newerLoadsTheFallback,
                plugin.hasActivePreviewSession()
            );
            assertEquals(newerLoadsTheFallback, plugin.hasNotifiedEvent("set"));
            assertEquals(0, updater.restoreResetStateCalls);
            if (newerLoadsTheFallback) {
                assertNull("the exit cleared its own fallback", updater.getPreviewFallbackBundle());
                // Auto-updates stay blocked until the fallback page reports ready, unless it already did.
                assertEquals(
                    "the guard is kept only while the fallback page has not reported ready",
                    !"fallbackReportedReady".equals(newerLoad),
                    updater.previewSession
                );
            } else {
                assertNotNull("the session that stays keeps its fallback", updater.getPreviewFallbackBundle());
                assertEquals("fallback-id", updater.getPreviewFallbackBundle().getId());
            }
        }
    }

    @Test
    public void testPreviewMenuListsStoredPreviewsAndCleansMissingBundles() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
            final String previewsKey = "CapacitorUpdater.previewSessions";
            final BundleInfo current = new BundleInfo("preview-current", "2.0.0", BundleStatus.SUCCESS, new Date(), "current");
            final BundleInfo other = new BundleInfo("preview-other", "1.5.0", BundleStatus.SUCCESS, new Date(), "other");
            final String sessions = new JSONObject()
                .put(
                    "preview-current",
                    new JSONObject()
                        .put("name", "Current preview")
                        .put("source", "qr")
                        .put("createdAt", "2026-01-01T00:00:00.000Z")
                        .put("updatedAt", "2026-01-02T00:00:00.000Z")
                        .put("lastUsedAt", "2026-01-03T00:00:00.000Z")
                )
                .put(
                    "preview-other",
                    new JSONObject()
                        .put("name", "Other preview")
                        .put("createdAt", "2026-01-01T00:00:00.000Z")
                        .put("updatedAt", "2026-01-01T00:00:00.000Z")
                        .put("lastUsedAt", "2026-01-02T00:00:00.000Z")
                )
                .put("missing-preview", new JSONObject().put("name", "Missing preview").put("lastUsedAt", "2026-01-04T00:00:00.000Z"))
                .toString();

            updater.currentBundle = current;
            updater.listedBundles.add(current);
            updater.listedBundles.add(other);
            plugin.implementation = updater;
            plugin.previewSessionEnabled = true;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "prefs", prefs);
            setPrivateField(plugin, "editor", editor);

            when(prefs.getString(eq(previewsKey), nullable(String.class))).thenReturn(sessions);
            when(editor.putString(eq(previewsKey), anyString())).thenReturn(editor);

            final JSArray previews = plugin.previewMenuPreviews();

            assertEquals(2, previews.length());
            final JSONObject first = previews.getJSONObject(0);
            assertEquals("preview-current", first.getString("id"));
            assertEquals("Current preview", first.getString("name"));
            assertEquals("qr", first.getString("source"));
            assertTrue(first.getBoolean("isActive"));

            final JSONObject second = previews.getJSONObject(1);
            assertEquals("preview-other", second.getString("id"));
            assertFalse(second.getBoolean("isActive"));

            final ArgumentCaptor<String> cleanedSessions = ArgumentCaptor.forClass(String.class);
            verify(editor).putString(eq(previewsKey), cleanedSessions.capture());
            assertFalse(new JSONObject(cleanedSessions.getValue()).has("missing-preview"));
        }
    }

    @Test
    public void resetDistinguishesAppliedReloadFromUnconfirmedCancellation() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.cancellationConfirmed = false;
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            Method method = CapacitorUpdaterPlugin.class.getDeclaredMethod("_reset", Boolean.class, Boolean.class);
            method.setAccessible(true);
            assertEquals(CapacitorUpdaterPlugin.ResetOutcome.CANCELLATION_UNCONFIRMED, method.invoke(plugin, false, false));
            assertTrue(updater.finalizeResetTransitionCalled);
            assertEquals(0, updater.restoreResetStateCalls);
        }
    }

    @Test
    public void testResetToLastSuccessfulWithoutInstallableFallbackFallsBackToBuiltin() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.fallbackBundle = new BundleInfo("fallback-id", "1.5.0", BundleStatus.SUCCESS, new Date(), "fallback");
            updater.canSetResult = false;

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateResetMethod(plugin, true, false);

            assertTrue(result);
            assertEquals(1, updater.canSetCalls);
            assertEquals(0, updater.setCalls);
            assertFalse(updater.resetCalled);
            assertTrue(updater.prepareResetStateForTransitionCalled);
            assertTrue(updater.finalizeResetTransitionCalled);
            assertEquals("1.0.0", updater.finalizeResetTransitionPreviousBundleName);
            assertFalse(updater.finalizeResetTransitionInternal);
            assertEquals(0, updater.restoreResetStateCalls);
        }
    }

    @Test
    public void testResetToLastSuccessfulBelowNativeFloorFallsBackToBuiltin() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            // A native upgrade to 2.0.0 left a 1.5.0 last successful bundle behind.
            updater.versionBuild = "2.0.0";
            updater.fallbackBundle = new BundleInfo("fallback-id", "1.5.0", BundleStatus.SUCCESS, new Date(), "fallback");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateResetMethod(plugin, true, false);

            assertTrue(result);
            assertEquals(0, updater.setCalls);
            assertTrue(updater.prepareResetStateForTransitionCalled);
            assertTrue(updater.finalizeResetTransitionCalled);
            assertEquals(0, updater.restoreResetStateCalls);
        }
    }

    @Test
    public void testResetToLastSuccessfulRestoresStateWhenSwitchFails() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.fallbackBundle = new BundleInfo("fallback-id", "1.5.0", BundleStatus.SUCCESS, new Date(), "fallback");
            updater.setResult = false;

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateResetMethod(plugin, true, false);

            assertFalse(result);
            assertFalse(updater.resetCalled);
            assertTrue(updater.prepareResetStateForTransitionCalled);
            assertFalse(updater.finalizeResetTransitionCalled);
            assertEquals(1, updater.canSetCalls);
            assertEquals(1, updater.setCalls);
            assertEquals(1, updater.restoreResetStateCalls);
            assertSame(updater.capturedState, updater.restoredState);
        }
    }

    @Test
    public void testResetToLastSuccessfulRestoresStateWhenFallbackReloadFails() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final SequenceReloadCapacitorUpdaterPlugin plugin = new SequenceReloadCapacitorUpdaterPlugin(false);
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.fallbackBundle = new BundleInfo("fallback-id", "1.5.0", BundleStatus.SUCCESS, new Date(), "fallback");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateResetMethod(plugin, true, false);

            assertFalse(result);
            assertTrue(updater.prepareResetStateForTransitionCalled);
            assertEquals(1, updater.prepareResetStateForTransitionCalls);
            assertFalse(updater.finalizeResetTransitionCalled);
            assertEquals(1, updater.canSetCalls);
            assertEquals(1, updater.setCalls);
            assertEquals(1, updater.restoreResetStateCalls);
            assertSame(updater.capturedState, updater.restoredState);
            assertEquals(1, plugin.restoreLiveBundleStateAfterFailedReloadCalls);
        }
    }

    @Test
    public void watchdogReusesPreparedBuiltinWhenFallbackDisappears() throws Exception {
        try (
            MockedStatic<Looper> looper = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looper.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            var plugin = new SequenceReloadCapacitorUpdaterPlugin(true);
            var updater = new ResetTrackingCapgoUpdater();
            updater.currentBundle = new BundleInfo("current-id", "2.0.0", BundleStatus.ERROR, new Date(), "");
            updater.fallbackBundle = new BundleInfo("fallback-id", "1.5.0", BundleStatus.SUCCESS, new Date(), "");
            updater.setResult = false;
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            assertTrue(invokePrivateInternalResetMethod(plugin, true, false, true));
            assertEquals(1, updater.setCalls);
            assertEquals(1, updater.prepareResetStateForTransitionCalls);
            assertEquals(1, updater.finalizeResetTransitionCalls);
        }
    }

    @Test
    public void testInternalResetToLastSuccessfulFallsBackToBuiltinWhenFallbackReloadFails() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final SequenceReloadCapacitorUpdaterPlugin plugin = new SequenceReloadCapacitorUpdaterPlugin(false, true);
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.currentBundle = new BundleInfo("current-id", "2.0.0", BundleStatus.ERROR, new Date(), "abc123");
            updater.fallbackBundle = new BundleInfo("fallback-id", "1.5.0", BundleStatus.SUCCESS, new Date(), "fallback");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateInternalResetMethod(plugin, true, false, true);

            assertTrue(result);
            assertTrue(updater.prepareResetStateForTransitionCalled);
            assertEquals(2, updater.prepareResetStateForTransitionCalls);
            assertTrue(updater.finalizeResetTransitionCalled);
            assertEquals(1, updater.finalizeResetTransitionCalls);
            assertEquals("2.0.0", updater.finalizeResetTransitionPreviousBundleName);
            assertTrue(updater.finalizeResetTransitionInternal);
            assertEquals(1, updater.canSetCalls);
            assertEquals(1, updater.setCalls);
            assertEquals(0, updater.restoreResetStateCalls);
            assertEquals(0, plugin.restoreLiveBundleStateAfterFailedReloadCalls);
        }
    }

    @Test
    public void testFinalizePendingReloadPreservesSuccessfulBundleStatus() {
        final PendingReloadFinalizeCapgoUpdater updater = new PendingReloadFinalizeCapgoUpdater();
        final BundleInfo successfulBundle = new BundleInfo("pending-id", "2.0.0", BundleStatus.SUCCESS, new Date(), "pending");
        final BundleInfo pendingBundle = new BundleInfo("pending-id", "2.0.0", BundleStatus.PENDING, new Date(), "pending");
        updater.bundleInfos.put("pending-id", successfulBundle);

        updater.finalizePendingReload(pendingBundle, "1.0.0");

        assertEquals(BundleStatus.SUCCESS, updater.bundleInfos.get("pending-id").getStatus());
        assertEquals("set", updater.lastStatsAction);
        assertEquals("2.0.0", updater.lastStatsVersionName);
        assertEquals("1.0.0", updater.lastStatsOldVersionName);
    }

    @Test
    public void testShouldRestoreStateAfterPendingBundleReloadFailureSkipsRestoreOnAppReadyTimeout() {
        final BundleInfo pending = new BundleInfo("pending-id", "2.0.0", BundleStatus.PENDING, new Date(), "pending");
        final BundleInfo builtin = new BundleInfo(
            BundleInfo.ID_BUILTIN,
            "builtin",
            BundleStatus.SUCCESS,
            BundleInfo.DOWNLOADED_BUILTIN,
            "builtin"
        );
        final BundleInfo successfulNext = new BundleInfo("success-id", "2.0.0", BundleStatus.SUCCESS, new Date(), "checksum");
        final BundleInfo activeAfterSet = new BundleInfo("success-id", "2.0.0", BundleStatus.PENDING, new Date(), "checksum");
        assertFalse(CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(true, pending, false, pending, false));
        assertTrue(CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(false, pending, false, pending, false));
        assertTrue(CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(true, builtin, false, builtin, false));
        assertTrue(
            CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(true, successfulNext, false, successfulNext, false)
        );
        assertFalse(CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(true, activeAfterSet, false, pending, false));
        final BundleInfo fallbackAfterWatchdog = new BundleInfo("fallback-id", "1.5.0", BundleStatus.SUCCESS, new Date(), "fallback");
        assertFalse(
            CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(true, fallbackAfterWatchdog, false, pending, false)
        );
        assertFalse(
            CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(true, successfulNext, true, successfulNext, false)
        );
        assertTrue(CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(true, pending, false, pending, true));
        assertFalse(CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(true, activeAfterSet, false, pending, true));
    }

    @Test
    public void testReloadAppReadyTimeoutFlagIsNotClearedByWatchdogReloadOnAnotherThread() throws Exception {
        final BundleInfo pending = new BundleInfo("pending-id", "2.0.0", BundleStatus.PENDING, new Date(), "pending");
        final CountDownLatch reloadTimedOut = new CountDownLatch(1);
        final CountDownLatch watchdogMayRun = new CountDownLatch(1);
        final AtomicReference<Boolean> reloadThreadShouldRestore = new AtomicReference<>();

        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin() {
                @Override
                protected boolean _reload() {
                    if (Thread.currentThread().getName().startsWith("watchdog")) {
                        CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(false);
                        watchdogMayRun.countDown();
                        return true;
                    }
                    CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(true);
                    reloadTimedOut.countDown();
                    return false;
                }
            };
            plugin.setLoggerForTesting(mock(Logger.class));

            final Thread reloadThread = new Thread(() -> {
                plugin._reload();
                try {
                    assertTrue(watchdogMayRun.await(5, TimeUnit.SECONDS));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                reloadThreadShouldRestore.set(
                    CapacitorUpdaterPlugin.shouldRestoreStateAfterPendingBundleReloadFailure(
                        CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get(),
                        pending,
                        false,
                        pending,
                        false
                    )
                );
            }, "reload-thread");
            reloadThread.start();
            assertTrue(reloadTimedOut.await(5, TimeUnit.SECONDS));

            final Thread watchdogThread = new Thread(() -> plugin._reload(), "watchdog-thread");
            watchdogThread.start();
            reloadThread.join(5000);
            watchdogThread.join(5000);

            assertFalse(reloadThreadShouldRestore.get());
        }
    }

    @Test
    public void testUserReloadRestoresStateWhileConcurrentInternalWatchdogResetWaitsForAppReady() throws Exception {
        final CountDownLatch internalResetInReload = new CountDownLatch(1);
        final CountDownLatch userReloadMayFinish = new CountDownLatch(1);
        final CountDownLatch userReloadFinished = new CountDownLatch(1);

        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadAppReadyTimeoutCapacitorUpdaterPlugin plugin = new ReloadAppReadyTimeoutCapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    final Thread thread = new Thread(() -> {
                        try {
                            function.run();
                        } finally {
                            userReloadFinished.countDown();
                        }
                    }, "user-reload-thread");
                    thread.start();
                    return thread;
                }

                @Override
                protected boolean _reload() {
                    if ("internal-watchdog-thread".equals(Thread.currentThread().getName())) {
                        internalResetInReload.countDown();
                        try {
                            assertTrue(userReloadMayFinish.await(5, TimeUnit.SECONDS));
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                        CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(true);
                        return false;
                    }
                    CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(true);
                    return false;
                }
            };
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.fallbackBundle = new BundleInfo("fallback-id", "1.5.0", BundleStatus.SUCCESS, new Date(), "fallback");
            updater.nextBundle = new BundleInfo("success-id", "2.0.0", BundleStatus.SUCCESS, new Date(), "checksum");
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final Thread internalWatchdogThread = new Thread(() -> {
                try {
                    invokePrivateInternalResetMethod(plugin, true, false, true);
                } catch (final Exception e) {
                    throw new RuntimeException(e);
                }
            }, "internal-watchdog-thread");
            internalWatchdogThread.start();
            assertTrue(internalResetInReload.await(5, TimeUnit.SECONDS));

            final PluginCall call = mock(PluginCall.class);
            plugin.reload(call);
            assertTrue(userReloadFinished.await(5, TimeUnit.SECONDS));
            userReloadMayFinish.countDown();
            internalWatchdogThread.join(5000);

            assertEquals(1, updater.restoreResetStateCalls);
            assertEquals(1, plugin.restoreLiveBundleStateAfterFailedReloadCalls);
            verify(call).reject("Reload failed after applying pending bundle: 2.0.0");
        }
    }

    @Test
    public void testReloadSkipsRestoreWhenPendingApplyReloadTimesOutWaitingForAppReady() {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadAppReadyTimeoutCapacitorUpdaterPlugin plugin = new ReloadAppReadyTimeoutCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            final PluginCall call = mock(PluginCall.class);
            updater.nextBundle = new BundleInfo("pending-id", "2.0.0", BundleStatus.PENDING, new Date(), "pending");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            plugin.reload(call);

            assertEquals(0, updater.restoreResetStateCalls);
            assertEquals(0, plugin.restoreLiveBundleStateAfterFailedReloadCalls);
            verify(call).reject("Reload failed after applying pending bundle: 2.0.0");
        }
    }

    @Test
    public void testReloadRestoresStateWhenSuccessfulPendingBundleReloadTimesOutWaitingForAppReady() {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadAppReadyTimeoutCapacitorUpdaterPlugin plugin = new ReloadAppReadyTimeoutCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            final PluginCall call = mock(PluginCall.class);
            updater.nextBundle = new BundleInfo("success-id", "2.0.0", BundleStatus.SUCCESS, new Date(), "checksum");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            plugin.reload(call);

            assertEquals(1, updater.restoreResetStateCalls);
            assertEquals(1, plugin.restoreLiveBundleStateAfterFailedReloadCalls);
            verify(call).reject("Reload failed after applying pending bundle: 2.0.0");
        }
    }

    @Test
    public void testResetToPendingBuiltinPendingDoesNotPreserveFallbackForWatchdog() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.nextBundle = new BundleInfo(
                BundleInfo.ID_BUILTIN,
                "builtin",
                BundleStatus.SUCCESS,
                BundleInfo.DOWNLOADED_BUILTIN,
                "builtin"
            );

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateResetMethod(plugin, false, true);

            assertTrue(result);
            assertEquals(0, updater.preserveFallbackForWatchdogCalls);
        }
    }

    @Test
    public void testResetToPendingSkipsRestoreWhenReloadTimesOutWaitingForAppReady() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadAppReadyTimeoutCapacitorUpdaterPlugin plugin = new ReloadAppReadyTimeoutCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.nextBundle = new BundleInfo("pending-id", "2.0.0", BundleStatus.PENDING, new Date(), "pending");
            updater.simulatePendingActiveBundleOnSet = true;

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateResetMethod(plugin, false, true);

            assertFalse(result);
            assertEquals(0, updater.restoreResetStateCalls);
            assertEquals(2, updater.preserveFallbackForWatchdogCalls);
            assertSame(updater.capturedState, updater.preservedFallbackState);
            assertEquals(0, updater.restoreResetStateRollbackTargetsCalls);
            assertEquals(0, plugin.restoreLiveBundleStateAfterFailedReloadCalls);
        }
    }

    @Test
    public void testResetToPendingRestoresStateWhenReloadTimesOutDuringPreviewSession() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadAppReadyTimeoutCapacitorUpdaterPlugin plugin = new ReloadAppReadyTimeoutCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.nextBundle = new BundleInfo("pending-id", "2.0.0", BundleStatus.PENDING, new Date(), "pending");
            updater.simulatePendingActiveBundleOnSet = true;

            plugin.implementation = updater;
            plugin.previewSessionEnabled = true;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateResetMethod(plugin, false, true);

            assertFalse(result);
            assertEquals(1, updater.restoreResetStateCalls);
            assertEquals(1, updater.preserveFallbackForWatchdogCalls);
            assertEquals(0, updater.restoreResetStateRollbackTargetsCalls);
            assertEquals(1, plugin.restoreLiveBundleStateAfterFailedReloadCalls);
        }
    }

    @Test
    public void testResetToFallbackSkipsRestoreWhenReloadTimesOutAfterSetMarksBundlePending() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadAppReadyTimeoutCapacitorUpdaterPlugin plugin = new ReloadAppReadyTimeoutCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.simulatePendingActiveBundleOnSet = true;
            updater.fallbackBundle = new BundleInfo("fallback-id", "1.5.0", BundleStatus.SUCCESS, new Date(), "fallback");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final boolean result = invokePrivateResetMethod(plugin, true, false);

            assertFalse(result);
            assertEquals(0, updater.restoreResetStateCalls);
            assertEquals(1, updater.preserveFallbackForWatchdogCalls);
            assertEquals(0, updater.restoreResetStateRollbackTargetsCalls);
            assertEquals(0, plugin.restoreLiveBundleStateAfterFailedReloadCalls);
            assertFalse(updater.resetCalled);
        }
    }

    @Test
    public void testCanSetRejectsErrorStatusBundle() {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final BundleInfo errorBundle = new BundleInfo("failed-id", "1.0.0", BundleStatus.ERROR, new Date(), "checksum");
        assertFalse(updater.canSet(errorBundle));
    }

    @Test
    public void testReloadRestoresStateWhenPendingApplyReloadFails() {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadFailureCapacitorUpdaterPlugin plugin = new ReloadFailureCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            final PluginCall call = mock(PluginCall.class);
            updater.nextBundle = new BundleInfo("pending-id", "2.0.0", BundleStatus.PENDING, new Date(), "pending");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            plugin.reload(call);

            assertEquals(0, updater.setCalls);
            assertEquals(1, updater.stagePendingReloadCalls);
            assertEquals(0, updater.finalizePendingReloadCalls);
            assertEquals(1, updater.restoreResetStateCalls);
            assertSame(updater.capturedState, updater.restoredState);
            assertEquals(1, plugin.restoreLiveBundleStateAfterFailedReloadCalls);
            verify(call).reject("Reload failed after applying pending bundle: 2.0.0");
        }
    }

    @Test
    public void testReloadFinalizesPendingBundleSideEffectsAfterSuccess() {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            final PluginCall call = mock(PluginCall.class);
            updater.nextBundle = new BundleInfo("pending-id", "2.0.0", BundleStatus.PENDING, new Date(), "pending");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            final BundleInfo pending = updater.nextBundle;
            plugin.reload(call);

            assertEquals(0, updater.setCalls);
            assertEquals(1, updater.stagePendingReloadCalls);
            assertEquals(1, updater.finalizePendingReloadCalls);
            assertEquals("1.0.0", updater.finalizePendingReloadPreviousBundleName);
            assertSame(pending, updater.finalizedPendingReloadBundle);
            assertNull(updater.getNextBundle());
            verify(call).resolve();
        }
    }

    @Test
    public void testReloadRestoresStateWhenBuiltinPendingReloadFails() {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadFailureCapacitorUpdaterPlugin plugin = new ReloadFailureCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            final PluginCall call = mock(PluginCall.class);
            updater.nextBundle = new BundleInfo(
                BundleInfo.ID_BUILTIN,
                "builtin",
                BundleStatus.SUCCESS,
                BundleInfo.DOWNLOADED_BUILTIN,
                "builtin"
            );

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            plugin.reload(call);

            assertEquals(0, updater.setCalls);
            assertEquals(0, updater.stagePendingReloadCalls);
            assertEquals(0, updater.finalizePendingReloadCalls);
            assertTrue(updater.prepareResetStateForTransitionCalled);
            assertFalse(updater.finalizeResetTransitionCalled);
            assertEquals(1, updater.restoreResetStateCalls);
            assertSame(updater.capturedState, updater.restoredState);
            assertEquals(1, plugin.restoreLiveBundleStateAfterFailedReloadCalls);
            verify(call).reject("Reload failed after applying pending bundle: builtin");
        }
    }

    private static void configureImmediateWebViewReload(final Bridge bridge, final WebView webView) {
        when(bridge.getLocalServer()).thenReturn(mock(com.getcapacitor.WebViewLocalServer.class));
        when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
            ((Runnable) inv.getArgument(0)).run();
            return true;
        });
    }

    private static void configureReadinessBridge(final CapacitorUpdaterPlugin plugin, final Bridge bridge) {
        final PluginHandle handle = mock(PluginHandle.class);
        final CapConfig config = mock(CapConfig.class);
        when(handle.getId()).thenReturn("CapacitorUpdater");
        when(bridge.getConfig()).thenReturn(config);
        when(config.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
        plugin.setPluginHandle(handle);
        plugin.setBridge(bridge);
    }

    @Test
    public void testReplacedFreshReloadPreservesWatchdogState() throws Exception {
        assertReplacedReloadPreservesWatchdogState(true);
    }

    @Test
    public void testReplacedCachedReloadPreservesWatchdogState() throws Exception {
        assertReplacedReloadPreservesWatchdogState(false);
    }

    private void assertReplacedReloadPreservesWatchdogState(final boolean fresh) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            updater.setSuccess(updater.getCurrentBundle(), false);
            final CapgoUpdater.ResetState previous = updater.captureResetState();
            final BundleInfo incoming = updater.getBundleInfo("bundleB002");
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.useRealReload = true;
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);
            plugin.setBridge(bridge);
            final CountDownLatch dispatched = new CountDownLatch(1);
            plugin.beforeNotification = (event) -> {
                if ("appReloaded".equals(event)) dispatched.countDown();
            };
            final Runnable finishDownload;
            if (fresh) {
                plugin.setAutoUpdateModeForTesting("always");
                invokeBackgroundDownload(plugin);
                plugin.workers.remove(0);
                plugin.scheduleDirectUpdateFinish(
                    incoming,
                    (CapgoUpdater.BackgroundDownloadContext) getPrivateField(plugin, "backgroundDownloadContext")
                );
                finishDownload = plugin.workers.remove(0);
            } else {
                finishDownload = null;
            }
            final AtomicReference<Boolean> result = new AtomicReference<>();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread installing = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    if (fresh) {
                        finishDownload.run();
                        result.set(plugin.hasNotifiedEvent("set"));
                    } else {
                        assertTrue(updater.set(incoming));
                        final Method reload = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                            "reloadAutomaticBundle",
                            BundleInfo.class,
                            CapgoUpdater.ResetState.class
                        );
                        reload.setAccessible(true);
                        result.set((Boolean) reload.invoke(plugin, incoming, previous));
                    }
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            installing.start();
            try {
                assertTrue(dispatched.await(2, TimeUnit.SECONDS));
                synchronized (plugin) {
                    updater.setError(incoming);
                    updater.prepareBuiltinTransition();
                    // The watchdog's fallback page retires the failed install's readiness phase.
                    invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
                }
                installing.join(2000);
                assertFalse(installing.isAlive());
                assertNull(failure.get());
                assertEquals(Boolean.FALSE, result.get());
                assertEquals(
                    "Old reload recovery must not undo watchdog rollback",
                    BundleInfo.ID_BUILTIN,
                    updater.getCurrentBundle().getId()
                );
                assertEquals(BundleInfo.ID_BUILTIN, updater.getFallbackBundle().getId());
                assertEquals(BundleStatus.ERROR, updater.getBundleInfo(incoming.getId()).getStatus());
                assertNull("A superseded install must not requeue the failed bundle", updater.getNextBundle());
                assertFalse(plugin.hasNotifiedEvent("updateAvailable"));
            } finally {
                installing.interrupt();
                installing.join(2000);
                invokePrivateVoidMethod(plugin, "clearPendingNotifyAppReadyWait");
            }
        }
    }

    @Test
    public void testNotificationTimeoutCannotCompleteReload() throws Exception {
        assertReloadRequiresItsPageReadiness("timeout");
    }

    @Test
    public void testNotificationInterruptionCannotCompleteReload() throws Exception {
        assertReloadRequiresItsPageReadiness("interrupted");
    }

    @Test
    public void testPageReplacementCannotCompletePreviousReload() throws Exception {
        assertReloadRequiresItsPageReadiness("replaced");
    }

    @Test
    public void testAcknowledgedReloadRemainsSuccessfulAfterPageReplacement() throws Exception {
        assertReloadRequiresItsPageReadiness("acknowledged-then-replaced");
    }

    private void assertReloadRequiresItsPageReadiness(final String outcome) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.useRealReload = true;
            // Keep reload blocked on its armed wait; the launch notification worker reads appReadyTimeout when it runs.
            setPrivateField(plugin, "appReadyTimeout", 30_000);
            setPrivateField(plugin, "autoDeletePrevious", false);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig config = mock(CapConfig.class);
            plugin.setPluginHandle(handle);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(config);
            when(config.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);
            plugin.setBridge(bridge);
            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0); // The check's response is completed explicitly below.
            plugin.emitLaunchDownloadReady(
                updater.getCurrentBundle(),
                "disabled",
                (CapgoUpdater.BackgroundDownloadContext) getPrivateField(plugin, "backgroundDownloadContext")
            );
            final Runnable notification = plugin.workers.remove(0);
            final CountDownLatch dispatched = new CountDownLatch(1);
            plugin.beforeNotification = (event) -> {
                if ("appReloaded".equals(event)) dispatched.countDown();
            };
            final AtomicReference<Boolean> result = new AtomicReference<>();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread reload = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    result.set(plugin._reload());
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            reload.start();
            try {
                assertTrue(dispatched.await(2, TimeUnit.SECONDS));
                final Phaser semaphore = (Phaser) getPrivateField(plugin, "semaphoreReady");
                final int reloadPhase = semaphore.getPhase();
                if ("timeout".equals(outcome) || "interrupted".equals(outcome)) {
                    try {
                        setPrivateField(plugin, "appReadyTimeout", 1);
                        if ("interrupted".equals(outcome)) Thread.currentThread().interrupt();
                        notification.run();
                        if ("interrupted".equals(outcome)) assertTrue(Thread.currentThread().isInterrupted());
                    } finally {
                        Thread.interrupted();
                    }
                    assertTrue("Notification still completes on its own deadline", plugin.hasNotifiedEvent("appReady"));
                    assertEquals("Notification cleanup must leave the reload phase pending", reloadPhase, semaphore.getPhase());
                    assertEquals(1, semaphore.getRegisteredParties());
                    assertNull("No page has reported ready", result.get());
                    assertEquals(BundleStatus.PENDING, updater.getCurrentBundle().getStatus());
                }
                if ("replaced".equals(outcome)) {
                    invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
                } else {
                    final PluginCall ready = mock(PluginCall.class);
                    final JSObject data = new JSObject();
                    data.put("loadGeneration", getPrivateField(plugin, "readyGeneration"));
                    when(ready.getData()).thenReturn(data);
                    synchronized (plugin) {
                        plugin.notifyAppReady(ready);
                        if ("acknowledged-then-replaced".equals(outcome)) {
                            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
                        }
                    }
                    verify(ready).resolve(any(JSObject.class));
                }
                reload.join(2000);
                assertFalse(reload.isAlive());
                assertNull(failure.get());
                assertEquals(!"replaced".equals(outcome), result.get());
                assertEquals(
                    "replaced".equals(outcome) ? BundleStatus.PENDING : BundleStatus.SUCCESS,
                    updater.getCurrentBundle().getStatus()
                );
            } finally {
                reload.interrupt();
                reload.join(2000);
                invokePrivateVoidMethod(plugin, "clearPendingNotifyAppReadyWait");
            }
        }
    }

    @Test
    public void testReloadTimeoutUsesMilliseconds() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);

            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appReadyTimeout", 1);

            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);

            final long start = System.nanoTime();
            assertFalse(plugin._reload());
            assertTrue(CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get());
            final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertTrue("Expected millisecond timeout but reload took " + elapsedMs + "ms", elapsedMs < 900);
            verify(bridge.getLocalServer()).hostFiles("/tmp/capgo-bundle");
        }
    }

    @Test
    public void testReloadClearsStaleAppReadyTimeoutFlagBeforeSuccessfulTrackedWait() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final BundleInfo bundle = new BundleInfo("current-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "checksum");
            final PluginCall call = mock(PluginCall.class);

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            when(updater.getCurrentBundle()).thenReturn(bundle);

            CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(true);

            final Method semaphoreUp = CapacitorUpdaterPlugin.class.getDeclaredMethod("semaphoreUp");
            semaphoreUp.setAccessible(true);
            final int phase = (int) semaphoreUp.invoke(plugin);

            plugin.notifyAppReady(call);

            final Method semaphoreWait = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "semaphoreWait",
                int.class,
                Number.class,
                boolean.class
            );
            semaphoreWait.setAccessible(true);
            assertTrue((boolean) semaphoreWait.invoke(plugin, phase, 1000, true));
            assertFalse(CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.get());
            verify(call).resolve(any(JSObject.class));
        }
    }

    @Test
    public void testReloadUsesConfiguredTimeoutForPendingBundleValidation() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final BundleInfo pendingBundle = new BundleInfo("pending-bundle-id", "2.0.0", BundleStatus.PENDING, new Date(), "abc123");

            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false, pendingBundle);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appReadyTimeout", 1);

            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);

            final long start = System.nanoTime();
            assertFalse(plugin._reload());
            final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertTrue("Expected configured appReadyTimeout but reload took " + elapsedMs + "ms", elapsedMs < 500);
            verify(bridge.getLocalServer()).hostFiles("/tmp/capgo-bundle");
        }
    }

    @Test
    public void testResolveAppReadyCheckTimeoutMatchesConfiguredValueForPendingBundle() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final BundleInfo pendingBundle = new BundleInfo("pending-bundle-id", "2.0.0", BundleStatus.PENDING, new Date(), "abc123");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false, pendingBundle);
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appReadyTimeout", 10000);

            final Method resolveTimeout = CapacitorUpdaterPlugin.class.getDeclaredMethod("resolveAppReadyCheckTimeoutMs");
            resolveTimeout.setAccessible(true);
            assertEquals(10000L, resolveTimeout.invoke(plugin));
        }
    }

    @Test
    public void testReloadTimeoutCleansUpPendingSemaphoreParty() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);

            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appReadyTimeout", 1);

            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);

            assertFalse(plugin._reload());

            final Phaser semaphore = (Phaser) getPrivateField(plugin, "semaphoreReady");
            assertEquals(0, semaphore.getRegisteredParties());
        }
    }

    @Test
    public void testNotifyAppReadyWithoutPendingReloadKeepsSemaphoreReusable() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final PluginCall call = mock(PluginCall.class);
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final BundleInfo bundle = new BundleInfo("current-bundle-id", "current-bundle", BundleStatus.SUCCESS, new Date(), "checksum");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            when(updater.getCurrentBundle()).thenReturn(bundle);

            plugin.notifyAppReady(call);

            final Phaser semaphore = (Phaser) getPrivateField(plugin, "semaphoreReady");
            assertFalse(semaphore.isTerminated());
            assertEquals(0, semaphore.getRegisteredParties());
            verify(call).resolve(any(JSObject.class));
        }
    }

    @Test
    public void testReadyCallFromPreviousPageDoesNotMarkBundleSuccess() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final PluginCall call = mock(PluginCall.class);
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final BundleInfo bundle = new BundleInfo("incoming", "2.0.0", BundleStatus.PENDING, new Date(), "checksum");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            when(updater.getCurrentBundle()).thenReturn(bundle);
            setPrivateField(plugin, "readyGuardArmed", true);
            setPrivateField(plugin, "readyGeneration", 2);

            plugin.notifyAppReady(call);

            verify(updater, never()).setSuccess(any(BundleInfo.class), any());
            verify(call).resolve(any(JSObject.class));
            assertEquals(0, ((Phaser) getPrivateField(plugin, "semaphoreReady")).getRegisteredParties());
        }
    }

    @Test
    public void testReadyCallWithMatchingGenerationMarksBundleSuccess() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final PluginCall call = mock(PluginCall.class);
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final BundleInfo bundle = new BundleInfo("incoming", "2.0.0", BundleStatus.PENDING, new Date(), "checksum");
            final JSObject data = new JSObject();
            data.put("loadGeneration", 2);

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            when(updater.getCurrentBundle()).thenReturn(bundle);
            when(call.getData()).thenReturn(data);
            setPrivateField(plugin, "readyGuardArmed", true);
            setPrivateField(plugin, "readyGeneration", 2);

            plugin.notifyAppReady(call);

            verify(updater).setSuccess(bundle, true);
        }
    }

    @Test
    public void testShouldAcceptReadyCallOnlyMatchesStampedGeneration() {
        assertTrue(CapacitorUpdaterPlugin.shouldAcceptReadyCall(false, 1, false, 0));
        assertFalse(CapacitorUpdaterPlugin.shouldAcceptReadyCall(true, 2, false, 0));
        assertFalse(CapacitorUpdaterPlugin.shouldAcceptReadyCall(true, 2, true, 1));
        assertTrue(CapacitorUpdaterPlugin.shouldAcceptReadyCall(true, 2, true, 2));
        final String script = CapacitorUpdaterPlugin.readyGenerationScript(2);
        assertTrue(script.contains("window.__CAPGO_READY_GEN=2"));
        assertTrue(script.contains("cap.nativePromise"));
        assertFalse(script.contains("plugin.notifyAppReady="));
    }

    @Test
    public void testSendReadyToJsWithoutPendingEmitsImmediately() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(null);

            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final BundleInfo bundle = new BundleInfo("id", "1.0.0", BundleStatus.SUCCESS, new Date(), "checksum");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appReadyTimeout", 2000);
            setPrivateField(plugin, "autoSplashscreen", false);
            when(updater.getCurrentBundle()).thenReturn(bundle);

            final long start = System.currentTimeMillis();
            invokeSendReadyToJs(plugin, bundle, "disabled");
            final long elapsed = System.currentTimeMillis() - start;

            assertTrue(plugin.hasNotifiedEvent("appReady"));
            assertEquals("disabled", plugin.getNotifiedEventPayload("appReady").getString("status"));
            assertTrue("expected immediate emit, took " + elapsed + "ms", elapsed < 500);
            assertFalse((Boolean) getPrivateField(plugin, "pendingNotifyAppReadyWait"));
        }
    }

    @Test
    public void testLegacyCompletionRetainsContextOwnedReadinessWait() throws Exception {
        assertSuccessorReadinessWait(true);
    }

    @Test
    public void testLegacyCompletionRetainsLegacyReadinessWait() throws Exception {
        assertSuccessorReadinessWait(false);
    }

    private void assertSuccessorReadinessWait(final boolean contextOwned) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            setPrivateField(plugin, "autoSplashscreen", true);
            plugin.setAutoUpdateModeForTesting("always");
            plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
            final Object deadline = getPrivateField(plugin, "splashscreenTimeoutRunnable");
            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            if (contextOwned) {
                final CapgoUpdater.BackgroundDownloadContext owner = new CapgoUpdater.BackgroundDownloadContext(0, true);
                setPrivateField(plugin, "backgroundDownloadContext", owner);
                plugin.emitLaunchDownloadReady(updater.getCurrentBundle(), "download settled", owner);
            } else {
                invokeSendReadyToJs(plugin, updater.getCurrentBundle(), "first legacy completion");
            }
            invokeSendReadyToJs(plugin, updater.getCurrentBundle(), "later legacy completion");
            assertFalse("The successor must not bypass the consumed readiness gate", plugin.hasNotifiedEvent("appReady"));
            assertSame(deadline, getPrivateField(plugin, "splashscreenTimeoutRunnable"));
            assertEquals(2, plugin.workers.size());
            invokePrivateVoidMethod(plugin, "semaphoreDown");
            while (!plugin.workers.isEmpty()) {
                plugin.workers.remove(0).run();
            }
            assertEquals(2, ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("appReady"::equals).count());
            assertFalse(plugin.hasSplashscreenTimeoutScheduledForTesting());
        }
    }

    @Test
    public void testBackgroundReloadCarriesContextlessReadinessCompletion() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            invokeSendReadyToJs(plugin, updater.getCurrentBundle(), "old page");
            final Phaser gate = (Phaser) getPrivateField(plugin, "semaphoreReady");
            final int oldPhase = gate.getPhase();
            // The actual background reload arms this gate before applying its new page.
            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            assertEquals("Replacing the page must retire the consumed waiter party", 1, gate.getRegisteredParties());
            assertNotEquals(oldPhase, gate.getPhase());
            invokeSendReadyToJs(plugin, updater.getCurrentBundle(), "new page");
            assertFalse(plugin.hasNotifiedEvent("appReady"));
            invokePrivateVoidMethod(plugin, "semaphoreDown");
            plugin.workers.remove(0).run();
            assertEquals("old page", plugin.getNotifiedEventPayload("appReady").getString("status"));
            assertEquals(1, ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("appReady"::equals).count());
            plugin.workers.remove(0).run();
            assertEquals(2, ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("appReady"::equals).count());
            assertEquals("new page", plugin.getNotifiedEventPayload("appReady").getString("status"));
        }
    }

    @Test
    public void testBackgroundInstallDispatchDoesNotWaitForReadiness() throws Exception {
        assertBackgroundInstallDispatchBeforeReadiness(false);
    }

    @Test
    public void testDelayedBackgroundInstallDispatchDoesNotWaitForReadiness() throws Exception {
        assertBackgroundInstallDispatchBeforeReadiness(true);
    }

    private void assertBackgroundInstallDispatchBeforeReadiness(final boolean delayClears) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("background");
            setPrivateField(plugin, "appInBackground", true);
            setPrivateField(plugin, "appReadyTimeout", 50);
            if (delayClears) {
                final DelayUpdateUtils delays = (DelayUpdateUtils) getPrivateField(plugin, "delayUpdateUtils");
                when(delays.parseDelayConditions(anyString())).thenReturn(
                    new ArrayList<>(List.of(new DelayCondition(DelayUntilNext.background, ""))),
                    new ArrayList<>()
                );
            }
            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            final CapgoUpdater.BackgroundDownloadContext owner = new CapgoUpdater.BackgroundDownloadContext(0, false);
            setPrivateField(plugin, "backgroundDownloadContext", owner);
            plugin.scheduleDirectUpdateFinish(updater.getBundleInfo("bundleB002"), owner);
            plugin.workers.remove(0).run();
            assertEquals(
                "Dispatch must not consume the readiness timeout",
                1,
                ((Phaser) getPrivateField(plugin, "semaphoreReady")).getRegisteredParties()
            );
            assertFalse(plugin.hasNotifiedEvent("appReady"));
            assertEquals("Readiness and installation must both be dispatched", 2, plugin.workers.size());
            plugin.workers.remove(1).run();
            assertEquals(1, plugin.reloadCalls);
            assertEquals("bundleB002", updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
            invokePrivateVoidMethod(plugin, "semaphoreDown");
            plugin.workers.remove(0).run();
            assertTrue(plugin.hasNotifiedEvent("appReady"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testRetryReadinessDoesNotBlockContextCancellation() throws Exception {
        try (
            MockedStatic<Looper> mainLoopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            mainLoopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            final CapgoUpdater.BackgroundDownloadContext original = new CapgoUpdater.BackgroundDownloadContext(0, true);
            final CapgoUpdater.BackgroundDownloadContext replacement = new CapgoUpdater.BackgroundDownloadContext(1, true);
            original.deferredForRetry = true;
            setPrivateField(plugin, "backgroundDownloadContext", replacement);
            setPrivateField(plugin, "appReadyTimeout", 2000);
            ((Map<String, CapgoUpdater.BackgroundDownloadContext>) getPrivateField(updater, "backgroundDownloadContexts")).put(
                "retry",
                original
            );
            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            final CountDownLatch entered = new CountDownLatch(1);
            final CountDownLatch returned = new CountDownLatch(1);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            doAnswer((inv) -> {
                entered.countDown();
                plugin.reuseBackgroundDownload(inv.getArgument(0), inv.getArgument(1));
                return null;
            })
                .when(updater)
                .backgroundDownloadReused(any(), any());
            final Thread handoff = new Thread(() -> {
                try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
                    loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
                    assertTrue(updater.reuseBackgroundDownload("retry", replacement));
                    returned.countDown();
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            handoff.start();
            try {
                assertTrue(entered.await(1, TimeUnit.SECONDS));
                assertTrue("Handoff must release the context monitor before readiness", returned.await(500, TimeUnit.MILLISECONDS));
                final Method complete = CapgoUpdater.class.getDeclaredMethod(
                    "completeBackgroundDownload",
                    String.class,
                    CapgoUpdater.BackgroundDownloadContext.class,
                    Runnable.class
                );
                complete.setAccessible(true);
                complete.invoke(updater, "retry", original, (Runnable) () -> {});
                assertFalse(updater.reuseBackgroundDownload("retry", replacement));
                assertFalse(plugin.hasNotifiedEvent("appReady"));
            } finally {
                invokePrivateVoidMethod(plugin, "semaphoreDown");
                handoff.join(3000);
            }
            assertNull(failure.get());
            assertFalse(handoff.isAlive());
        }
    }

    @Test
    public void testSendReadyToJsWithPendingUnblocksAfterNotifyAppReady() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(null);

            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final PluginCall call = mock(PluginCall.class);
            final BundleInfo bundle = new BundleInfo("id", "1.0.0", BundleStatus.SUCCESS, new Date(), "checksum");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appReadyTimeout", 5000);
            setPrivateField(plugin, "autoSplashscreen", false);
            when(updater.getCurrentBundle()).thenReturn(bundle);

            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            assertTrue((Boolean) getPrivateField(plugin, "pendingNotifyAppReadyWait"));

            // Signal before sendReadyToJs waits — proves pending wait observes notifyAppReady.
            plugin.notifyAppReady(call);

            final long start = System.currentTimeMillis();
            invokeSendReadyToJs(plugin, bundle, "update installed");
            final long elapsed = System.currentTimeMillis() - start;

            assertTrue(plugin.hasNotifiedEvent("appReady"));
            assertEquals("update installed", plugin.getNotifiedEventPayload("appReady").getString("status"));
            assertTrue("expected quick unblock after notifyAppReady, took " + elapsed + "ms", elapsed < 500);
            assertFalse((Boolean) getPrivateField(plugin, "pendingNotifyAppReadyWait"));
            assertEquals(0, ((Phaser) getPrivateField(plugin, "semaphoreReady")).getRegisteredParties());
        }
    }

    @Test
    public void testSupersededSendReadyToJsReportsTheAcknowledgedReplacementBundle() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            looperMock.when(Looper::myLooper).thenReturn(null);

            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleB002"));
            final BundleInfo acknowledged = updater.getCurrentBundle();
            final BundleInfo newerSelection = new BundleInfo("bundleC003", "3.0.0", BundleStatus.PENDING, new Date(), "c");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appReadyTimeout", 50);
            setPrivateField(plugin, "autoSplashscreen", false);
            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");

            final PluginCall ready = mock(PluginCall.class);
            when(ready.getData()).thenReturn(new JSObject());
            plugin.notifyAppReady(ready);
            verify(ready).resolve(any(JSObject.class));

            doReturn(newerSelection).when(updater).getCurrentBundle();
            invokeSendReadyToJs(plugin, null, "Direct update superseded by a newer reload");

            final JSObject payload = plugin.getNotifiedEventPayload("appReady");
            assertNotNull(payload);
            final JSObject bundleJson = payload.getJSObject("bundle");
            assertNotNull(bundleJson);
            assertEquals(acknowledged.getId(), bundleJson.getString("id"));
            assertNotEquals(newerSelection.getId(), bundleJson.getString("id"));
        }
    }

    @Test
    public void testSupersededSendReadyToJsWithoutReplacementWaitReportsCurrentBundle() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            looperMock.when(Looper::myLooper).thenReturn(null);

            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final BundleInfo bundleA = updater.getCurrentBundle();
            final BundleInfo bundleC = new BundleInfo("bundleC003", "3.0.0", BundleStatus.PENDING, new Date(), "c");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "autoSplashscreen", false);

            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            final PluginCall readyA = mock(PluginCall.class);
            when(readyA.getData()).thenReturn(new JSObject());
            plugin.notifyAppReady(readyA);

            // A background reload without a WebView must retire its own wait and leave no stale owner.
            setPrivateField(plugin, "appInBackground", true);
            assertFalse(plugin._reload());
            assertEquals(-1, getPrivateField(plugin, "pendingNotifyAppReadyPhase"));
            when(updater.getBundleInfo("bundleC003")).thenReturn(bundleC);
            doReturn(bundleC).when(updater).getCurrentBundle();
            invokeSendReadyToJs(plugin, null, "Direct update superseded before replacement armed ready");

            final JSObject payload = plugin.getNotifiedEventPayload("appReady");
            assertNotNull(payload);
            final JSObject bundleJson = payload.getJSObject("bundle");
            assertNotNull(bundleJson);
            assertEquals(bundleC.getId(), bundleJson.getString("id"));
            assertNotEquals(bundleA.getId(), bundleJson.getString("id"));
        }
    }

    // An earlier acknowledgement must not win while the completion waits for a newer replacement phase.
    @Test
    public void testSupersededSendReadyToJsWaitingOnReplacementPhaseReportsReplacementBundle() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            looperMock.when(Looper::myLooper).thenReturn(null);

            final Logger logger = mock(Logger.class);
            final AtomicReference<Thread> readinessWorker = new AtomicReference<>();
            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin() {
                @Override
                public Thread startNewThread(final Runnable function) {
                    final Thread worker = new Thread(function);
                    readinessWorker.set(worker);
                    worker.setDaemon(true);
                    worker.start();
                    return worker;
                }
            };
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final BundleInfo bundleA = updater.getCurrentBundle();
            final BundleInfo bundleX = new BundleInfo("bundleX999", "9.0.0", BundleStatus.SUCCESS, new Date(), "x");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(logger);
            setPrivateField(plugin, "appReadyTimeout", 5000);
            setPrivateField(plugin, "autoSplashscreen", false);

            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            final Phaser phaser = (Phaser) getPrivateField(plugin, "semaphoreReady");
            assertTrue("bundle A arms a readiness phase", phaser.getRegisteredParties() > 0);

            final PluginCall readyA = mock(PluginCall.class);
            when(readyA.getData()).thenReturn(new JSObject());
            plugin.notifyAppReady(readyA);
            verify(readyA).resolve(any(JSObject.class));
            assertEquals(bundleA.getId(), ((BundleInfo) getPrivateField(plugin, "acknowledgedReadyBundle")).getId());

            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            assertTrue("the replacement reload arms its own phase", phaser.getRegisteredParties() > 0);

            final AtomicReference<Exception> failure = new AtomicReference<>();
            final Thread completionCaller = new Thread(() -> {
                try {
                    invokeSendReadyToJs(plugin, null, "Direct update superseded by a newer reload");
                } catch (Exception e) {
                    failure.set(e);
                }
            });
            completionCaller.setDaemon(true);
            completionCaller.start();

            final long workerDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (readinessWorker.get() == null && System.nanoTime() < workerDeadline) {
                Thread.sleep(5);
            }
            final Thread worker = readinessWorker.get();
            assertNotNull("sendReadyToJs started a readiness worker", worker);
            assertTrue("the readiness worker waits on the replacement phase", awaitParkedIn(worker, "semaphoreWait", 5_000));
            assertFalse(plugin.hasNotifiedEvent("appReady"));

            when(updater.getBundleInfo("bundleX999")).thenReturn(bundleX);
            doReturn(bundleX).when(updater).getCurrentBundle();
            final PluginCall readyX = mock(PluginCall.class);
            when(readyX.getData()).thenReturn(new JSObject());
            plugin.notifyAppReady(readyX);

            worker.join(5_000);
            completionCaller.join(5_000);
            assertNull(failure.get());
            assertFalse(worker.isAlive());
            verify(logger, never()).error(org.mockito.ArgumentMatchers.startsWith("Semaphore timeout"));

            final JSObject payload = plugin.getNotifiedEventPayload("appReady");
            assertNotNull(payload);
            final JSObject bundleJson = payload.getJSObject("bundle");
            assertNotNull(bundleJson);
            assertEquals(bundleX.getId(), bundleJson.getString("id"));
            assertNotEquals(bundleA.getId(), bundleJson.getString("id"));
        }
    }

    @Test
    public void testSupersededSendReadyToJsAfterReplacementReadyTimeoutReportsCurrentBundle() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            looperMock.when(Looper::myLooper).thenReturn(null);

            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final BundleInfo bundleA = updater.getCurrentBundle();
            final BundleInfo bundleB = new BundleInfo("bundleB002", "2.0.0", BundleStatus.SUCCESS, new Date(), "b");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "autoSplashscreen", false);

            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            final PluginCall readyA = mock(PluginCall.class);
            when(readyA.getData()).thenReturn(new JSObject());
            plugin.notifyAppReady(readyA);
            verify(readyA).resolve(any(JSObject.class));

            when(updater.getBundleInfo("bundleB002")).thenReturn(bundleB);
            doReturn(bundleB).when(updater).getCurrentBundle();
            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            final int replacementPhase = (Integer) getPrivateField(plugin, "pendingNotifyAppReadyPhase");
            assertTrue(replacementPhase >= 0);
            final Method cleanupTimedOut = CapacitorUpdaterPlugin.class.getDeclaredMethod("cleanupTimedOutSemaphoreWait", int.class);
            cleanupTimedOut.setAccessible(true);
            cleanupTimedOut.invoke(plugin, replacementPhase);

            invokeSendReadyToJs(plugin, null, "Direct update superseded by a newer reload");

            final JSObject payload = plugin.getNotifiedEventPayload("appReady");
            assertNotNull(payload);
            final JSObject bundleJson = payload.getJSObject("bundle");
            assertNotNull(bundleJson);
            assertEquals(bundleB.getId(), bundleJson.getString("id"));
            assertNotEquals(bundleA.getId(), bundleJson.getString("id"));
        }
    }

    @Test
    public void testPreviewExitDoesNotFinalizeWhenNavigationIsVisibleWithoutTheCarryingPage() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.currentBundle = new BundleInfo("preview-id", "preview", BundleStatus.SUCCESS, new Date(), "preview");
            updater.previewFallbackBundle = new BundleInfo("fallback-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "fallback");
            plugin.implementation = updater;
            plugin.previewSessionEnabled = true;
            plugin.setLoggerForTesting(mock(Logger.class));

            final Class<?> readyPageClass = Class.forName("ee.forgr.capacitor_updater.CapacitorUpdaterPlugin$ReadyPageState");
            final java.lang.reflect.Constructor<?> readyPage = readyPageClass.getDeclaredConstructor(
                String.class,
                int.class,
                boolean.class
            );
            readyPage.setAccessible(true);

            setPrivateField(plugin, "liveReadyPage", readyPage.newInstance("versions/preview-id", 1, true));
            setNewestNavigatedReload(plugin, 2L);
            setLastReloadSupersededOnThisThread(plugin, true);

            final java.util.concurrent.atomic.AtomicLong selections = (java.util.concurrent.atomic.AtomicLong) getPrivateField(
                plugin,
                "previewSelections"
            );
            final java.util.concurrent.atomic.AtomicLong sessionGeneration = (java.util.concurrent.atomic.AtomicLong) getPrivateField(
                plugin,
                "previewSessionGeneration"
            );
            final java.lang.reflect.Method finish = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "finishPreviewExit",
                String.class,
                long.class,
                long.class,
                Runnable.class,
                java.util.concurrent.atomic.AtomicBoolean.class
            );
            finish.setAccessible(true);
            final java.util.concurrent.atomic.AtomicBoolean finalized = new java.util.concurrent.atomic.AtomicBoolean();
            final Runnable markFinalized = () -> finalized.set(true);
            assertFalse(
                (Boolean) finish.invoke(plugin, "versions/fallback-id", selections.get(), sessionGeneration.get(), markFinalized, finalized)
            );
            assertFalse(finalized.get());
            assertTrue(plugin.hasActivePreviewSession());

            setPrivateField(plugin, "pendingNavigationLivePage", readyPage.newInstance("versions/fallback-id", 2, true));
            assertTrue(
                (Boolean) finish.invoke(plugin, "versions/fallback-id", selections.get(), sessionGeneration.get(), markFinalized, finalized)
            );
            assertTrue(finalized.get());
        }
    }

    @Test
    public void testFinishPreviewExitTokenFastPathRequiresThisExitFinalized() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            plugin.setLoggerForTesting(mock(Logger.class));

            final java.util.concurrent.atomic.AtomicLong selections = (java.util.concurrent.atomic.AtomicLong) getPrivateField(
                plugin,
                "previewSelections"
            );
            final java.util.concurrent.atomic.AtomicLong sessionGeneration = (java.util.concurrent.atomic.AtomicLong) getPrivateField(
                plugin,
                "previewSessionGeneration"
            );
            setPrivateField(plugin, "lastFinalizedPreviewSelectionToken", selections.get());
            setPrivateField(plugin, "lastFinalizedPreviewSessionGeneration", sessionGeneration.get());

            final java.lang.reflect.Method finish = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "finishPreviewExit",
                String.class,
                long.class,
                long.class,
                Runnable.class,
                java.util.concurrent.atomic.AtomicBoolean.class
            );
            finish.setAccessible(true);
            final java.util.concurrent.atomic.AtomicBoolean firstExitFinalized = new java.util.concurrent.atomic.AtomicBoolean(true);
            final java.util.concurrent.atomic.AtomicBoolean secondExitFinalized = new java.util.concurrent.atomic.AtomicBoolean(false);
            final Runnable noop = () -> {};
            assertTrue(
                (Boolean) finish.invoke(plugin, "versions/fallback-a", selections.get(), sessionGeneration.get(), noop, firstExitFinalized)
            );
            assertFalse(
                (Boolean) finish.invoke(plugin, "versions/fallback-b", selections.get(), sessionGeneration.get(), noop, secondExitFinalized)
            );
        }
    }

    @Test
    public void testFinishPreviewExitReturnsSuccessWhenAlreadyFinalizedDespiteSelectionChange() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadBypassCapacitorUpdaterPlugin plugin = new ReloadBypassCapacitorUpdaterPlugin();
            plugin.setLoggerForTesting(mock(Logger.class));

            final java.util.concurrent.atomic.AtomicLong selections = (java.util.concurrent.atomic.AtomicLong) getPrivateField(
                plugin,
                "previewSelections"
            );
            final long selectionsAtStart = selections.get();
            final java.util.concurrent.atomic.AtomicLong sessionGeneration = (java.util.concurrent.atomic.AtomicLong) getPrivateField(
                plugin,
                "previewSessionGeneration"
            );
            final java.lang.reflect.Method finish = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "finishPreviewExit",
                String.class,
                long.class,
                long.class,
                Runnable.class,
                java.util.concurrent.atomic.AtomicBoolean.class
            );
            finish.setAccessible(true);
            final java.util.concurrent.atomic.AtomicBoolean exitFinalized = new java.util.concurrent.atomic.AtomicBoolean(true);
            final Runnable noop = () -> {};
            selections.incrementAndGet();
            assertTrue(
                (Boolean) finish.invoke(plugin, "versions/fallback", selectionsAtStart, sessionGeneration.get(), noop, exitFinalized)
            );
        }
    }

    @Test
    public void testSendReadyToJsWithPendingTimesOutAndStillEmits() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(null);

            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final BundleInfo bundle = new BundleInfo("id", "1.0.0", BundleStatus.SUCCESS, new Date(), "checksum");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appReadyTimeout", 50);
            setPrivateField(plugin, "autoSplashscreen", false);
            when(updater.getCurrentBundle()).thenReturn(bundle);

            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");

            final long start = System.currentTimeMillis();
            invokeSendReadyToJs(plugin, bundle, "disabled");
            final long elapsed = System.currentTimeMillis() - start;

            assertTrue(plugin.hasNotifiedEvent("appReady"));
            assertTrue("expected timeout wait, took " + elapsed + "ms", elapsed >= 40);
            assertFalse((Boolean) getPrivateField(plugin, "pendingNotifyAppReadyWait"));
            assertEquals(0, ((Phaser) getPrivateField(plugin, "semaphoreReady")).getRegisteredParties());
        }
    }

    @Test
    public void testReloadClearsLaunchPendingNotifyWait() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            looperMock.when(Looper::myLooper).thenReturn(null);

            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);

            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appReadyTimeout", 1);

            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);

            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            assertTrue((Boolean) getPrivateField(plugin, "pendingNotifyAppReadyWait"));

            plugin._reload();

            assertFalse((Boolean) getPrivateField(plugin, "pendingNotifyAppReadyWait"));
            assertEquals(-1, (int) getPrivateField(plugin, "pendingNotifyAppReadyPhase"));
        }
    }

    @Test
    public void testForegroundReloadClearsConsumedLaunchWait() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appReadyTimeout", 1);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);
            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            invokeSendReadyToJs(plugin, new BundleInfo("id", "old", BundleStatus.SUCCESS, new Date(), ""), "old page");
            assertFalse((Boolean) getPrivateField(plugin, "pendingNotifyAppReadyWait"));
            plugin._reload();
            assertEquals(
                "The consumed launch party must not leak into reload",
                0,
                ((Phaser) getPrivateField(plugin, "semaphoreReady")).getRegisteredParties()
            );
            assertEquals(-1, (int) getPrivateField(plugin, "pendingNotifyAppReadyPhase"));
        }
    }

    @Test
    public void testSendReadyToJsOnMainThreadDoesNotBlockCaller() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);

            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            final CapgoUpdater updater = mock(CapgoUpdater.class);
            final PluginCall call = mock(PluginCall.class);
            final BundleInfo bundle = new BundleInfo("id", "1.0.0", BundleStatus.SUCCESS, new Date(), "checksum");

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appReadyTimeout", 5000);
            setPrivateField(plugin, "autoSplashscreen", false);
            when(updater.getCurrentBundle()).thenReturn(bundle);

            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            plugin.notifyAppReady(call);

            final long start = System.currentTimeMillis();
            invokeSendReadyToJs(plugin, bundle, "disabled");
            final long elapsed = System.currentTimeMillis() - start;

            assertTrue(plugin.hasNotifiedEvent("appReady"));
            assertTrue("main-thread caller should not block on wait, took " + elapsed + "ms", elapsed < 1000);
        }
    }

    @Test
    public void testInstallNextDispatchesReloadOffLifecycleThread() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final InstallNextDispatchPlugin plugin = new InstallNextDispatchPlugin();
            final InstallNextCapgoUpdater updater = new InstallNextCapgoUpdater();
            setPrivateField(plugin, "appInBackground", true);
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final DelayUpdateUtils delayUpdateUtils = mock(DelayUpdateUtils.class);

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            when(prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]")).thenReturn("[]");
            when(delayUpdateUtils.parseDelayConditions("[]")).thenReturn(new ArrayList<>());

            setPrivateField(plugin, "prefs", prefs);
            setPrivateField(plugin, "delayUpdateUtils", delayUpdateUtils);

            invokePrivateVoidMethod(plugin, "installNext");

            assertTrue(plugin.startNewThreadCalled);
            assertTrue(plugin.reloadCalled);
            assertEquals(1, updater.setCalls);
            assertNull(updater.lastSetNextBundleId);
        }
    }

    @Test
    public void testTimedOutCompletionAndBackgroundTransitionInstallOnlyOnce() throws Exception {
        assertDeferredCompletionAndBackgroundTransitionInstallOnlyOnce(false);
    }

    @Test
    public void testDelayedCompletionAndBackgroundTransitionInstallOnlyOnce() throws Exception {
        assertDeferredCompletionAndBackgroundTransitionInstallOnlyOnce(true);
    }

    private void assertDeferredCompletionAndBackgroundTransitionInstallOnlyOnce(final boolean delayed) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.simulatePendingActiveBundleOnSet = true;
            final ArrayList<DelayCondition> conditions = new ArrayList<>();
            if (delayed) {
                conditions.add(new DelayCondition(DelayUntilNext.kill, ""));
            }
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, conditions);
            plugin.configureDirectUpdateModeForTesting("onLaunch", true);
            setPrivateField(plugin, "autoSplashscreenTimedOut", true);
            plugin.onReady = () -> {
                conditions.clear();
                // The transition sees the queued bundle before direct completion asks to install it.
                plugin.appMovedToBackground();
            };
            plugin.scheduleDirectUpdateFinish(new BundleInfo("download-id", "2.0.0", BundleStatus.PENDING, new Date(), "checksum"));
            plugin.workers.remove(0).run();
            final int admittedWorkers = plugin.workers.size();
            while (!plugin.workers.isEmpty()) {
                plugin.workers.remove(0).run();
            }

            assertEquals("Only one installation may be admitted before dispatch", 1, admittedWorkers);
            assertEquals(1, updater.setCalls);
            assertEquals(1, plugin.reloadCalls);
            assertEquals("download-id", updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
            assertEquals(1, ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("set"::equals).count());
        }
    }

    @Test
    public void testBackgroundInstallPreservesBundleQueuedDuringReload() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.simulatePendingActiveBundleOnSet = true;
            updater.setNextBundle("first-id");
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.beforeReload = () -> {
                assertFalse("Reload must not hold the plugin monitor", Thread.holdsLock(plugin));
                updater.setNextBundle("newer-id");
                plugin.installNextIfInBackground();
            };
            plugin.appMovedToBackground();
            plugin.workers.remove(0).run();

            assertEquals("first-id", updater.getCurrentBundle().getId());
            assertNotNull("Completing the first install must preserve a newer queued bundle", updater.getNextBundle());
            assertEquals("newer-id", updater.getNextBundle().getId());
            assertEquals(1, updater.setCalls);
            assertEquals(1, plugin.reloadCalls);

            plugin.beforeReload = null;
            // Completion must also service the download whose request arrived during the reload.
            assertEquals(1, plugin.workers.size());
            plugin.installNextIfInBackground();
            assertEquals(1, plugin.workers.size());
            plugin.workers.remove(0).run();
            assertEquals("newer-id", updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
            assertEquals(2, updater.setCalls);
            assertEquals(2, plugin.reloadCalls);
        }
    }

    @Test
    public void testAcceptedReadinessFinishesBeforeReplacementStaging() throws Exception {
        assertAcceptedReadinessFinishesBeforeReplacementStaging(true);
    }

    @Test
    public void testAcceptedReadinessSurvivesFailedReplacementStaging() throws Exception {
        assertAcceptedReadinessFinishesBeforeReplacementStaging(false);
    }

    private void assertAcceptedReadinessFinishesBeforeReplacementStaging(final boolean reloadSucceeds) throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.reloadResult = reloadSucceeds;
            setPrivateField(plugin, "readyGeneration", 7);
            setPrivateField(plugin, "readyGuardArmed", true);
            setPrivateField(plugin, "autoDeletePrevious", false);
            final PluginCall readyCall = mock(PluginCall.class);
            when(readyCall.getData()).thenReturn(new JSObject().put("loadGeneration", 7));
            final CountDownLatch accepted = new CountDownLatch(1);
            final CountDownLatch resume = new CountDownLatch(1);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread ready = new Thread(() -> plugin.notifyAppReady(readyCall));
            final java.util.concurrent.atomic.AtomicBoolean paused = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer((invocation) -> {
                if (Thread.currentThread() == ready && paused.compareAndSet(false, true)) {
                    accepted.countDown();
                    assertTrue(resume.await(2, TimeUnit.SECONDS));
                }
                return invocation.callRealMethod();
            })
                .when(updater)
                .getCurrentBundle();
            final Thread replacement = new Thread(() -> {
                try {
                    final Method apply = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                        "applyDownloadedBundleForDirectUpdate",
                        BundleInfo.class
                    );
                    apply.setAccessible(true);
                    assertEquals(reloadSucceeds, apply.invoke(plugin, updater.getBundleInfo("bundleB002")));
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            ready.start();
            try {
                assertTrue(accepted.await(2, TimeUnit.SECONDS));
                replacement.start();
                replacement.join(150);
            } finally {
                resume.countDown();
                ready.join(2000);
                replacement.join(2000);
            }
            assertNull(failure.get());
            assertFalse(ready.isAlive());
            assertFalse(replacement.isAlive());
            assertEquals(BundleStatus.SUCCESS, updater.getBundleInfo("bundleA001").getStatus());
            assertEquals(BundleStatus.PENDING, updater.getBundleInfo("bundleB002").getStatus());
            assertEquals("The recovery snapshot must include accepted readiness", "bundleA001", updater.getFallbackBundle().getId());
            assertEquals(reloadSucceeds ? "bundleB002" : "bundleA001", updater.getCurrentBundle().getId());
        }
    }

    @Test
    public void testCachedStagingRejectsPreviousPageReadiness() throws Exception {
        assertResponseStagingRejectsPreviousReadiness(false);
    }

    @Test
    public void testBuiltinStagingRejectsPreviousPageReadiness() throws Exception {
        assertResponseStagingRejectsPreviousReadiness(true);
    }

    private void assertResponseStagingRejectsPreviousReadiness(final boolean builtin) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final BundleInfo incoming = updater.getBundleInfo(builtin ? BundleInfo.ID_BUILTIN : "bundleB002");
            doReturn(incoming).when(updater).getBundleInfoByName(incoming.getVersionName());
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((invocation) -> {
                response.set(invocation.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            setPrivateField(plugin, "readyGeneration", 7);
            setPrivateField(plugin, "readyGuardArmed", true);
            final PluginCall ready = mock(PluginCall.class);
            when(ready.getData()).thenReturn(new JSObject().put("loadGeneration", 7));
            plugin.beforeReload = () -> {
                plugin.notifyAppReady(ready);
                verify(updater, never()).setSuccess(any(), any());
            };
            runAutomaticInstall(plugin, updater, builtin ? "builtin" : "cached", incoming, response);
            assertEquals(1, plugin.reloadCalls);
            verify(ready).resolve(any(JSObject.class));
        }
    }

    @Test
    public void testFailedStagingKeepsPreviousPageReadinessValid() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            doReturn(false).when(updater).stagePendingReload(any());
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            setPrivateField(plugin, "readyGeneration", 7);
            setPrivateField(plugin, "readyGuardArmed", true);
            setPrivateField(plugin, "autoDeletePrevious", false);
            final Method apply = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyDownloadedBundleForDirectUpdate", BundleInfo.class);
            apply.setAccessible(true);
            assertEquals(Boolean.FALSE, apply.invoke(plugin, updater.getBundleInfo("bundleB002")));
            final PluginCall ready = mock(PluginCall.class);
            when(ready.getData()).thenReturn(new JSObject().put("loadGeneration", 7));
            plugin.notifyAppReady(ready);
            assertEquals(BundleStatus.SUCCESS, updater.getBundleInfo("bundleA001").getStatus());
            assertEquals(0, plugin.reloadCalls);
        }
    }

    @Test
    public void testCurrentWatchdogRetainsAdmissionThroughRollback() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            final SharedPreferences prefs = (SharedPreferences) getPrivateField(plugin, "prefs");
            when(prefs.edit()).thenReturn(mock(SharedPreferences.Editor.class, RETURNS_SELF));
            setPrivateField(plugin, "autoDeleteFailed", false);
            setPrivateField(plugin, "automaticInstallInProgress", true);
            armReloadReadyGuard(plugin, nextReloadNumber(plugin));
            plugin.beforeReload = () -> {
                plugin.beforeReload = null;
                assertFalse("Rollback must not wait for the page under the ownership monitor", Thread.holdsLock(plugin));
                try {
                    // The failed install can finish while its watchdog is still reloading fallback.
                    invokePrivateVoidMethod(plugin, "releaseAutomaticInstall");
                    setPrivateField(plugin, "appInBackground", true);
                    assertTrue(updater.setNextBundle("bundleB002"));
                    plugin.installNextIfInBackground();
                    assertTrue("Replacement must wait for rollback dispatch", plugin.workers.isEmpty());
                } catch (Exception error) {
                    throw new AssertionError(error);
                }
            };
            invokeCheckRevert(plugin);
            assertTrue(plugin.hasNotifiedEvent("updateFailed"));
            assertEquals(BundleStatus.ERROR, updater.getBundleInfo("bundleA001").getStatus());
            assertEquals(BundleInfo.ID_BUILTIN, updater.getCurrentBundle().getId());
            assertEquals(1, plugin.workers.size());
            plugin.workers.remove(0).run();
            assertEquals("bundleB002", updater.getCurrentBundle().getId());
        }
    }

    @Test
    public void testFreshStagingRejectsPreviousPageReadiness() throws Exception {
        assertStagingRejectsPreviousPageReadiness(false, false);
    }

    @Test
    public void testQueuedStagingRejectsPreviousPageReadiness() throws Exception {
        assertStagingRejectsPreviousPageReadiness(true, false);
    }

    @Test
    public void testFreshStagingRejectsUnstampedPreviousPageReadiness() throws Exception {
        assertStagingRejectsPreviousPageReadiness(false, true);
    }

    private void assertStagingRejectsPreviousPageReadiness(final boolean queued, final boolean unstamped) throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            setPrivateField(plugin, "readyGeneration", 7);
            setPrivateField(plugin, "readyGuardArmed", !unstamped);
            setPrivateField(plugin, "autoDeletePrevious", false);
            final CountDownLatch staged = new CountDownLatch(1);
            final CountDownLatch resume = new CountDownLatch(1);
            final org.mockito.stubbing.Answer<Object> pause = (invocation) -> {
                final Object result = invocation.callRealMethod();
                staged.countDown();
                assertTrue(resume.await(2, TimeUnit.SECONDS));
                return result;
            };
            if (queued) {
                doAnswer(pause).when(updater).setQueuedBundle(any());
                assertTrue(updater.setNextBundle("bundleB002"));
                setPrivateField(plugin, "appInBackground", true);
                invokePrivateVoidMethod(plugin, "installNext");
            } else {
                doAnswer(pause).when(updater).stagePendingReload(any());
            }
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread installer = new Thread(() -> {
                try {
                    if (queued) {
                        plugin.workers.remove(0).run();
                    } else {
                        final Method apply = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                            "applyDownloadedBundleForDirectUpdate",
                            BundleInfo.class
                        );
                        apply.setAccessible(true);
                        assertEquals(Boolean.TRUE, apply.invoke(plugin, updater.getBundleInfo("bundleB002")));
                    }
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            final PluginCall oldReady = mock(PluginCall.class);
            final JSObject data = new JSObject();
            if (!unstamped) data.put("loadGeneration", 7);
            when(oldReady.getData()).thenReturn(data);
            final Thread ready = new Thread(() -> plugin.notifyAppReady(oldReady));
            installer.start();
            try {
                assertTrue(staged.await(2, TimeUnit.SECONDS));
                ready.start();
                ready.join(150);
            } finally {
                resume.countDown();
                installer.join(2000);
                ready.join(2000);
            }
            assertFalse(installer.isAlive());
            assertFalse(ready.isAlive());
            assertNull(failure.get());
            assertEquals(
                "Old-page readiness must not commit a staged bundle",
                BundleStatus.PENDING,
                updater.getBundleInfo("bundleB002").getStatus()
            );
            verify(oldReady).resolve(any(JSObject.class));
        }
    }

    @Test
    public void testWatchdogDoesNotRollBackABundleWhosePageNeverLoaded() throws Exception {
        assertWatchdogRollsBackOnlyALoadedBundle(false);
    }

    @Test
    public void testWatchdogRollsBackTheBundleWhosePageLoadedWithoutReportingReady() throws Exception {
        assertWatchdogRollsBackOnlyALoadedBundle(true);
    }

    /**
     * Reload A's page is live (generation 7). Bundle B was then selected, and A's watchdog recorded B. B's
     * reload failed before loadUrl, so readiness went back to A's page. When the watchdog fires, it rolls
     * back B only if B's page is the one that loaded ({@code bLoaded}).
     */
    private void assertWatchdogRollsBackOnlyALoadedBundle(final boolean bLoaded) throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final String pathA = updater.getCurrentBundlePath();
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            setPrivateField(plugin, "autoDeleteFailed", false);
            setPrivateField(plugin, "readyGeneration", 7);
            final SharedPreferences prefs = (SharedPreferences) getPrivateField(plugin, "prefs");
            when(prefs.edit()).thenReturn(mock(SharedPreferences.Editor.class, RETURNS_SELF));
            assertTrue(updater.set("bundleB002"));
            final String livePath = bLoaded ? updater.getCurrentBundlePath() : pathA;
            final Class<?> readyPageClass = Class.forName("ee.forgr.capacitor_updater.CapacitorUpdaterPlugin$ReadyPageState");
            final java.lang.reflect.Constructor<?> readyPage = readyPageClass.getDeclaredConstructor(
                String.class,
                int.class,
                boolean.class
            );
            readyPage.setAccessible(true);
            setPrivateField(plugin, "liveReadyPage", readyPage.newInstance(livePath, 7, true));
            final Method check = CapacitorUpdaterPlugin.class.getDeclaredMethod("runDeferredAppReadyCheck", String.class, int.class);
            check.setAccessible(true);
            final String fallbackId = updater.getFallbackBundle().getId();
            check.invoke(plugin, "bundleB002", 7);
            assertEquals("rolled back only when its page loaded", bLoaded, plugin.hasNotifiedEvent("updateFailed"));
            assertEquals(bLoaded, BundleStatus.ERROR == updater.getBundleInfo("bundleB002").getStatus());
            if (bLoaded) {
                assertEquals("the rollback selects the fallback", fallbackId, updater.getCurrentBundle().getId());
            } else {
                assertEquals("the selection is left as it was", "bundleB002", updater.getCurrentBundle().getId());
            }
        }
    }

    @Test
    public void testReadyReportFromAPageShowingAnotherBundleDoesNotMarkTheSelectedOne() throws Exception {
        assertReadyReportMarksOnlyTheLoadedBundle(false);
    }

    @Test
    public void testReadyReportFromTheSelectedBundlesPageMarksIt() throws Exception {
        assertReadyReportMarksOnlyTheLoadedBundle(true);
    }

    /**
     * Page A is live (generation 7). Bundle B was selected, and its reload armed its readiness wait but
     * has not loaded yet (or failed before loadUrl, so readiness went back to A's page). When A reports
     * ready, B is not marked successful and B's readiness wait stays pending: its page never loaded, and
     * B's reload must not report ready for it. Only when B's page is the live one ({@code bLoaded}) does
     * the report mark B and release that wait.
     */
    private void assertReadyReportMarksOnlyTheLoadedBundle(final boolean bLoaded) throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final String pathA = updater.getCurrentBundlePath();
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            setPrivateField(plugin, "readyGeneration", 7);
            setPrivateField(plugin, "readyGuardArmed", true);
            final SharedPreferences prefs = (SharedPreferences) getPrivateField(plugin, "prefs");
            when(prefs.edit()).thenReturn(mock(SharedPreferences.Editor.class, RETURNS_SELF));
            assertTrue(updater.set("bundleB002"));
            final String livePath = bLoaded ? updater.getCurrentBundlePath() : pathA;
            final Class<?> readyPageClass = Class.forName("ee.forgr.capacitor_updater.CapacitorUpdaterPlugin$ReadyPageState");
            final java.lang.reflect.Constructor<?> readyPage = readyPageClass.getDeclaredConstructor(
                String.class,
                int.class,
                boolean.class
            );
            readyPage.setAccessible(true);
            setPrivateField(plugin, "liveReadyPage", readyPage.newInstance(livePath, 7, true));
            final Phaser semaphore = (Phaser) getPrivateField(plugin, "semaphoreReady");
            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            final int armedPhase = semaphore.getPhase();
            assertEquals(1, semaphore.getRegisteredParties());
            final PluginCall ready = mock(PluginCall.class);
            final JSObject data = new JSObject();
            data.put("loadGeneration", 7);
            when(ready.getData()).thenReturn(data);
            plugin.notifyAppReady(ready);
            verify(ready).resolve(any(JSObject.class));
            assertEquals(
                "only the selected bundle's page releases its readiness wait",
                bLoaded ? armedPhase + 1 : armedPhase,
                semaphore.getPhase()
            );
            assertEquals(bLoaded ? 0 : 1, semaphore.getRegisteredParties());
            assertEquals(
                "only the bundle whose page reported ready is marked",
                bLoaded ? BundleStatus.SUCCESS : BundleStatus.PENDING,
                updater.getBundleInfo("bundleB002").getStatus()
            );
            assertEquals("the selection is unchanged", "bundleB002", updater.getCurrentBundle().getId());
        }
    }

    @Test
    public void testExpiredWatchdogCannotOvertakeAdmittedReplacement() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            setPrivateField(plugin, "autoDeleteFailed", false);
            setPrivateField(plugin, "readyGeneration", 7);
            final SharedPreferences prefs = (SharedPreferences) getPrivateField(plugin, "prefs");
            when(prefs.edit()).thenReturn(mock(SharedPreferences.Editor.class, RETURNS_SELF));
            final CountDownLatch checked = new CountDownLatch(1);
            final CountDownLatch resume = new CountDownLatch(1);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread watchdog = new Thread(() -> {
                try {
                    final Method check = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                        "runDeferredAppReadyCheck",
                        String.class,
                        int.class
                    );
                    check.setAccessible(true);
                    check.invoke(plugin, "bundleA001", 7);
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            final java.util.concurrent.atomic.AtomicBoolean paused = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer((invocation) -> {
                final Object current = invocation.callRealMethod();
                if (Thread.currentThread() == watchdog && paused.compareAndSet(false, true)) {
                    checked.countDown();
                    assertTrue(resume.await(2, TimeUnit.SECONDS));
                }
                return current;
            })
                .when(updater)
                .getCurrentBundle();
            watchdog.start();
            try {
                assertTrue(checked.await(2, TimeUnit.SECONDS));
                assertTrue(updater.setNextBundle("bundleB002"));
                setPrivateField(plugin, "appInBackground", true);
                invokePrivateVoidMethod(plugin, "installNext");
                assertEquals(1, plugin.workers.size());
            } finally {
                resume.countDown();
                watchdog.join(2000);
            }
            assertNull(failure.get());
            assertFalse("The previous page's watchdog must not roll back an admitted replacement", plugin.hasNotifiedEvent("updateFailed"));
            plugin.workers.remove(0).run();
            assertEquals("bundleB002", updater.getCurrentBundle().getId());
        }
    }

    @Test
    public void testSetActivationExcludesConcurrentDeletion() throws Exception {
        assertActivationExcludesConcurrentDeletion("set");
    }

    @Test
    public void testFreshStagingDoesNotBlockReadinessDuringDeleteCancellation() throws Exception {
        assertStagingDuringDeleteCancellation("fresh");
    }

    @Test
    public void testCachedStagingDoesNotBlockReadinessDuringDeleteCancellation() throws Exception {
        assertStagingDuringDeleteCancellation("cached");
    }

    @Test
    public void testQueuedStagingDoesNotBlockReadinessDuringDeleteCancellation() throws Exception {
        assertStagingDuringDeleteCancellation("queued");
    }

    private void assertStagingDuringDeleteCancellation(final String kind) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final android.content.Context context = mock(android.content.Context.class);
            final android.content.res.AssetManager assets = mock(android.content.res.AssetManager.class);
            when(context.getAssets()).thenReturn(assets);
            when(assets.open(anyString())).thenAnswer((inv) -> new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)));
            doReturn(context).when(updater).context();
            final BundleInfo incoming = updater.getBundleInfo("bundleA001");
            doReturn(incoming).when(updater).getBundleInfoByName(incoming.getVersionName());
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            final CountDownLatch cancelling = new CountDownLatch(1);
            final CountDownLatch releaseDelete = new CountDownLatch(1);
            final CountDownLatch staging = new CountDownLatch(1);
            final CountDownLatch installed = new CountDownLatch(1);
            final CountDownLatch checked = new CountDownLatch(1);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final org.mockito.stubbing.Answer<Object> observeStage = (inv) -> {
                staging.countDown();
                return inv.callRealMethod();
            };
            if ("fresh".equals(kind)) doAnswer(observeStage).when(updater).stagePendingReload(any());
            else if ("queued".equals(kind)) doAnswer(observeStage).when(updater).setQueuedBundle(any());
            else doAnswer(observeStage).when(updater).set(any(BundleInfo.class));
            final Thread deleting = new Thread(() -> {
                try (MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class)) {
                    downloads
                        .when(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(context, "bundleB002", "bundleB002"))
                        .thenAnswer((inv) -> {
                            cancelling.countDown();
                            assertTrue(releaseDelete.await(5, TimeUnit.SECONDS));
                            return true;
                        });
                    assertTrue(updater.delete("bundleB002", true));
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
            final Thread installing = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    runAutomaticInstall(plugin, updater, kind, incoming, response);
                    if ("queued".equals(kind)) plugin.workers.remove(0).run();
                    assertEquals("bundleA001", updater.getCurrentBundle().getId());
                    installed.countDown();
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
            final Thread checking = new Thread(() -> {
                try {
                    invokeBackgroundDownload(plugin);
                    checked.countDown();
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
            boolean installedWhileCancelling = false;
            boolean checkedWhileCancelling = false;
            try {
                deleting.start();
                assertTrue(cancelling.await(2, TimeUnit.SECONDS));
                installing.start();
                assertTrue(staging.await(2, TimeUnit.SECONDS));
                checking.start();
                installedWhileCancelling = installed.await(1, TimeUnit.SECONDS);
                checkedWhileCancelling = checked.await(1, TimeUnit.SECONDS);
            } finally {
                releaseDelete.countDown();
                deleting.join(3000);
                installing.join(3000);
                checking.join(3000);
            }
            assertNull(failure.get());
            assertTrue("Automatic staging must finish while unrelated cancellation is held", installedWhileCancelling);
            assertTrue("A foreground check must retain access to the plugin monitor", checkedWhileCancelling);
            assertFalse(new File(updater.documentsDir, "versions/bundleB002").exists());
        }
    }

    @Test
    public void testPendingActivationExcludesConcurrentDeletion() throws Exception {
        assertActivationExcludesConcurrentDeletion("pending");
    }

    @Test
    public void testManualDiskDeletionDoesNotHoldActivationLock() throws Exception {
        assertDiskDeletionDoesNotHoldActivationLock(false);
    }

    @Test
    public void testTombstoneDiskDeletionDoesNotHoldActivationLock() throws Exception {
        assertDiskDeletionDoesNotHoldActivationLock(true);
    }

    private void assertDiskDeletionDoesNotHoldActivationLock(final boolean tombstone) throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        if (tombstone) assertTrue(
            updater.saveBundleInfo("bundleB002", updater.getBundleInfo("bundleB002").setStatus(BundleStatus.DELETED))
        );
        final CountDownLatch removing = new CountDownLatch(1);
        final CountDownLatch releaseDelete = new CountDownLatch(1);
        final CountDownLatch activated = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        doAnswer((inv) -> {
            removing.countDown();
            assertTrue(releaseDelete.await(5, TimeUnit.SECONDS));
            return inv.callRealMethod();
        })
            .when(updater)
            .deleteDirectory(any(File.class));
        final Thread deletion = new Thread(() -> {
            try {
                assertTrue(tombstone ? updater.deleteDeletedBundle("bundleB002") : updater.delete("bundleB002", true, false));
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        final Thread activation = new Thread(() -> {
            try {
                assertTrue(updater.set("bundleA001"));
                activated.countDown();
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        boolean activatedBeforeDelete;
        try {
            deletion.start();
            assertTrue(removing.await(2, TimeUnit.SECONDS));
            assertEquals(BundleStatus.DELETING, updater.getBundleInfo("bundleB002").getStatus());
            activation.start();
            activatedBeforeDelete = activated.await(1, TimeUnit.SECONDS);
        } finally {
            releaseDelete.countDown();
            deletion.join(3000);
            activation.join(3000);
        }
        assertNull(failure.get());
        assertTrue("Disk removal must not delay activation of a different bundle", activatedBeforeDelete);
        assertFalse(new File(updater.documentsDir, "versions/bundleB002").exists());
        assertTrue(new File(updater.documentsDir, "versions/bundleA001/index.html").exists());
    }

    @Test
    public void testDeleteClaimRejectsSameBundleActivationAndDuplicateCleanup() throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        final BundleInfo deleting = updater.getBundleInfo("bundleB002");
        final CountDownLatch removing = new CountDownLatch(1);
        final CountDownLatch releaseDelete = new CountDownLatch(1);
        final CountDownLatch rejected = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        doAnswer((inv) -> {
            removing.countDown();
            assertTrue(releaseDelete.await(5, TimeUnit.SECONDS));
            return inv.callRealMethod();
        })
            .when(updater)
            .deleteDirectory(any(File.class));
        final Thread deletion = new Thread(() -> {
            try {
                assertTrue(updater.delete(deleting.getId(), false, false));
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        final Thread contender = new Thread(() -> {
            try {
                assertFalse(updater.set(deleting));
                assertEquals(BundleStatus.DELETING, updater.getBundleInfo(deleting.getId()).getStatus());
                // A download's delayed registry write cannot bypass the active deletion claim.
                assertTrue(updater.saveBundleInfo(deleting.getId(), deleting.setStatus(BundleStatus.PENDING)));
                assertFalse(updater.set(deleting));
                assertFalse(updater.stagePendingReload(deleting));
                assertFalse(updater.stagePreviewFallbackReload(deleting));
                assertFalse(updater.setNextBundle(deleting.getId()));
                assertFalse(updater.delete(deleting.getId(), true, false));
                assertFalse(updater.deleteDeletedBundle(deleting.getId()));
                rejected.countDown();
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        boolean rejectedBeforeDelete;
        try {
            deletion.start();
            assertTrue(removing.await(2, TimeUnit.SECONDS));
            contender.start();
            rejectedBeforeDelete = rejected.await(1, TimeUnit.SECONDS);
        } finally {
            releaseDelete.countDown();
            deletion.join(3000);
            contender.join(3000);
        }
        assertNull(failure.get());
        assertTrue("Deleting IDs must be rejected without waiting for disk cleanup", rejectedBeforeDelete);
        assertEquals(BundleInfo.ID_BUILTIN, updater.getCurrentBundle().getId());
        assertEquals(BundleStatus.DELETED, updater.getBundleInfo(deleting.getId()).getStatus());
        verify(updater, times(1)).deleteDirectory(any(File.class));
        assertTrue(updater.deleteDeletedBundle(deleting.getId()));
    }

    @Test
    public void testDeleteReportsPendingRemovalCommitFailure() throws Exception {
        for (boolean removeInfo : new boolean[] { true, false }) {
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            // Intent, marker and registry finalization succeed; removing retry intent fails.
            when(updater.editor.commit()).thenReturn(true, true, true, false);
            assertFalse("Deletion must not report a durable completion", updater.delete("bundleB002", removeInfo, false));
            assertFalse(new File(updater.documentsDir, "versions/bundleB002").exists());
            assertFalse("Completed disk cleanup must not recreate a DELETING registry", updater.getBundleInfo("bundleB002").isDeleting());
        }
    }

    @Test
    public void testRestartClearsPendingDeleteAfterFilesAndRegistryAreGone() throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        final AtomicReference<Map<String, String>> beforeRemoval = new AtomicReference<>();
        final org.mockito.stubbing.Stubbing remove = mockingDetails(updater.editor)
            .getStubbings()
            .stream()
            .filter((stub) -> stub.getInvocation().getMethod().getName().equals("remove"))
            .findFirst()
            .orElseThrow();
        doAnswer((inv) -> {
            beforeRemoval.set(deletionSnapshot(updater));
            return remove.answer(inv);
        })
            .when(updater.editor)
            .remove("pendingDeleteIds");
        when(updater.editor.commit()).thenReturn(true, true, true, false);
        updater.delete("bundleB002", true, false);
        assertFalse(new File(updater.documentsDir, "versions/bundleB002").exists());
        final CapgoUpdater restarted = spy(restartedDeletionUpdater(beforeRemoval.get()));
        // The durable registry removal and disk cleanup survived, but pending-ID removal did not.
        restarted.editor.remove("bundleB002_info").commit();
        Files.delete(new File(restarted.documentsDir, "versions/bundleB002/index.html").toPath());
        Files.delete(new File(restarted.documentsDir, "versions/bundleB002").toPath());
        final android.content.Context context = mock(android.content.Context.class);
        doReturn(context).when(restarted).context();
        doReturn(null).when(restarted).getPreviewFallbackBundle();
        doReturn(null).when(restarted).getNextBundle();
        try (MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class)) {
            restarted.drainPendingDeletes();
            downloads.verifyNoInteractions();
        }
        assertEquals("Already-complete deletions must retire their pending record", "", restarted.prefs.getString("pendingDeleteIds", ""));
        assertEquals("", restarted.prefs.getString("pendingDeleteNoCancelIds", ""));
        assertFalse(restarted.prefs.contains("bundleB002_info"));
        assertTrue(new File(restarted.documentsDir, "versions/bundleA001/index.html").exists());
        assertFalse("Unknown IDs without pending intent must still be rejected", restarted.delete("unknown001", true, false));
    }

    @Test
    public void testQueueAdmissionPreventsConcurrentDeletion() throws Exception {
        assertQueueAdmissionPreventsConcurrentDeletion(false);
    }

    @Test
    public void testEmptyQueueAdmissionPreventsConcurrentDeletion() throws Exception {
        assertQueueAdmissionPreventsConcurrentDeletion(true);
    }

    private void assertQueueAdmissionPreventsConcurrentDeletion(final boolean onlyIfEmpty) throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        final CountDownLatch validated = new CountDownLatch(1);
        final CountDownLatch releaseQueue = new CountDownLatch(1);
        final CountDownLatch deleteStarted = new CountDownLatch(1);
        final CountDownLatch deleteFinished = new CountDownLatch(1);
        final AtomicReference<Boolean> queued = new AtomicReference<>();
        final AtomicReference<Boolean> deleted = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final org.mockito.stubbing.Stubbing write = mockingDetails(updater.editor)
            .getStubbings()
            .stream()
            .filter((stub) -> stub.getInvocation().getMethod().getName().equals("putString"))
            .findFirst()
            .orElseThrow();
        doAnswer((inv) -> {
            validated.countDown();
            assertTrue(releaseQueue.await(5, TimeUnit.SECONDS));
            return write.answer(inv);
        })
            .when(updater.editor)
            .putString("nextVersion", "bundleB002");
        final Thread queue = new Thread(() -> {
            try {
                queued.set(onlyIfEmpty ? updater.setNextBundleIfEmpty("bundleB002") : updater.setNextBundle("bundleB002"));
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        final Thread deletion = new Thread(() -> {
            try {
                deleteStarted.countDown();
                deleted.set(updater.delete("bundleB002", true, false));
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            } finally {
                deleteFinished.countDown();
            }
        });
        try {
            queue.start();
            assertTrue(validated.await(2, TimeUnit.SECONDS));
            deletion.start();
            assertTrue(deleteStarted.await(2, TimeUnit.SECONDS));
            deleteFinished.await(1, TimeUnit.SECONDS);
        } finally {
            releaseQueue.countDown();
            queue.join(3000);
            deletion.join(3000);
        }
        assertFalse(queue.isAlive());
        assertFalse(deletion.isAlive());
        assertNull(failure.get());
        assertEquals(Boolean.TRUE, queued.get());
        assertEquals("Queue admission must protect its bundle before releasing the queue lock", Boolean.FALSE, deleted.get());
        assertEquals("bundleB002", updater.getNextBundle().getId());
        assertEquals(BundleStatus.PENDING, updater.getNextBundle().getStatus());
        assertTrue(new File(updater.documentsDir, "versions/bundleB002/index.html").exists());
    }

    @Test
    public void testDeletionAdmissionRejectsQueueDespiteLateMetadata() throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        doAnswer((inv) -> {
            assertTrue(updater.saveBundleInfo("bundleB002", updater.getBundleInfo("bundleB002").setStatus(BundleStatus.PENDING)));
            assertFalse(updater.setNextBundle("bundleB002"));
            assertFalse(updater.setNextBundleIfEmpty("bundleB002"));
            assertNull(updater.getNextBundle());
            assertTrue("Unrelated queue admission must remain available during disk cleanup", updater.setNextBundle("bundleA001"));
            return inv.callRealMethod();
        })
            .when(updater)
            .deleteDirectory(any(File.class));
        assertTrue(updater.delete("bundleB002", true, false));
        assertEquals("bundleA001", updater.getNextBundle().getId());
        assertTrue(new File(updater.documentsDir, "versions/bundleA001/index.html").exists());
        assertFalse(new File(updater.documentsDir, "versions/bundleB002").exists());
    }

    @Test
    public void testConcurrentPendingDeleteWritersRetainBothRecordsAcrossRestart() throws Exception {
        assertConcurrentPendingDeleteWriters(false);
    }

    @Test
    public void testConcurrentPendingDeleteInstancesRetainBothRecordsAcrossRestart() throws Exception {
        assertConcurrentPendingDeleteWriters(true);
    }

    private void assertConcurrentPendingDeleteWriters(final boolean separateInstance) throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        updater.editor.putString("pastVersion", "bundleA001").commit();
        final CapgoUpdater successUpdater = separateInstance ? spy(persistentQueuedInstallUpdater()) : updater;
        if (separateInstance) {
            successUpdater.documentsDir = updater.documentsDir;
            successUpdater.prefs = updater.prefs;
            successUpdater.editor = updater.editor;
        }
        setPrivateField(successUpdater, "io", mock(java.util.concurrent.ExecutorService.class));
        doReturn(false).when(successUpdater).saveBundleInfo(eq("bundleA001"), any(BundleInfo.class));
        doThrow(new IOException("Interrupted deletion")).when(updater).deleteDirectory(any(File.class));
        final CountDownLatch readPending = new CountDownLatch(1);
        final CountDownLatch releaseWriter = new CountDownLatch(1);
        final CountDownLatch deletionStarted = new CountDownLatch(1);
        final CountDownLatch deletionFinished = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread success = new Thread(() -> {
            try {
                successUpdater.setSuccess(successUpdater.getCurrentBundle(), true);
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        final org.mockito.stubbing.Stubbing read = mockingDetails(updater.prefs)
            .getStubbings()
            .stream()
            .filter((stub) -> stub.getInvocation().getMethod().getName().equals("getString"))
            .findFirst()
            .orElseThrow();
        doAnswer((inv) -> {
            final Object snapshot = read.answer(inv);
            if (Thread.currentThread() == success) {
                readPending.countDown();
                assertTrue(releaseWriter.await(5, TimeUnit.SECONDS));
            }
            return snapshot;
        })
            .when(updater.prefs)
            .getString(eq("pendingDeleteIds"), anyString());
        final Thread deletion = new Thread(() -> {
            try {
                deletionStarted.countDown();
                assertFalse(updater.delete("bundleB002", true, false));
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            } finally {
                deletionFinished.countDown();
            }
        });
        try {
            success.start();
            assertTrue(readPending.await(2, TimeUnit.SECONDS));
            deletion.start();
            assertTrue(deletionStarted.await(2, TimeUnit.SECONDS));
            // Before the fix, B commits while A holds an older list snapshot.
            deletionFinished.await(1, TimeUnit.SECONDS);
        } finally {
            releaseWriter.countDown();
            success.join(3000);
            deletion.join(3000);
        }
        assertFalse(success.isAlive());
        assertFalse(deletion.isAlive());
        assertNull(failure.get());
        // A late callback removes the registry marker; only durable pending intent can recover B.
        assertTrue(updater.saveBundleInfo("bundleB002", updater.getBundleInfo("bundleB002").setStatus(BundleStatus.PENDING)));
        final CapgoUpdater restarted = restartedDeletionUpdater(deletionSnapshot(updater));
        restarted.drainPendingDeletes();
        for (String id : new String[] { "bundleA001", "bundleB002" }) {
            assertFalse(
                "Restart must recover both concurrent deletion records: " + id,
                new File(restarted.documentsDir, "versions/" + id).exists()
            );
            assertFalse(restarted.prefs.contains(id + "_info"));
        }
        assertEquals("", restarted.prefs.getString("pendingDeleteIds", ""));
    }

    @Test
    public void testTombstoneDeletionRestartPreservesNewerSameVersionDownload() throws Exception {
        assertDeletionRestartCancellationPolicy(true, false);
    }

    @Test
    public void testPendingDeleteCompletionPreservesConcurrentEnqueueAcrossRestart() throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        updater.editor.putString("pastVersion", "bundleA001").commit();
        setPrivateField(updater, "io", mock(java.util.concurrent.ExecutorService.class));
        doReturn(false).when(updater).saveBundleInfo(eq("bundleA001"), any(BundleInfo.class));
        final CountDownLatch readCompletion = new CountDownLatch(1);
        final CountDownLatch releaseCompletion = new CountDownLatch(1);
        final CountDownLatch successStarted = new CountDownLatch(1);
        final CountDownLatch successFinished = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread deletion = new Thread(() -> {
            try {
                assertTrue(updater.delete("bundleB002", true, false));
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        final org.mockito.stubbing.Stubbing read = mockingDetails(updater.prefs)
            .getStubbings()
            .stream()
            .filter((stub) -> stub.getInvocation().getMethod().getName().equals("getString"))
            .findFirst()
            .orElseThrow();
        final AtomicInteger pendingReads = new AtomicInteger();
        doAnswer((inv) -> {
            final Object snapshot = read.answer(inv);
            if (Thread.currentThread() == deletion && pendingReads.incrementAndGet() == 2) {
                readCompletion.countDown();
                assertTrue(releaseCompletion.await(5, TimeUnit.SECONDS));
            }
            return snapshot;
        })
            .when(updater.prefs)
            .getString(eq("pendingDeleteIds"), anyString());
        final Thread success = new Thread(() -> {
            try {
                successStarted.countDown();
                updater.setSuccess(updater.getCurrentBundle(), true);
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            } finally {
                successFinished.countDown();
            }
        });
        try {
            deletion.start();
            assertTrue(readCompletion.await(2, TimeUnit.SECONDS));
            success.start();
            assertTrue(successStarted.await(2, TimeUnit.SECONDS));
            successFinished.await(1, TimeUnit.SECONDS);
        } finally {
            releaseCompletion.countDown();
            deletion.join(3000);
            success.join(3000);
        }
        assertFalse(success.isAlive());
        assertFalse(deletion.isAlive());
        assertNull(failure.get());
        final CapgoUpdater restarted = restartedDeletionUpdater(deletionSnapshot(updater));
        restarted.drainPendingDeletes();
        assertFalse("Completing B must not erase A's pending deletion", new File(restarted.documentsDir, "versions/bundleA001").exists());
        assertFalse(restarted.prefs.contains("bundleA001_info"));
        assertEquals("", restarted.prefs.getString("pendingDeleteIds", ""));
        assertEquals("", restarted.prefs.getString("pendingDeleteNoCancelIds", ""));
    }

    @Test
    public void testNonCancellingDeletionRestartPreservesNewerSameVersionDownload() throws Exception {
        assertDeletionRestartCancellationPolicy(false, false);
    }

    @Test
    public void testCancellingDeletionRestartStillCancelsItsVersion() throws Exception {
        assertDeletionRestartCancellationPolicy(false, true);
    }

    @Test
    public void testExplicitDeleteCancelsAfterFailedNonCancellingDeletion() throws Exception {
        for (boolean tombstone : new boolean[] { true, false }) {
            final CapgoUpdater updater = failedNonCancellingDeletion(tombstone);
            final android.content.Context context = mock(android.content.Context.class);
            doReturn(context).when(updater).context();
            doReturn(null).when(updater).getPreviewFallbackBundle();
            doReturn(null).when(updater).getNextBundle();
            final File bundle = new File(updater.documentsDir, "versions/bundleB002");
            try (MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class)) {
                downloads
                    .when(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(context, "bundleB002", "bundleB002"))
                    .thenAnswer((inv) -> {
                        assertTrue("Explicit deletion must await cancellation before removing files", bundle.exists());
                        assertEquals(
                            "The explicit cancellation policy must already be persisted",
                            "",
                            updater.prefs.getString("pendingDeleteNoCancelIds", "")
                        );
                        return true;
                    });
                assertTrue(updater.delete("bundleB002"));
                downloads.verify(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(context, "bundleB002", "bundleB002"));
            }
            assertFalse(bundle.exists());
            assertFalse(updater.prefs.contains("bundleB002_info"));
            assertEquals("", updater.prefs.getString("pendingDeleteIds", ""));
        }
    }

    @Test
    public void testFailedExplicitCancellationRetainsFilesAndCancellationPolicyAcrossRestart() throws Exception {
        for (boolean tombstone : new boolean[] { true, false }) {
            final CapgoUpdater updater = failedNonCancellingDeletion(tombstone);
            final android.content.Context context = mock(android.content.Context.class);
            doReturn(context).when(updater).context();
            doReturn(null).when(updater).getPreviewFallbackBundle();
            doReturn(null).when(updater).getNextBundle();
            try (MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class)) {
                downloads
                    .when(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(context, "bundleB002", "bundleB002"))
                    .thenReturn(false);
                assertFalse("Unsettled cancellation must prevent disk removal", updater.delete("bundleB002"));
                downloads.verify(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(context, "bundleB002", "bundleB002"));
            }
            assertTrue(new File(updater.documentsDir, "versions/bundleB002/index.html").exists());
            assertEquals(BundleStatus.DELETING, updater.getBundleInfo("bundleB002").getStatus());
            final CapgoUpdater restarted = spy(restartedDeletionUpdater(deletionSnapshot(updater)));
            doReturn(context).when(restarted).context();
            doReturn(null).when(restarted).getPreviewFallbackBundle();
            doReturn(null).when(restarted).getNextBundle();
            try (MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class)) {
                downloads
                    .when(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(context, "bundleB002", "bundleB002"))
                    .thenReturn(true);
                restarted.drainPendingDeletes();
                downloads.verify(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(context, "bundleB002", "bundleB002"));
            }
            assertFalse(new File(restarted.documentsDir, "versions/bundleB002").exists());
            assertFalse(restarted.prefs.contains("bundleB002_info"));
            assertEquals("", restarted.prefs.getString("pendingDeleteIds", ""));
        }
    }

    private CapgoUpdater failedNonCancellingDeletion(final boolean tombstone) throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        if (tombstone) assertTrue(
            updater.saveBundleInfo("bundleB002", updater.getBundleInfo("bundleB002").setStatus(BundleStatus.DELETED))
        );
        doThrow(new IOException("Interrupted non-cancelling deletion")).when(updater).deleteDirectory(any(File.class));
        assertFalse(tombstone ? updater.deleteDeletedBundle("bundleB002") : updater.delete("bundleB002", true, false));
        assertEquals("bundleB002", updater.prefs.getString("pendingDeleteNoCancelIds", ""));
        doCallRealMethod().when(updater).deleteDirectory(any(File.class));
        return updater;
    }

    @Test
    public void testTombstoneDeletionPolicySurvivesStopBeforeRegistryMarker() throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        final BundleInfo tombstone = updater.getBundleInfo("bundleB002").setStatus(BundleStatus.DELETED);
        assertTrue(updater.saveBundleInfo(tombstone.getId(), tombstone));
        doThrow(new IllegalStateException("Process stopped before the registry marker"))
            .when(updater)
            .saveBundleInfo(eq(tombstone.getId()), any(BundleInfo.class));
        assertThrows(IllegalStateException.class, () -> updater.deleteDeletedBundle(tombstone.getId()));
        final CapgoUpdater restarted = spy(restartedDeletionUpdater(deletionSnapshot(updater)));
        final android.content.Context context = mock(android.content.Context.class);
        doReturn(context).when(restarted).context();
        doReturn(null).when(restarted).getPreviewFallbackBundle();
        doReturn(null).when(restarted).getNextBundle();
        try (MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class)) {
            restarted.drainPendingDeletes();
            downloads.verifyNoInteractions();
        }
        assertFalse(
            "The pre-marker restart must retain the deletion intent",
            new File(restarted.documentsDir, "versions/bundleB002").exists()
        );
        assertFalse(restarted.prefs.contains("bundleB002_info"));
        assertEquals("", restarted.prefs.getString("pendingDeleteNoCancelIds", ""));
    }

    private void assertDeletionRestartCancellationPolicy(final boolean tombstone, final boolean cancel) throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        if (tombstone) assertTrue(
            updater.saveBundleInfo("bundleB002", updater.getBundleInfo("bundleB002").setStatus(BundleStatus.DELETED))
        );
        final AtomicReference<Map<String, String>> snapshot = new AtomicReference<>();
        doAnswer((inv) -> {
            assertTrue(updater.saveBundleInfo("bundleB002", updater.getBundleInfo("bundleB002").setStatus(BundleStatus.PENDING)));
            snapshot.set(deletionSnapshot(updater));
            throw new IOException("Process stopped during deletion");
        })
            .when(updater)
            .deleteDirectory(any(File.class));
        assertFalse(tombstone ? updater.deleteDeletedBundle("bundleB002") : updater.delete("bundleB002", true, cancel));
        final CapgoUpdater restarted = spy(restartedDeletionUpdater(snapshot.get()));
        final android.content.Context context = mock(android.content.Context.class);
        doReturn(context).when(restarted).context();
        doReturn(null).when(restarted).getPreviewFallbackBundle();
        doReturn(null).when(restarted).getNextBundle();
        // A different bundle now downloads the same version as the old tombstone.
        final BundleInfo newer = new BundleInfo("bundleA001", "bundleB002", BundleStatus.DOWNLOADING, new Date(), "new-checksum");
        assertTrue(restarted.saveBundleInfo(newer.getId(), newer));
        final java.util.Set<String> activeDownloads = new java.util.HashSet<>(java.util.Arrays.asList("bundleB002", newer.getId()));
        try (MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class)) {
            downloads
                .when(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(eq(context), anyString(), eq("bundleB002")))
                .thenAnswer((inv) -> {
                    activeDownloads.remove((String) inv.getArgument(1));
                    return true;
                });
            restarted.drainPendingDeletes();
            downloads.verify(
                () -> DownloadWorkerManager.cancelBundleDownloadAndAwait(context, "bundleB002", "bundleB002"),
                times(cancel ? 1 : 0)
            );
        }
        assertEquals(!cancel, activeDownloads.contains("bundleB002"));
        assertTrue(activeDownloads.contains(newer.getId()));
        assertFalse(new File(restarted.documentsDir, "versions/bundleB002").exists());
        assertFalse(restarted.prefs.contains("bundleB002_info"));
        assertTrue(new File(restarted.documentsDir, "versions/bundleA001/index.html").exists());
        assertEquals(BundleStatus.DOWNLOADING, restarted.getBundleInfo("bundleA001").getStatus());
        assertEquals("", restarted.prefs.getString("pendingDeleteIds", ""));
        assertEquals("", restarted.prefs.getString("pendingDeleteNoCancelIds", ""));
    }

    private Map<String, String> deletionSnapshot(final CapgoUpdater updater) {
        final Map<String, String> snapshot = new HashMap<>();
        for (String key : new String[] { "bundleA001_info", "bundleB002_info", "pendingDeleteIds", "pendingDeleteNoCancelIds" }) {
            snapshot.put(key, updater.prefs.getString(key, ""));
        }
        return snapshot;
    }

    private CapgoUpdater restartedDeletionUpdater(final Map<String, String> snapshot) throws Exception {
        final CapgoUpdater restarted = persistentQueuedInstallUpdater();
        snapshot.forEach((key, value) -> restarted.editor.putString(key, value));
        assertTrue(restarted.editor.commit());
        when(restarted.prefs.getAll()).thenAnswer((inv) -> {
            final Map<String, String> registry = new HashMap<>();
            for (String id : new String[] { "bundleA001", "bundleB002" }) {
                if (restarted.prefs.contains(id + "_info")) registry.put(id + "_info", restarted.prefs.getString(id + "_info", ""));
            }
            return registry;
        });
        return restarted;
    }

    @Test
    public void testDeleteRestartResumesAfterDownloadOverwritesMarker() throws Exception {
        for (BundleStatus status : new BundleStatus[] { BundleStatus.PENDING, BundleStatus.ERROR }) {
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final AtomicReference<String> registryAtTermination = new AtomicReference<>();
            final AtomicReference<String> pendingAtTermination = new AtomicReference<>();
            doAnswer((inv) -> {
                // Capture persisted state while disk deletion is in progress, before finally can repair it.
                assertTrue(updater.saveBundleInfo("bundleB002", updater.getBundleInfo("bundleB002").setStatus(status)));
                registryAtTermination.set(updater.prefs.getString("bundleB002_info", ""));
                pendingAtTermination.set(updater.prefs.getString("pendingDeleteIds", ""));
                throw new IOException("Interrupted disk removal");
            })
                .when(updater)
                .deleteDirectory(any(File.class));
            assertFalse(updater.delete("bundleB002", true, false));

            final CapgoUpdater restarted = persistentQueuedInstallUpdater();
            restarted.editor.putString("bundleB002_info", registryAtTermination.get());
            restarted.editor.putString("pendingDeleteIds", pendingAtTermination.get());
            assertTrue(restarted.editor.commit());
            when(restarted.prefs.getAll()).thenAnswer((inv) ->
                restarted.prefs.contains("bundleB002_info")
                    ? Map.of("bundleB002_info", restarted.prefs.getString("bundleB002_info", ""))
                    : Map.of()
            );
            assertEquals(status, restarted.getBundleInfo("bundleB002").getStatus());
            restarted.drainPendingDeletes();
            assertFalse(
                "Restart must resume deletion despite the overwritten registry",
                new File(restarted.documentsDir, "versions/bundleB002").exists()
            );
            assertFalse(restarted.prefs.contains("bundleB002_info"));
            assertEquals("", restarted.prefs.getString("pendingDeleteIds", ""));
            assertTrue(new File(restarted.documentsDir, "versions/bundleA001/index.html").exists());
        }
    }

    @Test
    public void testDeleteDoesNotRemoveFilesWhenPendingIntentCommitFails() throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        // The independent restart record must succeed before a registry marker or disk removal.
        when(updater.editor.commit()).thenReturn(false);
        assertFalse(updater.delete("bundleB002", true, false));
        verify(updater, never()).deleteDirectory(any(File.class));
        assertTrue(new File(updater.documentsDir, "versions/bundleB002/index.html").exists());
        when(updater.editor.commit()).thenReturn(true);
        assertTrue("A failed admission must not retain the active deletion claim", updater.delete("bundleB002", true, false));
        assertEquals("", updater.prefs.getString("pendingDeleteIds", ""));
    }

    @Test
    public void testDeleteFailureRetainsMarkerAndReleasesClaimForRetry() throws Exception {
        for (String mode : new String[] { "cancel", "cancel-throw", "disk" }) {
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final android.content.Context context = mock(android.content.Context.class);
            doReturn(context).when(updater).context();
            doReturn(null).when(updater).getPreviewFallbackBundle();
            doReturn(null).when(updater).getNextBundle();
            try (MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class)) {
                downloads
                    .when(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(context, "bundleB002", "bundleB002"))
                    .thenAnswer((inv) -> {
                        if ("cancel-throw".equals(mode)) throw new IllegalStateException("Test cancellation failure");
                        if ("cancel".equals(mode)) {
                            assertTrue(
                                updater.saveBundleInfo("bundleB002", updater.getBundleInfo("bundleB002").setStatus(BundleStatus.PENDING))
                            );
                            return false;
                        }
                        return true;
                    });
                if ("disk".equals(mode)) doThrow(new IOException("Test disk failure")).when(updater).deleteDirectory(any(File.class));
                if ("cancel-throw".equals(mode)) assertThrows(IllegalStateException.class, () -> updater.delete("bundleB002", true));
                else assertFalse(updater.delete("bundleB002", true));
                assertEquals(BundleStatus.DELETING, updater.getBundleInfo("bundleB002").getStatus());
                assertFalse(updater.set("bundleB002"));
                assertEquals(
                    "Rejected activation must preserve the durable retry marker",
                    BundleStatus.DELETING,
                    updater.getBundleInfo("bundleB002").getStatus()
                );
                assertTrue(new File(updater.documentsDir, "versions/bundleB002/index.html").exists());
                downloads
                    .when(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(context, "bundleB002", "bundleB002"))
                    .thenReturn(true);
                doCallRealMethod().when(updater).deleteDirectory(any(File.class));
                assertTrue(updater.delete("bundleB002", true));
                assertFalse(new File(updater.documentsDir, "versions/bundleB002").exists());
            }
        }
    }

    @Test
    public void testPreviewActivationExcludesConcurrentDeletion() throws Exception {
        assertActivationExcludesConcurrentDeletion("preview");
    }

    private void assertActivationExcludesConcurrentDeletion(final String operation) throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        final CountDownLatch validated = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        final AtomicReference<Boolean> activated = new AtomicReference<>();
        final AtomicReference<Boolean> deleted = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread activation = new Thread(() -> {
            try {
                final BundleInfo bundle = updater.getBundleInfo("bundleB002");
                activated.set(
                    "set".equals(operation)
                        ? updater.set(bundle)
                        : "pending".equals(operation)
                          ? updater.stagePendingReload(bundle)
                          : updater.stagePreviewFallbackReload(bundle)
                );
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        final org.mockito.stubbing.Stubbing writePath = mockingDetails(updater.editor)
            .getStubbings()
            .stream()
            .filter((stub) -> stub.getInvocation().getMethod().getName().equals("putString"))
            .findFirst()
            .orElseThrow();
        doAnswer((invocation) -> {
            if (Thread.currentThread() == activation) {
                validated.countDown();
                assertTrue(resume.await(2, TimeUnit.SECONDS));
            }
            return writePath.answer(invocation);
        })
            .when(updater.editor)
            .putString(eq(updater.CAP_SERVER_PATH), anyString());
        final Thread deletion = new Thread(() -> {
            try {
                deleted.set(updater.delete("bundleB002", true, false));
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        activation.start();
        try {
            assertTrue(validated.await(2, TimeUnit.SECONDS));
            deletion.start();
            deletion.join(150);
        } finally {
            resume.countDown();
            activation.join(2000);
            deletion.join(2000);
        }
        assertNull(failure.get());
        assertEquals(Boolean.TRUE, activated.get());
        assertEquals("An activation that passed validation must keep its files", Boolean.FALSE, deleted.get());
        assertTrue(new File(updater.documentsDir, "versions/bundleB002/index.html").isFile());
        assertEquals("bundleB002", updater.getCurrentBundle().getId());
    }

    @Test
    public void testBackgroundInstallWaitsForWebViewLoad() throws Exception {
        assertBackgroundInstallWaitsForWebViewLoad(false, false);
    }

    @Test
    public void testQueuedReloadRejectsPreviousPageReady() throws Exception {
        assertQueuedReloadRejectsPreviousReadiness(false, false, true);
    }

    @Test
    public void testQueuedReloadRejectsUnstampedLaunchPageReady() throws Exception {
        assertQueuedReloadRejectsPreviousReadiness(false, false, false);
    }

    @Test
    public void testQueuedReloadIgnoresPreviousBundleWatchdog() throws Exception {
        assertQueuedReloadRejectsPreviousReadiness(true, false, true);
    }

    @Test
    public void testQueuedReloadIgnoresPreviousLoadWatchdogForSameBundle() throws Exception {
        assertQueuedReloadRejectsPreviousReadiness(true, true, true);
    }

    private void assertQueuedReloadRejectsPreviousReadiness(
        final boolean watchdog,
        final boolean sameBundle,
        final boolean stampedPage
    ) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.useRealReload = true;
            setPrivateField(plugin, "readyGeneration", 7);
            setPrivateField(plugin, "readyGuardArmed", stampedPage);
            setPrivateField(plugin, "autoDeletePrevious", false);
            final SharedPreferences prefs = (SharedPreferences) getPrivateField(plugin, "prefs");
            when(prefs.edit()).thenReturn(mock(SharedPreferences.Editor.class, RETURNS_SELF));
            final java.lang.reflect.Constructor<?> constructor = Class.forName(
                "ee.forgr.capacitor_updater.CapacitorUpdaterPlugin$DeferredNotifyAppReadyCheck"
            ).getDeclaredConstructor(CapacitorUpdaterPlugin.class, long.class);
            constructor.setAccessible(true);
            final Runnable expiredWatchdog = (Runnable) constructor.newInstance(plugin, 0L);
            final String incomingId = sameBundle ? "bundleA001" : "bundleB002";
            assertTrue(updater.set(incomingId));
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            plugin.setPluginHandle(handle);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            final CapConfig config = mock(CapConfig.class);
            when(bridge.getConfig()).thenReturn(config);
            when(config.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(mock(com.getcapacitor.WebViewLocalServer.class));
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            final java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            when(webView.post(any())).thenAnswer((inv) -> mainQueue.offer(inv.getArgument(0)));
            plugin.setBridge(bridge);
            final AtomicReference<Boolean> result = new AtomicReference<>();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread worker = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    result.set(plugin._reload());
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            worker.start();
            try {
                final Runnable dispatch = mainQueue.poll(2, TimeUnit.SECONDS);
                assertNotNull(dispatch);
                awaitReloadDispatchWaitOrCompletion(worker);
                if (watchdog) {
                    // Let the old check finish without dispatching a rollback reload on the broken implementation.
                    plugin.useRealReload = false;
                    expiredWatchdog.run();
                    plugin.useRealReload = true;
                } else {
                    final PluginCall oldReady = mock(PluginCall.class);
                    final JSObject data = new JSObject();
                    if (stampedPage) {
                        data.put("loadGeneration", 7);
                    }
                    when(oldReady.getData()).thenReturn(data);
                    plugin.notifyAppReady(oldReady);
                    verify(oldReady).resolve(any(JSObject.class));
                }
                assertEquals("The incoming bundle has not loaded yet", BundleStatus.PENDING, updater.getBundleInfo(incomingId).getStatus());
                assertEquals(incomingId, updater.getCurrentBundle().getId());
                assertFalse(plugin.hasNotifiedEvent("updateFailed"));
                assertEquals(1, ((Phaser) getPrivateField(plugin, "semaphoreReady")).getRegisteredParties());
                verify(webView, never()).loadUrl(anyString());

                dispatch.run();
                verify(webView).loadUrl("https://local-app-domain.com");
                final PluginCall newReady = mock(PluginCall.class);
                final JSObject data = new JSObject();
                data.put("loadGeneration", getPrivateField(plugin, "readyGeneration"));
                when(newReady.getData()).thenReturn(data);
                plugin.notifyAppReady(newReady);
                worker.join(2000);
                assertFalse(worker.isAlive());
                assertNull(failure.get());
                assertEquals(Boolean.TRUE, result.get());
                assertEquals(BundleStatus.SUCCESS, updater.getBundleInfo(incomingId).getStatus());
            } finally {
                worker.interrupt();
                worker.join(2000);
            }
        }
    }

    @Test
    public void testBuiltinBackgroundInstallWaitsForWebViewLoad() throws Exception {
        assertBackgroundInstallWaitsForWebViewLoad(true, false);
    }

    @Test
    public void testBackgroundInstallKeepsUrlWhileWaitingForWebViewLoad() throws Exception {
        assertBackgroundInstallWaitsForWebViewLoad(false, true);
    }

    private void assertBackgroundInstallWaitsForWebViewLoad(final boolean builtin, final boolean keepUrl) throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            if (builtin) {
                assertTrue(updater.set("bundleA001"));
            }
            final String firstId = builtin ? BundleInfo.ID_BUILTIN : "bundleA001";
            assertTrue(updater.setNextBundle(firstId));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.useRealReload = true;
            setPrivateField(plugin, "keepUrlPathAfterReload", keepUrl);
            setPrivateField(plugin, "appInBackground", true);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            final java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final List<String> loadedBundles = new ArrayList<>();
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            when(webView.getUrl()).thenReturn("https://local-app-domain.com/settings");
            when(webView.post(any())).thenAnswer((inv) -> mainQueue.offer(inv.getArgument(0)));
            doAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return null;
            })
                .when(bridge)
                .executeOnMainThread(any());
            doAnswer((inv) -> {
                loadedBundles.add(updater.getCurrentBundle().getId());
                return null;
            })
                .when(webView)
                .loadUrl(anyString());
            plugin.setBridge(bridge);
            plugin.installNextIfInBackground();
            final Runnable install = plugin.workers.remove(0);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread worker = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    install.run();
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            worker.start();
            try {
                final Runnable firstMainTask = mainQueue.poll(2, TimeUnit.SECONDS);
                assertNotNull("Reload must dispatch to the main thread", firstMainTask);
                awaitReloadDispatchWaitOrCompletion(worker);
                assertTrue(updater.setNextBundle("bundleB002"));
                plugin.installNextIfInBackground();
                assertTrue(
                    "The first install must retain admission until loadUrl runs",
                    (Boolean) getPrivateField(plugin, "automaticInstallInProgress")
                );
                assertTrue("A competing install must remain queued before the first load", plugin.workers.isEmpty());
                assertEquals(firstId, updater.getCurrentBundle().getId());
                assertTrue(loadedBundles.isEmpty());

                firstMainTask.run();
                Runnable task;
                while ((task = mainQueue.poll()) != null) {
                    task.run();
                }
                worker.join(2000);
                assertFalse(worker.isAlive());
                assertNull(failure.get());
                assertEquals(Arrays.asList(firstId), loadedBundles);
                verify(webView).loadUrl(keepUrl ? "https://local-app-domain.com/settings" : "https://local-app-domain.com");
                if (builtin) {
                    verify(server).hostAssets("public");
                } else {
                    verify(server).hostFiles(updater.getCurrentBundlePath());
                }
                assertEquals("bundleB002", updater.getNextBundle().getId());

                // Watchdogs are captured separately from follow-up installation workers.
                plugin.workers.remove(plugin.workers.size() - 1).run();
                assertEquals(Arrays.asList(firstId, "bundleB002"), loadedBundles);
                assertNull(updater.getNextBundle());
                assertFalse((Boolean) getPrivateField(plugin, "automaticInstallInProgress"));
            } finally {
                worker.interrupt();
                worker.join(2000);
            }
        }
    }

    private static void awaitReloadDispatchWaitOrCompletion(final Thread worker) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (worker.isAlive() && worker.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertTrue(
            "Reload worker must reach its dispatch wait or finish",
            !worker.isAlive() || worker.getState() == Thread.State.TIMED_WAITING
        );
    }

    @Test
    public void testRejectedWebViewReloadDoesNotReportSuccess() throws Exception {
        assertWebViewReloadFailure("rejected", false);
        assertWebViewReloadFailure("rejected", true);
        assertWebViewReloadFailure("dispatch-throw", false);
        assertWebViewReloadFailure("dispatch-throw", true);
    }

    @Test
    public void testThrowingWebViewReloadDoesNotReportSuccess() throws Exception {
        assertWebViewReloadFailure("throwing", false);
        assertWebViewReloadFailure("throwing", true);
    }

    @Test
    public void testInterruptedWebViewReloadCannotRunLater() throws Exception {
        assertWebViewReloadFailure("interrupted", true);
    }

    @Test
    public void testTimedOutWebViewReloadCannotRunLater() throws Exception {
        assertWebViewReloadFailure("timeout", true);
    }

    private void assertWebViewReloadFailure(final String mode, final boolean background) throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", background);
            setPrivateField(plugin, "readyGeneration", 7);
            setPrivateField(plugin, "readyGuardArmed", true);
            final java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            when(webView.post(any())).thenAnswer((inv) -> {
                if ("dispatch-throw".equals(mode)) {
                    throw new IllegalStateException("Test dispatch failure");
                }
                if ("rejected".equals(mode)) {
                    return false;
                }
                if ("throwing".equals(mode)) {
                    ((Runnable) inv.getArgument(0)).run();
                } else {
                    mainQueue.add(inv.getArgument(0));
                }
                return true;
            });
            if ("throwing".equals(mode)) {
                doThrow(new IllegalStateException("Test load failure")).when(webView).loadUrl(anyString());
            }
            final AtomicReference<Boolean> result = new AtomicReference<>();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final java.util.concurrent.atomic.AtomicBoolean interrupted = new java.util.concurrent.atomic.AtomicBoolean();
            final Thread worker = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    result.set(plugin._reload());
                    interrupted.set(Thread.currentThread().isInterrupted());
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            worker.start();
            try {
                Runnable delayed = null;
                if ("interrupted".equals(mode) || "timeout".equals(mode)) {
                    delayed = mainQueue.poll(2, TimeUnit.SECONDS);
                    assertNotNull(delayed);
                    awaitReloadDispatchWaitOrCompletion(worker);
                    if ("interrupted".equals(mode)) {
                        worker.interrupt();
                    }
                }
                worker.join("timeout".equals(mode) ? 12000 : 2000);
                assertFalse("Dispatch failure must not strand the reload worker", worker.isAlive());
                assertNull(failure.get());
                assertEquals(Boolean.FALSE, result.get());
                assertFalse(plugin.hasNotifiedEvent("appReloaded"));
                assertEquals(0, ((Phaser) getPrivateField(plugin, "semaphoreReady")).getRegisteredParties());
                assertFalse((Boolean) getPrivateField(plugin, "pendingNotifyAppReadyWait"));
                if (!"throwing".equals(mode)) {
                    assertEquals(
                        "An undispatched reload must retain the live page's readiness token",
                        7,
                        getPrivateField(plugin, "readyGeneration")
                    );
                    assertEquals(true, getPrivateField(plugin, "readyGuardArmed"));
                }
                if (delayed != null) {
                    // A timed-out or interrupted callback must remain inert even after another bundle is active.
                    plugin.implementation = new FixedPathCapgoUpdater("/tmp/newer-bundle", false);
                    delayed.run();
                    Runnable task;
                    while ((task = mainQueue.poll()) != null) {
                        task.run();
                    }
                    verifyNoInteractions(server);
                    verify(webView, never()).loadUrl(anyString());
                }
                assertEquals("interrupted".equals(mode), interrupted.get());
            } finally {
                worker.interrupt();
                worker.join(2000);
            }
        }
    }

    @Test
    public void testReloadDispatchWaitsForPluginCallsQueuedBeforeTheHold() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            setPrivateField(plugin, "pageTransitionListenerInstalled", true);
            final java.util.concurrent.BlockingQueue<Runnable> pluginQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());
            doAnswer((inv) -> {
                pluginQueue.add(inv.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            final List<Thread> posters = java.util.Collections.synchronizedList(new ArrayList<>());
            when(webView.post(any())).thenAnswer((inv) -> {
                order.add("post");
                posters.add(Thread.currentThread());
                mainQueue.add(inv.getArgument(0));
                return true;
            });
            doAnswer((inv) -> {
                order.add("loadUrl");
                return null;
            })
                .when(webView)
                .loadUrl(anyString());
            // A call the outgoing page queued before the reload.
            pluginQueue.add(() -> order.add("queued call"));
            final Thread worker = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    plugin._reload();
                }
            });
            worker.start();
            final Thread pluginThread = new Thread(() -> {
                try {
                    while (!Thread.currentThread().isInterrupted()) {
                        pluginQueue.take().run();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            try {
                // Wait until the reload queued its barrier behind the earlier call and waits for its
                // dispatch. The load must not be posted while the plugin thread has not reached the barrier.
                final long readyBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (pluginQueue.size() < 2 || worker.getState() != Thread.State.TIMED_WAITING) {
                    assertTrue("the reload did not reach its dispatch wait", System.nanoTime() < readyBy);
                    Thread.sleep(10);
                }
                assertFalse(order.contains("post"));
                pluginThread.start();
                final Runnable dispatch = mainQueue.poll(2, TimeUnit.SECONDS);
                assertNotNull(dispatch);
                // This thread stands in for the main thread.
                loopers.when(Looper::myLooper).thenReturn(main);
                dispatch.run();
                assertEquals(Arrays.asList("queued call", "post", "loadUrl"), order);
                // The barrier posted it from the plugin thread, not the reload's fallback.
                assertEquals(java.util.Collections.singletonList(pluginThread), posters);
            } finally {
                // End the dispatched load, so its barrier stops parking the plugin thread.
                ((PageTransitionEventGate<?>) getPrivateField(plugin, "pageTransitionEvents")).pageStarted();
                worker.interrupt();
                worker.join(2000);
                pluginThread.interrupt();
                pluginThread.join(2000);
                assertFalse("the plugin thread stopped", pluginThread.isAlive());
            }
        }
    }

    @Test
    public void testReloadDispatchFromAnEarlyBarrierMarksItsHoldDispatched() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            setPrivateField(plugin, "pageTransitionListenerInstalled", true);
            final java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final List<Thread> pluginThreads = java.util.Collections.synchronizedList(new ArrayList<>());
            when(webView.post(any())).thenAnswer((inv) -> {
                mainQueue.add(inv.getArgument(0));
                return true;
            });
            // The plugin thread reaches the barrier at once, and the main thread runs the posted
            // dispatch before the reload thread returns from starting its hold.
            final CountDownLatch dispatchRan = new CountDownLatch(1);
            doAnswer((inv) -> {
                final Runnable barrier = inv.getArgument(0);
                final Thread pluginThread = new Thread(barrier);
                pluginThreads.add(pluginThread);
                pluginThread.start();
                final Runnable dispatch = mainQueue.poll(5, TimeUnit.SECONDS);
                assertNotNull("the barrier posted the dispatch", dispatch);
                dispatch.run();
                dispatchRan.countDown();
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            final Thread worker = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    plugin._reload();
                }
            });
            @SuppressWarnings("unchecked")
            final PageTransitionEventGate<Object> gate = (PageTransitionEventGate<Object>) getPrivateField(plugin, "pageTransitionEvents");
            worker.start();
            try {
                verify(webView, timeout(5_000)).loadUrl(anyString());
                // The whole dispatch ran, navigationStarted included, so its page start opens the barrier.
                assertTrue("the dispatch finished", dispatchRan.await(5, TimeUnit.SECONDS));
                // The barrier posted the dispatch and parks in the gate until the page start.
                for (final Thread pluginThread : pluginThreads) {
                    assertTrue("the barrier parks in the gate", awaitParkedIn(pluginThread, "awaitRelease", 5_000));
                }
                assertTrue(gate.pageStarted());
                for (final Thread pluginThread : pluginThreads) {
                    pluginThread.join(5_000);
                    assertFalse("the barrier opened with the page start", pluginThread.isAlive());
                }
            } finally {
                // On a failure above: stop the worker first, so its dispatch is no longer under way,
                // then end the load, so no barrier thread outlives the test.
                worker.interrupt();
                worker.join(2000);
                gate.pageStarted();
                synchronized (pluginThreads) {
                    for (final Thread pluginThread : pluginThreads) {
                        pluginThread.join(2000);
                        assertFalse("the barrier stopped", pluginThread.isAlive());
                    }
                }
            }
        }
    }

    @Test
    public void testReloadDispatchWaitsForAnEarlierLoadOnItsWay() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            setPrivateField(plugin, "pageTransitionListenerInstalled", true);
            @SuppressWarnings("unchecked")
            final PageTransitionEventGate<Object> gate = (PageTransitionEventGate<Object>) getPrivateField(plugin, "pageTransitionEvents");
            // An earlier reload's load is on its way.
            final long earlier = gate.hold(10_000);
            assertTrue(gate.markDispatched(earlier));
            gate.navigationStarted(earlier);
            final java.util.concurrent.BlockingQueue<Runnable> pluginQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            doAnswer((inv) -> {
                pluginQueue.add(inv.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(webView.post(any())).thenAnswer((inv) -> {
                mainQueue.add(inv.getArgument(0));
                return true;
            });
            when(webView.postDelayed(any(), anyLong())).thenAnswer((inv) -> {
                mainQueue.add(inv.getArgument(0));
                return true;
            });
            final Thread worker = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    plugin._reload();
                }
            });
            worker.setDaemon(true);
            worker.start();
            final Thread pluginThread = new Thread(() -> {
                try {
                    pluginQueue.take().run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            pluginThread.setDaemon(true);
            try {
                pluginThread.start();
                // This thread stands in for the main thread.
                loopers.when(Looper::myLooper).thenReturn(main);
                final Runnable first = mainQueue.poll(5, TimeUnit.SECONDS);
                assertNotNull("the barrier posted the dispatch", first);
                first.run();
                verify(webView, never()).loadUrl(anyString());
                verify(server, never()).hostAssets(anyString());
                verify(server, never()).hostFiles(anyString());
                final Runnable retry = mainQueue.poll(5, TimeUnit.SECONDS);
                assertNotNull("the dispatch posted itself again", retry);

                // The earlier load's page starts, so this one can go.
                assertTrue(gate.pageStarted());
                retry.run();
                verify(webView).loadUrl(anyString());
                assertTrue("the new load is on its way", gate.isLoadOnItsWay());
            } finally {
                // End the second load, so its barrier stops parking the plugin thread.
                gate.pageStarted();
                worker.interrupt();
                worker.join(2000);
                pluginThread.interrupt();
                pluginThread.join(2000);
                assertFalse("the plugin thread stopped", pluginThread.isAlive());
            }
        }
    }

    @Test
    public void testLateBarrierFallbackDoesNotPostOnceTheCapHasPassed() throws Exception {
        // The earlier load ends at least 850 ms into the wait, so the budget after it reaches the cap.
        assertLateBarrierFallbackPosts(850, 0);
    }

    @Test
    public void testLateBarrierFallbackPostsOnceWhenTheBudgetEndsBeforeTheCap() throws Exception {
        // The earlier load ends as soon as the worker waits behind it: without a plugin-thread barrier,
        // the reload still must not post navigation.
        assertLateBarrierFallbackPosts(0, 0);
    }

    /**
     * Budget 400 ms, so a cap of 1200 ms from the start of the dispatch wait. An earlier load is on its
     * way when the worker starts waiting, and the test checks the worker waits behind it (parked in
     * awaitReloadDispatch while that load is on its way). The load then ends {@code endAfterParkedMs}
     * after that checkpoint; the wait started before it. The plugin thread never runs the barrier. The
     * The reload never posts without an active plugin-thread barrier; that post is never run, so the reload
     * fails either way.
     */
    private void assertLateBarrierFallbackPosts(final long endAfterParkedMs, final int expectedPosts) throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(mock(com.getcapacitor.WebViewLocalServer.class));
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            final Logger logger = mock(Logger.class);
            plugin.setLoggerForTesting(logger);
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            setPrivateField(plugin, "pageTransitionListenerInstalled", true);
            @SuppressWarnings("unchecked")
            final PageTransitionEventGate<Object> gate = (PageTransitionEventGate<Object>) getPrivateField(plugin, "pageTransitionEvents");
            plugin.reloadDispatchTimeoutMs = 400;
            // The earlier load stays on its way until the test ends it.
            final long earlier = gate.hold(10_000);
            assertTrue(gate.markDispatched(earlier));
            gate.navigationStarted(earlier);
            doAnswer((inv) -> null)
                .when(bridge)
                .execute(any(Runnable.class));
            final java.util.concurrent.atomic.AtomicInteger posts = new java.util.concurrent.atomic.AtomicInteger();
            when(webView.post(any())).thenAnswer((inv) -> {
                posts.incrementAndGet();
                return true;
            });
            final java.util.concurrent.atomic.AtomicReference<Boolean> result = new java.util.concurrent.atomic.AtomicReference<>();
            final Thread worker = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    result.set(plugin.reloadWithoutWaitingForAppReady());
                }
            });
            worker.setDaemon(true);
            try {
                worker.start();
                // The checkpoint: the worker waits behind the earlier load.
                assertTrue("it waits for the dispatch", awaitParkedIn(worker, "awaitReloadDispatch", 5_000));
                // The dispatch wait cap is measured from entering awaitReloadDispatch, not from worker.start().
                final long beforeStart = System.nanoTime();
                assertTrue("behind the earlier load", gate.isLoadOnItsWay());
                if (endAfterParkedMs > 0) {
                    Thread.sleep(endAfterParkedMs);
                }
                assertTrue("the earlier page starts", gate.pageStarted());
                // The earlier load ended before the cap, so the budget after it (not the earlier load
                // still on its way) is what decides whether the fallback posts.
                // The fallback posts only when the earlier load ends within the first two budgets: a later
                // end pushes the budget after it to the cap.
                final long endLimitMs = expectedPosts > 0 ? 2 * 400 : 3 * 400;
                assertTrue(
                    "the earlier load ended in time for the expected outcome",
                    System.nanoTime() - beforeStart < TimeUnit.MILLISECONDS.toNanos(endLimitMs)
                );
                worker.join(5_000);
                assertFalse(worker.isAlive());
                assertEquals(Boolean.FALSE, result.get());
                // Without time left under the cap, no fallback dispatch was posted that could still load
                // after the reload gave up.
                assertEquals(expectedPosts, posts.get());
                verify(webView, never()).loadUrl(anyString());
                // Its timeout decision saw the earlier load ended (not a stale "on its way" read), so the
                // cap, not the earlier load, is what kept the fallback from posting.
                verify(logger).error("WebView reload dispatch failed: timed out waiting for the dispatch");
                verify(logger, never()).error("WebView reload dispatch failed: timed out waiting for an earlier page load");
            } finally {
                gate.pageStarted();
                worker.interrupt();
                worker.join(2000);
            }
        }
    }

    @Test
    public void testDeferredReloadRetryRunsAsSupersededOnceANewerReloadLoads() throws Exception {
        assertDeferredReloadIsSuperseded(true);
    }

    @Test
    public void testDeferredReloadThatTimesOutAfterANewerReloadLoadsIsSupersededNotFailed() throws Exception {
        assertDeferredReloadIsSuperseded(false);
    }

    /**
     * A reload's dispatch waits behind an earlier load, and a newer reload begins loading meanwhile. Its
     * retry ({@code runRetry}) runs at once as superseded instead of waiting again; or its worker times
     * out first, and then cancels it as superseded instead of failing (no recovery over the newer page).
     */
    private void assertDeferredReloadIsSuperseded(final boolean runRetry) throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            setPrivateField(plugin, "pageTransitionListenerInstalled", true);
            @SuppressWarnings("unchecked")
            final PageTransitionEventGate<Object> gate = (PageTransitionEventGate<Object>) getPrivateField(plugin, "pageTransitionEvents");
            // An earlier reload's load is on its way.
            final long earlier = gate.hold(10_000);
            assertTrue(gate.markDispatched(earlier));
            gate.navigationStarted(earlier);
            final java.util.concurrent.BlockingQueue<Runnable> pluginQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            doAnswer((inv) -> {
                pluginQueue.add(inv.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(webView.post(any())).thenAnswer((inv) -> {
                mainQueue.add(inv.getArgument(0));
                return true;
            });
            when(webView.postDelayed(any(), anyLong())).thenAnswer((inv) -> {
                mainQueue.add(inv.getArgument(0));
                return true;
            });
            final java.util.concurrent.atomic.AtomicReference<Boolean> result = new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicReference<Boolean> superseded = new java.util.concurrent.atomic.AtomicReference<>();
            final Thread worker = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    final boolean reloaded = plugin.reloadWithoutWaitingForAppReady();
                    superseded.set(plugin.lastReloadWasSuperseded());
                    result.set(reloaded);
                }
            });
            worker.setDaemon(true);
            final Thread pluginThread = new Thread(() -> {
                try {
                    pluginQueue.take().run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            pluginThread.setDaemon(true);
            // Waits for the retry (10 s), or times out after its last budget (3 x 1 s, within the join).
            plugin.reloadDispatchTimeoutMs = runRetry ? 10_000 : 1_000;
            try {
                pluginThread.start();
                worker.start();
                // This thread stands in for the main thread.
                loopers.when(Looper::myLooper).thenReturn(main);
                final Runnable dispatch = mainQueue.poll(5, TimeUnit.SECONDS);
                assertNotNull("the barrier posted the dispatch", dispatch);
                dispatch.run();
                final Runnable retry = mainQueue.poll(5, TimeUnit.SECONDS);
                assertNotNull("the dispatch waits behind the earlier load", retry);
                // A newer reload began loading; the earlier load is still on its way.
                setNewestNavigatedReload(plugin, Long.MAX_VALUE);
                assertTrue(gate.isLoadOnItsWay());
                if (runRetry) {
                    retry.run();
                    assertNull("it did not wait again", mainQueue.poll(200, TimeUnit.MILLISECONDS));
                }
                worker.join(5_000);
                assertFalse(worker.isAlive());
                assertEquals("superseded, not failed", Boolean.TRUE, result.get());
                assertEquals(Boolean.TRUE, superseded.get());
                if (!runRetry) {
                    // The cancelled dispatch does nothing when its retry finally runs.
                    retry.run();
                }
                verify(webView, never()).loadUrl(anyString());
                verify(server, never()).hostFiles(anyString());
            } finally {
                gate.pageStarted();
                worker.interrupt();
                worker.join(2000);
                pluginThread.interrupt();
                pluginThread.join(2000);
            }
        }
    }

    @Test
    public void testOlderReloadRetryDoesNotLoadOverANewerReload() throws Exception {
        assertOlderReloadRetryAfterANewerDispatch(true);
    }

    @Test
    public void testOlderReloadRetryIsNotSupersededByANewerReloadThatFailedBeforeLoading() throws Exception {
        assertOlderReloadRetryAfterANewerDispatch(false);
    }

    /**
     * An older reload's dispatch waits behind an earlier load; a newer reload dispatches first. When the
     * newer one navigates ({@code newerNavigates}), the older retry loads nothing and is superseded. When
     * the newer one fails in hosting, before loadUrl, nothing replaced the page: the older retry is not
     * superseded and fails, and nothing navigates (testPublicSetRejectsWhenANewerReloadFailedBeforeLoading
     * covers the public set() call).
     */
    private void assertOlderReloadRetryAfterANewerDispatch(final boolean newerNavigates) throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            setPrivateField(plugin, "pageTransitionListenerInstalled", true);
            @SuppressWarnings("unchecked")
            final PageTransitionEventGate<Object> gate = (PageTransitionEventGate<Object>) getPrivateField(plugin, "pageTransitionEvents");
            // An earlier reload's load is on its way.
            final long earlier = gate.hold(10_000);
            assertTrue(gate.markDispatched(earlier));
            gate.navigationStarted(earlier);
            final java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final java.util.concurrent.BlockingQueue<Runnable> pluginQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            doAnswer((inv) -> {
                pluginQueue.add(inv.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            final Thread pluginThread = new Thread(() -> {
                try {
                    while (true) {
                        pluginQueue.take().run();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "CapacitorPlugins");
            pluginThread.setDaemon(true);
            pluginThread.start();
            when(webView.post(any())).thenAnswer((inv) -> {
                mainQueue.add(inv.getArgument(0));
                return true;
            });
            when(webView.postDelayed(any(), anyLong())).thenAnswer((inv) -> {
                mainQueue.add(inv.getArgument(0));
                return true;
            });
            final java.util.concurrent.atomic.AtomicReference<Boolean> olderResult = new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicReference<Boolean> newerResult = new java.util.concurrent.atomic.AtomicReference<>();
            final Map<java.util.concurrent.atomic.AtomicReference<Boolean>, Boolean> superseded =
                new java.util.concurrent.ConcurrentHashMap<>();
            final java.util.function.Function<java.util.concurrent.atomic.AtomicReference<Boolean>, Thread> reloadThread = (result) -> {
                final Thread thread = new Thread(() -> {
                    try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                        workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                        // Reload workers are background threads; the outer mock stands in as main only on this thread.
                        workerLoopers.when(Looper::myLooper).thenReturn(null);
                        final boolean reloaded = plugin.reloadWithoutWaitingForAppReady();
                        superseded.put(result, plugin.lastReloadWasSuperseded());
                        result.set(reloaded);
                    }
                });
                thread.setDaemon(true);
                return thread;
            };
            plugin.reloadDispatchTimeoutMs = 10_000;
            // Older barrier parks on its PENDING load until it times out or dispatches; keep this short
            // so the plugin thread can reach the newer barrier without running the older retry first.
            plugin.pageTransitionHoldMs = 200;
            if (!newerNavigates) {
                // The first hosting call is the newer dispatch's (the older one waits behind the earlier load).
                doThrow(new IllegalStateException("hosting failed")).doNothing().when(server).hostFiles(anyString());
            }
            final Thread older = reloadThread.apply(olderResult);
            final Thread newer = reloadThread.apply(newerResult);
            try {
                older.start();
                final long olderBarrierDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (mainQueue.isEmpty() && System.nanoTime() < olderBarrierDeadline) {
                    Thread.onSpinWait();
                }
                assertFalse("the older reload started its plugin thread barrier", mainQueue.isEmpty());
                // This thread stands in for the main thread.
                loopers.when(Looper::myLooper).thenReturn(main);
                final Runnable olderDispatch = mainQueue.poll(5, TimeUnit.SECONDS);
                assertNotNull("the older barrier posted its dispatch", olderDispatch);
                olderDispatch.run();
                final Runnable olderRetry = mainQueue.poll(5, TimeUnit.SECONDS);
                assertNotNull("the older dispatch waits behind the earlier load", olderRetry);
                verify(webView, never()).loadUrl(anyString());

                // The older worker reads its budget before it waits on its dispatch: wait for that, so
                // the shorter budget below is the newer worker's only.
                final long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (older.getState() != Thread.State.TIMED_WAITING && System.nanoTime() - waitDeadline < 0) {
                    Thread.onSpinWait();
                }
                assertEquals("the older worker waits on its dispatch", Thread.State.TIMED_WAITING, older.getState());
                // The newer reload's barrier waits behind the older one on the plugin thread, then posts
                // its dispatch once the older barrier released.
                plugin.reloadDispatchTimeoutMs = 1_000;
                plugin.pageTransitionHoldMs = 10_000;
                newer.start();
                assertTrue(gate.pageStarted());
                gate.cleanupDone((event) -> {});
                final Runnable newerDispatch = mainQueue.poll(10, TimeUnit.SECONDS);
                assertNotNull("the newer barrier posted its dispatch", newerDispatch);
                // The newer dispatch takes the free place first and loads (or fails before loadUrl).
                if (!newerNavigates) {
                    // The dispatch task records the hosting failure for the newer worker.
                    newerDispatch.run();
                    newer.join(5_000);
                    assertFalse("the newer reload finished", newer.isAlive());
                    assertEquals("the newer reload failed", Boolean.FALSE, newerResult.get());
                    olderRetry.run();
                    Runnable more;
                    while ((more = mainQueue.poll(200, TimeUnit.MILLISECONDS)) != null) {
                        more.run();
                    }
                    older.join(5_000);
                    assertFalse("the older reload finished", older.isAlive());
                    assertEquals("not superseded: nothing replaced its page", Boolean.FALSE, superseded.get(olderResult));
                    assertEquals("it fails rather than resolving as superseded", Boolean.FALSE, olderResult.get());
                    assertEquals(Boolean.FALSE, superseded.get(newerResult));
                    verify(webView, never()).loadUrl(anyString());
                    verify(server, times(1)).hostFiles(anyString());
                    assertEquals(0L, plugin.countNotifiedEvent("appReloaded"));
                    return;
                }
                newerDispatch.run();
                verify(webView, times(1)).loadUrl(anyString());
                // The newer page starts; only then does the older retry run.
                assertTrue(gate.pageStarted());
                gate.cleanupDone((event) -> {});
                newer.join(5_000);
                assertFalse("the newer reload finished", newer.isAlive());
                assertEquals("the newer reload sent its appReloaded", 1L, plugin.countNotifiedEvent("appReloaded"));
                olderRetry.run();
                Runnable more;
                while ((more = mainQueue.poll(200, TimeUnit.MILLISECONDS)) != null) {
                    more.run();
                }
                verify(webView, times(1)).loadUrl(anyString());
                verify(server, times(1)).hostFiles(anyString());
                older.join(5_000);
                assertFalse("the older reload finished", older.isAlive());
                assertEquals("the superseded retry sends no appReloaded", 1L, plugin.countNotifiedEvent("appReloaded"));
                assertEquals("superseded, not failed", Boolean.TRUE, olderResult.get());
                assertEquals(Boolean.TRUE, newerResult.get());
                assertEquals("the older request skips its events", Boolean.TRUE, superseded.get(olderResult));
                assertEquals(Boolean.FALSE, superseded.get(newerResult));
            } finally {
                gate.pageStarted();
                older.interrupt();
                newer.interrupt();
                older.join(2000);
                newer.join(2000);
                pluginThread.interrupt();
                pluginThread.join(2000);
            }
        }
    }

    @Test
    public void testReloadQueuedBehindALongEarlierLoadStillNavigates() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            setPrivateField(plugin, "pageTransitionListenerInstalled", true);
            @SuppressWarnings("unchecked")
            final PageTransitionEventGate<Object> gate = (PageTransitionEventGate<Object>) getPrivateField(plugin, "pageTransitionEvents");
            // An earlier reload's load is on its way.
            final long earlier = gate.hold(10_000);
            assertTrue(gate.markDispatched(earlier));
            gate.navigationStarted(earlier);
            final java.util.concurrent.BlockingQueue<Runnable> pluginQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            doAnswer((inv) -> {
                pluginQueue.add(inv.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(webView.post(any())).thenAnswer((inv) -> {
                mainQueue.add(inv.getArgument(0));
                return true;
            });
            when(webView.postDelayed(any(), anyLong())).thenAnswer((inv) -> {
                mainQueue.add(inv.getArgument(0));
                return true;
            });
            // The earlier load stays on its way past both the reload's dispatch budget and its own hold
            // timeout; the cap (three budgets) leaves one full budget of margin.
            plugin.reloadDispatchTimeoutMs = 500;
            plugin.pageTransitionHoldMs = 500;
            final java.util.concurrent.atomic.AtomicReference<Boolean> reloaded = new java.util.concurrent.atomic.AtomicReference<>();
            final Thread worker = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    reloaded.set(plugin.reloadWithoutWaitingForAppReady());
                }
            });
            worker.setDaemon(true);
            worker.start();
            final Thread pluginThread = new Thread(() -> {
                try {
                    pluginQueue.take().run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            pluginThread.setDaemon(true);
            try {
                pluginThread.start();
                // This thread stands in for the main thread.
                loopers.when(Looper::myLooper).thenReturn(main);
                final Runnable first = mainQueue.poll(5, TimeUnit.SECONDS);
                assertNotNull("the barrier posted the dispatch", first);
                first.run();
                verify(webView, never()).loadUrl(anyString());
                verify(server, never()).hostAssets(anyString());
                verify(server, never()).hostFiles(anyString());
                // The earlier load stays on its way for two budgets (the cap is three).
                final long behindUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_000);
                Runnable retry = mainQueue.poll(5, TimeUnit.SECONDS);
                while (System.nanoTime() < behindUntil) {
                    assertNotNull("the dispatch posted itself again", retry);
                    Thread.sleep(16); // the retry delay the main thread would apply
                    retry.run();
                    retry = mainQueue.poll(5, TimeUnit.SECONDS);
                }
                assertNotNull("the dispatch is still waiting, not timed out", retry);
                verify(webView, never()).loadUrl(anyString());

                // The earlier load's page starts, so this one can go. Its own hold timeout has passed,
                // but that page start gave it a fresh one under the gate lock, so it is admitted under
                // the hold whether the parked barrier or this retry acts on the page start first.
                assertTrue(gate.pageStarted());
                retry.run();
                verify(webView).loadUrl(anyString());
                // The earlier page start's cleanup runs: only a load still held keeps the hold now.
                gate.cleanupDone((event) -> {});
                assertTrue("it loaded under the hold, not after it expired", gate.isHolding());
                assertTrue("its navigation took the place on its way", gate.isLoadOnItsWay());
                worker.join(5_000);
                assertEquals("the reload succeeded", Boolean.TRUE, reloaded.get());
            } finally {
                // End the second load, so its barrier stops parking the plugin thread.
                gate.pageStarted();
                worker.interrupt();
                worker.join(2000);
                pluginThread.interrupt();
                pluginThread.join(2000);
                assertFalse("the plugin thread stopped", pluginThread.isAlive());
            }
        }
    }

    @Test
    public void testReloadDispatchThatFailsBeforeLoadingEndsItsHold() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            // Runs on this thread as the main thread, so the dispatch runs synchronously.
            loopers.when(Looper::myLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            setPrivateField(plugin, "pageTransitionListenerInstalled", true);
            @SuppressWarnings("unchecked")
            final PageTransitionEventGate<Object> gate = (PageTransitionEventGate<Object>) getPrivateField(plugin, "pageTransitionEvents");
            // The dispatch holds the page change and takes the place on its way, then hosting fails.
            final java.util.concurrent.atomic.AtomicBoolean heldWhenHosting = new java.util.concurrent.atomic.AtomicBoolean(false);
            doAnswer((inv) -> {
                heldWhenHosting.set(gate.isHolding() && gate.isLoadOnItsWay());
                throw new IllegalStateException("hosting failed");
            })
                .when(server)
                .hostFiles(anyString());

            assertFalse(plugin.reloadWithoutWaitingForAppReady());
            verify(server).hostFiles(anyString());
            verify(webView, never()).loadUrl(anyString());
            assertTrue("the dispatch held the page change while hosting", heldWhenHosting.get());
            assertFalse("no page start will come, so the hold ended with the failed dispatch", gate.isHolding());
            assertFalse(gate.isLoadOnItsWay());
        }
    }

    @Test
    public void testReloadBeforeThePostedListenerInstallRanIsStillHeld() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            // Runs on this thread as the main thread, so the dispatch runs synchronously.
            loopers.when(Looper::myLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            // load() posted the listener install, which has not run yet.
            setPrivateField(plugin, "pageTransitionListenerPosted", true);
            @SuppressWarnings("unchecked")
            final PageTransitionEventGate<Object> gate = (PageTransitionEventGate<Object>) getPrivateField(plugin, "pageTransitionEvents");

            assertTrue(plugin.reloadWithoutWaitingForAppReady());
            // The dispatch installed the listener itself before loading, and the load is held.
            final org.mockito.InOrder order = inOrder(bridge, webView);
            order.verify(bridge).addWebViewListener(any());
            order.verify(webView).loadUrl(anyString());
            assertTrue(gate.isHolding());
            assertTrue(gate.isLoadOnItsWay());
        }
    }

    @Test
    public void testReloadDispatchLoadsWithoutTheHoldWhenItsHoldEndedFirst() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            final Logger logger = mock(Logger.class);
            plugin.setLoggerForTesting(logger);
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            setPrivateField(plugin, "pageTransitionListenerInstalled", true);
            final java.util.concurrent.BlockingQueue<Runnable> pluginQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            doAnswer((inv) -> {
                pluginQueue.add(inv.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            when(webView.post(any())).thenAnswer((inv) -> {
                mainQueue.add(inv.getArgument(0));
                return true;
            });
            final java.util.concurrent.atomic.AtomicReference<Boolean> reloaded = new java.util.concurrent.atomic.AtomicReference<>();
            final Thread worker = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    reloaded.set(plugin.reloadWithoutWaitingForAppReady());
                }
            });
            worker.setDaemon(true);
            worker.start();
            try {
                final Runnable barrier = pluginQueue.poll(5, TimeUnit.SECONDS);
                assertNotNull("the reload queued its plugin thread barrier", barrier);
                // An interrupted barrier stops waiting at once, like one that reached its deadline
                // while the main thread was stalled. It posts the dispatch first.
                final Thread pluginThread = new Thread(() -> {
                    Thread.currentThread().interrupt();
                    barrier.run();
                });
                pluginThread.start();
                pluginThread.join(5_000);
                assertFalse(pluginThread.isAlive());
                final Runnable dispatch = mainQueue.poll(5, TimeUnit.SECONDS);
                assertNotNull(dispatch);
                // This thread stands in for the main thread.
                loopers.when(Looper::myLooper).thenReturn(main);
                dispatch.run();
                worker.join(5_000);
                assertFalse(worker.isAlive());
                // The hold never fails a reload: its load already ended, so it loads without the hold.
                assertEquals(Boolean.TRUE, reloaded.get());
                verify(webView).loadUrl(anyString());
                @SuppressWarnings("unchecked")
                final PageTransitionEventGate<Object> gate = (PageTransitionEventGate<Object>) getPrivateField(
                    plugin,
                    "pageTransitionEvents"
                );
                assertFalse("nothing is held for it", gate.isHolding());
                // Its load still takes the one place on its way until its page starts.
                assertTrue(gate.isLoadOnItsWay());
                assertFalse("no held events to release", gate.pageStarted());
                assertFalse("its page start freed the place", gate.isLoadOnItsWay());
                verify(logger).warn("Page transition wait interrupted before the next page started, resuming plugin calls");
            } finally {
                worker.interrupt();
                worker.join(2000);
            }
        }
    }

    @Test
    public void testReloadStillLoadsWhenThePluginThreadIsBusyPastTheBudget() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            final Logger logger = mock(Logger.class);
            plugin.setLoggerForTesting(logger);
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            // A full second for each budget, so the fallback still runs within its own budget when this
            // thread is descheduled after taking it.
            plugin.reloadDispatchTimeoutMs = 1_000;
            setPrivateField(plugin, "pageTransitionListenerInstalled", true);
            final java.util.concurrent.BlockingQueue<Runnable> pluginQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            doAnswer((inv) -> {
                pluginQueue.add(inv.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            final java.util.concurrent.atomic.AtomicReference<Thread> dispatchPoster = new java.util.concurrent.atomic.AtomicReference<>();
            when(webView.post(any())).thenAnswer((inv) -> {
                dispatchPoster.compareAndSet(null, Thread.currentThread());
                mainQueue.add(inv.getArgument(0));
                return true;
            });
            final java.util.concurrent.atomic.AtomicReference<Boolean> reloaded = new java.util.concurrent.atomic.AtomicReference<>();
            final Thread worker = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    workerLoopers.when(Looper::myLooper).thenReturn(null);
                    reloaded.set(plugin.reloadWithoutWaitingForAppReady());
                }
            });
            worker.setDaemon(true);
            @SuppressWarnings("unchecked")
            final PageTransitionEventGate<Object> gate = (PageTransitionEventGate<Object>) getPrivateField(plugin, "pageTransitionEvents");
            final java.util.concurrent.atomic.AtomicReference<Thread> pluginBarrierThread =
                new java.util.concurrent.atomic.AtomicReference<>();
            worker.start();
            final long barrierQueuedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (pluginQueue.isEmpty() && System.nanoTime() < barrierQueuedDeadline) {
                Thread.onSpinWait();
            }
            assertFalse("the reload queued its plugin thread barrier", pluginQueue.isEmpty());
            final Runnable barrier = pluginQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull(barrier);
            assertNull("the reload must not navigate before the barrier is active", mainQueue.poll(100, TimeUnit.MILLISECONDS));
            Thread.sleep(plugin.reloadDispatchTimeoutMs + 200L);
            verify(logger, timeout(plugin.reloadDispatchTimeoutMs + 500L)).warn(
                "Plugin thread busy, waiting for the barrier before dispatching the reload"
            );
            pluginBarrierThread.set(new Thread(barrier));
            pluginBarrierThread.get().setDaemon(true);
            pluginBarrierThread.get().start();
            final Runnable dispatch = mainQueue.poll(5, TimeUnit.SECONDS);
            assertNotNull("the barrier posted the dispatch", dispatch);
            assertSame("the dispatch was posted from the plugin thread barrier", pluginBarrierThread.get(), dispatchPoster.get());
            final Thread mainDispatchThread = new Thread(() -> {
                try (MockedStatic<Looper> dispatchLoopers = mockStatic(Looper.class)) {
                    dispatchLoopers.when(Looper::myLooper).thenReturn(main);
                    dispatch.run();
                }
            });
            mainDispatchThread.setDaemon(true);
            mainDispatchThread.start();
            try {
                mainDispatchThread.join(5_000);
                assertTrue("the events are held until its page starts", gate.isHolding());
                assertTrue("its navigation is tracked until its page starts", gate.isLoadOnItsWay());
                assertTrue(gate.pageStarted());
                worker.join(5_000);
                pluginBarrierThread.get().join(5_000);
                assertFalse(worker.isAlive());
                assertEquals(Boolean.TRUE, reloaded.get());
                verify(webView).loadUrl(anyString());
            } finally {
                gate.pageStarted();
                worker.interrupt();
                worker.join(2000);
                mainDispatchThread.interrupt();
                mainDispatchThread.join(2000);
                final Thread pluginBarrier = pluginBarrierThread.get();
                if (pluginBarrier != null) {
                    pluginBarrier.interrupt();
                    pluginBarrier.join(2000);
                }
            }
        }
    }

    @Test
    public void testReloadStillLoadsWhenTheBarrierStallsInsideItsPost() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            final Logger logger = mock(Logger.class);
            plugin.setLoggerForTesting(logger);
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            plugin.reloadDispatchTimeoutMs = 1_000;
            setPrivateField(plugin, "pageTransitionListenerInstalled", true);
            final java.util.concurrent.BlockingQueue<Runnable> pluginQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            final java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            doAnswer((inv) -> {
                pluginQueue.add(inv.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            final String pluginThreadName = "capacitor-plugin-test";
            final CountDownLatch barrierInPost = new CountDownLatch(1);
            final CountDownLatch unstallBarrier = new CountDownLatch(1);
            // Set when the fallback posts before the barrier is inside its post: that schedule covers a
            // late barrier, not a stalled one, so the test fails on it.
            final java.util.concurrent.atomic.AtomicBoolean fallbackBeforeBarrier = new java.util.concurrent.atomic.AtomicBoolean(false);
            when(webView.post(any())).thenAnswer((inv) -> {
                if (pluginThreadName.equals(Thread.currentThread().getName())) {
                    // The plugin thread stalls inside the barrier's post, past the dispatch budget.
                    barrierInPost.countDown();
                    assertTrue(unstallBarrier.await(5, TimeUnit.SECONDS));
                } else if (barrierInPost.getCount() > 0) {
                    fallbackBeforeBarrier.set(true);
                }
                mainQueue.add(inv.getArgument(0));
                return true;
            });
            final java.util.concurrent.atomic.AtomicReference<Boolean> reloaded = new java.util.concurrent.atomic.AtomicReference<>();
            final Thread worker = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    reloaded.set(plugin.reloadWithoutWaitingForAppReady());
                }
            });
            worker.setDaemon(true);
            final Thread pluginThread = new Thread(() -> {
                try {
                    pluginQueue.take().run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, pluginThreadName);
            pluginThread.setDaemon(true);
            // The plugin thread is already waiting for the barrier when the reload queues it.
            pluginThread.start();
            worker.start();
            try {
                assertTrue("the barrier is inside its post", barrierInPost.await(5, TimeUnit.SECONDS));
                assertNull("the reload must not navigate before the barrier finishes posting", mainQueue.poll(100, TimeUnit.MILLISECONDS));
                assertFalse("the reload must not post from outside the barrier", fallbackBeforeBarrier.get());
                verify(logger, timeout(plugin.reloadDispatchTimeoutMs + 500L)).warn(
                    "Plugin thread busy, waiting for the barrier before dispatching the reload"
                );
                assertNull("the busy budget must expire before any dispatch is posted", mainQueue.poll(100, TimeUnit.MILLISECONDS));
                unstallBarrier.countDown();
                final Runnable dispatch = mainQueue.poll(5, TimeUnit.SECONDS);
                assertNotNull("the barrier posted the dispatch after its post finished", dispatch);
                // This thread stands in for the main thread.
                loopers.when(Looper::myLooper).thenReturn(main);
                dispatch.run();
                worker.join(5_000);
                assertFalse(worker.isAlive());
                assertEquals(Boolean.TRUE, reloaded.get());
                verify(webView, times(1)).loadUrl(anyString());
                @SuppressWarnings("unchecked")
                final PageTransitionEventGate<Object> gate = (PageTransitionEventGate<Object>) getPrivateField(
                    plugin,
                    "pageTransitionEvents"
                );
                // The barrier left its post and parks in the gate until the page start.
                assertTrue("the barrier parks in the gate", awaitParkedIn(pluginThread, "awaitRelease", 5_000));
                assertTrue(gate.pageStarted());
                pluginThread.join(5_000);
                assertFalse("the barrier stopped parking at the page start", pluginThread.isAlive());
            } finally {
                unstallBarrier.countDown();
                worker.interrupt();
                worker.join(2000);
                // An interrupt does not end the barrier's wait for a dispatched load: end the load too.
                @SuppressWarnings("unchecked")
                final PageTransitionEventGate<Object> cleanupGate = (PageTransitionEventGate<Object>) getPrivateField(
                    plugin,
                    "pageTransitionEvents"
                );
                cleanupGate.pageStarted();
                pluginThread.interrupt();
                pluginThread.join(2000);
                assertFalse("the barrier stopped", pluginThread.isAlive());
            }
        }
    }

    @Test
    public void testReloadPostedInTimeGetsNoExtraBudgetWhenTheMainThreadNeverRunsIt() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(server);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            final Logger logger = mock(Logger.class);
            plugin.setLoggerForTesting(logger);
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            final long budgetMs = 500;
            plugin.reloadDispatchTimeoutMs = budgetMs;
            setPrivateField(plugin, "pageTransitionListenerInstalled", true);
            final java.util.concurrent.BlockingQueue<Runnable> pluginQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            doAnswer((inv) -> {
                pluginQueue.add(inv.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            final CountDownLatch posted = new CountDownLatch(1);
            // The main thread takes the dispatch but never runs it.
            when(webView.post(any())).thenAnswer((inv) -> {
                posted.countDown();
                return true;
            });
            final java.util.concurrent.atomic.AtomicReference<Boolean> reloaded = new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicLong startedAt = new java.util.concurrent.atomic.AtomicLong();
            final java.util.concurrent.atomic.AtomicLong endedAt = new java.util.concurrent.atomic.AtomicLong();
            final Thread worker = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    startedAt.set(System.nanoTime());
                    reloaded.set(plugin.reloadWithoutWaitingForAppReady());
                    endedAt.set(System.nanoTime());
                }
            });
            worker.setDaemon(true);
            final Thread pluginThread = new Thread(() -> {
                try {
                    pluginQueue.take().run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            pluginThread.setDaemon(true);
            worker.start();
            try {
                // The barrier runs at once and posts the dispatch in time.
                pluginThread.start();
                assertTrue("the barrier posted the dispatch", posted.await(5, TimeUnit.SECONDS));
                // Its post returned and it now parks in the gate (after it recorded that it posted).
                final long parkDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (pluginThread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() - parkDeadline < 0) {
                    Thread.onSpinWait();
                }
                assertEquals("the barrier parks in the gate", Thread.State.TIMED_WAITING, pluginThread.getState());
                worker.join(5_000);
                assertFalse(worker.isAlive());
                assertEquals("a dispatch that never runs fails the reload", Boolean.FALSE, reloaded.get());
                // Only a late barrier earns a second budget, and only through a fallback post: this
                // barrier posted in time, so nothing else was posted and the first budget ended it.
                verify(webView, times(1)).post(any());
                final long elapsed = endedAt.get() - startedAt.get();
                assertTrue("it waited out its budget", elapsed >= TimeUnit.MILLISECONDS.toNanos(budgetMs));
                verify(logger, never()).warn("Plugin thread busy, dispatching the reload without waiting for its queued calls");
                verify(webView, never()).loadUrl(anyString());
                pluginThread.join(5_000);
                assertFalse("the cancelled reload released its barrier", pluginThread.isAlive());
            } finally {
                worker.interrupt();
                worker.join(2000);
                pluginThread.interrupt();
                pluginThread.join(2000);
            }
        }
    }

    @Test
    public void testRejectedReloadRetainsLastDispatchedPageGuard() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appInBackground", true);
            setPrivateField(plugin, "autoDeletePrevious", false);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);
            configureReadinessBridge(plugin, bridge);
            assertTrue(plugin._reload());
            final Object liveGeneration = getPrivateField(plugin, "readyGeneration");
            final Object liveGuard = getPrivateField(plugin, "readyGuardArmed");
            when(webView.post(any())).thenReturn(false);
            assertFalse(plugin._reload());
            assertEquals(liveGeneration, getPrivateField(plugin, "readyGeneration"));
            assertEquals(liveGuard, getPrivateField(plugin, "readyGuardArmed"));
            final PluginCall ready = mock(PluginCall.class);
            when(ready.getData()).thenReturn(new JSObject().put("loadGeneration", liveGeneration));
            plugin.notifyAppReady(ready);
            assertEquals(BundleStatus.SUCCESS, updater.getCurrentBundle().getStatus());
            verify(webView, times(1)).loadUrl(anyString());
        }
    }

    @Test
    public void testSupersededReloadKeepsTheNewerPagesReadinessGuardAndSkipsItsEvents() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appInBackground", true);
            setPrivateField(plugin, "autoDeletePrevious", false);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);
            configureReadinessBridge(plugin, bridge);
            // The newer reload loads its page.
            assertTrue(plugin._reload());
            assertFalse(plugin.lastReloadWasSuperseded());
            final Object liveGeneration = getPrivateField(plugin, "readyGeneration");
            final Object liveGuard = getPrivateField(plugin, "readyGuardArmed");
            final long appReloadedBefore = plugin.countNotifiedEvent("appReloaded");
            assertEquals(1, appReloadedBefore);
            // An older reload took its number before the newer one loaded, but arms its readiness guard
            // and dispatches only now.
            final java.util.concurrent.atomic.AtomicLong sequence = (java.util.concurrent.atomic.AtomicLong) getPrivateField(
                plugin,
                "reloadSequence"
            );
            setNewestNavigatedReload(plugin, sequence.get() + 2);
            assertTrue("superseded, not failed", plugin.reloadWithoutWaitingForAppReady());
            assertTrue(plugin.lastReloadWasSuperseded());
            verify(webView, times(1)).loadUrl(anyString());
            // Its events are left to the newer reload.
            assertEquals(appReloadedBefore, plugin.countNotifiedEvent("appReloaded"));
            final java.lang.reflect.Method notifySet = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "notifyBundleSetAfterReload",
                BundleInfo.class
            );
            notifySet.setAccessible(true);
            notifySet.invoke(plugin, updater.getCurrentBundle());
            assertFalse(plugin.hasNotifiedEvent("set"));
            // The guard it armed is restored, so the newer page's notifyAppReady is accepted.
            assertEquals(liveGeneration, getPrivateField(plugin, "readyGeneration"));
            assertEquals(liveGuard, getPrivateField(plugin, "readyGuardArmed"));
            final PluginCall ready = mock(PluginCall.class);
            when(ready.getData()).thenReturn(new JSObject().put("loadGeneration", liveGeneration));
            plugin.notifyAppReady(ready);
            assertEquals(BundleStatus.SUCCESS, updater.getCurrentBundle().getStatus());
            // An older reload that armed its guard first, then is superseded when its dispatch runs,
            // restores the live page's guard.
            final java.util.concurrent.atomic.AtomicInteger armedGeneration = new java.util.concurrent.atomic.AtomicInteger();
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                armedGeneration.set((int) getPrivateField(plugin, "readyGeneration"));
                setNewestNavigatedReload(plugin, sequence.get() + 1);
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            assertTrue(plugin.reloadWithoutWaitingForAppReady());
            assertTrue(plugin.lastReloadWasSuperseded());
            assertTrue("it armed its own guard first", armedGeneration.get() > (int) liveGeneration);
            assertEquals(liveGeneration, getPrivateField(plugin, "readyGeneration"));
            assertEquals(liveGuard, getPrivateField(plugin, "readyGuardArmed"));
            verify(webView, times(1)).loadUrl(anyString());
            configureImmediateWebViewReload(bridge, webView);
            // The next reload on this thread is not superseded, and its set event is sent.
            assertTrue(plugin.reloadWithoutWaitingForAppReady());
            assertFalse(plugin.lastReloadWasSuperseded());
            notifySet.invoke(plugin, updater.getCurrentBundle());
            assertTrue(plugin.hasNotifiedEvent("set"));
            // Through _reload (background, then foreground), a superseded reload did not install: it
            // returns false with the page-replacement flag, so callers neither finalize nor recover.
            @SuppressWarnings("unchecked")
            final ThreadLocal<Boolean> replaced = (ThreadLocal<Boolean>) getPrivateField(plugin, "reloadSupersededByPageReplacement");
            final long appReloadedAfter = plugin.countNotifiedEvent("appReloaded");
            for (final boolean background : new boolean[] { true, false }) {
                setPrivateField(plugin, "appInBackground", background);
                setNewestNavigatedReload(plugin, sequence.get() + 2);
                assertFalse(plugin._reload());
                assertTrue(replaced.get());
            }
            verify(webView, times(2)).loadUrl(anyString());
            assertEquals(appReloadedAfter, plugin.countNotifiedEvent("appReloaded"));
        }
    }

    @Test
    public void testPublicCallsWhoseReloadIsSupersededResolveInsteadOfRejecting() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appInBackground", true);
            setPrivateField(plugin, "autoDeletePrevious", false);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);
            configureReadinessBridge(plugin, bridge);
            assertTrue(plugin._reload());
            // A newer reload has begun loading: every reload these calls run is superseded.
            final long sequence = ((java.util.concurrent.atomic.AtomicLong) getPrivateField(plugin, "reloadSequence")).get();
            setNewestNavigatedReload(plugin, sequence + 100);
            final PluginCall set = mock(PluginCall.class);
            when(set.getString("id")).thenReturn("bundleB002");
            plugin.set(set);
            verify(set).resolve();
            verify(set, never()).reject(anyString());
            final PluginCall reload = mock(PluginCall.class);
            plugin.reload(reload);
            verify(reload).resolve();
            verify(reload, never()).reject(anyString());
            final PluginCall reset = mock(PluginCall.class);
            when(reset.getBoolean(anyString(), any())).thenReturn(false);
            plugin.reset(reset);
            verify(reset).resolve();
            verify(reset, never()).reject(anyString());
            // None of them loaded a page, and their events are left to the newer reload.
            verify(webView, times(1)).loadUrl(anyString());
            assertFalse(plugin.hasNotifiedEvent("set"));
            // A reload that genuinely fails still rejects.
            setNewestNavigatedReload(plugin, 0);
            when(bridge.getWebView()).thenReturn(null);
            final PluginCall failing = mock(PluginCall.class);
            plugin.reload(failing);
            verify(failing).reject("Reload failed");
            verify(failing, never()).resolve();
        }
    }

    @Test
    public void testPublicSetRejectsWhenANewerReloadFailedBeforeLoading() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appInBackground", true);
            setPrivateField(plugin, "autoDeletePrevious", false);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getLocalServer()).thenReturn(server);
            configureReadinessBridge(plugin, bridge);
            // Posted dispatches run at once, except that set()'s own dispatch is preceded by a newer reload.
            final java.util.concurrent.atomic.AtomicBoolean injectNewerReload = new java.util.concurrent.atomic.AtomicBoolean(false);
            final java.util.concurrent.atomic.AtomicReference<Boolean> newerResult = new java.util.concurrent.atomic.AtomicReference<>();
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                if (injectNewerReload.compareAndSet(true, false)) {
                    // set()'s reload took its number and posted its dispatch. A newer reload takes a newer
                    // number and dispatches first: it begins loading, then its hosting throws before loadUrl.
                    doThrow(new IllegalStateException("hosting failed")).when(server).hostFiles(anyString());
                    newerResult.set(plugin.reloadWithoutWaitingForAppReady());
                    doNothing().when(server).hostFiles(anyString());
                }
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            // The live page of the current bundle.
            assertTrue(plugin._reload());
            verify(webView, times(1)).loadUrl(anyString());
            final long appReloadedBefore = plugin.countNotifiedEvent("appReloaded");
            clearInvocations(webView, server);

            injectNewerReload.set(true);
            final PluginCall set = mock(PluginCall.class);
            when(set.getString("id")).thenReturn("bundleB002");
            plugin.set(set);

            assertFalse("the newer reload ran first", injectNewerReload.get());
            assertEquals("the newer reload failed before loading", Boolean.FALSE, newerResult.get());
            verify(server, times(1)).hostFiles(anyString());
            // Nothing replaced the page, so set() is not superseded: it rejects, it does not resolve.
            verify(set).reject("Reload failed after setting bundle bundleB002");
            verify(set, never()).resolve();
            verify(set, never()).resolve(any(JSObject.class));
            // The page is unchanged: no navigation, no appReloaded, no set event.
            verify(webView, never()).loadUrl(anyString());
            assertEquals(appReloadedBefore, plugin.countNotifiedEvent("appReloaded"));
            assertFalse(plugin.hasNotifiedEvent("set"));
        }
    }

    @Test
    public void testPublicCallsWhosePageIsReplacedBeforeItReportsReadyResolve() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final PageReplacedReloadPlugin plugin = new PageReplacedReloadPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "autoDeletePrevious", false);
            final PluginCall set = mock(PluginCall.class);
            when(set.getString("id")).thenReturn("bundleB002");
            plugin.set(set);
            verify(set).resolve();
            verify(set, never()).reject(anyString());
            final PluginCall reload = mock(PluginCall.class);
            plugin.reload(reload);
            verify(reload).resolve();
            final PluginCall reset = mock(PluginCall.class);
            when(reset.getBoolean(anyString(), any())).thenReturn(false);
            plugin.reset(reset);
            verify(reset).resolve();
            verify(reset, never()).reject(anyString());
            // A reload that failed (no replacement) still rejects.
            plugin.replaced = false;
            final PluginCall failing = mock(PluginCall.class);
            plugin.reload(failing);
            verify(failing).reject("Reload failed");
        }
    }

    @Test
    public void testFailedBackgroundReloadClearsOnlyItsOwnReadinessWait() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final java.util.concurrent.atomic.AtomicReference<Runnable> duringReload = new java.util.concurrent.atomic.AtomicReference<>();
            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin() {
                @Override
                protected boolean reloadWithoutWaitingForAppReady() {
                    if (duringReload.get() != null) {
                        duringReload.get().run();
                    }
                    return false;
                }
            };
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appInBackground", true);
            final java.lang.reflect.Method armBackground = CapacitorUpdaterPlugin.class.getDeclaredMethod("armBackgroundReloadReadyWait");
            armBackground.setAccessible(true);
            final java.util.concurrent.atomic.AtomicInteger newerPhase = new java.util.concurrent.atomic.AtomicInteger(-1);
            // Background reload A times out behind an earlier load after background reload B armed its wait.
            duringReload.set(() -> {
                try {
                    newerPhase.set((int) armBackground.invoke(plugin));
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            assertFalse(plugin._reload());
            assertTrue(newerPhase.get() >= 0);
            assertEquals("B keeps its wait", newerPhase.get(), getPrivateField(plugin, "pendingNotifyAppReadyPhase"));
            assertEquals(Boolean.TRUE, getPrivateField(plugin, "pendingNotifyAppReadyWait"));
            // A failed reload with no successor still clears its own wait.
            duringReload.set(null);
            assertFalse(plugin._reload());
            assertEquals(-1, getPrivateField(plugin, "pendingNotifyAppReadyPhase"));
            assertEquals(Boolean.FALSE, getPrivateField(plugin, "pendingNotifyAppReadyWait"));
        }
    }

    @Test
    public void testReloadTakesItsNumberWithItsReadinessPhase() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "autoDeletePrevious", false);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);
            configureReadinessBridge(plugin, bridge);
            final java.lang.reflect.Method arm = CapacitorUpdaterPlugin.class.getDeclaredMethod("armReloadReadyWait");
            arm.setAccessible(true);
            final java.lang.reflect.Method apply = CapacitorUpdaterPlugin.class.getDeclaredMethod("applyCurrentBundleToBridge");
            apply.setAccessible(true);
            @SuppressWarnings("unchecked")
            final ThreadLocal<Long> armedNumber = (ThreadLocal<Long>) getPrivateField(plugin, "armedReloadNumber");
            // Reload A arms its readiness phase, but reaches the bridge only after reload B armed and loaded.
            final java.util.concurrent.CountDownLatch aArmed = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.CountDownLatch bLoaded = new java.util.concurrent.CountDownLatch(1);
            final java.util.concurrent.atomic.AtomicLong numberA = new java.util.concurrent.atomic.AtomicLong();
            final java.util.concurrent.atomic.AtomicBoolean appliedA = new java.util.concurrent.atomic.AtomicBoolean();
            final java.util.concurrent.atomic.AtomicBoolean supersededA = new java.util.concurrent.atomic.AtomicBoolean();
            final java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
            final Thread reloadA = new Thread(() -> {
                // Static mocks are per thread.
                try (MockedStatic<Looper> threadLoopers = mockStatic(Looper.class)) {
                    threadLoopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
                    arm.invoke(plugin);
                    numberA.set(armedNumber.get());
                    aArmed.countDown();
                    assertTrue(bLoaded.await(5, java.util.concurrent.TimeUnit.SECONDS));
                    appliedA.set((boolean) apply.invoke(plugin));
                    supersededA.set(plugin.lastReloadWasSuperseded());
                    assertEquals("the armed number is used once", 0L, (long) armedNumber.get());
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            reloadA.start();
            assertTrue(aArmed.await(5, java.util.concurrent.TimeUnit.SECONDS));
            // Reload B arms after A, retiring A's phase, so it takes the newer number and owns the phase.
            arm.invoke(plugin);
            final int phaseB = (int) getPrivateField(plugin, "pendingNotifyAppReadyPhase");
            final long numberB = armedNumber.get();
            assertTrue("reload order follows phase order", numberB > numberA.get());
            assertTrue((boolean) apply.invoke(plugin));
            assertFalse(plugin.lastReloadWasSuperseded());
            bLoaded.countDown();
            reloadA.join(5000);
            assertFalse(reloadA.isAlive());
            if (failure.get() != null) {
                throw new AssertionError(failure.get());
            }
            // A is superseded: it loads nothing over B's page and leaves B's phase active.
            assertTrue("superseded, not failed", appliedA.get());
            assertTrue(supersededA.get());
            verify(webView, times(1)).loadUrl(anyString());
            assertEquals(phaseB, getPrivateField(plugin, "pendingNotifyAppReadyPhase"));
            // A load that did not arm a readiness phase takes a fresh, newer number.
            assertTrue((boolean) apply.invoke(plugin));
            assertFalse(plugin.lastReloadWasSuperseded());
            assertTrue(((java.util.concurrent.atomic.AtomicLong) getPrivateField(plugin, "reloadSequence")).get() > numberB);
        }
    }

    @Test
    public void testLoadingReloadTakesReadinessBackFromAnOlderReloadThatArmedAfterIt() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appInBackground", true);
            setPrivateField(plugin, "autoDeletePrevious", false);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            when(bridge.getLocalServer()).thenReturn(mock(com.getcapacitor.WebViewLocalServer.class));
            configureReadinessBridge(plugin, bridge);
            // An earlier reload loaded the live page.
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            assertTrue(plugin.reloadWithoutWaitingForAppReady());
            // An older reload takes its number first. This reload arms, then the older one arms
            // before this dispatch begins loading: the older one will be superseded, so this page
            // owns readiness.
            final long olderReload = nextReloadNumber(plugin);
            setPrivateField(plugin, "automaticInstallInProgress", true);
            final java.util.concurrent.atomic.AtomicInteger loadingGeneration = new java.util.concurrent.atomic.AtomicInteger();
            final java.util.concurrent.atomic.AtomicInteger olderGeneration = new java.util.concurrent.atomic.AtomicInteger();
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                loadingGeneration.set((int) getPrivateField(plugin, "readyGeneration"));
                olderGeneration.set(armReloadReadyGuard(plugin, olderReload));
                assertEquals(olderGeneration.get(), getPrivateField(plugin, "automaticInstallPageGeneration"));
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            assertTrue(plugin.reloadWithoutWaitingForAppReady());
            assertTrue("the older reload armed after this one", olderGeneration.get() > loadingGeneration.get());
            assertEquals(loadingGeneration.get(), getPrivateField(plugin, "readyGeneration"));
            assertEquals(
                "the watchdog follows the loading page",
                loadingGeneration.get(),
                getPrivateField(plugin, "automaticInstallPageGeneration")
            );
            setPrivateField(plugin, "automaticInstallInProgress", false);
            // The older reload is superseded: it arms nothing more and loads nothing.
            assertTrue(olderReload < ((java.util.concurrent.atomic.AtomicLong) getPrivateField(plugin, "reloadSequence")).get());
            assertEquals(Integer.MIN_VALUE, armReloadReadyGuard(plugin, olderReload));
            assertEquals(loadingGeneration.get(), getPrivateField(plugin, "readyGeneration"));
            final PluginCall ready = mock(PluginCall.class);
            when(ready.getData()).thenReturn(new JSObject().put("loadGeneration", loadingGeneration.get()));
            plugin.notifyAppReady(ready);
            assertEquals(BundleStatus.SUCCESS, updater.getCurrentBundle().getStatus());
            verify(webView, times(2)).loadUrl(anyString());
        }
    }

    @Test
    public void testReloadWhoseHostingFailsAfterTakingReadinessBackRestoresTheLivePagesGuard() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appInBackground", true);
            setPrivateField(plugin, "autoDeletePrevious", false);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final com.getcapacitor.WebViewLocalServer server = mock(com.getcapacitor.WebViewLocalServer.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            when(bridge.getLocalServer()).thenReturn(server);
            configureReadinessBridge(plugin, bridge);
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            // The live page.
            assertTrue(plugin.reloadWithoutWaitingForAppReady());
            final Object liveGeneration = getPrivateField(plugin, "readyGeneration");
            final Object liveGuard = getPrivateField(plugin, "readyGuardArmed");
            // An older reload arms after this one, so this one takes readiness back when it begins
            // loading; then its hosting fails before loadUrl.
            final long olderReload = nextReloadNumber(plugin);
            final java.util.concurrent.atomic.AtomicInteger olderGeneration = new java.util.concurrent.atomic.AtomicInteger();
            when(webView.post(any(Runnable.class))).thenAnswer((inv) -> {
                olderGeneration.set(armReloadReadyGuard(plugin, olderReload));
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            doThrow(new IllegalStateException("hosting failed")).when(server).hostFiles(anyString());
            assertFalse(plugin.reloadWithoutWaitingForAppReady());
            assertNotEquals(Integer.MIN_VALUE, olderGeneration.get());
            verify(server, times(2)).hostFiles(anyString());
            verify(webView, times(1)).loadUrl(anyString());
            // The page did not change: the live page's guard is back, so its notifyAppReady is accepted.
            assertEquals(liveGeneration, getPrivateField(plugin, "readyGeneration"));
            assertEquals(liveGuard, getPrivateField(plugin, "readyGuardArmed"));
            assertEquals(0L, getPrivateField(plugin, "readyGuardReloadOwner"));
            final PluginCall ready = mock(PluginCall.class);
            when(ready.getData()).thenReturn(new JSObject().put("loadGeneration", liveGeneration));
            plugin.notifyAppReady(ready);
            assertEquals(BundleStatus.SUCCESS, updater.getCurrentBundle().getStatus());
        }
    }

    @Test
    public void testStaleReloadCleanupDoesNotRestoreAGuardItNoLongerOwns() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appInBackground", true);
            setPrivateField(plugin, "autoDeletePrevious", false);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);
            configureReadinessBridge(plugin, bridge);
            // The live page of the current bundle.
            assertTrue(plugin._reload());
            // Reload B arms, then older reload A arms after it; B begins loading and takes readiness
            // back; then reload C arms again and gets A's generation number.
            final long reloadA = nextReloadNumber(plugin);
            final long reloadB = nextReloadNumber(plugin);
            final int generationB = armReloadReadyGuard(plugin, reloadB);
            final int generationA = armReloadReadyGuard(plugin, reloadA);
            final java.lang.reflect.Method mark = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "markReloadLoading",
                long.class,
                int.class
            );
            mark.setAccessible(true);
            mark.invoke(plugin, reloadB, generationB);
            assertEquals(generationB, getPrivateField(plugin, "readyGeneration"));
            final int generationC = armReloadReadyGuard(plugin, nextReloadNumber(plugin));
            assertTrue("C gets a generation no document received before", generationC > generationA);
            // A's cleanup cannot restore over C's guard.
            final java.lang.reflect.Method restore = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "restoreUndispatchedReadyGuard",
                long.class,
                int.class
            );
            restore.setAccessible(true);
            restore.invoke(plugin, reloadA, generationA);
            assertEquals(generationC, getPrivateField(plugin, "readyGeneration"));
            assertEquals(Boolean.TRUE, getPrivateField(plugin, "readyGuardArmed"));
        }
    }

    @Test
    public void testStaleArmPublishesItsAutomaticInstallGenerationBeforeANewerReloadTakesReadinessBack() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "automaticInstallInProgress", true);
            final Object readyGuardLock = getPrivateField(plugin, "readyGuardLock");
            final Object automaticInstallLock = getPrivateField(plugin, "automaticInstallLock");
            final java.lang.reflect.Method mark = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "markReloadLoading",
                long.class,
                int.class
            );
            mark.setAccessible(true);
            // Automatic reload B arms first; older reload A arms after it.
            final long reloadA = nextReloadNumber(plugin);
            final long reloadB = nextReloadNumber(plugin);
            final int generationB = armReloadReadyGuard(plugin, reloadB);
            assertEquals(generationB, getPrivateField(plugin, "automaticInstallPageGeneration"));
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread armA = new Thread(() -> {
                try {
                    armReloadReadyGuard(plugin, reloadA);
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            final Thread markB = new Thread(() -> {
                try {
                    mark.invoke(plugin, reloadB, generationB);
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            armA.setDaemon(true);
            markB.setDaemon(true);
            synchronized (automaticInstallLock) {
                // A stalls while publishing its automatic-install generation...
                armA.start();
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (armA.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
                // ... still holding the readiness guard, so B cannot take readiness back in that gap.
                markB.start();
                assertBlockedOnMonitor(markB, readyGuardLock, armA);
            }
            armA.join(5_000);
            markB.join(5_000);
            assertFalse(armA.isAlive());
            assertFalse(markB.isAlive());
            assertNull(failure.get());
            // B's page owns readiness, and the automatic-install generation names that same page.
            assertEquals(generationB, getPrivateField(plugin, "readyGeneration"));
            assertEquals(generationB, getPrivateField(plugin, "automaticInstallPageGeneration"));
        }
    }

    @Test
    public void testFailedStageDoesNotRestoreTheGuardOfAReloadSupersededMeanwhile() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appInBackground", true);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);
            configureReadinessBridge(plugin, bridge);
            assertTrue(plugin._reload());
            // B arms, then older reload A arms after it and owns the guard.
            final long reloadA = nextReloadNumber(plugin);
            final long reloadB = nextReloadNumber(plugin);
            final int generationB = armReloadReadyGuard(plugin, reloadB);
            armReloadReadyGuard(plugin, reloadA);
            final java.lang.reflect.Method mark = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "markReloadLoading",
                long.class,
                int.class
            );
            mark.setAccessible(true);
            final java.lang.reflect.Method stage = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "stageBundleForReload",
                java.util.function.BooleanSupplier.class
            );
            stage.setAccessible(true);
            // A stage runs; B begins loading meanwhile; the stage fails.
            final java.util.function.BooleanSupplier failingStage = () -> {
                try {
                    mark.invoke(plugin, reloadB, generationB);
                } catch (final Exception e) {
                    throw new IllegalStateException(e);
                }
                return false;
            };
            assertEquals(Boolean.FALSE, stage.invoke(plugin, failingStage));
            // The rollback gives readiness to B's loading page, not back to superseded A. B's stamp
            // result is not known yet: the guard stays armed until B's dispatch applies it.
            assertEquals(generationB, getPrivateField(plugin, "readyGeneration"));
            assertEquals(reloadB, getPrivateField(plugin, "readyGuardReloadOwner"));
            assertEquals(Boolean.TRUE, getPrivateField(plugin, "readyGuardArmed"));
            final java.lang.reflect.Method recordStamp = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "recordLoadingStampLocked",
                long.class,
                int.class,
                boolean.class
            );
            recordStamp.setAccessible(true);
            recordStamp.invoke(plugin, reloadB, generationB, false);
            assertEquals("B's failed stamp disarms its guard", Boolean.FALSE, getPrivateField(plugin, "readyGuardArmed"));

            // Same, but D's dispatch recorded its failed stamp before the stage fails: the rollback keeps
            // D's page disarmed instead of arming it.
            final long reloadA2 = nextReloadNumber(plugin);
            final long reloadD = nextReloadNumber(plugin);
            final int generationD = armReloadReadyGuard(plugin, reloadD);
            armReloadReadyGuard(plugin, reloadA2);
            assertEquals(
                Boolean.FALSE,
                stage.invoke(
                    plugin,
                    (java.util.function.BooleanSupplier) () -> {
                        try {
                            mark.invoke(plugin, reloadD, generationD);
                            recordStamp.invoke(plugin, reloadD, generationD, false);
                        } catch (final Exception e) {
                            throw new IllegalStateException(e);
                        }
                        return false;
                    }
                )
            );
            assertEquals(generationD, getPrivateField(plugin, "readyGeneration"));
            assertEquals(Boolean.FALSE, getPrivateField(plugin, "readyGuardArmed"));

            // With no reload superseded meanwhile, a failed stage restores what was there: C's guard,
            // not the newest loading page's.
            final long reloadC = nextReloadNumber(plugin);
            final int generationC = armReloadReadyGuard(plugin, reloadC);
            assertEquals(Boolean.FALSE, stage.invoke(plugin, (java.util.function.BooleanSupplier) () -> false));
            assertEquals(generationC, getPrivateField(plugin, "readyGeneration"));
            assertEquals(reloadC, getPrivateField(plugin, "readyGuardReloadOwner"));
            assertEquals(Boolean.TRUE, getPrivateField(plugin, "readyGuardArmed"));

            // E owns the guard when the stage snapshots it, then begins loading and its stamp fails: the
            // rollback keeps E's recorded stamp result instead of the armed snapshot.
            final long reloadE = nextReloadNumber(plugin);
            final int generationE = armReloadReadyGuard(plugin, reloadE);
            assertEquals(
                Boolean.FALSE,
                stage.invoke(
                    plugin,
                    (java.util.function.BooleanSupplier) () -> {
                        try {
                            mark.invoke(plugin, reloadE, generationE);
                            recordStamp.invoke(plugin, reloadE, generationE, false);
                        } catch (final Exception e) {
                            throw new IllegalStateException(e);
                        }
                        return false;
                    }
                )
            );
            assertEquals(generationE, getPrivateField(plugin, "readyGeneration"));
            assertEquals("E's failed stamp", Boolean.FALSE, getPrivateField(plugin, "readyGuardArmed"));

            final Object livePage = getPrivateField(plugin, "liveReadyPage");
            final java.lang.reflect.Field liveGenerationField = livePage.getClass().getDeclaredField("generation");
            liveGenerationField.setAccessible(true);
            final int liveGeneration = (int) liveGenerationField.get(livePage);
            final java.lang.reflect.Method forget = CapacitorUpdaterPlugin.class.getDeclaredMethod(
                "forgetUndispatchedLoad",
                long.class,
                int.class
            );
            forget.setAccessible(true);
            // G owns the guard when the stage snapshots it, then its dispatch fails before loadUrl: the
            // live page is still shown, so it gets readiness back, not G's never-loaded page.
            final long reloadG = nextReloadNumber(plugin);
            final int generationG = armReloadReadyGuard(plugin, reloadG);
            assertEquals(
                Boolean.FALSE,
                stage.invoke(
                    plugin,
                    (java.util.function.BooleanSupplier) () -> {
                        try {
                            mark.invoke(plugin, reloadG, generationG);
                            forget.invoke(plugin, reloadG, generationG);
                        } catch (final Exception e) {
                            throw new IllegalStateException(e);
                        }
                        return false;
                    }
                )
            );
            assertEquals(liveGeneration, getPrivateField(plugin, "readyGeneration"));
            assertEquals(0L, getPrivateField(plugin, "readyGuardReloadOwner"));

            // H arms, older reload A3 arms after it and owns the guard; H begins loading but fails before
            // loadUrl: the rollback does not hand readiness to H's never-loaded page, nor leave it with
            // superseded A3 (which will skip its dispatch): the live page can report ready at once.
            final long reloadA3 = nextReloadNumber(plugin);
            final long reloadH = nextReloadNumber(plugin);
            final int generationH = armReloadReadyGuard(plugin, reloadH);
            final int generationA3 = armReloadReadyGuard(plugin, reloadA3);
            assertEquals(
                Boolean.FALSE,
                stage.invoke(
                    plugin,
                    (java.util.function.BooleanSupplier) () -> {
                        try {
                            mark.invoke(plugin, reloadH, generationH);
                            forget.invoke(plugin, reloadH, generationH);
                        } catch (final Exception e) {
                            throw new IllegalStateException(e);
                        }
                        return false;
                    }
                )
            );
            assertNotEquals("not H's never-loaded page", generationH, getPrivateField(plugin, "readyGeneration"));
            assertNotEquals("not superseded A3's", generationA3, getPrivateField(plugin, "readyGeneration"));
            assertEquals("the live page's", liveGeneration, getPrivateField(plugin, "readyGeneration"));
            assertEquals(0L, getPrivateField(plugin, "readyGuardReloadOwner"));

            // J armed its generation, but the live page holds the guard (owner 0) when the stage snapshots
            // it; J begins loading during the stage, so it cannot take readiness from the staged guard.
            // The rollback hands readiness to J's loading page, not back to the page it replaces.
            final long reloadJ = nextReloadNumber(plugin);
            final int generationJ = armReloadReadyGuard(plugin, reloadJ);
            setPrivateField(plugin, "readyGeneration", liveGeneration);
            setPrivateField(plugin, "readyGuardArmed", true);
            setPrivateField(plugin, "readyGuardReloadOwner", 0L);
            assertEquals(
                Boolean.FALSE,
                stage.invoke(
                    plugin,
                    (java.util.function.BooleanSupplier) () -> {
                        try {
                            mark.invoke(plugin, reloadJ, generationJ);
                        } catch (final Exception e) {
                            throw new IllegalStateException(e);
                        }
                        return false;
                    }
                )
            );
            assertEquals("J's loading page", generationJ, getPrivateField(plugin, "readyGeneration"));
            assertEquals(reloadJ, getPrivateField(plugin, "readyGuardReloadOwner"));
            assertEquals(Boolean.TRUE, getPrivateField(plugin, "readyGuardArmed"));
        }
    }

    @Test
    public void testFailedReloadDoesNotReadAsSupersededFromAnEarlierCall() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            plugin.implementation = new FixedPathCapgoUpdater("/tmp/capgo-bundle", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);
            plugin.setBridge(bridge);
            setPrivateField(plugin, "appInBackground", false);
            setNewestNavigatedReload(plugin, Long.MAX_VALUE);
            assertTrue(plugin.reloadWithoutWaitingForAppReady());
            assertTrue(plugin.lastReloadWasSuperseded());
            // The next reload on this thread fails before it loads (no WebView): it is a failure, so
            // callers report it as one.
            when(bridge.getWebView()).thenReturn(null);
            assertFalse(plugin.reloadWithoutWaitingForAppReady());
            assertFalse(plugin.lastReloadWasSuperseded());
        }
    }

    @Test
    public void testCancelledDispatchCannotRestoreOverNewerReadinessGuard() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            final NoOpThreadCapacitorUpdaterPlugin plugin = new NoOpThreadCapacitorUpdaterPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "appInBackground", true);
            setPrivateField(plugin, "readyGeneration", 7);
            setPrivateField(plugin, "readyGuardArmed", true);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(webView.post(any())).thenAnswer((inv) -> {
                armReloadReadyGuard(plugin, nextReloadNumber(plugin));
                return false;
            });
            configureReadinessBridge(plugin, bridge);
            assertFalse(plugin._reload());
            assertEquals(9, getPrivateField(plugin, "readyGeneration"));
            final PluginCall ready = mock(PluginCall.class);
            when(ready.getData()).thenReturn(new JSObject().put("loadGeneration", 7));
            plugin.notifyAppReady(ready);
            assertEquals(BundleStatus.PENDING, updater.getCurrentBundle().getStatus());
            verify(webView, never()).loadUrl(anyString());
        }
    }

    @Test
    public void testBackgroundInstallDefersIfForegroundWinsDispatch() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.simulatePendingActiveBundleOnSet = true;
            updater.setNextBundle("first-id");
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.appMovedToBackground();
            // Foreground handling changes this flag before the admitted worker gets CPU time.
            setPrivateField(plugin, "appInBackground", false);
            plugin.workers.remove(0).run();

            assertEquals(0, updater.setCalls);
            assertEquals(0, plugin.reloadCalls);
            assertEquals("current-id", updater.getCurrentBundle().getId());
            assertEquals("first-id", updater.getNextBundle().getId());
            assertFalse(plugin.hasNotifiedEvent("set"));
            assertTrue(plugin.workers.isEmpty());

            plugin.appMovedToBackground();
            assertEquals(1, plugin.workers.size());
            plugin.workers.remove(0).run();
            assertEquals(1, updater.setCalls);
            assertEquals(1, plugin.reloadCalls);
            assertEquals("first-id", updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
        }
    }

    @Test
    public void testBackgroundTransitionBeforeForegroundAbortReleaseIsNotLost() throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.simulatePendingActiveBundleOnSet = true;
            updater.setNextBundle("first-id");
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            final Logger logger = mock(Logger.class);
            plugin.setLoggerForTesting(logger);
            final CountDownLatch foregroundObserved = new CountDownLatch(1);
            final CountDownLatch releaseWorker = new CountDownLatch(1);
            final AtomicReference<Throwable> workerFailure = new AtomicReference<>();
            doAnswer((inv) -> {
                foregroundObserved.countDown();
                assertTrue(releaseWorker.await(5, TimeUnit.SECONDS));
                return null;
            })
                .when(logger)
                .info("App returned to foreground before deferred install, keeping bundle queued");
            plugin.appMovedToBackground();
            setPrivateField(plugin, "appInBackground", false);
            final Runnable admittedWorker = plugin.workers.remove(0);
            final Thread worker = new Thread(() -> {
                try {
                    admittedWorker.run();
                } catch (Throwable error) {
                    workerFailure.set(error);
                }
            });
            try {
                worker.start();
                assertTrue(foregroundObserved.await(5, TimeUnit.SECONDS));
                // This background request arrives while the foreground-aborted worker still owns admission.
                plugin.appMovedToBackground();
                assertTrue(plugin.workers.isEmpty());
                assertEquals(0, updater.setCalls);
            } finally {
                releaseWorker.countDown();
                worker.join(5000);
            }
            assertFalse(worker.isAlive());
            assertNull(workerFailure.get());
            assertEquals("The background request must be serviced after admission is released", 1, plugin.workers.size());
            assertEquals("first-id", updater.getNextBundle().getId());
            plugin.workers.remove(0).run();
            assertEquals(1, updater.setCalls);
            assertEquals(1, plugin.reloadCalls);
            assertEquals("first-id", updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
            assertTrue(plugin.hasNotifiedEvent("set"));
            assertTrue(plugin.workers.isEmpty());
        }
    }

    @Test
    public void testTimedOutBuiltinResponseInstallsWhenAlreadyBackgrounded() throws Exception {
        assertTimedOutExistingResponseInstalls(true, "background");
    }

    @Test
    public void testTimedOutCachedResponseInstallsWhenAlreadyBackgrounded() throws Exception {
        assertTimedOutExistingResponseInstalls(false, "background");
    }

    @Test
    public void testTimedOutBuiltinResponseStaysQueuedInForeground() throws Exception {
        assertTimedOutExistingResponseInstalls(true, "foreground");
    }

    @Test
    public void testTimedOutCachedResponseStaysQueuedInForeground() throws Exception {
        assertTimedOutExistingResponseInstalls(false, "foreground");
    }

    @Test
    public void testTimedOutBuiltinResponseHonorsBackgroundDelay() throws Exception {
        assertTimedOutExistingResponseInstalls(true, "delay");
    }

    @Test
    public void testTimedOutCachedResponseHonorsBackgroundDelay() throws Exception {
        assertTimedOutExistingResponseInstalls(false, "delay");
    }

    @Test
    public void testTimedOutBuiltinResponseHonorsPreviewAtCompletion() throws Exception {
        assertTimedOutExistingResponseInstalls(true, "preview");
    }

    @Test
    public void testTimedOutCachedResponseHonorsPreviewAtCompletion() throws Exception {
        assertTimedOutExistingResponseInstalls(false, "preview");
    }

    private void assertTimedOutExistingResponseInstalls(final boolean builtin, final String guard) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class);
            MockedStatic<CapConfig> configMock = mockStatic(CapConfig.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            configMock.when(() -> CapConfig.loadDefault(any())).thenReturn(mock(CapConfig.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final BundleInfo latest = updater.getBundleInfo(builtin ? BundleInfo.ID_BUILTIN : "bundleB002");
            doReturn(latest).when(updater).getBundleInfoByName(anyString());
            final AtomicReference<Callback> responseCallback = new AtomicReference<>();
            doAnswer((inv) -> {
                responseCallback.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final ArrayList<DelayCondition> conditions = new ArrayList<>();
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, conditions);
            plugin.setAutoUpdateModeForTesting("onLaunch");
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 10_000);
            plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
            final Runnable timeout = (Runnable) getPrivateField(plugin, "splashscreenTimeoutRunnable");
            assertNotNull(timeout);
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            assertNotNull(responseCallback.get());
            timeout.run();
            if (!"foreground".equals(guard)) {
                plugin.appMovedToBackground();
            }
            if ("delay".equals(guard)) {
                conditions.add(new DelayCondition(DelayUntilNext.kill, ""));
            } else if ("preview".equals(guard)) {
                plugin.onReady = () -> plugin.previewSessionEnabled = true;
            }
            assertTrue(plugin.workers.isEmpty());
            assertNull(updater.getNextBundle());
            plugin.beforeDispatch = () -> {
                assertTrue("Report readiness before installing the deferred response", plugin.hasNotifiedEvent("appReady"));
                try {
                    assertNull(
                        "Complete the update check before dispatching installation",
                        getPrivateField(plugin, "backgroundDownloadTask")
                    );
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            };
            final Map<String, Object> response = new HashMap<>();
            response.put("version", builtin ? "builtin" : latest.getVersionName());
            response.put("url", "https://example.com/update.zip");
            response.put("checksum", "checksum");
            responseCallback.get().callback(response);

            assertEquals(latest.getId(), updater.getNextBundle().getId());
            assertFalse(plugin.hasNotifiedEvent("downloadFailed"));
            assertEquals("bundleA001", updater.getCurrentBundle().getId());
            assertEquals(0, plugin.reloadCalls);
            assertEquals("background".equals(guard) ? 1 : 0, plugin.workers.size());
            if (!"background".equals(guard)) {
                conditions.clear();
                plugin.previewSessionEnabled = false;
                plugin.onReady = null;
                plugin.appMovedToBackground();
            }
            assertEquals(1, plugin.workers.size());
            plugin.workers.remove(0).run();
            assertEquals(latest.getId(), updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
            assertEquals(1, plugin.reloadCalls);
            assertTrue(plugin.hasNotifiedEvent("set"));
            assertTrue(plugin.workers.isEmpty());
        }
    }

    @Test
    public void testFailedDirectInstallRequeueCannotOverwriteConcurrentWriter() throws Exception {
        assertDirectInstallQueueOperationPreservesConcurrentWriter(false);
    }

    @Test
    public void testDirectInstallRollbackCannotOverwriteConcurrentWriter() throws Exception {
        assertDirectInstallQueueOperationPreservesConcurrentWriter(true);
    }

    private void assertDirectInstallQueueOperationPreservesConcurrentWriter(final boolean rollback) throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        if (rollback) {
            assertTrue(updater.setNextBundle("bundleA001"));
        }
        final CapgoUpdater writer = new CapgoUpdater(mock(Logger.class));
        writer.documentsDir = updater.documentsDir;
        writer.CAP_SERVER_PATH = updater.CAP_SERVER_PATH;
        writer.prefs = updater.prefs;
        writer.editor = updater.editor;
        writer.statsUrl = "";
        final CapgoUpdater.ResetState previous = updater.captureResetState();
        final CountDownLatch queueRead = new CountDownLatch(1);
        final CountDownLatch finishOperation = new CountDownLatch(1);
        final CountDownLatch writerStarted = new CountDownLatch(1);
        final AtomicInteger reads = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        doAnswer((inv) -> {
            final BundleInfo next = (BundleInfo) inv.callRealMethod();
            if (reads.getAndIncrement() == 0) {
                queueRead.countDown();
                assertTrue(finishOperation.await(5, TimeUnit.SECONDS));
            }
            return next;
        })
            .when(updater)
            .getNextBundle();
        final Thread completing = new Thread(() -> {
            try {
                if (rollback) {
                    updater.restoreResetStatePreservingNextBundle(previous);
                } else {
                    assertTrue(updater.setNextBundleIfEmpty("bundleA001"));
                }
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        final Thread writing = new Thread(() -> {
            writerStarted.countDown();
            try {
                assertTrue(writer.setNextBundle("bundleB002"));
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        try {
            completing.start();
            assertTrue(queueRead.await(5, TimeUnit.SECONDS));
            writing.start();
            assertTrue(writerStarted.await(5, TimeUnit.SECONDS));
            assertBlockedOnMonitor(writing, getPrivateField(updater, "nextBundleLock"), completing);
        } finally {
            finishOperation.countDown();
            completing.join(5000);
            writing.join(5000);
        }
        assertFalse(completing.isAlive());
        assertFalse(writing.isAlive());
        assertNull(failure.get());
        assertEquals("bundleB002", updater.getNextBundle().getId());
    }

    @Test
    public void testDirectInstallPreservesBundleQueuedDuringSuccessfulReload() throws Exception {
        assertDirectInstallQueueCompletion("success", true);
    }

    @Test
    public void testFreshInstallExcludesCachedReload() throws Exception {
        assertAutomaticInstallsDoNotOverlap("fresh", "cached");
    }

    @Test
    public void testFreshInstallExcludesBuiltinReload() throws Exception {
        assertAutomaticInstallsDoNotOverlap("fresh", "builtin");
    }

    @Test
    public void testFreshInstallExcludesFreshReload() throws Exception {
        assertAutomaticInstallsDoNotOverlap("fresh", "fresh");
    }

    @Test
    public void testFreshInstallExcludesBackgroundReload() throws Exception {
        assertAutomaticInstallsDoNotOverlap("fresh", "queued");
    }

    @Test
    public void testFailedFreshInstallServicesNewerBackgroundQueue() throws Exception {
        assertAutomaticInstallsDoNotOverlap("fresh", "queued", false);
    }

    @Test
    public void testCachedInstallExcludesFreshReload() throws Exception {
        assertAutomaticInstallsDoNotOverlap("cached", "fresh");
    }

    @Test
    public void testCachedInstallExcludesCachedReload() throws Exception {
        assertAutomaticInstallsDoNotOverlap("cached", "cached");
    }

    @Test
    public void testBuiltinInstallExcludesCachedReload() throws Exception {
        assertAutomaticInstallsDoNotOverlap("builtin", "cached");
    }

    @Test
    public void testDirectInstallAdmissionSerializesQueueCutover() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.setNextBundle("bundleA001"));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            final Method claim = CapacitorUpdaterPlugin.class.getDeclaredMethod("claimDirectUpdateInstall", long.class, BundleInfo.class);
            claim.setAccessible(true);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread installing = new Thread(() -> {
                try (MockedStatic<Looper> workerLooper = mockStatic(Looper.class)) {
                    workerLooper.when(Looper::getMainLooper).thenReturn(main);
                    workerLooper.when(Looper::myLooper).thenReturn(main);
                    assertTrue((boolean) claim.invoke(plugin, 0L, updater.getBundleInfo("bundleA001")));
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
            final Thread writing = new Thread(() -> {
                try {
                    assertTrue(updater.setNextBundle("bundleB002"));
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
            try {
                synchronized (getPrivateField(plugin, "splashscreenTimeoutLock")) {
                    installing.start();
                    assertBlockedOnMonitor(installing, getPrivateField(plugin, "splashscreenTimeoutLock"), Thread.currentThread());
                    writing.start();
                    assertBlockedOnMonitor(writing, getPrivateField(updater, "nextBundleLock"), installing);
                }
            } finally {
                installing.join(5000);
                writing.join(5000);
            }
            assertFalse(installing.isAlive());
            assertFalse(writing.isAlive());
            assertNull(failure.get());
            assertNotNull("The queue write after admission must survive the cutover", updater.getNextBundle());
            assertEquals("bundleB002", updater.getNextBundle().getId());
            final Method release = CapacitorUpdaterPlugin.class.getDeclaredMethod("releaseAutomaticInstall");
            release.setAccessible(true);
            release.invoke(plugin);
            plugin.appMovedToBackground();
            assertEquals(1, plugin.workers.size());
            plugin.workers.remove(0).run();
            assertEquals("bundleB002", updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
        }
    }

    @Test
    public void testBuiltinStagingPreservesBundleQueuedAfterAdmission() throws Exception {
        assertBuiltinStagingPreservesNewQueue(true);
    }

    @Test
    public void testFailedBuiltinStagingPreservesBundleQueuedAfterAdmission() throws Exception {
        assertBuiltinStagingPreservesNewQueue(false);
    }

    private void assertBuiltinStagingPreservesNewQueue(final boolean reloadSucceeds) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            plugin.reloadResult = reloadSucceeds;
            doAnswer((inv) -> {
                assertTrue((boolean) getPrivateField(plugin, "automaticInstallInProgress"));
                final AtomicReference<Throwable> failure = new AtomicReference<>();
                final Thread writer = new Thread(() -> {
                    try {
                        assertTrue(updater.setNextBundle("bundleB002"));
                    } catch (Throwable error) {
                        failure.set(error);
                    }
                });
                writer.start();
                writer.join(5000);
                assertFalse("Queue writes must proceed after admission", writer.isAlive());
                assertNull(failure.get());
                return inv.callRealMethod();
            })
                .when(updater)
                .captureResetState();
            runAutomaticInstall(plugin, updater, "builtin", updater.getBundleInfo(BundleInfo.ID_BUILTIN), response);
            assertEquals(reloadSucceeds ? BundleInfo.ID_BUILTIN : "bundleA001", updater.getCurrentBundle().getId());
            assertNotNull("Builtin staging must not erase the newer queue", updater.getNextBundle());
            assertEquals("bundleB002", updater.getNextBundle().getId());
            plugin.reloadResult = true;
            plugin.appMovedToBackground();
            assertEquals(1, plugin.workers.size());
            plugin.workers.remove(0).run();
            assertEquals("bundleB002", updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
        }
    }

    @Test
    public void testBackgroundInstallExcludesFreshReload() throws Exception {
        assertAutomaticInstallsDoNotOverlap("queued", "fresh");
    }

    @Test
    public void testBackgroundInstallExcludesCachedReload() throws Exception {
        assertAutomaticInstallsDoNotOverlap("queued", "cached");
    }

    private void runAutomaticInstall(
        final QueuedInstallPlugin plugin,
        final CapgoUpdater updater,
        final String kind,
        final BundleInfo bundle,
        final AtomicReference<Callback> response
    ) throws Exception {
        if ("queued".equals(kind)) {
            assertTrue(updater.setNextBundle(bundle.getId()));
            plugin.appMovedToBackground();
            return;
        }
        invokeBackgroundDownload(plugin);
        plugin.workers.remove(0).run();
        if ("fresh".equals(kind)) {
            plugin.scheduleDirectUpdateFinish(
                bundle,
                (CapgoUpdater.BackgroundDownloadContext) getPrivateField(plugin, "backgroundDownloadContext")
            );
            plugin.workers.remove(0).run();
        } else {
            final Map<String, Object> payload = new HashMap<>();
            payload.put("version", "builtin".equals(kind) ? "builtin" : bundle.getVersionName());
            payload.put("url", "https://example.com/update.zip");
            payload.put("checksum", "checksum");
            response.get().callback(payload);
        }
    }

    private void assertAutomaticInstallsDoNotOverlap(final String first, final String second) throws Exception {
        assertAutomaticInstallsDoNotOverlap(first, second, true);
    }

    private void assertAutomaticInstallsDoNotOverlap(
        final String first,
        final String second,
        final boolean firstSucceeds
    ) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final BundleInfo a = updater.getBundleInfo("builtin".equals(first) ? BundleInfo.ID_BUILTIN : "bundleA001");
            final BundleInfo b = updater.getBundleInfo("builtin".equals(second) ? BundleInfo.ID_BUILTIN : "bundleB002");
            doAnswer((inv) -> a.getVersionName().equals(inv.getArgument(0)) ? a : b)
                .when(updater)
                .getBundleInfoByName(anyString());
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            plugin.reloadResult = firstSucceeds;
            plugin.beforeReload = () -> {
                plugin.beforeReload = null;
                assertEquals(a.getId(), updater.getCurrentBundle().getId());
                assertFalse("Reload must not hold the ownership monitor", Thread.holdsLock(plugin));
                try {
                    runAutomaticInstall(plugin, updater, second, b, response);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                assertEquals("The second install must not enter reload", 1, plugin.reloadCalls);
                assertEquals("The active bundle must remain A until its reload completes", a.getId(), updater.getCurrentBundle().getId());
                assertNotNull("The competing install must stay queued", updater.getNextBundle());
                assertEquals(b.getId(), updater.getNextBundle().getId());
                assertTrue("Background dispatch must also wait for the active reload", plugin.workers.isEmpty());
            };
            runAutomaticInstall(plugin, updater, first, a, response);
            if ("queued".equals(first)) {
                plugin.workers.remove(0).run();
            }
            assertEquals(1, plugin.reloadCalls);
            assertEquals(firstSucceeds ? a.getId() : BundleInfo.ID_BUILTIN, updater.getCurrentBundle().getId());
            assertEquals(b.getId(), updater.getNextBundle().getId());
            plugin.reloadResult = true;
            plugin.appMovedToBackground();
            assertEquals("Release must service the queued update once", 1, plugin.workers.size());
            plugin.workers.remove(0).run();
            assertEquals(2, plugin.reloadCalls);
            assertEquals(b.getId(), updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
            assertTrue(plugin.workers.isEmpty());
        }
    }

    @Test
    public void testDirectInstallPreservesBundleQueuedDuringFailedReload() throws Exception {
        assertDirectInstallQueueCompletion("reload-failure", true);
    }

    @Test
    public void testFreshInstallClaimReleasesAfterStagingException() throws Exception {
        assertAutomaticInstallClaimReleased("fresh", "stage-throw");
    }

    @Test
    public void testFreshInstallClaimReleasesAfterReloadException() throws Exception {
        assertAutomaticInstallClaimReleased("fresh", "reload-throw");
    }

    @Test
    public void testCachedInstallClaimReleasesAfterSetFailure() throws Exception {
        assertAutomaticInstallClaimReleased("cached", "stage-false");
    }

    @Test
    public void testCachedInstallClaimReleasesAfterReloadException() throws Exception {
        assertAutomaticInstallClaimReleased("cached", "reload-throw");
    }

    @Test
    public void testBuiltinInstallClaimReleasesAfterStagingException() throws Exception {
        assertAutomaticInstallClaimReleased("builtin", "stage-throw");
    }

    @Test
    public void testBuiltinInstallClaimReleasesAfterReloadFailure() throws Exception {
        assertAutomaticInstallClaimReleased("builtin", "reload-false");
    }

    private void assertAutomaticInstallClaimReleased(final String first, final String failurePoint) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final BundleInfo a = updater.getBundleInfo("builtin".equals(first) ? BundleInfo.ID_BUILTIN : "bundleA001");
            final BundleInfo b = updater.getBundleInfo("bundleB002");
            doAnswer((inv) -> a.getVersionName().equals(inv.getArgument(0)) ? a : b)
                .when(updater)
                .getBundleInfoByName(anyString());
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            if (failurePoint.startsWith("stage")) {
                if ("fresh".equals(first)) {
                    doThrow(new IllegalStateException("Test staging failure")).when(updater).stagePendingReload(a);
                } else if ("cached".equals(first)) {
                    doReturn(false).when(updater).set(a);
                } else {
                    doThrow(new IllegalStateException("Test reset staging failure")).when(updater).prepareBuiltinTransition();
                }
            }
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            if ("reload-throw".equals(failurePoint)) {
                plugin.beforeReload = () -> {
                    throw new IllegalStateException("Test reload failure");
                };
            }
            plugin.reloadResult = !"reload-false".equals(failurePoint);
            runAutomaticInstall(plugin, updater, first, a, response);
            final int previousReloads = plugin.reloadCalls;
            assertEquals(failurePoint.startsWith("reload") ? 1 : 0, previousReloads);
            plugin.beforeReload = null;
            plugin.reloadResult = true;
            runAutomaticInstall(plugin, updater, "cached", b, response);
            assertEquals("Failure must release admission for the next install", previousReloads + 1, plugin.reloadCalls);
            assertEquals(b.getId(), updater.getCurrentBundle().getId());
            assertTrue(plugin.workers.isEmpty());
        }
    }

    @Test
    public void testDirectInstallPreservesBundleQueuedDuringFailedStaging() throws Exception {
        assertDirectInstallQueueCompletion("stage-failure", true);
    }

    @Test
    public void testDirectInstallSupersedesPreviouslyQueuedBundle() throws Exception {
        assertDirectInstallQueueCompletion("success", false);
    }

    @Test
    public void testFailedDirectInstallQueuesItselfWhenNoNewerBundleExists() throws Exception {
        assertDirectInstallQueueCompletion("reload-failure", false);
    }

    @Test
    public void testTimedOutDirectInstallPreservesWatchdogFailure() throws Exception {
        assertTimedOutDirectInstallPreservesWatchdog(false);
    }

    @Test
    public void testTimedOutDirectInstallPreservesNewerQueue() throws Exception {
        assertTimedOutDirectInstallPreservesWatchdog(true);
    }

    @Test
    public void testStaleAppReadyTimeoutDoesNotPreventRequeueAfterStageFailure() throws Exception {
        CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(true);
        assertDirectInstallQueueCompletion("stage-failure", false);
    }

    @Test
    public void testSupersededDirectUpdateStillSendsItsReadyCompletion() throws Exception {
        assertSupersededInstallStillSendsItsReadyCompletion(true);
    }

    @Test
    public void testSupersededCachedUpdateStillSendsItsReadyCompletion() throws Exception {
        assertSupersededInstallStillSendsItsReadyCompletion(false);
    }

    @Test
    public void testSupersededCompletionNamesTheAcknowledgedBundleNotALaterSelection() throws Exception {
        assertSupersededInstallStillSendsItsReadyCompletion(true, true);
    }

    private void assertSupersededInstallStillSendsItsReadyCompletion(final boolean direct) throws Exception {
        assertSupersededInstallStillSendsItsReadyCompletion(direct, false);
    }

    /**
     * {@code selectAnotherBeforeEmit}: another bundle is selected after the newer page acknowledged
     * readiness but before the completion emits; appReady still names the acknowledged page's bundle.
     */
    private void assertSupersededInstallStillSendsItsReadyCompletion(
        final boolean direct,
        final boolean selectAnotherBeforeEmit
    ) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            updater.setSuccess(updater.getCurrentBundle(), false);
            final BundleInfo incoming = updater.getBundleInfo("bundleB002");
            doReturn(incoming).when(updater).getBundleInfoByName(incoming.getVersionName());
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            final Logger logger = mock(Logger.class);
            plugin.setLoggerForTesting(logger);
            if (direct) {
                plugin.configureDirectUpdateModeForTesting("always", false);
            } else {
                plugin.setAutoUpdateModeForTesting("always");
            }
            // The ready completion hides the splash, on the main thread.
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 0);
            final Bridge bridge = mock(Bridge.class);
            final PluginHandle splash = mock(PluginHandle.class);
            when(bridge.getPlugin("SplashScreen")).thenReturn(splash);
            plugin.setBridge(bridge);
            final Handler mainHandler = (Handler) getPrivateField(plugin, "mainHandler");
            final List<Runnable> mainThreadWork = java.util.Collections.synchronizedList(new ArrayList<>());
            doAnswer((inv) -> {
                mainThreadWork.add(inv.getArgument(0));
                return true;
            })
                .when(mainHandler)
                .post(any(Runnable.class));
            final Runnable runMainThreadWork = () -> {
                while (!mainThreadWork.isEmpty()) {
                    mainThreadWork.remove(0).run();
                }
            };
            final java.lang.reflect.Method armPending = CapacitorUpdaterPlugin.class.getDeclaredMethod("armPendingNotifyAppReadyWait");
            armPending.setAccessible(true);
            final Phaser semaphore = (Phaser) getPrivateField(plugin, "semaphoreReady");
            final java.util.concurrent.atomic.AtomicInteger successorPhase = new java.util.concurrent.atomic.AtomicInteger(-1);
            // A newer reload loads its page while this install's reload runs: it did not install. That
            // reload arms its own readiness phase, which retires the phase armed for this install.
            plugin.reloadResult = false;
            plugin.beforeReload = () -> {
                try {
                    @SuppressWarnings("unchecked")
                    final ThreadLocal<Boolean> replaced = (ThreadLocal<Boolean>) getPrivateField(
                        plugin,
                        "reloadSupersededByPageReplacement"
                    );
                    replaced.set(true);
                    successorPhase.set((int) armPending.invoke(plugin));
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            };
            // The newer page has not reported ready yet: the completion waits for it. Its readiness
            // timeout is far beyond the joins below, so only notifyAppReady can release the wait in time.
            setPrivateField(plugin, "appReadyTimeout", 600_000);
            final int firstPhase = (int) armPending.invoke(plugin);
            if (direct) {
                plugin.scheduleDirectUpdateFinish(incoming);
                plugin.workers.remove(0).run();
            } else {
                invokeBackgroundDownload(plugin);
                plugin.workers.remove(0).run();
                response
                    .get()
                    .callback(new HashMap<>(Map.of("version", incoming.getVersionName(), "url", "https://example.com/cached.zip")));
            }
            assertEquals(1, plugin.reloadCalls);
            assertTrue("the newer reload armed its own phase", successorPhase.get() > firstPhase);
            assertEquals("the install's phase is retired, the newer page's is pending", successorPhase.get(), semaphore.getPhase());
            // Superseded is not failed: no recovery restored the pre-install bundle over the newer page.
            assertEquals("bundleB002", updater.getCurrentBundle().getId());
            // The abandoned update is not queued for a later install either.
            assertNull(updater.getNextBundle());
            // The completion runs and waits for the newer page's readiness.
            final List<Runnable> queued = new ArrayList<>(plugin.workers);
            plugin.workers.clear();
            assertFalse("a completion was queued", queued.isEmpty());
            final AtomicReference<Throwable> completionFailure = new AtomicReference<>();
            final Looper mainLooper = Looper.getMainLooper();
            final Thread completion = new Thread(() -> {
                // Static mocks are per thread: this worker is not the main thread, so it posts the hide.
                try (MockedStatic<Looper> threadLoopers = mockStatic(Looper.class)) {
                    threadLoopers.when(Looper::getMainLooper).thenReturn(mainLooper);
                    for (final Runnable work : queued) {
                        work.run();
                    }
                } catch (Throwable error) {
                    completionFailure.set(error);
                }
            });
            completion.setDaemon(true);
            completion.start();
            try {
                // Its install's phase already retired: it waits on the newer page's phase, not the abandoned one.
                assertTrue("it waits for readiness", awaitParkedIn(completion, "semaphoreWait", 5_000));
                assertFalse("it waits for the newer page", plugin.hasNotifiedEvent("appReady"));
                assertEquals("the newer page's phase is still pending", successorPhase.get(), semaphore.getPhase());
                runMainThreadWork.run();
                verify(splash, never()).invoke(eq("hide"), any());
                // The bundle changes before the newer page reports ready: appReady names the bundle current then.
                final String loaded = "bundleA001";
                assertTrue(updater.set(loaded));
                final PluginCall readyCall = mock(PluginCall.class);
                when(readyCall.getData()).thenReturn(new JSObject().put("loadGeneration", getPrivateField(plugin, "readyGeneration")));
                // The completion emits under the plugin monitor: holding it orders the later selection
                // between the acknowledgement and the emit.
                synchronized (plugin) {
                    plugin.notifyAppReady(readyCall);
                    if (selectAnotherBeforeEmit) {
                        assertTrue(updater.set("bundleB002"));
                    }
                }
                completion.join(5_000);
                assertFalse("released by notifyAppReady, well before its readiness timeout", completion.isAlive());
                assertNull(completionFailure.get());
                // Not released by its readiness timeout, however long the test thread stalled.
                verify(logger, never()).error(org.mockito.ArgumentMatchers.startsWith("Semaphore timeout"));
                final JSObject readyBundle = plugin.getNotifiedEventPayload("appReady").getJSObject("bundle");
                assertEquals(loaded, readyBundle.getString("id"));
                // As committed by its notifyAppReady, not as it was read before.
                assertEquals("success", readyBundle.getString("status"));
            } finally {
                completion.interrupt();
                completion.join(2_000);
            }
            while (!plugin.workers.isEmpty()) {
                plugin.workers.remove(0).run();
            }
            // Not a failure: no failure events or queueing ...
            assertFalse(plugin.hasNotifiedEvent("downloadFailed"));
            assertFalse(plugin.hasNotifiedEvent("updateFailed"));
            assertFalse(plugin.hasNotifiedEvent("updateAvailable"));
            assertFalse(plugin.hasNotifiedEvent("noNeedUpdate"));
            // ... but the task still ends with exactly one ready completion, which hides the splash once.
            assertEquals(1, plugin.countNotifiedEvent("appReady"));
            runMainThreadWork.run();
            verify(splash, times(1)).invoke(eq("hide"), any());
            final JSObject ready = plugin.getNotifiedEventPayload("appReady");
            assertTrue(ready.getString("status").contains("superseded by a newer reload"));
        }
    }

    private void assertTimedOutDirectInstallPreservesWatchdog(final boolean queueNewer) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            final BundleInfo failed = updater.getBundleInfo("bundleA001");
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.configureDirectUpdateModeForTesting("always", false);
            plugin.reloadResult = false;
            plugin.beforeReload = () -> {
                CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(true);
                updater.setError(failed);
                updater.prepareBuiltinTransition();
                if (queueNewer) assertTrue(updater.setNextBundle("bundleB002"));
            };
            plugin.scheduleDirectUpdateFinish(failed);
            plugin.workers.remove(0).run();
            assertEquals(BundleStatus.ERROR, updater.getBundleInfo(failed.getId()).getStatus());
            assertTrue(updater.getCurrentBundle().isBuiltin());
            assertFalse(plugin.hasNotifiedEvent("updateAvailable"));
            if (queueNewer) {
                assertEquals("bundleB002", updater.getNextBundle().getId());
            } else {
                assertNull(updater.getNextBundle());
            }
            plugin.beforeReload = null;
            plugin.reloadResult = true;
            plugin.appMovedToBackground();
            assertEquals(queueNewer ? 1 : 0, plugin.workers.size());
            if (queueNewer) {
                plugin.workers.remove(0).run();
                assertEquals("bundleB002", updater.getCurrentBundle().getId());
                assertNull(updater.getNextBundle());
            }
            assertEquals(BundleStatus.ERROR, updater.getBundleInfo(failed.getId()).getStatus());
        }
    }

    private void assertDirectInstallQueueCompletion(final String outcome, final boolean queueDuringInstall) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final BundleInfo latest = updater.getBundleInfo("bundleA001");
            assertTrue(updater.setNextBundle(BundleInfo.ID_BUILTIN));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.configureDirectUpdateModeForTesting("always", false);
            plugin.reloadResult = "success".equals(outcome);
            final Runnable queueNewer = () -> {
                if (queueDuringInstall) {
                    assertTrue(updater.setNextBundle("bundleB002"));
                }
            };
            if ("stage-failure".equals(outcome)) {
                doAnswer((inv) -> {
                    queueNewer.run();
                    return false;
                })
                    .when(updater)
                    .stagePendingReload(latest);
            } else {
                plugin.beforeReload = queueNewer;
            }
            plugin.scheduleDirectUpdateFinish(latest);
            plugin.workers.remove(0).run();

            assertEquals("stage-failure".equals(outcome) ? 0 : 1, plugin.reloadCalls);
            assertEquals("success".equals(outcome) ? latest.getId() : BundleInfo.ID_BUILTIN, updater.getCurrentBundle().getId());
            if (queueDuringInstall) {
                assertNotNull("Direct completion must preserve the newer queue entry", updater.getNextBundle());
                assertEquals("bundleB002", updater.getNextBundle().getId());
                assertFalse("A was not queued after failure", plugin.hasNotifiedEvent("updateAvailable"));
            } else if ("success".equals(outcome)) {
                assertNull("An older queued builtin must not undo the successful direct install", updater.getNextBundle());
            } else {
                assertEquals(latest.getId(), updater.getNextBundle().getId());
                assertTrue(plugin.hasNotifiedEvent("updateAvailable"));
            }
            if (queueDuringInstall) {
                plugin.beforeReload = null;
                plugin.reloadResult = true;
                plugin.appMovedToBackground();
                assertEquals(1, plugin.workers.size());
                plugin.workers.remove(0).run();
                assertEquals("bundleB002", updater.getCurrentBundle().getId());
                assertNull(updater.getNextBundle());
                assertTrue(plugin.workers.isEmpty());
            }
        }
    }

    @Test
    public void testBuiltinBackgroundInstallPreservesBundleQueuedBeforeDispatch() throws Exception {
        assertBuiltinBackgroundInstallPreservesNewerBundle(false);
    }

    @Test
    public void testStaleBuiltinResponseAfterCleanupPreservesNewerCheck() throws Exception {
        assertStaleResponseAfterCleanupPreservesNewerCheck(true);
    }

    @Test
    public void testDeletedBundleCleanupDoesNotBlockNewerCheck() throws Exception {
        assertDeletedBundleResponseCleanup(true);
    }

    @Test
    public void testDeletedBundleCleanupDoesNotCancelSameVersionDownload() throws Exception {
        assertDeletedBundleResponseCleanup(false);
    }

    private void assertDeletedBundleResponseCleanup(final boolean replaceCheck) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final BundleInfo deleted = updater.getBundleInfo("bundleA001").setStatus(BundleStatus.DELETED);
            assertTrue(updater.saveBundleInfo(deleted.getId(), deleted));
            doReturn(deleted).when(updater).getBundleInfoByName(deleted.getVersionName());
            final android.content.Context context = mock(android.content.Context.class);
            final android.content.res.AssetManager assets = mock(android.content.res.AssetManager.class);
            when(context.getAssets()).thenReturn(assets);
            when(assets.open(anyString())).thenAnswer((inv) -> new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)));
            doReturn(context).when(updater).context();
            final List<Callback> responses = new ArrayList<>();
            doAnswer((inv) -> {
                responses.add(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("background");
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            final CountDownLatch deleting = new CountDownLatch(1);
            final CountDownLatch finishDelete = new CountDownLatch(1);
            doAnswer((inv) -> {
                deleting.countDown();
                assertTrue(finishDelete.await(5, TimeUnit.SECONDS));
                return inv.callRealMethod();
            })
                .when(updater)
                .deleteDirectory(any(File.class));
            final Map<String, Object> response = new HashMap<>();
            response.put("version", deleted.getVersionName());
            response.put("url", "https://example.com/update.zip");
            response.put("checksum", "checksum");
            final AtomicInteger cancellations = new AtomicInteger();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread completing = new Thread(() -> {
                try (
                    MockedStatic<Looper> workerLoopers = mockStatic(Looper.class);
                    MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class)
                ) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    downloads
                        .when(() -> DownloadWorkerManager.cancelBundleDownloadAndAwait(context, deleted.getId(), deleted.getVersionName()))
                        .thenAnswer((inv) -> {
                            cancellations.incrementAndGet();
                            return true;
                        });
                    responses.get(0).callback(response);
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
            final CountDownLatch replaced = new CountDownLatch(1);
            final AtomicReference<Object> newerContext = new AtomicReference<>();
            final Thread replacing = new Thread(() -> {
                try {
                    invokeBackgroundDownload(plugin);
                    newerContext.set(getPrivateField(plugin, "backgroundDownloadContext"));
                    replaced.countDown();
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
            boolean replacementFinished = false;
            try {
                completing.start();
                assertTrue(deleting.await(5, TimeUnit.SECONDS));
                // A new download of the same version has its own ID and must survive old-ID cleanup.
                final BundleInfo newer = new BundleInfo(
                    "bundleB002",
                    deleted.getVersionName(),
                    BundleStatus.PENDING,
                    new Date(),
                    "checksum"
                );
                assertTrue(updater.saveBundleInfo(newer.getId(), newer));
                assertTrue(updater.setNextBundle(newer.getId()));
                if (replaceCheck) {
                    replacing.start();
                    replacementFinished = replaced.await(1, TimeUnit.SECONDS);
                }
            } finally {
                finishDelete.countDown();
                completing.join(5000);
                if (replaceCheck) replacing.join(5000);
            }
            assertFalse(completing.isAlive());
            assertFalse(replacing.isAlive());
            assertNull(failure.get());
            if (replaceCheck) {
                assertTrue("A new check must start while old bundle cleanup is held", replacementFinished);
                assertSame(newerContext.get(), getPrivateField(plugin, "backgroundDownloadContext"));
            }
            assertEquals("Old-ID cleanup must not cancel newer work with the same version", 0, cancellations.get());
            assertFalse(new File(updater.documentsDir, "versions/bundleA001").exists());
            assertTrue(new File(updater.documentsDir, "versions/bundleB002/index.html").exists());
            assertEquals("bundleB002", updater.getNextBundle().getId());
            assertTrue(updater.set("bundleB002"));
            assertEquals("bundleB002", updater.getCurrentBundle().getId());
            assertEquals("Only the current check may schedule its next worker", 1, plugin.workers.size());
            assertFalse(plugin.hasNotifiedEvent("appReady"));
            assertFalse(plugin.hasNotifiedEvent("downloadFailed"));
        }
    }

    @Test
    public void testDeletedBundleCleanupPreservesChangedBundleState() throws Exception {
        final CapgoUpdater updater = persistentQueuedInstallUpdater();
        final BundleInfo bundle = updater.getBundleInfo("bundleA001");
        for (BundleStatus status : new BundleStatus[] {
            BundleStatus.DOWNLOADING,
            BundleStatus.PENDING,
            BundleStatus.SUCCESS,
            BundleStatus.DELETING
        }) {
            assertTrue(updater.saveBundleInfo(bundle.getId(), bundle.setStatus(status)));
            assertFalse(updater.deleteDeletedBundle(bundle.getId()));
            assertTrue(new File(updater.documentsDir, "versions/bundleA001/index.html").exists());
            assertEquals(status, updater.getBundleInfo(bundle.getId()).getStatus());
        }
    }

    @Test
    public void testStaleCachedResponseAfterCleanupPreservesNewerCheck() throws Exception {
        assertStaleResponseAfterCleanupPreservesNewerCheck(false);
    }

    private void assertStaleResponseAfterCleanupPreservesNewerCheck(final boolean builtin) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final BundleInfo staleBundle = updater.getBundleInfo("bundleA001");
            doReturn(staleBundle).when(updater).getBundleInfoByName(anyString());
            final List<Callback> responses = new ArrayList<>();
            doAnswer((inv) -> {
                responses.add(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("background");
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            final CountDownLatch cleanup = mock(CountDownLatch.class);
            final AtomicReference<Object> newerTask = new AtomicReference<>();
            final AtomicReference<Object> newerContext = new AtomicReference<>();
            doAnswer((inv) -> {
                invokeSupersedingBackgroundDownload(plugin);
                plugin.workers.remove(0).run();
                newerTask.set(getPrivateField(plugin, "backgroundDownloadTask"));
                newerContext.set(getPrivateField(plugin, "backgroundDownloadContext"));
                assertTrue(updater.setNextBundle("bundleB002"));
                setPrivateField(plugin, "cleanupComplete", true);
                return true;
            })
                .when(cleanup)
                .await(anyLong(), any(TimeUnit.class));
            setPrivateField(plugin, "cleanupLatch", cleanup);
            setPrivateField(plugin, "cleanupComplete", false);
            final Map<String, Object> response = new HashMap<>();
            response.put("version", builtin ? "builtin" : staleBundle.getVersionName());
            response.put("url", "https://example.com/update.zip");
            response.put("checksum", "checksum");
            responses.get(0).callback(response);

            verify(cleanup).await(60L, TimeUnit.SECONDS);
            assertEquals(2, responses.size());
            assertEquals("bundleB002", updater.getNextBundle().getId());
            assertSame(newerTask.get(), getPrivateField(plugin, "backgroundDownloadTask"));
            assertSame(newerContext.get(), getPrivateField(plugin, "backgroundDownloadContext"));
            assertFalse(plugin.hasNotifiedEvent("appReady"));
            assertFalse(plugin.hasNotifiedEvent("updateAvailable"));
            assertTrue(updater.getCurrentBundle().isBuiltin());
            assertEquals(0, plugin.reloadCalls);
        }
    }

    @Test
    public void testBuiltinBackgroundInstallPreservesBundleQueuedDuringReload() throws Exception {
        assertBuiltinBackgroundInstallPreservesNewerBundle(true);
    }

    @Test
    public void testCachedDirectInstallSupersedesOlderQueue() throws Exception {
        assertCachedDirectInstallQueue("none");
    }

    @Test
    public void testSuccessorReadinessSurvivesForegroundCachedReload() throws Exception {
        assertSuccessorReadinessSurvivesCachedReload(false);
    }

    @Test
    public void testSuccessorReadinessSurvivesBackgroundCachedReload() throws Exception {
        assertSuccessorReadinessSurvivesCachedReload(true);
    }

    private void assertSuccessorReadinessSurvivesCachedReload(final boolean background) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class, (handler, context) ->
                when(handler.post(any())).thenAnswer((inv) -> {
                    ((Runnable) inv.getArgument(0)).run();
                    return true;
                })
            )
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final BundleInfo cached = updater.getBundleInfo("bundleA001");
            doReturn(cached).when(updater).getBundleInfoByName(cached.getVersionName());
            final List<Callback> responses = new ArrayList<>();
            doAnswer((inv) -> {
                responses.add(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            plugin.useRealReload = true;
            setPrivateField(plugin, "appInBackground", background);
            setPrivateField(plugin, "appReadyTimeout", 5000);
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 0);
            setPrivateField(plugin, "autoDeletePrevious", false);
            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig config = mock(CapConfig.class);
            plugin.setPluginHandle(handle);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(config);
            when(config.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(mock(com.getcapacitor.WebViewLocalServer.class));
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            final java.util.concurrent.BlockingQueue<Runnable> mainQueue = new java.util.concurrent.LinkedBlockingQueue<>();
            when(webView.post(any())).thenAnswer((inv) -> mainQueue.offer(inv.getArgument(0)));
            plugin.setBridge(bridge);
            final Map<String, Object> latest = new HashMap<>(
                Map.of("version", cached.getVersionName(), "url", "https://example.com/cached.zip")
            );
            plugin.beforeReload = () -> {
                try {
                    invokeBackgroundDownload(plugin);
                    plugin.workers.remove(0).run();
                    responses.get(1).callback(latest);
                } catch (Exception error) {
                    throw new RuntimeException(error);
                }
            };
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread install = new Thread(() -> {
                try (MockedStatic<Looper> workerLoopers = mockStatic(Looper.class)) {
                    workerLoopers.when(Looper::getMainLooper).thenReturn(main);
                    responses.get(0).callback(latest);
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            install.start();
            Thread waiter = null;
            try {
                final Runnable dispatch = mainQueue.poll(2, TimeUnit.SECONDS);
                assertNotNull(dispatch);
                assertEquals(1, plugin.workers.size());
                final Runnable readiness = plugin.workers.remove(0);
                waiter = new Thread(() -> {
                    try (MockedStatic<Looper> waiterLoopers = mockStatic(Looper.class)) {
                        waiterLoopers.when(Looper::getMainLooper).thenReturn(main);
                        readiness.run();
                    } catch (Throwable error) {
                        failure.set(error);
                    }
                });
                waiter.start();
                awaitReloadDispatchWaitOrCompletion(waiter);
                assertFalse(plugin.hasNotifiedEvent("appReady"));
                assertEquals(0, getPrivateField(plugin, "splashscreenInvocationToken"));
                dispatch.run();
                final PluginCall ready = mock(PluginCall.class);
                final JSObject data = new JSObject();
                data.put("loadGeneration", getPrivateField(plugin, "readyGeneration"));
                when(ready.getData()).thenReturn(data);
                plugin.notifyAppReady(ready);
                install.join(2000);
                waiter.join(2000);
                assertFalse(install.isAlive());
                assertFalse(waiter.isAlive());
                assertNull(failure.get());
                assertEquals(1, ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("appReady"::equals).count());
                assertEquals("No need to update", plugin.getNotifiedEventPayload("appReady").getString("status"));
                assertEquals(1, getPrivateField(plugin, "splashscreenInvocationToken"));
                assertEquals(BundleStatus.SUCCESS, updater.getCurrentBundle().getStatus());
            } finally {
                install.interrupt();
                install.join(2000);
                if (waiter != null) {
                    waiter.interrupt();
                    waiter.join(2000);
                }
            }
        }
    }

    @Test
    public void testRejectedCachedReloadRestoresPreviousBundle() throws Exception {
        assertFailedAutomaticDispatchRestoresState(false, "rejected");
    }

    @Test
    public void testContextlessForegroundCompletionSurvivesQueuedReload() throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedStatic<CapConfig> configs = mockStatic(CapConfig.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("false");
            plugin.useRealReload = true;
            setPrivateField(plugin, "appInBackground", true);
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoDeletePrevious", false);
            invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            final PluginHandle handle = mock(PluginHandle.class);
            final CapConfig config = mock(CapConfig.class);
            configs.when(() -> CapConfig.loadDefault(any())).thenReturn(config);
            when(handle.getId()).thenReturn("CapacitorUpdater");
            when(bridge.getConfig()).thenReturn(config);
            when(config.getPluginConfiguration("CapacitorUpdater")).thenReturn(mock(PluginConfig.class));
            plugin.setPluginHandle(handle);
            plugin.setBridge(bridge);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureImmediateWebViewReload(bridge, webView);
            final AtomicReference<Runnable> completion = new AtomicReference<>();
            plugin.beforeReload = () -> {
                assertEquals("bundleA001", updater.getCurrentBundle().getId());
                plugin.appMovedToForeground();
                completion.set(plugin.workers.remove(0));
                assertFalse(plugin.hasNotifiedEvent("appReady"));
            };
            doAnswer((inv) -> {
                final PluginCall ready = mock(PluginCall.class);
                when(ready.getData()).thenReturn(new JSObject().put("loadGeneration", getPrivateField(plugin, "readyGeneration")));
                plugin.notifyAppReady(ready);
                return null;
            })
                .when(webView)
                .loadUrl(anyString());
            assertTrue(updater.setNextBundle("bundleA001"));
            plugin.installNextIfInBackground();
            plugin.workers.remove(0).run();
            assertNotNull(completion.get());
            completion.get().run();
            assertEquals(1, ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("appReady"::equals).count());
            assertEquals("disabled", plugin.getNotifiedEventPayload("appReady").getString("status"));
            assertEquals("bundleA001", plugin.getNotifiedEventPayload("appReady").getJSObject("bundle").getString("id"));
            assertEquals(1, getPrivateField(plugin, "splashscreenInvocationToken"));
            assertEquals(BundleStatus.SUCCESS, updater.getCurrentBundle().getStatus());
            assertNull(updater.getNextBundle());
        }
    }

    @Test
    public void testInterruptedCachedReloadRestoresPreviousBundle() throws Exception {
        assertFailedAutomaticDispatchRestoresState(false, "interrupted");
    }

    @Test
    public void testRejectedQueuedReloadRestoresPreviousBundle() throws Exception {
        assertFailedAutomaticDispatchRestoresState(true, "rejected");
    }

    @Test
    public void testInterruptedQueuedReloadRestoresPreviousBundle() throws Exception {
        assertFailedAutomaticDispatchRestoresState(true, "interrupted");
    }

    @Test
    public void testNextBundleGetterPreservesRejectedQueuedReload() throws Exception {
        assertNextBundleGetterPreservesFailedQueuedReload(false);
    }

    @Test
    public void testNextBundleGetterPreservesInterruptedQueuedReload() throws Exception {
        assertNextBundleGetterPreservesFailedQueuedReload(true);
    }

    private void assertNextBundleGetterPreservesFailedQueuedReload(final boolean interrupted) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            updater.setSuccess(updater.getCurrentBundle(), false);
            assertTrue(updater.setNextBundle("bundleB002"));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.useRealReload = true;
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            configureReadinessBridge(plugin, bridge);
            final PluginCall getter = mock(PluginCall.class);
            final List<Runnable> cancelledDispatches = new ArrayList<>();
            when(webView.post(any())).thenAnswer((inv) -> {
                cancelledDispatches.add(inv.getArgument(0));
                if ("bundleB002".equals(updater.getCurrentBundle().getId())) {
                    setPrivateField(plugin, "appInBackground", false);
                    plugin.getNextBundle(getter);
                    if (interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                return interrupted;
            });
            setPrivateField(plugin, "appInBackground", true);
            plugin.installNextIfInBackground();
            try {
                plugin.workers.remove(0).run();
            } finally {
                Thread.interrupted();
            }

            assertEquals("bundleA001", updater.getCurrentBundle().getId());
            assertEquals("bundleA001", updater.getFallbackBundle().getId());
            assertNotNull("Reading the staged update must not remove it after a failed reload", updater.getNextBundle());
            assertEquals("bundleB002", updater.getNextBundle().getId());
            final ArgumentCaptor<JSObject> result = ArgumentCaptor.forClass(JSObject.class);
            verify(getter).resolve(result.capture());
            assertEquals("bundleB002", result.getValue().getString("id"));
            assertFalse(plugin.hasNotifiedEvent("set"));
            assertFalse(plugin.hasNotifiedEvent("appReloaded"));
            assertEquals(false, getPrivateField(plugin, "automaticInstallInProgress"));
            assertTrue(plugin.workers.isEmpty());
            for (Runnable dispatch : cancelledDispatches) {
                dispatch.run();
            }
            verify(webView, never()).loadUrl(anyString());

            // The retained update remains installable on the next background transition.
            plugin.useRealReload = false;
            setPrivateField(plugin, "appInBackground", true);
            plugin.installNextIfInBackground();
            plugin.workers.remove(0).run();
            assertEquals("bundleB002", updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
            assertTrue(plugin.hasNotifiedEvent("set"));
            assertEquals(false, getPrivateField(plugin, "automaticInstallInProgress"));
        }
    }

    @Test
    public void testNextBundleGetterClearsAlreadyInstalledBundleWhenIdle() throws Exception {
        try (MockedStatic<Looper> loopers = mockStatic(Looper.class)) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.setNextBundle("bundleA001"));
            assertTrue(updater.set("bundleA001"));
            assertNotNull(updater.getNextBundle());
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            final PluginCall getter = mock(PluginCall.class);
            plugin.getNextBundle(getter);
            assertNull(updater.getNextBundle());
            verify(getter).resolve((JSObject) null);
        }
    }

    @Test
    public void testCachedReloadRecoveryPreservesWatchdogRollback() throws Exception {
        assertFailedAutomaticDispatchRestoresState(false, "watchdog");
    }

    @Test
    public void testQueuedReloadRecoveryPreservesWatchdogRollback() throws Exception {
        assertFailedAutomaticDispatchRestoresState(true, "watchdog");
    }

    @Test
    public void testRejectedReloadRecoveryRearmsPendingBundleWatchdog() throws Exception {
        assertRecoveryRearmsPendingBundleWatchdog(false, false, false);
    }

    @Test
    public void testInterruptedReloadRecoveryRearmsPendingBundleWatchdog() throws Exception {
        assertRecoveryRearmsPendingBundleWatchdog(true, false, false);
    }

    @Test
    public void testRejectedRecoveryDispatchRearmsPendingBundleWatchdog() throws Exception {
        assertRecoveryRearmsPendingBundleWatchdog(false, true, false);
    }

    @Test
    public void testRecoveredBundleReadinessPreventsWatchdogRollback() throws Exception {
        assertRecoveryRearmsPendingBundleWatchdog(false, false, true);
    }

    private void assertRecoveryRearmsPendingBundleWatchdog(
        final boolean interrupted,
        final boolean rejectRecovery,
        final boolean reportReady
    ) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final BundleInfo incoming = updater.getBundleInfo("bundleB002");
            doReturn(incoming).when(updater).getBundleInfoByName(incoming.getVersionName());
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = spy(queuedInstallPlugin(updater, new ArrayList<>()));
            plugin.setAutoUpdateModeForTesting("always");
            plugin.useRealReload = true;
            setPrivateField(plugin, "appReadyTimeout", 0);
            setPrivateField(plugin, "autoDeleteFailed", false);
            setPrivateField(plugin, "autoDeletePrevious", false);
            final SharedPreferences prefs = (SharedPreferences) getPrivateField(plugin, "prefs");
            when(prefs.edit()).thenReturn(mock(SharedPreferences.Editor.class, RETURNS_SELF));
            final java.lang.reflect.Constructor<?> constructor = Class.forName(
                "ee.forgr.capacitor_updater.CapacitorUpdaterPlugin$DeferredNotifyAppReadyCheck"
            ).getDeclaredConstructor(CapacitorUpdaterPlugin.class, long.class);
            constructor.setAccessible(true);
            final Runnable launchWatchdog = (Runnable) constructor.newInstance(plugin, 0L);
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            when(bridge.getLocalServer()).thenReturn(mock(com.getcapacitor.WebViewLocalServer.class));
            when(bridge.getAppUrl()).thenReturn("https://local-app-domain.com");
            configureReadinessBridge(plugin, bridge);
            when(webView.post(any())).thenAnswer((inv) -> {
                if (incoming.getId().equals(updater.getCurrentBundle().getId())) {
                    // The launch check can expire while replacement admission owns a different page.
                    launchWatchdog.run();
                    if (interrupted) Thread.currentThread().interrupt();
                    return interrupted;
                }
                if (rejectRecovery) return false;
                ((Runnable) inv.getArgument(0)).run();
                return true;
            });
            try {
                invokeBackgroundDownload(plugin);
                plugin.workers.remove(0).run();
                response
                    .get()
                    .callback(new HashMap<>(Map.of("version", incoming.getVersionName(), "url", "https://example.com/cached.zip")));
            } finally {
                Thread.interrupted();
            }
            assertEquals("bundleA001", updater.getCurrentBundle().getId());
            assertEquals(BundleStatus.PENDING, updater.getCurrentBundle().getStatus());
            assertFalse(plugin.hasNotifiedEvent("updateFailed"));
            if (rejectRecovery) verify(webView, never()).loadUrl(anyString());
            else verify(webView).loadUrl("https://local-app-domain.com");
            if (reportReady) {
                final PluginCall ready = mock(PluginCall.class);
                when(ready.getData()).thenReturn(new JSObject().put("loadGeneration", getPrivateField(plugin, "readyGeneration")));
                plugin.notifyAppReady(ready);
            }
            // Exercise the scheduled watchdog without a wall-clock deadline; reset dispatch is unrelated.
            plugin.useRealReload = false;
            for (Runnable watchdog : new ArrayList<>(plugin.readinessWatchdogs)) {
                watchdog.run();
            }
            assertEquals(!reportReady, plugin.hasNotifiedEvent("updateFailed"));
            assertEquals(reportReady ? "bundleA001" : BundleInfo.ID_BUILTIN, updater.getCurrentBundle().getId());
            assertEquals(reportReady ? BundleStatus.SUCCESS : BundleStatus.ERROR, updater.getBundleInfo("bundleA001").getStatus());
        }
    }

    private void assertFailedAutomaticDispatchRestoresState(final boolean queued, final String failure) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            updater.setSuccess(updater.getCurrentBundle(), false);
            final CapgoUpdater.ResetState previous = updater.captureResetState();
            final BundleInfo incoming = updater.getBundleInfo("bundleB002");
            doReturn(incoming).when(updater).getBundleInfoByName(incoming.getVersionName());
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            plugin.useRealReload = true;
            setPrivateField(plugin, "readyGeneration", 7);
            setPrivateField(plugin, "readyGuardArmed", true);
            final boolean watchdog = "watchdog".equals(failure);
            if (watchdog) {
                plugin.useRealReload = false;
                plugin.reloadResult = false;
                plugin.beforeReload = () -> {
                    updater.setError(incoming);
                    updater.prepareBuiltinTransition();
                    assertTrue(updater.setNextBundle(null));
                    CapacitorUpdaterPlugin.reloadFailedDueToAppReadyTimeout.set(true);
                };
            }
            final Bridge bridge = mock(Bridge.class);
            final WebView webView = mock(WebView.class);
            when(bridge.getWebView()).thenReturn(webView);
            final List<Runnable> rejectedDispatches = new ArrayList<>();
            when(webView.post(any())).thenAnswer((inv) -> {
                rejectedDispatches.add(inv.getArgument(0));
                if (updater.getCurrentBundle().getId().equals(incoming.getId())) {
                    final PluginCall staleReady = mock(PluginCall.class);
                    when(staleReady.getData()).thenReturn(new JSObject().put("loadGeneration", 7));
                    plugin.notifyAppReady(staleReady);
                    assertEquals(
                        "An unloaded incoming bundle cannot be certified by the old page",
                        BundleStatus.PENDING,
                        updater.getCurrentBundle().getStatus()
                    );
                }
                assertTrue(updater.setNextBundle(BundleInfo.ID_BUILTIN));
                if ("interrupted".equals(failure)) {
                    Thread.currentThread().interrupt();
                    return true;
                }
                return false;
            });
            configureReadinessBridge(plugin, bridge);
            try {
                if (queued) {
                    assertTrue(updater.setNextBundle(incoming.getId()));
                    setPrivateField(plugin, "appInBackground", true);
                    plugin.installNextIfInBackground();
                    plugin.workers.remove(0).run();
                } else {
                    invokeBackgroundDownload(plugin);
                    plugin.workers.remove(0).run();
                    response
                        .get()
                        .callback(new HashMap<>(Map.of("version", incoming.getVersionName(), "url", "https://example.com/cached.zip")));
                }
                assertEquals(watchdog ? BundleInfo.ID_BUILTIN : "bundleA001", updater.getCurrentBundle().getId());
                assertEquals(watchdog ? "public" : previous.currentBundlePath, updater.getCurrentBundlePath());
                assertEquals(watchdog ? BundleInfo.ID_BUILTIN : previous.fallbackBundleId, updater.getFallbackBundle().getId());
                if (watchdog) {
                    assertEquals(BundleStatus.ERROR, updater.getBundleInfo(incoming.getId()).getStatus());
                }
                if (watchdog) {
                    assertNull(updater.getNextBundle());
                } else {
                    assertEquals(BundleInfo.ID_BUILTIN, updater.getNextBundle().getId());
                    assertEquals(
                        "Restoring native state must also restore the undisplaced page's token",
                        7,
                        getPrivateField(plugin, "readyGeneration")
                    );
                    assertEquals(true, getPrivateField(plugin, "readyGuardArmed"));
                }
                assertFalse(plugin.hasNotifiedEvent("set"));
                assertFalse(plugin.hasNotifiedEvent("appReloaded"));
                for (final Runnable dispatch : rejectedDispatches) {
                    dispatch.run();
                }
                verify(webView, never()).loadUrl(anyString());
                assertEquals(
                    "A background failure must still service a different queued bundle",
                    queued && !watchdog,
                    getPrivateField(plugin, "automaticInstallInProgress")
                );
                if (queued && !watchdog) {
                    assertEquals(1, plugin.workers.size());
                }
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    public void testCachedDirectInstallClearsItsOwnQueueEntryAfterReload() throws Exception {
        assertCachedDirectInstallQueue("self");
    }

    @Test
    public void testCachedDirectInstallPreservesNewerQueueAfterReload() throws Exception {
        assertCachedDirectInstallQueue("newer");
    }

    @Test
    public void testFailedCachedDirectReloadPreservesNewerQueue() throws Exception {
        assertCachedDirectInstallQueue("failed-newer");
    }

    private void assertCachedDirectInstallQueue(final String duringReload) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final BundleInfo cached = updater.getBundleInfo("bundleA001");
            doReturn(cached).when(updater).getBundleInfoByName(cached.getVersionName());
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            assertTrue(updater.setNextBundle("bundleB002"));
            plugin.reloadResult = !duringReload.startsWith("failed");
            plugin.beforeReload = () -> {
                assertNull("Cached admission must supersede the older queue before reload", updater.getNextBundle());
                if ("self".equals(duringReload)) {
                    assertTrue(updater.setNextBundle(cached.getId()));
                } else if (duringReload.endsWith("newer")) {
                    assertTrue(updater.setNextBundle("bundleB002"));
                }
            };
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            response.get().callback(new HashMap<>(Map.of("version", cached.getVersionName(), "url", "https://example.com/cached.zip")));
            assertEquals(1, plugin.reloadCalls);
            assertEquals(duringReload.startsWith("failed") ? BundleInfo.ID_BUILTIN : cached.getId(), updater.getCurrentBundle().getId());
            plugin.beforeReload = null;
            plugin.reloadResult = true;
            if (duringReload.endsWith("newer")) {
                assertEquals("bundleB002", updater.getNextBundle().getId());
                plugin.appMovedToBackground();
                assertEquals(1, plugin.workers.size());
                plugin.workers.remove(0).run();
                assertEquals("bundleB002", updater.getCurrentBundle().getId());
                assertEquals(2, plugin.reloadCalls);
            } else {
                assertNull(updater.getNextBundle());
                plugin.appMovedToBackground();
                assertTrue("An older queue must not replace the newly installed cached bundle", plugin.workers.isEmpty());
                assertEquals(cached.getId(), updater.getCurrentBundle().getId());
                assertEquals(1, plugin.reloadCalls);
            }
            assertNull(updater.getNextBundle());
        }
    }

    @Test
    public void testDirectBuiltinResponseHonorsDelayInForeground() throws Exception {
        assertDirectBuiltinDelay(false);
    }

    @Test
    public void testDirectBuiltinResponseHonorsDelayInBackground() throws Exception {
        assertDirectBuiltinDelay(true);
    }

    private void assertDirectBuiltinDelay(final boolean inBackground) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final ArrayList<DelayCondition> conditions = new ArrayList<>(List.of(new DelayCondition(DelayUntilNext.kill, "")));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, conditions);
            plugin.setAutoUpdateModeForTesting("always");
            setPrivateField(plugin, "appInBackground", inBackground);
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            response.get().callback(new HashMap<>(Map.of("version", "builtin")));
            assertEquals("The builtin response must not bypass an active delay", 0, plugin.reloadCalls);
            assertEquals("bundleA001", updater.getCurrentBundle().getId());
            assertNotNull(updater.getNextBundle());
            assertTrue(updater.getNextBundle().isBuiltin());
            plugin.appMovedToBackground();
            assertTrue("Background installation must still respect the delay", plugin.workers.isEmpty());
            conditions.clear();
            plugin.installNextIfInBackground();
            assertEquals(1, plugin.workers.size());
            plugin.workers.remove(0).run();
            assertTrue(updater.getCurrentBundle().isBuiltin());
            assertNull(updater.getNextBundle());
            assertEquals(1, plugin.reloadCalls);
        }
    }

    @Test
    public void testDirectBuiltinFinalizationPreservesNewerWorkManagerDownload() throws Exception {
        assertBuiltinFinalizationPreservesNewerDownload(false);
    }

    @Test
    public void testQueuedBuiltinResetStatRequiresSuccessfulReload() throws Exception {
        for (final boolean success : new boolean[] { false, true }) {
            try (
                MockedStatic<Looper> loopers = mockStatic(Looper.class);
                MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
            ) {
                loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
                final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
                assertTrue(updater.set("bundleA001"));
                final String previousVersion = updater.getCurrentBundle().getVersionName();
                final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
                plugin.reloadResult = success;
                plugin.beforeReload = () -> verify(updater, never()).sendStats(eq("reset"), anyString(), anyString());
                assertTrue(updater.setNextBundle(BundleInfo.ID_BUILTIN));
                setPrivateField(plugin, "appInBackground", true);
                plugin.installNextIfInBackground();
                plugin.workers.remove(0).run();
                assertEquals(1, plugin.reloadCalls);
                verify(updater, times(success ? 1 : 0)).sendStats("reset", "builtin", previousVersion);
                assertEquals(success, plugin.hasNotifiedEvent("set"));
                if (success) assertNull(updater.getNextBundle());
                else {
                    assertEquals("bundleA001", updater.getCurrentBundle().getId());
                    assertTrue(updater.getNextBundle().isBuiltin());
                }
            }
        }
    }

    @Test
    public void testPreviewSetRejectsFailedReload() throws Exception {
        assertPreviewSetReloadResult(false);
    }

    @Test
    public void testPreviewSetResolvesSuccessfulReload() throws Exception {
        assertPreviewSetReloadResult(true);
    }

    private void assertPreviewSetReloadResult(final boolean success) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            loopers.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            final TestableCapacitorUpdaterPlugin plugin = success
                ? new ReloadBypassCapacitorUpdaterPlugin()
                : new ReloadFailureCapacitorUpdaterPlugin();
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.previewSessionEnabled = true;
            setPrivateField(plugin, "prefs", updater.prefs);
            setPrivateField(plugin, "editor", updater.editor);
            final PluginCall call = mock(PluginCall.class);
            when(call.getString("id")).thenReturn("bundleB002");
            plugin.set(call);
            verify(call, times(success ? 1 : 0)).resolve();
            verify(call, times(success ? 0 : 1)).reject("Reload failed after setting bundle bundleB002");
            assertEquals(success, plugin.hasNotifiedEvent("set"));
        }
    }

    @Test
    public void testQueuedBuiltinFinalizationPreservesNewerWorkManagerDownload() throws Exception {
        assertBuiltinFinalizationPreservesNewerDownload(true);
    }

    @SuppressWarnings("unchecked")
    private void assertBuiltinFinalizationPreservesNewerDownload(final boolean queued) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class, (handler, unused) -> {
                doAnswer((inv) -> {
                    inv.<Runnable>getArgument(0).run();
                    return true;
                })
                    .when(handler)
                    .post(any(Runnable.class));
            });
            MockedStatic<CapConfig> configs = mockStatic(CapConfig.class);
            MockedStatic<androidx.work.WorkManager> workManagers = mockStatic(androidx.work.WorkManager.class);
            MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class, MockDownloadSubmission::answer)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            configs.when(() -> CapConfig.loadDefault(any())).thenReturn(mock(CapConfig.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final android.content.Context context = mock(android.content.Context.class);
            when(context.getApplicationContext()).thenReturn(context);
            final android.content.res.AssetManager assets = mock(android.content.res.AssetManager.class);
            when(context.getAssets()).thenReturn(assets);
            when(assets.open(anyString())).thenAnswer((inv) -> new java.io.ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)));
            doReturn(context).when(updater).context();
            doReturn(null).when(updater).getBundleInfoByName(anyString());
            doNothing().when(updater).runPreDownloadSecurityGates(anyString(), anyString(), any());
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting(queued ? "background" : "always");
            final java.util.concurrent.ExecutorService io = mock(java.util.concurrent.ExecutorService.class);
            doAnswer((inv) -> {
                inv.<Runnable>getArgument(0).run();
                return null;
            })
                .when(io)
                .execute(any(Runnable.class));
            setPrivateField(updater, "io", io);
            doAnswer((inv) -> {
                plugin.acceptBackgroundUpdate(inv.getArgument(0));
                return null;
            })
                .when(updater)
                .backgroundDownloadStarted(any());
            doAnswer((inv) -> {
                plugin.scheduleDirectUpdateFinish(inv.getArgument(0), inv.getArgument(1));
                return null;
            })
                .when(updater)
                .directUpdateFinish(any(BundleInfo.class), any(CapgoUpdater.BackgroundDownloadContext.class));
            doAnswer((inv) -> {
                plugin.emitLaunchDownloadReady(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
                return null;
            })
                .when(updater)
                .backgroundDownloadSettled(any(), anyString(), any(CapgoUpdater.BackgroundDownloadContext.class));
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final androidx.work.WorkManager manager = mock(androidx.work.WorkManager.class);
            workManagers.when(() -> androidx.work.WorkManager.getInstance(context)).thenReturn(manager);
            final androidx.lifecycle.LiveData<List<androidx.work.WorkInfo>> liveData = mock(androidx.lifecycle.LiveData.class);
            final AtomicReference<String> id = new AtomicReference<>();
            final AtomicReference<androidx.lifecycle.Observer<List<androidx.work.WorkInfo>>> observer = new AtomicReference<>();
            when(manager.getWorkInfosForUniqueWorkLiveData(anyString())).thenAnswer((inv) -> {
                id.set(inv.<String>getArgument(0).split("_", 3)[1]);
                return liveData;
            });
            doAnswer((inv) -> {
                observer.set(inv.getArgument(0));
                return null;
            })
                .when(liveData)
                .observeForever(any());
            final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
            downloads
                .when(() -> DownloadWorkerManager.cancelAllDownloads(context))
                .thenAnswer((inv) -> {
                    cancelled.set(true);
                    if (observer.get() != null) {
                        final androidx.work.WorkInfo work = mock(androidx.work.WorkInfo.class);
                        when(work.getState()).thenReturn(androidx.work.WorkInfo.State.CANCELLED);
                        when(work.getProgress()).thenReturn(androidx.work.Data.EMPTY);
                        observer.get().onChanged(List.of(work));
                    }
                    return null;
                });
            final Runnable startNewerDownload = () -> {
                try {
                    plugin.setAutoUpdateModeForTesting("background");
                    invokeBackgroundDownload(plugin);
                    plugin.workers.remove(0).run();
                    final Map<String, Object> fresh = new HashMap<>();
                    fresh.put("version", "newer-download");
                    fresh.put("url", "https://example.com/newer.zip");
                    fresh.put("manifest", new JSONArray());
                    response.get().callback(fresh);
                    plugin.workers.remove(0).run();
                    assertNotNull(observer.get());
                } catch (Exception error) {
                    throw new IllegalStateException(error);
                }
            };
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            if (!queued) {
                plugin.beforeReload = () -> {
                    plugin.beforeReload = null;
                    startNewerDownload.run();
                };
            }
            response.get().callback(new HashMap<>(Map.of("version", "builtin")));
            if (queued) {
                plugin.appMovedToBackground();
                final Runnable installBuiltin = plugin.workers.remove(0);
                startNewerDownload.run();
                installBuiltin.run();
            }
            assertEquals(1, plugin.reloadCalls);
            assertTrue(updater.getCurrentBundle().isBuiltin());
            assertFalse("Automatic builtin finalization must not cancel the newer download", cancelled.get());
            final long readyBefore = ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames
                .stream()
                .filter("appReady"::equals)
                .count();
            assertEquals(queued ? 1 : 0, readyBefore);
            final Path staging = updater.documentsDir.toPath().resolve("newer-staging");
            Files.createDirectories(staging);
            staging.toFile().deleteOnExit();
            Files.write(staging.resolve("index.html"), "newer update".getBytes(StandardCharsets.UTF_8)).toFile().deleteOnExit();
            final androidx.work.WorkInfo completed = mock(androidx.work.WorkInfo.class);
            when(completed.getState()).thenReturn(androidx.work.WorkInfo.State.SUCCEEDED);
            when(completed.getProgress()).thenReturn(androidx.work.Data.EMPTY);
            when(completed.getOutputData()).thenReturn(
                new androidx.work.Data.Builder()
                    .putString(DownloadService.VERSION, "newer-download")
                    .putString(DownloadService.FILEDEST, "newer-staging")
                    .putBoolean(DownloadService.IS_MANIFEST, true)
                    .putString(DownloadService.SESSIONKEY, "")
                    .putString(DownloadService.CHECKSUM, "")
                    .build()
            );
            observer.get().onChanged(List.of(completed));
            while (!plugin.workers.isEmpty()) {
                plugin.workers.remove(0).run();
            }
            assertEquals(
                readyBefore + 1,
                ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("appReady"::equals).count()
            );
            if (!queued) {
                assertEquals(id.get(), updater.getNextBundle().getId());
                plugin.appMovedToBackground();
                plugin.workers.remove(0).run();
            }
            assertEquals(id.get(), updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
            assertEquals(2, plugin.reloadCalls);
            updater.reset(false);
            assertTrue("Explicit reset must retain its cancellation behavior", cancelled.get());
        }
    }

    @Test
    public void testSupersededBuiltinResponseCannotQueueAfterOwnershipCheck() throws Exception {
        assertResponseCompletionOwnership("builtin", false, false);
    }

    @Test
    public void testSupersededCachedResponseCannotQueueAfterOwnershipCheck() throws Exception {
        assertResponseCompletionOwnership("cached", false, false);
    }

    @Test
    public void testSupersededBuiltinResponseCannotInstallAfterOwnershipCheck() throws Exception {
        assertResponseCompletionOwnership("builtin", true, false);
    }

    @Test
    public void testSupersededCachedResponseCannotInstallAfterOwnershipCheck() throws Exception {
        assertResponseCompletionOwnership("cached", true, false);
    }

    @Test
    public void testSupersededErrorResponseCannotCompleteNewerCheck() throws Exception {
        assertResponseCompletionOwnership("error", false, false);
    }

    @Test
    public void testSupersededCurrentVersionResponseCannotCompleteNewerCheck() throws Exception {
        assertResponseCompletionOwnership("current", false, false);
    }

    @Test
    public void testResponseReadyCallbackCannotClearNewerCheck() throws Exception {
        assertResponseCompletionOwnership("current", false, true);
    }

    @Test
    public void testSupersededFreshResponseCannotChangeNewerDownloadPlan() throws Exception {
        assertResponseCompletionOwnership("fresh", false, false);
    }

    private void assertResponseCompletionOwnership(
        final String kind,
        final boolean direct,
        final boolean replaceDuringReady
    ) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final BundleInfo staleBundle = updater.getBundleInfo("bundleA001");
            final BundleInfo original = updater.getCurrentBundle();
            doReturn("fresh".equals(kind) ? null : staleBundle)
                .when(updater)
                .getBundleInfoByName(anyString());
            doNothing().when(updater).runPreDownloadSecurityGates(anyString(), anyString(), any());
            final List<Callback> responses = new ArrayList<>();
            doAnswer((inv) -> {
                responses.add(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting(direct ? "always" : "background");
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 10_000);
            plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
            final Object timeout = getPrivateField(plugin, "splashscreenTimeoutRunnable");
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            final AtomicReference<Object> newerTask = new AtomicReference<>();
            final AtomicReference<Object> newerContext = new AtomicReference<>();
            final Runnable replace = () -> {
                try {
                    invokeSupersedingBackgroundDownload(plugin);
                    plugin.workers.remove(0).run();
                    newerTask.set(getPrivateField(plugin, "backgroundDownloadTask"));
                    newerContext.set(getPrivateField(plugin, "backgroundDownloadContext"));
                    setPrivateField(plugin, "downloadStartTimeMs", 123L);
                    updater.directUpdate = true;
                    assertTrue(updater.setNextBundle("bundleB002"));
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            };
            final java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
            doAnswer((inv) -> {
                // The second read is after the cleanup ownership check; error responses use the first read.
                if (!replaceDuringReady && reads.incrementAndGet() == ("error".equals(kind) ? 1 : 2)) {
                    replace.run();
                }
                return inv.callRealMethod();
            })
                .when(updater)
                .getCurrentBundle();
            if (replaceDuringReady) {
                plugin.onReady = replace;
            }
            final Map<String, Object> response = new HashMap<>();
            response.put(
                "version",
                "builtin".equals(kind) ? "builtin" : "current".equals(kind) ? original.getVersionName() : staleBundle.getVersionName()
            );
            response.put("url", "https://example.com/update.zip");
            response.put("checksum", "checksum");
            if ("error".equals(kind)) {
                response.put("error", "network_error");
                response.put("kind", "failed");
            }
            responses.get(0).callback(response);

            assertEquals(2, responses.size());
            assertEquals("bundleB002", updater.getNextBundle().getId());
            assertSame(newerTask.get(), getPrivateField(plugin, "backgroundDownloadTask"));
            assertSame(newerContext.get(), getPrivateField(plugin, "backgroundDownloadContext"));
            assertEquals(123L, getPrivateField(plugin, "downloadStartTimeMs"));
            assertTrue(updater.directUpdate);
            assertSame(timeout, getPrivateField(plugin, "splashscreenTimeoutRunnable"));
            assertEquals(replaceDuringReady, plugin.hasNotifiedEvent("appReady"));
            assertFalse(plugin.hasNotifiedEvent("updateAvailable"));
            assertFalse(plugin.hasNotifiedEvent("downloadFailed"));
            assertEquals(original.getId(), updater.getCurrentBundle().getId());
            assertEquals(0, plugin.reloadCalls);
            assertTrue(plugin.workers.isEmpty());
        }
    }

    @Test
    public void testResponseQueueCommitBlocksOwnershipReplacement() throws Exception {
        assertResponseCommitBlocksReplacement("queue", true);
    }

    @Test
    public void testCachedResponseStagingBlocksOwnershipReplacement() throws Exception {
        assertResponseCommitBlocksReplacement("cached", true);
    }

    @Test
    public void testBuiltinResponseStagingBlocksOwnershipReplacement() throws Exception {
        assertResponseCommitBlocksReplacement("builtin", true);
    }

    @Test
    public void testFailedBuiltinResponseReloadPreservesNewerQueue() throws Exception {
        assertResponseCommitBlocksReplacement("builtin", false);
    }

    private void assertResponseCommitBlocksReplacement(final String kind, final boolean reloadResult) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final BundleInfo latest = updater.getBundleInfo("bundleA001");
            doReturn(latest).when(updater).getBundleInfoByName(anyString());
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("queue".equals(kind) ? "background" : "always");
            plugin.reloadResult = reloadResult;
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            final CountDownLatch committing = new CountDownLatch(1);
            final CountDownLatch finishCommit = new CountDownLatch(1);
            final org.mockito.stubbing.Answer<Object> pauseCommit = (inv) -> {
                committing.countDown();
                assertTrue(finishCommit.await(5, TimeUnit.SECONDS));
                return inv.callRealMethod();
            };
            if ("queue".equals(kind)) {
                doAnswer(pauseCommit).when(updater).setNextBundle(latest.getId());
            } else if ("builtin".equals(kind)) {
                doAnswer(pauseCommit).when(updater).prepareBuiltinTransition();
            } else {
                doAnswer(pauseCommit).when(updater).set(latest);
            }
            final CountDownLatch replacementStarted = new CountDownLatch(1);
            final CountDownLatch replacementFinished = new CountDownLatch(1);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicReference<Object> newerTask = new AtomicReference<>();
            final AtomicReference<Object> newerContext = new AtomicReference<>();
            plugin.beforeReload = () -> {
                try {
                    assertTrue("Replacement must be able to run while reload waits", replacementFinished.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            };
            final Map<String, Object> payload = new HashMap<>();
            payload.put("version", "builtin".equals(kind) ? "builtin" : latest.getVersionName());
            payload.put("url", "https://example.com/update.zip");
            payload.put("checksum", "checksum");
            final Thread completing = new Thread(() -> {
                try {
                    response.get().callback(payload);
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
            final Thread replacing = new Thread(() -> {
                replacementStarted.countDown();
                try {
                    invokeBackgroundDownload(plugin);
                    newerTask.set(getPrivateField(plugin, "backgroundDownloadTask"));
                    newerContext.set(getPrivateField(plugin, "backgroundDownloadContext"));
                    setPrivateField(plugin, "downloadStartTimeMs", 123L);
                    assertTrue(updater.setNextBundle("bundleB002"));
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                } finally {
                    replacementFinished.countDown();
                }
            });
            try {
                completing.start();
                assertTrue(committing.await(5, TimeUnit.SECONDS));
                replacing.start();
                assertTrue(replacementStarted.await(5, TimeUnit.SECONDS));
                assertBlockedOnMonitor(replacing, plugin, completing);
            } finally {
                finishCommit.countDown();
                completing.join(5000);
                replacing.join(5000);
            }
            assertFalse(completing.isAlive());
            assertFalse(replacing.isAlive());
            assertNull(failure.get());
            assertEquals("bundleB002", updater.getNextBundle().getId());
            assertSame(newerTask.get(), getPrivateField(plugin, "backgroundDownloadTask"));
            assertSame(newerContext.get(), getPrivateField(plugin, "backgroundDownloadContext"));
            assertEquals(123L, getPrivateField(plugin, "downloadStartTimeMs"));
            assertEquals("queue".equals(kind) ? 0 : 1, plugin.reloadCalls);
            assertEquals("cached".equals(kind) ? latest.getId() : BundleInfo.ID_BUILTIN, updater.getCurrentBundle().getId());
        }
    }

    private void assertBuiltinBackgroundInstallPreservesNewerBundle(final boolean duringReload) throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapgoUpdater updater = persistentQueuedInstallUpdater();
            assertTrue(updater.set("bundleA001"));
            assertTrue(updater.setNextBundle(BundleInfo.ID_BUILTIN));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            final Runnable queueNewer = () -> {
                assertTrue(updater.setNextBundle("bundleB002"));
                plugin.installNextIfInBackground();
                assertTrue("The builtin worker still owns admission", plugin.workers.isEmpty());
            };
            plugin.appMovedToBackground();
            final Runnable builtinWorker = plugin.workers.remove(0);
            if (duringReload) {
                plugin.beforeReload = queueNewer;
            } else {
                queueNewer.run();
            }
            builtinWorker.run();

            assertTrue(updater.getCurrentBundle().isBuiltin());
            assertTrue(updater.getFallbackBundle().isBuiltin());
            assertNotNull("Installing builtin must preserve the newer queued bundle", updater.getNextBundle());
            assertEquals("bundleB002", updater.getNextBundle().getId());
            assertEquals(1, plugin.reloadCalls);
            assertEquals(1, plugin.workers.size());
            plugin.beforeReload = null;
            plugin.workers.remove(0).run();
            assertEquals("bundleB002", updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
            assertEquals(2, plugin.reloadCalls);
            assertEquals(2, ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("set"::equals).count());
            assertTrue(plugin.workers.isEmpty());
        }
    }

    @Test
    public void testExplicitResetStillClearsQueuedBundle() throws Exception {
        final CapgoUpdater updater = persistentQueuedInstallUpdater();
        assertTrue(updater.set("bundleA001"));
        assertTrue(updater.setNextBundle("bundleB002"));
        updater.reset();
        assertTrue(updater.getCurrentBundle().isBuiltin());
        assertTrue(updater.getFallbackBundle().isBuiltin());
        assertNull(updater.getNextBundle());
    }

    /** Waits, up to timeoutMs, until thread is parked (WAITING or TIMED_WAITING) inside a method named method. */
    private static boolean awaitParkedIn(final Thread thread, final String method, final long timeoutMs) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            final Thread.State state = thread.getState();
            if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
                for (final StackTraceElement frame : thread.getStackTrace()) {
                    if (method.equals(frame.getMethodName())) {
                        return true;
                    }
                }
            }
            Thread.sleep(5);
        }
        return false;
    }

    private CapgoUpdater persistentQueuedInstallUpdater() throws Exception {
        final Path tempDir = createExistingBundleDirectory("capgo-builtin-queue", "bundleA001");
        final Path newerDir = tempDir.resolve("versions").resolve("bundleB002");
        Files.createDirectories(newerDir);
        newerDir.toFile().deleteOnExit();
        Files.createFile(newerDir.resolve("index.html")).toFile().deleteOnExit();
        final Map<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
        for (String id : new String[] { "bundleA001", "bundleB002" }) {
            store.put(id + "_info", new BundleInfo(id, id, BundleStatus.PENDING, new Date(), "checksum").toString());
        }
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class)) {
            @Override
            android.content.Context context() {
                return null;
            }
        };
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        updater.documentsDir = tempDir.toFile();
        updater.CAP_SERVER_PATH = "server-path";
        updater.prefs = prefs;
        updater.editor = editor;
        when(prefs.edit()).thenReturn(editor);
        updater.statsUrl = "";
        when(prefs.contains(anyString())).thenAnswer((inv) -> store.containsKey(inv.getArgument(0)));
        when(prefs.getString(anyString(), any())).thenAnswer((inv) -> store.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        when(editor.putString(anyString(), anyString())).thenAnswer((inv) -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return editor;
        });
        when(editor.remove(anyString())).thenAnswer((inv) -> {
            store.remove(inv.getArgument(0));
            return editor;
        });
        when(editor.commit()).thenReturn(true);
        return updater;
    }

    @Test
    public void testBackgroundInstallServicesNewerBundleAfterSetFailure() throws Exception {
        assertBackgroundInstallServicesNewerBundleAfterFailure("set");
    }

    @Test
    public void testBackgroundInstallServicesNewerBundleAfterReloadFailure() throws Exception {
        assertBackgroundInstallServicesNewerBundleAfterFailure("reload");
    }

    @Test
    public void testBackgroundInstallServicesNewerBundleAfterWorkerException() throws Exception {
        assertBackgroundInstallServicesNewerBundleAfterFailure("exception");
    }

    @Test
    public void testBackgroundInstallServicesNewerBundleAfterDispatchFailure() throws Exception {
        assertBackgroundInstallServicesNewerBundleAfterFailure("dispatch");
    }

    private void assertBackgroundInstallServicesNewerBundleAfterFailure(final String failure) throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.setNextBundle("first-id");
            updater.setResult = !"set".equals(failure);
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.reloadResult = !"reload".equals(failure);
            final Runnable queueNewer = () -> {
                updater.setNextBundle("newer-id");
                plugin.installNextIfInBackground();
                assertTrue("The first install still owns admission", plugin.workers.isEmpty());
            };
            if ("dispatch".equals(failure)) {
                plugin.beforeDispatch = () -> {
                    plugin.beforeDispatch = null;
                    queueNewer.run();
                    throw new IllegalStateException("Test dispatch failure after queueing a newer bundle");
                };
            } else if (!"set".equals(failure)) {
                plugin.beforeReload = () -> {
                    queueNewer.run();
                    if ("exception".equals(failure)) {
                        throw new IllegalStateException("Test reload exception after queueing a newer bundle");
                    }
                };
            }
            plugin.appMovedToBackground();
            if (!"dispatch".equals(failure)) {
                final Runnable firstWorker = plugin.workers.remove(0);
                if ("set".equals(failure)) {
                    queueNewer.run();
                }
                firstWorker.run();
            }
            assertEquals("newer-id", updater.getNextBundle().getId());
            assertFalse(plugin.hasNotifiedEvent("set"));
            assertEquals("A newer bundle must be serviced without another lifecycle transition", 1, plugin.workers.size());
            updater.setResult = true;
            updater.simulatePendingActiveBundleOnSet = true;
            plugin.reloadResult = true;
            plugin.beforeReload = null;
            plugin.workers.remove(0).run();
            assertEquals("newer-id", updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
            assertEquals(1, ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("set"::equals).count());
            assertTrue(plugin.workers.isEmpty());
        }
    }

    @Test
    public void testBackgroundInstallReleasesAdmissionAfterSetFailure() throws Exception {
        assertBackgroundInstallReleasesAdmissionAfterFailure("set");
    }

    @Test
    public void testBackgroundInstallReleasesAdmissionAfterReloadFailure() throws Exception {
        assertBackgroundInstallReleasesAdmissionAfterFailure("reload");
    }

    @Test
    public void testBackgroundInstallReleasesAdmissionAfterWorkerException() throws Exception {
        assertBackgroundInstallReleasesAdmissionAfterFailure("exception");
    }

    @Test
    public void testBackgroundInstallReleasesAdmissionAfterDispatchFailure() throws Exception {
        assertBackgroundInstallReleasesAdmissionAfterFailure("dispatch");
    }

    private void assertBackgroundInstallReleasesAdmissionAfterFailure(final String failure) throws Exception {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            updater.setNextBundle("first-id");
            updater.setResult = !"set".equals(failure);
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.reloadResult = !"reload".equals(failure);
            plugin.failDispatch = "dispatch".equals(failure);
            if ("exception".equals(failure)) {
                plugin.beforeReload = () -> {
                    throw new IllegalStateException("Test reload failure");
                };
            }
            plugin.appMovedToBackground();
            if (!plugin.failDispatch) {
                plugin.workers.remove(0).run();
            }
            assertEquals("first-id", updater.getNextBundle().getId());
            assertFalse(plugin.hasNotifiedEvent("set"));
            assertTrue("A failed install must not start an automatic retry loop", plugin.workers.isEmpty());

            updater.setResult = true;
            updater.simulatePendingActiveBundleOnSet = true;
            plugin.reloadResult = true;
            plugin.failDispatch = false;
            plugin.beforeReload = null;
            plugin.installNextIfInBackground();
            assertEquals(1, plugin.workers.size());
            plugin.workers.remove(0).run();
            assertEquals("first-id", updater.getCurrentBundle().getId());
            assertNull(updater.getNextBundle());
            assertTrue(plugin.hasNotifiedEvent("set"));
            assertTrue(plugin.workers.isEmpty());
        }
    }

    private QueuedInstallPlugin queuedInstallPlugin(
        final CapgoUpdater updater,
        final ArrayList<DelayCondition> conditions
    ) throws Exception {
        final QueuedInstallPlugin plugin = new QueuedInstallPlugin();
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final DelayUpdateUtils delayUtils = mock(DelayUpdateUtils.class);
        when(prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]")).thenReturn("[]");
        when(delayUtils.parseDelayConditions("[]")).thenReturn(conditions);
        plugin.implementation = updater;
        plugin.setLoggerForTesting(mock(Logger.class));
        setPrivateField(plugin, "prefs", prefs);
        setPrivateField(plugin, "delayUpdateUtils", delayUtils);
        return plugin;
    }

    @Test
    public void testOnLaunchCompletionConsumesWindowWithoutClearingInFlightDirectUpdate() {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            plugin.implementation = new CapgoUpdater(null);
            plugin.implementation.directUpdate = true;
            plugin.configureDirectUpdateModeForTesting("onLaunch", false);
            plugin.setLoggerForTesting(mock(Logger.class));

            BundleInfo current = new BundleInfo("test-id", "1.0.0", BundleStatus.SUCCESS, new Date(), "abc123");

            assertTrue(plugin.shouldUseDirectUpdateForTesting());
            assertFalse(plugin.hasConsumedOnLaunchDirectUpdateForTesting());

            plugin.completeBackgroundTaskForTesting(current, true);

            assertTrue(plugin.hasConsumedOnLaunchDirectUpdateForTesting());
            assertFalse(plugin.shouldUseDirectUpdateForTesting());
            assertTrue(plugin.implementation.directUpdate);
        }
    }

    @Test
    public void testOnLaunchFreshDownloadConsumesWindowBeforeDownloadStarts() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            FreshDownloadCapgoUpdater updater = new FreshDownloadCapgoUpdater();

            plugin.implementation = updater;
            plugin.configureDirectUpdateModeForTesting("onLaunch", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            updater.consumedStateSupplier = plugin::hasConsumedOnLaunchDirectUpdateForTesting;
            updater.directUpdateStateSupplier = () -> Boolean.TRUE.equals(plugin.implementation.directUpdate);

            assertTrue(plugin.shouldUseDirectUpdateForTesting());
            assertFalse(plugin.hasConsumedOnLaunchDirectUpdateForTesting());

            invokeBackgroundDownload(plugin);

            assertTrue(updater.downloadBackgroundCalled);
            assertTrue(updater.consumedWhenDownloadStarted);
            assertTrue(updater.directUpdateWhenDownloadStarted);
            assertTrue(plugin.hasConsumedOnLaunchDirectUpdateForTesting());
            assertFalse(plugin.shouldUseDirectUpdateForTesting());
            assertTrue(plugin.implementation.directUpdate);
        }
    }

    @Test
    public void testOnlyDownloadModeDownloadsWithoutSchedulingOrDirectUpdate() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            final FreshDownloadCapgoUpdater updater = configureOnlyDownloadBackgroundDownload(plugin);

            plugin.implementation.directUpdate = true;
            updater.directUpdateStateSupplier = () -> Boolean.TRUE.equals(plugin.implementation.directUpdate);

            assertFalse(plugin.shouldUseDirectUpdateForTesting());

            invokeBackgroundDownload(plugin);

            assertTrue(updater.downloadBackgroundCalled);
            assertFalse(updater.downloadBackgroundSetNext);
            assertFalse(updater.setNextBundleCalled);
            assertNull(updater.lastSetNextBundleId);
            assertFalse(updater.directUpdateWhenDownloadStarted);
            assertFalse(plugin.implementation.directUpdate);
            assertTrue(plugin.hasNotifiedEvent("updateAvailable"));
        }
    }

    @Test
    public void testOnlyDownloadModeDoesNotScheduleExistingDownloadedBundle() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            final FreshDownloadCapgoUpdater updater = configureOnlyDownloadBackgroundDownload(plugin);
            updater.existingLatestBundle = new BundleInfo("downloaded-id", "2.0.0", BundleStatus.PENDING, new Date(), "checksum");

            invokeBackgroundDownload(plugin);

            assertFalse(updater.downloadBackgroundCalled);
            assertFalse(updater.setNextBundleCalled);
            assertNull(updater.lastSetNextBundleId);
            assertTrue(plugin.hasNotifiedEvent("updateAvailable"));
            assertFalse(plugin.hasNotifiedEvent("noNeedUpdate"));

            final JSObject completionPayload = plugin.getNotifiedEventPayload("appReady");
            final JSONObject completionBundle = completionPayload.getJSONObject("bundle");
            assertEquals(updater.currentBundle.getId(), completionBundle.getString("id"));
        }
    }

    @Test
    public void testOnlyDownloadModeBuiltinNotifiesUpdateAvailableWithoutScheduling() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            final BuiltinLatestCapgoUpdater updater = new BuiltinLatestCapgoUpdater();

            plugin.implementation = updater;
            plugin.setAutoUpdateModeForTesting("onlyDownload");
            plugin.setLoggerForTesting(mock(Logger.class));

            assertFalse(plugin.shouldUseDirectUpdateForTesting());

            invokeBackgroundDownload(plugin);

            assertFalse(updater.setNextBundleCalled);
            assertNull(updater.lastSetNextBundleId);
            assertTrue(plugin.hasNotifiedEvent("updateAvailable"));

            final JSObject updatePayload = plugin.getNotifiedEventPayload("updateAvailable");
            final JSONObject updateBundle = updatePayload.getJSONObject("bundle");
            assertEquals(BundleInfo.ID_BUILTIN, updateBundle.getString("id"));
            // The app applies onlyDownload updates itself, so the event waits for a listener that attaches later.
            assertTrue(plugin.hasRetainedEvent("updateAvailable"));
            assertFalse(plugin.hasNotifiedEvent("noNeedUpdate"));
        }
    }

    @Test
    public void testFreshDownloadUpdateAvailableIsRetainedOnlyInOnlyDownloadMode() {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final Map<String, Object> res = new HashMap<>();
            res.put("version", "1.2.3");

            // The app applies onlyDownload bundles itself, so a fresh download must reach a listener that attaches later.
            final TestableCapacitorUpdaterPlugin onlyDownload = new TestableCapacitorUpdaterPlugin();
            onlyDownload.setAutoUpdateModeForTesting("onlyDownload");
            onlyDownload.emitCoreEvent("updateAvailable", res);
            onlyDownload.emitCoreEvent("downloadComplete", res);
            assertTrue(onlyDownload.hasRetainedEvent("updateAvailable"));
            assertEquals("1.2.3", onlyDownload.getNotifiedEventPayload("updateAvailable").getString("version"));
            assertTrue(onlyDownload.hasNotifiedEvent("downloadComplete"));
            assertFalse(onlyDownload.hasRetainedEvent("downloadComplete"));

            for (final String mode : new String[] { "atBackground", "always", "off" }) {
                final TestableCapacitorUpdaterPlugin control = new TestableCapacitorUpdaterPlugin();
                control.setAutoUpdateModeForTesting(mode);
                control.emitCoreEvent("updateAvailable", res);
                assertTrue(mode + " still notifies", control.hasNotifiedEvent("updateAvailable"));
                assertFalse(mode + " queues the bundle itself", control.hasRetainedEvent("updateAvailable"));
            }
        }
    }

    @Test
    public void testOnlyDownloadModeBuiltinDoesNotNotifyWhenBuiltinIsCurrent() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            final BundleInfo current = new BundleInfo(
                BundleInfo.ID_BUILTIN,
                "builtin",
                BundleStatus.SUCCESS,
                BundleInfo.DOWNLOADED_BUILTIN,
                "builtin"
            );
            final BuiltinLatestCapgoUpdater updater = new BuiltinLatestCapgoUpdater(current);

            plugin.implementation = updater;
            plugin.setAutoUpdateModeForTesting("onlyDownload");
            plugin.setLoggerForTesting(mock(Logger.class));

            invokeBackgroundDownload(plugin);

            assertFalse(updater.setNextBundleCalled);
            assertNull(updater.lastSetNextBundleId);
            assertFalse(plugin.hasNotifiedEvent("updateAvailable"));
            assertTrue(plugin.hasNotifiedEvent("noNeedUpdate"));
        }
    }

    @Test
    public void testNoNewVersionAvailableDoesNotNotifyDownloadFailed() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            NoNewVersionCapgoUpdater updater = new NoNewVersionCapgoUpdater();

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            invokeBackgroundDownload(plugin);

            assertTrue(plugin.hasNotifiedEvent("noNeedUpdate"));
            // Retained like updateAvailable and appReady, so a listener attached after the check still sees it.
            assertTrue(plugin.hasRetainedEvent("noNeedUpdate"));
            assertTrue(plugin.hasNotifiedEvent("updateCheckResult"));
            JSObject payload = plugin.getNotifiedEventPayload("updateCheckResult");
            assertNotNull(payload);
            assertEquals("up_to_date", payload.getString("kind"));
            assertEquals(200, payload.getInt("statusCode"));
            assertEquals("1.0.0", payload.getString("version"));
            assertFalse(plugin.hasNotifiedEvent("downloadFailed"));
            assertFalse(updater.sendStatsCalled);
        }
    }

    @Test
    public void testGetLatestRejectsLegacyErrorWithoutBackendKind() {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            PluginCall call = mock(PluginCall.class);

            plugin.implementation = new NoNewVersionCapgoUpdater(false);
            plugin.setLoggerForTesting(mock(Logger.class));

            plugin.getLatest(call);

            verify(call, never()).resolve(any(JSObject.class));
            verify(call).reject("no_new_version_available");
        }
    }

    @Test
    public void testBlockedUpdateCheckDoesNotNotifyDownloadFailed() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            BlockedUpdateCapgoUpdater updater = new BlockedUpdateCapgoUpdater();

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            invokeBackgroundDownload(plugin);

            assertTrue(plugin.hasNotifiedEvent("noNeedUpdate"));
            assertTrue(plugin.hasNotifiedEvent("updateCheckResult"));
            JSObject payload = plugin.getNotifiedEventPayload("updateCheckResult");
            assertNotNull(payload);
            assertEquals("blocked", payload.getString("kind"));
            assertEquals(200, payload.getInt("statusCode"));
            assertEquals("1.0.0", payload.getString("version"));
            assertFalse(plugin.hasNotifiedEvent("downloadFailed"));
            assertFalse(updater.sendStatsCalled);
        }
    }

    @Test
    public void testBreakingNoUrlUpdateCheckNotifiesBreakingListeners() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            BreakingNoUrlCapgoUpdater updater = new BreakingNoUrlCapgoUpdater();

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            invokeBackgroundDownload(plugin);

            assertTrue(plugin.hasNotifiedEvent("breakingAvailable"));
            assertFalse(plugin.hasNotifiedEvent("majorAvailable"));
            assertEquals("1.0.17", plugin.getNotifiedEventPayload("breakingAvailable").getString("version"));
            assertTrue(plugin.hasNotifiedEvent("downloadFailed"));
            assertTrue(updater.downloadFailStatsCalled);
        }
    }

    @Test
    public void testGetLatestBreakingResponseNotifiesBreakingListeners() {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            PluginCall call = mock(PluginCall.class);

            plugin.implementation = new BreakingNoUrlCapgoUpdater();
            plugin.setLoggerForTesting(mock(Logger.class));

            plugin.getLatest(call);

            assertTrue(plugin.hasNotifiedEvent("breakingAvailable"));
            assertFalse(plugin.hasNotifiedEvent("majorAvailable"));
            assertEquals("1.0.17", plugin.getNotifiedEventPayload("breakingAvailable").getString("version"));
            verify(call).reject("store_update_required");
        }
    }

    @Test
    public void testFailedUpdateCheckNotifiesDownloadFailed() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            FailedUpdateCapgoUpdater updater = new FailedUpdateCapgoUpdater();

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            invokeBackgroundDownload(plugin);

            assertTrue(plugin.hasNotifiedEvent("updateCheckResult"));
            JSObject payload = plugin.getNotifiedEventPayload("updateCheckResult");
            assertNotNull(payload);
            assertEquals("failed", payload.getString("kind"));
            assertEquals(500, payload.getInt("statusCode"));
            assertEquals("1.0.0", payload.getString("version"));
            assertTrue(plugin.hasNotifiedEvent("downloadFailed"));
            // A failed check downloaded nothing: report update_check_error, not download_fail.
            assertFalse(updater.downloadFailStatsCalled);
            assertEquals(1, updater.updateCheckErrorStatsCount);
            assertEquals("1.0.0", updater.updateCheckErrorVersionName);
            assertEquals("response_error", updater.updateCheckErrorMetadata.get("error"));
            assertEquals("500", updater.updateCheckErrorMetadata.get("status_code"));
        }
    }

    @Test
    public void testEveryEventIsDeliveredOnlyAsUpdaterEvent() {
        try (
            MockedStatic<com.getcapacitor.Logger> ignored = mockStatic(com.getcapacitor.Logger.class);
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignoredHandler = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            PluginCall listener = mock(PluginCall.class);
            when(listener.getString("eventName")).thenReturn(CapacitorUpdaterPlugin.UPDATER_EVENT);
            plugin.addListener(listener);
            // Per-event listeners were removed in 9.0.0: nothing is emitted under the legacy name.
            PluginCall legacyListener = mock(PluginCall.class);
            when(legacyListener.getString("eventName")).thenReturn("download");
            plugin.addListener(legacyListener);

            JSObject data = new JSObject();
            data.put("percent", 10);
            plugin.notifyListeners("download", data, false);
            plugin.notifyListeners("appReloaded", new JSObject());

            ArgumentCaptor<JSObject> captor = ArgumentCaptor.forClass(JSObject.class);
            verify(listener, times(2)).resolve(captor.capture());
            assertEquals("download", captor.getAllValues().get(0).getString("type"));
            assertEquals(10, captor.getAllValues().get(0).getJSObject("data").getInteger("percent").intValue());
            assertEquals("appReloaded", captor.getAllValues().get(1).getString("type"));
            verify(legacyListener, never()).resolve(any(JSObject.class));
        }
    }

    @Test
    public void testRetainedEventsAreRetainedForUpdaterEvent() {
        try (
            MockedStatic<com.getcapacitor.Logger> ignored = mockStatic(com.getcapacitor.Logger.class);
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignoredHandler = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            JSObject data = new JSObject();
            data.put("status", "ok");
            plugin.notifyListeners("appReady", data, true);

            PluginCall listener = mock(PluginCall.class);
            when(listener.getString("eventName")).thenReturn(CapacitorUpdaterPlugin.UPDATER_EVENT);
            plugin.addListener(listener);

            ArgumentCaptor<JSObject> captor = ArgumentCaptor.forClass(JSObject.class);
            verify(listener, times(1)).resolve(captor.capture());
            assertEquals("appReady", captor.getValue().getString("type"));
            assertEquals("ok", captor.getValue().getJSObject("data").getString("status"));
        }
    }

    @Test
    public void testAppReloadedHeldAcrossThePageTransitionIsRetainedForTheIncomingListener() throws Exception {
        try (
            MockedStatic<com.getcapacitor.Logger> ignored = mockStatic(com.getcapacitor.Logger.class);
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignoredHandler = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            // Sent immediately, appReloaded keeps its own retention: a later listener does not get it.
            plugin.notifyListeners("appReloaded", new JSObject(), false);
            PluginCall early = mock(PluginCall.class);
            when(early.getString("eventName")).thenReturn(CapacitorUpdaterPlugin.UPDATER_EVENT);
            plugin.addListener(early);
            verify(early, never()).resolve(any(JSObject.class));
            // The production page-start path: the plugin's WebView listener, then its cleanup queued on
            // the plugin thread (modeled by this queue, run in order), where Bridge.reset drops the
            // outgoing page's listeners.
            final Bridge bridge = mock(Bridge.class);
            plugin.setBridge(bridge);
            final List<Runnable> pluginThread = new ArrayList<>();
            doAnswer((inv) -> {
                pluginThread.add(inv.getArgument(0));
                return null;
            })
                .when(bridge)
                .execute(any(Runnable.class));
            doAnswer((inv) -> {
                plugin.removeAllListeners(mock(PluginCall.class));
                return null;
            })
                .when(bridge)
                .reset();
            final java.lang.reflect.Method install = CapacitorUpdaterPlugin.class.getDeclaredMethod("installPageTransitionEventRelease");
            install.setAccessible(true);
            install.invoke(plugin);
            final ArgumentCaptor<com.getcapacitor.WebViewListener> pageListener = ArgumentCaptor.forClass(
                com.getcapacitor.WebViewListener.class
            );
            verify(bridge).addWebViewListener(pageListener.capture());
            // A reload's load is on its way: appReloaded is held until its page starts.
            @SuppressWarnings("unchecked")
            final PageTransitionEventGate<Object> gate = (PageTransitionEventGate<Object>) getPrivateField(plugin, "pageTransitionEvents");
            final long hold = gate.hold(10_000);
            assertTrue(gate.markDispatched(hold));
            gate.navigationStarted(hold);
            plugin.notifyListeners("appReloaded", new JSObject(), false);
            verify(early, never()).resolve(any(JSObject.class));
            // The outgoing page registered another listener just before its page was replaced: that call
            // is already queued on the plugin thread when the page starts.
            final PluginCall outgoingLate = mock(PluginCall.class);
            when(outgoingLate.getString("eventName")).thenReturn(CapacitorUpdaterPlugin.UPDATER_EVENT);
            pluginThread.add(() -> plugin.addListener(outgoingLate));
            pageListener.getValue().onPageStarted(mock(WebView.class));
            // The page start only queues its cleanup behind it: nothing is reset or released yet.
            assertEquals("the cleanup is queued on the plugin thread", 2, pluginThread.size());
            verify(bridge, never()).reset();
            assertTrue(gate.isHolding());
            pluginThread.remove(0).run();
            verify(outgoingLate, never()).resolve(any(JSObject.class));
            pluginThread.remove(0).run();
            verify(bridge).reset();
            assertFalse(gate.isHolding());
            // The outgoing listeners are gone; the incoming page's listener receives appReloaded once.
            verify(early, never()).resolve(any(JSObject.class));
            verify(outgoingLate, never()).resolve(any(JSObject.class));
            PluginCall incoming = mock(PluginCall.class);
            when(incoming.getString("eventName")).thenReturn(CapacitorUpdaterPlugin.UPDATER_EVENT);
            plugin.addListener(incoming);
            ArgumentCaptor<JSObject> captor = ArgumentCaptor.forClass(JSObject.class);
            verify(incoming, times(1)).resolve(captor.capture());
            assertEquals("appReloaded", captor.getValue().getString("type"));
            PluginCall later = mock(PluginCall.class);
            when(later.getString("eventName")).thenReturn(CapacitorUpdaterPlugin.UPDATER_EVENT);
            plugin.addListener(later);
            verify(later, never()).resolve(any(JSObject.class));

            // Another plugin's removeAllListeners throws inside Bridge.reset, after this plugin dropped the
            // outgoing page's listeners: the exception still propagates, but the cleanup the page start
            // counted runs, so the held event is delivered.
            doAnswer((inv) -> {
                plugin.removeAllListeners(mock(PluginCall.class));
                throw new IllegalStateException("removeAllListeners failed");
            })
                .when(bridge)
                .reset();
            final long next = gate.hold(10_000);
            assertTrue(gate.markDispatched(next));
            gate.navigationStarted(next);
            plugin.notifyListeners("appReloaded", new JSObject(), false);
            pageListener.getValue().onPageStarted(mock(WebView.class));
            assertEquals(1, pluginThread.size());
            assertTrue("held until the queued cleanup runs", gate.isHolding());
            verify(later, never()).resolve(any(JSObject.class));
            assertThrows(IllegalStateException.class, pluginThread.remove(0)::run);
            assertFalse("the cleanup ran", gate.isHolding());
            // The outgoing listener was dropped before the failure: it never gets the held event.
            verify(later, never()).resolve(any(JSObject.class));
            // The held appReloaded itself went out (no new event is offered): the incoming page's
            // listener receives it exactly once.
            final PluginCall incomingAfterFailedReset = mock(PluginCall.class);
            when(incomingAfterFailedReset.getString("eventName")).thenReturn(CapacitorUpdaterPlugin.UPDATER_EVENT);
            plugin.addListener(incomingAfterFailedReset);
            final ArgumentCaptor<JSObject> afterFailedReset = ArgumentCaptor.forClass(JSObject.class);
            verify(incomingAfterFailedReset, times(1)).resolve(afterFailedReset.capture());
            assertEquals("appReloaded", afterFailedReset.getValue().getString("type"));
        }
    }

    @Test
    public void testRetainedEventReplayIsDeliveredOnce() {
        try (
            MockedStatic<com.getcapacitor.Logger> ignored = mockStatic(com.getcapacitor.Logger.class);
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignoredHandler = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            CapacitorUpdaterPlugin plugin = new CapacitorUpdaterPlugin();
            plugin.notifyListeners("set", new JSObject(), true);
            plugin.notifyListeners("appReady", new JSObject(), true);

            PluginCall setListener = mock(PluginCall.class);
            when(setListener.getString("eventName")).thenReturn("set");
            plugin.addListener(setListener);

            PluginCall updaterListener = mock(PluginCall.class);
            when(updaterListener.getString("eventName")).thenReturn(CapacitorUpdaterPlugin.UPDATER_EVENT);
            plugin.addListener(updaterListener);

            PluginCall lateUpdaterListener = mock(PluginCall.class);
            when(lateUpdaterListener.getString("eventName")).thenReturn(CapacitorUpdaterPlugin.UPDATER_EVENT);
            plugin.addListener(lateUpdaterListener);

            ArgumentCaptor<JSObject> captor = ArgumentCaptor.forClass(JSObject.class);
            verify(updaterListener, times(2)).resolve(captor.capture());
            assertEquals("set", captor.getAllValues().get(0).getString("type"));
            assertEquals("appReady", captor.getAllValues().get(1).getString("type"));
            // Replay consumed the retained events: neither a later listener nor a legacy name gets them again.
            verify(lateUpdaterListener, never()).resolve(any(JSObject.class));
            verify(setListener, never()).resolve(any(JSObject.class));
        }
    }

    @Test
    public void testUpdateCheckErrorMetadataDefaults() {
        Map<String, String> metadata = CapacitorUpdaterPlugin.updateCheckErrorMetadata("", 0);
        assertEquals("unknown", metadata.get("error"));
        assertFalse(metadata.containsKey("status_code"));
    }

    @Test
    public void testInFlightDirectUpdateIsNotClearedByFollowUpForegroundCheck() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            FreshDownloadCapgoUpdater updater = new FreshDownloadCapgoUpdater();
            updater.existingLatestBundle = new BundleInfo("download-id", "2.0.0", BundleStatus.DOWNLOADING, new Date(), "next-checksum");

            plugin.implementation = updater;
            plugin.implementation.directUpdate = true;
            plugin.configureDirectUpdateModeForTesting("onLaunch", true);
            plugin.versionDownloadInProgress = true;
            plugin.setLoggerForTesting(mock(Logger.class));
            updater.directUpdateStateSupplier = () -> Boolean.TRUE.equals(plugin.implementation.directUpdate);

            invokeBackgroundDownload(plugin);

            assertTrue(updater.downloadBackgroundCalled);
            assertTrue(updater.directUpdateWhenDownloadStarted);
            assertTrue(plugin.implementation.directUpdate);
            assertFalse(plugin.shouldUseDirectUpdateForTesting());
        }
    }

    @Test
    public void testStaleDirectUpdateFlagIsClearedBeforeRetryingStaleDownloadingBundle() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            ImmediateThreadCapacitorUpdaterPlugin plugin = new ImmediateThreadCapacitorUpdaterPlugin();
            FreshDownloadCapgoUpdater updater = new FreshDownloadCapgoUpdater();

            plugin.implementation = updater;
            plugin.implementation.directUpdate = true;
            plugin.configureDirectUpdateModeForTesting("onLaunch", true);
            updater.existingLatestBundle = new BundleInfo("stale-download-id", "2.0.0", BundleStatus.DOWNLOADING, new Date(), "checksum");
            plugin.setLoggerForTesting(mock(Logger.class));
            updater.directUpdateStateSupplier = () -> Boolean.TRUE.equals(plugin.implementation.directUpdate);

            assertFalse(plugin.shouldUseDirectUpdateForTesting());

            invokeBackgroundDownload(plugin);

            assertTrue(updater.downloadBackgroundCalled);
            assertFalse(updater.directUpdateWhenDownloadStarted);
            assertFalse(plugin.implementation.directUpdate);
            assertFalse(plugin.shouldUseDirectUpdateForTesting());
        }
    }

    @Test
    public void testHideSplashscreenInvokesSplashPluginWithoutMessageHandler() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final PluginHandle splashScreenPlugin = mock(PluginHandle.class);

            when(bridge.getPlugin("SplashScreen")).thenReturn(splashScreenPlugin);

            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            invokePrivateVoidMethod(plugin, "hideSplashscreenInternal");

            final ArgumentCaptor<PluginCall> callCaptor = ArgumentCaptor.forClass(PluginCall.class);
            verify(splashScreenPlugin).invoke(eq("hide"), callCaptor.capture());
            callCaptor.getValue().resolve();
            assertEquals(PluginCall.CALLBACK_ID_DANGLING, callCaptor.getValue().getCallbackId());
            assertEquals("hide", callCaptor.getValue().getMethodName());
        }
    }

    @Test
    public void testLaunchSplashSchedulesAutoSplashscreenTimeoutOnForeground() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> handlerConstruction = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            plugin.implementation = new CapgoUpdater(null);
            plugin.configureDirectUpdateModeForTesting("onLaunch", false);
            plugin.setAutoUpdateModeForTesting("onLaunch");
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 10_000);

            plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();

            assertTrue(plugin.hasSplashscreenTimeoutScheduledForTesting());
            assertEquals(1, handlerConstruction.constructed().size());
            verify(handlerConstruction.constructed().get(0)).postDelayed(any(Runnable.class), eq(10_000L));
        }
    }

    @Test
    public void testRepeatedForegroundPreservesOriginalSplashDeadline() throws Exception {
        assertRepeatedForegroundPreservesSplashDeadline(false);
    }

    @Test
    public void testRepeatedForegroundPreservesAdmittedInstallDeadline() throws Exception {
        assertRepeatedForegroundPreservesSplashDeadline(true);
    }

    private void assertRepeatedForegroundPreservesSplashDeadline(final boolean installStarted) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class);
            MockedStatic<CapConfig> configMock = mockStatic(CapConfig.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            configMock.when(() -> CapConfig.loadDefault(any())).thenReturn(mock(CapConfig.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(persistentQueuedInstallUpdater(), new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            setPrivateField(plugin, "updateUrl", "https://example.com/updates");
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 10_000);
            plugin.appMovedToForeground();
            final Runnable original = (Runnable) getPrivateField(plugin, "splashscreenTimeoutRunnable");
            assertNotNull(original);
            if (installStarted) {
                final Method admit = CapacitorUpdaterPlugin.class.getDeclaredMethod("beginDirectUpdateInstallBeforeTimeout", long.class);
                admit.setAccessible(true);
                assertEquals(true, admit.invoke(plugin, getPrivateField(plugin, "splashscreenTimeoutGeneration")));
            }
            plugin.appMovedToForeground();
            original.run();

            assertEquals("The original deadline must still expire", true, getPrivateField(plugin, "autoSplashscreenTimedOut"));
            assertFalse(plugin.hasSplashscreenTimeoutScheduledForTesting());
            assertEquals(installStarted, plugin.implementation.directUpdate);
            verify(handlers.constructed().get(0)).postDelayed(original, 10_000L);
            verify(handlers.constructed().get(0), times(1)).postDelayed(any(Runnable.class), eq(10_000L));

            // An explicit splash show starts a new cycle, unlike another foreground callback.
            invokePrivateVoidMethod(plugin, "showSplashscreenNow");
            final Runnable next = (Runnable) getPrivateField(plugin, "splashscreenTimeoutRunnable");
            assertNotNull(next);
            assertNotSame(original, next);
            assertEquals(false, getPrivateField(plugin, "autoSplashscreenTimedOut"));
            plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
            original.run();
            assertSame(next, getPrivateField(plugin, "splashscreenTimeoutRunnable"));
            next.run();
            assertEquals(true, getPrivateField(plugin, "autoSplashscreenTimedOut"));
        }
    }

    @Test
    public void testLaunchSplashDoesNotScheduleTimeoutWhenDirectUpdateIsNotActive() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            plugin.implementation = new CapgoUpdater(null);
            plugin.configureDirectUpdateModeForTesting("onLaunch", true);
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 10_000);

            plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();

            assertFalse(plugin.hasSplashscreenTimeoutScheduledForTesting());
        }
    }

    @Test
    public void testLaunchSplashTimeoutDoesNotConsumeAtInstallDirectUpdateWindow() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> handlerConstruction = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            plugin.implementation = new CapgoUpdater(null);
            plugin.configureDirectUpdateModeForTesting("atInstall", false);
            plugin.setLoggerForTesting(mock(Logger.class));
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 10_000);
            setPrivateField(plugin, "wasRecentlyInstalledOrUpdated", true);

            plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();

            assertTrue(plugin.hasSplashscreenTimeoutScheduledForTesting());
            assertTrue(plugin.shouldUseDirectUpdateForTesting());
        }
    }

    @Test
    public void testDirectUpdateFinishHonoursDelayConditionsOnFreshDownload() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final DirectUpdateDispatchPlugin plugin = new DirectUpdateDispatchPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            final BundleInfo latest = new BundleInfo("download-id", "2.0.0", BundleStatus.PENDING, new Date(), "checksum");
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final DelayUpdateUtils delayUpdateUtils = mock(DelayUpdateUtils.class);
            final ArrayList<DelayCondition> delayConditions = new ArrayList<>();
            delayConditions.add(new DelayCondition(DelayUntilNext.background, ""));

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            when(prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]")).thenReturn("[{\"kind\":\"background\"}]");
            when(delayUpdateUtils.parseDelayConditions("[{\"kind\":\"background\"}]")).thenReturn(delayConditions);

            setPrivateField(plugin, "prefs", prefs);
            setPrivateField(plugin, "delayUpdateUtils", delayUpdateUtils);

            plugin.scheduleDirectUpdateFinish(latest);

            assertTrue(plugin.startNewThreadCalled);
            assertFalse(plugin.reloadCalled);
            assertEquals(0, updater.stagePendingReloadCalls);
            assertEquals(1, updater.setNextBundleCalls);
            assertEquals("download-id", updater.lastSetNextBundleId);
        }
    }

    @Test
    public void testScheduleDirectUpdateFinishUsesBackgroundDispatchPath() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final DirectUpdateDispatchPlugin plugin = new DirectUpdateDispatchPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            final BundleInfo latest = new BundleInfo("download-id", "2.0.0", BundleStatus.SUCCESS, new Date(), "checksum");
            updater.documentsDir = createExistingBundleDirectory("capgo-direct-dispatch", latest.getId()).toFile();
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final DelayUpdateUtils delayUpdateUtils = mock(DelayUpdateUtils.class);

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            when(prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]")).thenReturn("[]");
            when(delayUpdateUtils.parseDelayConditions("[]")).thenReturn(new ArrayList<>());
            setPrivateField(plugin, "prefs", prefs);
            setPrivateField(plugin, "delayUpdateUtils", delayUpdateUtils);

            plugin.scheduleDirectUpdateFinish(latest);

            assertTrue(plugin.startNewThreadCalled);
            assertTrue(plugin.reloadCalled);
            assertEquals(0, updater.setCalls);
            assertEquals(1, updater.stagePendingReloadCalls);
            assertEquals(1, updater.finalizePendingReloadCalls);
            assertSame(latest, updater.finalizedPendingReloadBundle);
            assertSame(plugin.activity, updater.activity);
        }
    }

    @Test
    public void testDirectUpdateDefersWhenTimeoutWinsBeforeWorkerRuns() throws Exception {
        assertDirectUpdateTimeoutOrdering(true, false);
    }

    @Test
    public void testOldDownloadCompletionCannotInheritNewerDirectUpdate() throws Exception {
        assertOriginatingDownloadOwnership("success", true, true);
    }

    @Test
    public void testOldDownloadFailureCannotReleaseNewerLaunch() throws Exception {
        assertOriginatingDownloadOwnership("failure", true, true);
    }

    @Test
    public void testOldDownloadRetryCannotReleaseNewerLaunch() throws Exception {
        assertOriginatingDownloadOwnership("retry", true, true);
    }

    @Test
    public void testOriginatingDownloadStillInstallsBeforeDeadline() throws Exception {
        assertOriginatingDownloadOwnership("success", false, false);
    }

    @Test
    public void testDownloadSurvivesReplacementBlockedByManualDownload() throws Exception {
        assertOriginatingDownloadOwnership("followup-manual-before-success", false, true);
    }

    @Test
    public void testDownloadSurvivesReplacementObserverFailure() throws Exception {
        assertOriginatingDownloadOwnership("followup-observer-before-success", false, true);
    }

    @Test
    public void testAcceptedDownloadSurvivesCheckStartedDuringRegistration() throws Exception {
        assertOriginatingDownloadOwnership("followup-registration-pending-success", false, true);
    }

    @Test
    public void testLateRegistrationCannotSupersedeAcceptedCachedUpdate() throws Exception {
        assertOriginatingDownloadOwnership("replacement-cached-registration-success", false, true);
    }

    @Test
    public void testDownloadSurvivesReplacementCleanupFailure() throws Exception {
        assertOriginatingDownloadOwnership("followup-cleanup-before-success", false, true);
    }

    @Test
    public void testDownloadCompletesWhileReplacementStartIsPending() throws Exception {
        assertOriginatingDownloadOwnership("followup-manual-pending-success", false, true);
    }

    @Test
    public void testDownloadSurvivesFailedFollowUpNetworkCheck() throws Exception {
        assertOriginatingDownloadOwnership("followup-network-before-success", false, true);
    }

    @Test
    public void testDownloadSurvivesFailedFollowUpHttpCheck() throws Exception {
        assertOriginatingDownloadOwnership("followup-503-before-success", false, true);
    }

    @Test
    public void testDownloadFinishingDuringFollowUpNetworkCheckRemainsQueued() throws Exception {
        assertOriginatingDownloadOwnership("followup-network-pending-success", false, true);
    }

    @Test
    public void testDownloadFinishingDuringFollowUpHttpCheckRemainsQueued() throws Exception {
        assertOriginatingDownloadOwnership("followup-503-pending-success", false, true);
    }

    @Test
    public void testExpiredDownloadSurvivesFailedFollowUpCheck() throws Exception {
        assertOriginatingDownloadOwnership("followup-503-pending-success", true, true);
    }

    @Test
    public void testRetainedDownloadPreservesExistingQueueDuringFollowUpCheck() throws Exception {
        assertOriginatingDownloadOwnership("followup-503-pending-queued-success", false, true);
    }

    @Test
    public void testRetainedDownloadInstallsWhenFollowUpFailsInBackground() throws Exception {
        assertOriginatingDownloadOwnership("followup-503-background-before-success", false, true);
    }

    @Test
    public void testFollowUpStartedAfterDownloadDispatchPreservesCompletion() throws Exception {
        assertOriginatingDownloadOwnership("followup-503-pending-dispatch-success", false, true);
    }

    @Test
    public void testCachedReplacementSupersedesRetainedDownload() throws Exception {
        assertOriginatingDownloadOwnership("replacement-cached-success", false, true);
    }

    @Test
    public void testBuiltinReplacementSupersedesRetainedDownload() throws Exception {
        assertOriginatingDownloadOwnership("replacement-builtin-success", false, true);
    }

    @Test
    public void testQueuedCachedReplacementSupersedesRetainedDownload() throws Exception {
        assertOriginatingDownloadOwnership("replacement-cached-queued-success", false, true);
    }

    @Test
    public void testQueuedBuiltinReplacementSupersedesRetainedDownload() throws Exception {
        assertOriginatingDownloadOwnership("replacement-builtin-queued-success", false, true);
    }

    @Test
    public void testOriginatingDownloadStaysQueuedAfterDeadline() throws Exception {
        assertOriginatingDownloadOwnership("success", true, false);
    }

    @Test
    public void testOriginatingDownloadRetryStaysQueuedBeforeDeadline() throws Exception {
        assertOriginatingDownloadOwnership("retry", false, false);
    }

    @Test
    public void testOldDownloadCannotReplaceNewerQueueAfterBothDeadlines() throws Exception {
        assertOriginatingDownloadOwnership("deferred-success", true, true);
    }

    @Test
    public void testReusedDownloadStillInstallsBeforeOriginalDeadline() throws Exception {
        assertOriginatingDownloadOwnership("reuse-success", false, true);
    }

    @Test
    public void testLateRegisteredDownloadStillInstallsForTheReusingCheck() throws Exception {
        assertOriginatingDownloadOwnership("registration-success", false, true);
    }

    @Test
    public void testLateRegisteredDownloadKeepsItsExpiredDeadline() throws Exception {
        assertOriginatingDownloadOwnership("registration-success", true, true);
    }

    @Test
    public void testLateRegisteredDownloadFailureReleasesTheReusingCheck() throws Exception {
        assertOriginatingDownloadOwnership("registration-failure", false, true);
    }

    @Test
    public void testLateRegisteredRetryKeepsItsDeferralAndReleasesReadiness() throws Exception {
        assertOriginatingDownloadOwnership("registration-retry-during-check-success", false, true);
    }

    @Test
    public void testReusedDownloadStaysQueuedAfterOriginalDeadline() throws Exception {
        assertOriginatingDownloadOwnership("reuse-success", true, true);
    }

    @Test
    public void testReusedRetryingDownloadDoesNotRegainDirectInstall() throws Exception {
        assertOriginatingDownloadOwnership("reuse-after-retry", false, true);
    }

    @Test
    public void testReusedDownloadFailureReleasesTheCurrentLaunch() throws Exception {
        assertOriginatingDownloadOwnership("reuse-failure", false, true);
    }

    @Test
    public void testReusedDownloadCancellationReleasesLaunchWithoutTimeout() throws Exception {
        assertOriginatingDownloadOwnership("reuse-cancelled", false, true);
    }

    @Test
    public void testReusedRetryCancellationDoesNotRepeatReadiness() throws Exception {
        assertOriginatingDownloadOwnership("reuse-after-retry-cancelled", false, true);
    }

    @Test
    public void testStaleDownloadCancellationPreservesNewerLaunch() throws Exception {
        assertOriginatingDownloadOwnership("cancelled", false, true);
    }

    @Test
    public void testReusedDownloadReleasesRetryDuringCheckBeforeFailure() throws Exception {
        assertOriginatingDownloadOwnership("reuse-retry-during-check-failure", false, true);
    }

    @Test
    public void testReusedDownloadReleasesRetryDuringCheckBeforeSuccess() throws Exception {
        assertOriginatingDownloadOwnership("reuse-retry-during-check-success", false, true);
    }

    @Test
    public void testReusedDownloadReleasesEarlierRetryBeforeFailure() throws Exception {
        assertOriginatingDownloadOwnership("reuse-after-retry-failure", false, true);
    }

    @Test
    public void testQueuedRetryCallbackDoesNotRepeatHandoffReadiness() throws Exception {
        assertQueuedRetryReadiness(false, false);
    }

    @Test
    public void testQueuedRetryCallbackPreservesHandoffReadyWait() throws Exception {
        assertQueuedRetryReadiness(true, false);
    }

    @Test
    public void testLaterReusePreservesPendingReadyWaitAndSuppressesOldWaiter() throws Exception {
        assertQueuedRetryReadiness(true, true);
    }

    @SuppressWarnings("unchecked")
    private void assertQueuedRetryReadiness(final boolean waitForReady, final boolean reuseWhileWaiting) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class, (handler, context) -> {
                doAnswer((inv) -> {
                    inv.<Runnable>getArgument(0).run();
                    return true;
                })
                    .when(handler)
                    .post(any(Runnable.class));
            });
            MockedStatic<androidx.work.WorkManager> workManagers = mockStatic(androidx.work.WorkManager.class);
            MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class, MockDownloadSubmission::answer)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final android.content.Context context = mock(android.content.Context.class);
            when(context.getApplicationContext()).thenReturn(context);
            doReturn(context).when(updater).context();
            doReturn(null).when(updater).getBundleInfoByName(anyString());
            doNothing().when(updater).runPreDownloadSecurityGates(anyString(), anyString(), any());
            final java.util.concurrent.ExecutorService io = mock(java.util.concurrent.ExecutorService.class);
            final List<Runnable> ioCallbacks = new ArrayList<>();
            doAnswer((inv) -> {
                ioCallbacks.add(inv.getArgument(0));
                return null;
            })
                .when(io)
                .execute(any(Runnable.class));
            setPrivateField(updater, "io", io);
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 10_000);
            plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
            final Object deadline = getPrivateField(plugin, "splashscreenTimeoutRunnable");
            doAnswer((inv) -> {
                plugin.emitLaunchDownloadReady(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
                return null;
            })
                .when(updater)
                .backgroundDownloadSettled(any(), anyString(), any(CapgoUpdater.BackgroundDownloadContext.class));
            doAnswer((inv) -> {
                plugin.reuseBackgroundDownload(inv.getArgument(0), inv.getArgument(1));
                return null;
            })
                .when(updater)
                .backgroundDownloadReused(any(), any());
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final androidx.work.WorkManager manager = mock(androidx.work.WorkManager.class);
            workManagers.when(() -> androidx.work.WorkManager.getInstance(context)).thenReturn(manager);
            final androidx.lifecycle.LiveData<List<androidx.work.WorkInfo>> liveData = mock(androidx.lifecycle.LiveData.class);
            when(manager.getWorkInfosForUniqueWorkLiveData(anyString())).thenReturn(liveData);
            final AtomicReference<androidx.lifecycle.Observer<List<androidx.work.WorkInfo>>> observer = new AtomicReference<>();
            doAnswer((inv) -> {
                observer.set(inv.getArgument(0));
                return null;
            })
                .when(liveData)
                .observeForever(any());
            final Map<String, Object> payload = new HashMap<>();
            payload.put("version", "retrying-download");
            payload.put("url", "https://example.com/update.zip");
            payload.put("manifest", new JSONArray());
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            response.get().callback(payload);
            plugin.workers.remove(0).run();
            final Object originalContext = getPrivateField(plugin, "backgroundDownloadContext");

            invokeSupersedingBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            if (waitForReady) {
                invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            }
            final androidx.work.WorkInfo retry = mock(androidx.work.WorkInfo.class);
            when(retry.getProgress()).thenReturn(androidx.work.Data.EMPTY);
            when(retry.getState()).thenReturn(androidx.work.WorkInfo.State.ENQUEUED);
            when(retry.getRunAttemptCount()).thenReturn(1);
            observer.get().onChanged(List.of(retry));
            assertEquals("Hold the original retry callback on IO until after reuse", 1, ioCallbacks.size());
            downloads.when(() -> DownloadWorkerManager.isVersionDownloading(context, "retrying-download")).thenReturn(true);
            response.get().callback(payload);
            if (reuseWhileWaiting) {
                invokeSupersedingBackgroundDownload(plugin);
                plugin.workers.remove(plugin.workers.size() - 1).run();
                response.get().callback(payload);
            }
            ioCallbacks.remove(0).run();
            final TestableCapacitorUpdaterPlugin events = plugin;
            assertEquals(waitForReady ? 0 : 1, events.notifiedEventNames.stream().filter("appReady"::equals).count());
            assertSame(originalContext, getPrivateField(plugin, "backgroundDownloadContext"));
            assertFalse(updater.directUpdate);
            if (waitForReady) {
                assertSame(
                    "The duplicate callback must not hide the splash before readiness",
                    deadline,
                    getPrivateField(plugin, "splashscreenTimeoutRunnable")
                );
                assertEquals(reuseWhileWaiting ? 2 : 1, plugin.workers.size());
                assertEquals(1, ((Phaser) getPrivateField(plugin, "semaphoreReady")).getRegisteredParties());
                invokePrivateVoidMethod(plugin, "semaphoreDown");
                while (!plugin.workers.isEmpty()) {
                    plugin.workers.remove(0).run();
                }
            }
            assertEquals(
                "Only the current check may emit after the wait",
                1,
                events.notifiedEventNames.stream().filter("appReady"::equals).count()
            );
            assertFalse(plugin.hasSplashscreenTimeoutScheduledForTesting());
            // Reusing the same download on a later check still owes that check its own readiness.
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            response.get().callback(payload);
            assertEquals(2, events.notifiedEventNames.stream().filter("appReady"::equals).count());
            assertTrue(plugin.workers.isEmpty());
            assertEquals(0, plugin.reloadCalls);
        }
    }

    @Test
    public void testCancelledDownloadCannotBeReused() throws Exception {
        assertOriginatingDownloadOwnership("cancelled", false, false);
    }

    @Test
    public void testDownloadReuseCannotDisplaceAnotherCheck() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            plugin.implementation = new CapgoUpdater(null);
            final CapgoUpdater.BackgroundDownloadContext original = new CapgoUpdater.BackgroundDownloadContext(0, true);
            original.deferredForRetry = true;
            final CapgoUpdater.BackgroundDownloadContext replacement = new CapgoUpdater.BackgroundDownloadContext(1, true);
            final CapgoUpdater.BackgroundDownloadContext newer = new CapgoUpdater.BackgroundDownloadContext(2, true);
            setPrivateField(plugin, "backgroundDownloadContext", newer);
            plugin.implementation.directUpdate = true;
            plugin.reuseBackgroundDownload(original, replacement);
            assertSame(newer, getPrivateField(plugin, "backgroundDownloadContext"));
            assertTrue(plugin.implementation.directUpdate);
            assertFalse(plugin.hasNotifiedEvent("appReady"));
        }
    }

    @Test
    public void testRejectedZipSecurityStartReleasesReadiness() throws Exception {
        assertRejectedDownloadStart("https", false, false);
    }

    @Test
    public void testRejectedManifestSecurityStartReleasesReadiness() throws Exception {
        assertRejectedDownloadStart("session-key", false, false);
    }

    @Test
    public void testRejectedCleanupStartReleasesReadiness() throws Exception {
        assertRejectedDownloadStart("cleanup", false, false);
    }

    @Test
    public void testRejectedManualDownloadStartReleasesReadiness() throws Exception {
        assertRejectedDownloadStart("manual", false, false);
    }

    @Test
    public void testRejectedOrphanCancellationReleasesReadiness() throws Exception {
        assertRejectedDownloadStart("orphan", false, false);
    }

    @Test
    public void testRejectedRetryCancellationReleasesReadiness() throws Exception {
        assertRejectedDownloadStart("retry", false, false);
    }

    @Test
    public void testRejectedDownloadStartStillWaitsForPageReadiness() throws Exception {
        assertRejectedDownloadStart("cleanup", true, false);
    }

    @Test
    public void testRejectedDownloadStartPreservesNewerCheck() throws Exception {
        assertRejectedDownloadStart("cleanup", false, true);
    }

    @SuppressWarnings("unchecked")
    private void assertRejectedDownloadStart(final String reason, final boolean waitForReady, final boolean replaceCheck) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class);
            MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final android.content.Context context = mock(android.content.Context.class);
            doReturn(context).when(updater).context();
            doReturn(null).when(updater).getBundleInfoByName(anyString());
            updater.httpsOnly = false;
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.configureDirectUpdateModeForTesting("always", false);
            plugin.setAutoUpdateModeForTesting("always");
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 0);
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            final String version = "rejected-start";
            final Map<String, Object> payload = new HashMap<>();
            payload.put("version", version);
            payload.put("url", "http://example.com/update.zip");
            payload.put("checksum", "checksum");
            if ("session-key".equals(reason) || "cleanup".equals(reason) || "retry".equals(reason)) {
                payload.put("manifest", new JSONArray());
            }
            response.get().callback(payload);
            assertEquals("The response admitted a download worker", 1, plugin.workers.size());
            final Runnable download = plugin.workers.remove(0);
            final Object originalContext = getPrivateField(plugin, "backgroundDownloadContext");
            final int splashToken = (int) getPrivateField(plugin, "splashscreenInvocationToken");
            final AtomicReference<Object> newerContext = new AtomicReference<>();
            final AtomicReference<Object> newerTask = new AtomicReference<>();
            if (waitForReady) {
                invokePrivateVoidMethod(plugin, "armPendingNotifyAppReadyWait");
            }
            // Change the gate after response preflight, before the real core starts the download.
            if ("https".equals(reason)) {
                updater.httpsOnly = true;
            } else if ("session-key".equals(reason)) {
                updater.publicKey = "configured-public-key";
            } else if ("cleanup".equals(reason)) {
                updater.downloadGate = () -> {
                    if (replaceCheck) {
                        try {
                            invokeSupersedingBackgroundDownload(plugin);
                            plugin.workers.remove(0).run();
                            newerContext.set(getPrivateField(plugin, "backgroundDownloadContext"));
                            newerTask.set(getPrivateField(plugin, "backgroundDownloadTask"));
                            setPrivateField(plugin, "downloadStartTimeMs", 123L);
                            updater.directUpdate = true;
                            assertTrue(updater.setNextBundle("bundleB002"));
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        }
                    }
                    throw new IllegalStateException("Cleanup has not finished");
                };
            } else {
                downloads.when(() -> DownloadWorkerManager.isVersionDownloading(context, version)).thenReturn(true);
                if ("manual".equals(reason)) {
                    ((Map<String, String>) getPrivateField(updater, "observedDownloadVersions")).put("bundleA001", version);
                } else if ("retry".equals(reason)) {
                    doReturn(updater.getBundleInfo("bundleA001").setStatus(BundleStatus.ERROR)).when(updater).getBundleInfoByName(version);
                }
                downloads
                    .when(() -> DownloadWorkerManager.cancelOrphanedDownloads(eq(context), eq(version), any(), any()))
                    .thenReturn(false);
            }
            download.run();
            verify(updater, never()).notifyDownload(anyString(), anyInt());
            assertTrue(((Map<?, ?>) getPrivateField(updater, "backgroundDownloadContexts")).isEmpty());
            if ("orphan".equals(reason) || "retry".equals(reason)) {
                downloads.verify(() -> DownloadWorkerManager.cancelOrphanedDownloads(eq(context), eq(version), any(), any()));
            } else if ("manual".equals(reason)) {
                downloads.verify(() -> DownloadWorkerManager.cancelOrphanedDownloads(eq(context), eq(version), any(), any()), never());
            }
            if (replaceCheck) {
                assertNotSame(originalContext, newerContext.get());
                assertSame(newerContext.get(), getPrivateField(plugin, "backgroundDownloadContext"));
                assertSame(newerTask.get(), getPrivateField(plugin, "backgroundDownloadTask"));
                assertEquals(123L, getPrivateField(plugin, "downloadStartTimeMs"));
                assertTrue(updater.directUpdate);
                assertEquals("bundleB002", updater.getNextBundle().getId());
                assertFalse(plugin.hasNotifiedEvent("downloadFailed"));
                assertFalse(plugin.hasNotifiedEvent("noNeedUpdate"));
                assertFalse(plugin.hasNotifiedEvent("appReady"));
                assertEquals(splashToken, getPrivateField(plugin, "splashscreenInvocationToken"));
                return;
            }
            assertNull("A rejected start must release the automatic check", getPrivateField(plugin, "backgroundDownloadTask"));
            assertEquals(0L, getPrivateField(plugin, "downloadStartTimeMs"));
            assertFalse(updater.directUpdate);
            if (waitForReady) {
                assertFalse(plugin.hasNotifiedEvent("appReady"));
                assertEquals(splashToken, getPrivateField(plugin, "splashscreenInvocationToken"));
                assertEquals(1, plugin.workers.size());
                invokePrivateVoidMethod(plugin, "semaphoreDown");
                plugin.workers.remove(0).run();
            }
            final TestableCapacitorUpdaterPlugin events = plugin;
            for (String event : List.of("downloadFailed", "noNeedUpdate", "appReady")) {
                assertEquals("Exactly one " + event, 1, events.notifiedEventNames.stream().filter(event::equals).count());
            }
            assertEquals(version, plugin.getNotifiedEventPayload("downloadFailed").getString("version"));
            assertEquals("Error downloading file", plugin.getNotifiedEventPayload("appReady").getString("status"));
            assertEquals(splashToken + 1, getPrivateField(plugin, "splashscreenInvocationToken"));
            assertNull(updater.getNextBundle());
            assertEquals(0, plugin.reloadCalls);
            assertTrue(plugin.workers.isEmpty());
        }
    }

    @Test
    public void testStaleDownloadStartFailurePreservesNewerCheck() throws Exception {
        assertDownloadStartFailureOwnership("before-failure");
    }

    @Test
    public void testCurrentDownloadStartFailureReleasesCheck() throws Exception {
        assertDownloadStartFailureOwnership("current");
    }

    @Test
    public void testDownloadStartFailureNotificationCannotClearNewerCheck() throws Exception {
        assertDownloadStartFailureOwnership("during-notification");
    }

    @Test
    public void testDownloadStartFailureCleanupBlocksConcurrentCheck() throws Exception {
        assertDownloadStartFailureOwnership("during-cleanup");
    }

    @Test
    public void testDownloadStartFailureNotificationBlocksOwnershipReplacement() throws Exception {
        assertNotificationAdmissionBlocksReplacement(true, "downloadFailed");
    }

    @Test
    public void testDownloadStartNoUpdateNotificationBlocksOwnershipReplacement() throws Exception {
        assertNotificationAdmissionBlocksReplacement(true, "noNeedUpdate");
    }

    @Test
    public void testResponseFailureNotificationBlocksOwnershipReplacement() throws Exception {
        assertNotificationAdmissionBlocksReplacement(false, "downloadFailed");
    }

    @Test
    public void testResponseNoUpdateNotificationBlocksOwnershipReplacement() throws Exception {
        assertNotificationAdmissionBlocksReplacement(false, "noNeedUpdate");
    }

    @Test
    public void testReadyNotificationBlocksOwnershipReplacement() throws Exception {
        assertNotificationAdmissionBlocksReplacement(false, "appReady");
    }

    @Test
    public void testContextlessReadyNotificationBlocksOwnershipReplacement() throws Exception {
        assertNotificationAdmissionBlocksReplacement(false, "appReady", true);
    }

    private void assertNotificationAdmissionBlocksReplacement(final boolean startFailure, final String event) throws Exception {
        assertNotificationAdmissionBlocksReplacement(startFailure, event, false);
    }

    private void assertNotificationAdmissionBlocksReplacement(
        final boolean startFailure,
        final String event,
        final boolean contextless
    ) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            doReturn(null).when(updater).getBundleInfoByName(anyString());
            doNothing().when(updater).runPreDownloadSecurityGates(anyString(), anyString(), any());
            doThrow(new IllegalStateException("Test enqueue failure"))
                .when(updater)
                .downloadBackground(anyString(), anyString(), anyString(), anyString(), any(), anyBoolean(), any());
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            final AtomicReference<Callback> response = new AtomicReference<>();
            doAnswer((inv) -> {
                response.set(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            final Runnable completion;
            if (contextless) {
                completion = () -> {
                    try {
                        invokeSendReadyToJs(plugin, updater.getCurrentBundle(), "disabled");
                    } catch (Exception error) {
                        throw new AssertionError(error);
                    }
                };
            } else if (startFailure) {
                response
                    .get()
                    .callback(
                        new HashMap<>(
                            Map.of("version", "test-update", "url", "https://example.com/update.zip", "manifest", new JSONArray())
                        )
                    );
                completion = plugin.workers.remove(0);
            } else {
                final Callback original = response.get();
                completion = () -> original.callback(new HashMap<>(Map.of("error", "response_error", "statusCode", 503)));
            }
            final CountDownLatch beforeEvent = new CountDownLatch(1);
            final CountDownLatch finishEvent = new CountDownLatch(1);
            final List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());
            final java.util.concurrent.atomic.AtomicBoolean paused = new java.util.concurrent.atomic.AtomicBoolean();
            plugin.beforeNotification = (name) -> {
                if (event.equals(name) && paused.compareAndSet(false, true)) {
                    beforeEvent.countDown();
                    try {
                        assertTrue(finishEvent.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException error) {
                        throw new AssertionError(error);
                    }
                    order.add("event");
                }
            };
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicReference<Object> replacementContext = new AtomicReference<>();
            final AtomicReference<Object> replacementTask = new AtomicReference<>();
            final Thread completing = new Thread(() -> {
                try (MockedStatic<Looper> workerLooper = mockStatic(Looper.class)) {
                    workerLooper.when(Looper::getMainLooper).thenReturn(main);
                    workerLooper.when(Looper::myLooper).thenReturn(main);
                    completion.run();
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
            final Thread replacing = new Thread(() -> {
                try {
                    invokeBackgroundDownload(plugin);
                    replacementContext.set(getPrivateField(plugin, "backgroundDownloadContext"));
                    replacementTask.set(getPrivateField(plugin, "backgroundDownloadTask"));
                    order.add("replacement");
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
            try {
                completing.start();
                assertTrue(beforeEvent.await(5, TimeUnit.SECONDS));
                replacing.start();
                assertBlockedOnMonitor(replacing, plugin, completing);
            } finally {
                finishEvent.countDown();
                completing.join(5000);
                replacing.join(5000);
            }
            assertFalse(completing.isAlive());
            assertFalse(replacing.isAlive());
            assertNull(failure.get());
            assertEquals(List.of("event", "replacement"), order);
            assertSame(replacementContext.get(), getPrivateField(plugin, "backgroundDownloadContext"));
            assertSame(replacementTask.get(), getPrivateField(plugin, "backgroundDownloadTask"));
            assertEquals(1, ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter(event::equals).count());
        }
    }

    @Test
    public void testDirectReadySplashHideBlocksOwnershipReplacement() throws Exception {
        assertReadySplashHideBlocksReplacement(false);
    }

    @Test
    public void testPostedReadySplashHideBlocksOwnershipReplacement() throws Exception {
        assertReadySplashHideBlocksReplacement(true);
    }

    private void assertReadySplashHideBlocksReplacement(final boolean posted) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            doNothing().when(updater).getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 10_000);
            final Bridge bridge = mock(Bridge.class);
            final PluginHandle splash = mock(PluginHandle.class);
            when(bridge.getPlugin("SplashScreen")).thenReturn(splash);
            plugin.setBridge(bridge);
            final Handler handler = (Handler) getPrivateField(plugin, "mainHandler");
            final List<Runnable> postedHides = new ArrayList<>();
            doAnswer((inv) -> {
                postedHides.add(inv.getArgument(0));
                return true;
            })
                .when(handler)
                .post(any(Runnable.class));
            plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            final CapgoUpdater.BackgroundDownloadContext original = (CapgoUpdater.BackgroundDownloadContext) getPrivateField(
                plugin,
                "backgroundDownloadContext"
            );
            final Runnable emitReady = () -> plugin.emitLaunchDownloadReady(updater.getCurrentBundle(), "ready", original);
            final Runnable completion;
            if (posted) {
                loopers.when(Looper::myLooper).thenReturn(null);
                emitReady.run();
                loopers.when(Looper::myLooper).thenReturn(main);
                assertEquals(1, postedHides.size());
                completion = postedHides.remove(0);
            } else {
                completion = emitReady;
            }
            final CountDownLatch beforeHide = new CountDownLatch(1);
            final CountDownLatch finishHide = new CountDownLatch(1);
            final List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());
            doAnswer((inv) -> {
                beforeHide.countDown();
                assertTrue(finishHide.await(5, TimeUnit.SECONDS));
                order.add("hide");
                return null;
            })
                .when(splash)
                .invoke(eq("hide"), any(PluginCall.class));
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicReference<Object> newerContext = new AtomicReference<>();
            final AtomicReference<Object> newerDeadline = new AtomicReference<>();
            final Thread hiding = new Thread(() -> {
                try (MockedStatic<Looper> workerLooper = mockStatic(Looper.class)) {
                    workerLooper.when(Looper::getMainLooper).thenReturn(main);
                    workerLooper.when(Looper::myLooper).thenReturn(main);
                    completion.run();
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
            final Thread replacing = new Thread(() -> {
                try {
                    invokeBackgroundDownload(plugin);
                    newerContext.set(getPrivateField(plugin, "backgroundDownloadContext"));
                    plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
                    newerDeadline.set(getPrivateField(plugin, "splashscreenTimeoutRunnable"));
                    order.add("replacement");
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
            try {
                hiding.start();
                assertTrue(beforeHide.await(5, TimeUnit.SECONDS));
                replacing.start();
                assertBlockedOnMonitor(replacing, plugin, hiding);
            } finally {
                finishHide.countDown();
                hiding.join(5000);
                replacing.join(5000);
            }
            assertFalse(hiding.isAlive());
            assertFalse(replacing.isAlive());
            assertNull(failure.get());
            assertEquals(List.of("hide", "replacement"), order);
            assertSame(newerContext.get(), getPrivateField(plugin, "backgroundDownloadContext"));
            assertNotNull(newerDeadline.get());
            assertSame(newerDeadline.get(), getPrivateField(plugin, "splashscreenTimeoutRunnable"));
            verify(splash, times(1)).invoke(eq("hide"), any(PluginCall.class));
        }
    }

    private void assertDownloadStartFailureOwnership(final String replacementTiming) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            doReturn(null).when(updater).getBundleInfoByName(anyString());
            doNothing().when(updater).runPreDownloadSecurityGates(anyString(), anyString(), any());
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.configureDirectUpdateModeForTesting("always", false);
            plugin.setAutoUpdateModeForTesting("always");
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 10_000);
            plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
            final Object timeout = getPrivateField(plugin, "splashscreenTimeoutRunnable");
            final List<Callback> responses = new ArrayList<>();
            doAnswer((inv) -> {
                responses.add(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final AtomicReference<Object> newerTask = new AtomicReference<>();
            final AtomicReference<Object> newerContext = new AtomicReference<>();
            final CountDownLatch cleanupReached = new CountDownLatch(1);
            final CountDownLatch finishCleanup = new CountDownLatch(1);
            final java.util.concurrent.atomic.AtomicBoolean pauseFailureRead = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer((inv) -> {
                if (pauseFailureRead.getAndSet(false)) {
                    cleanupReached.countDown();
                    assertTrue(finishCleanup.await(5, TimeUnit.SECONDS));
                }
                return inv.callRealMethod();
            })
                .when(updater)
                .getCurrentBundle();
            final Runnable replaceCheck = () -> {
                try {
                    invokeSupersedingBackgroundDownload(plugin);
                    plugin.workers.remove(0).run();
                    newerTask.set(getPrivateField(plugin, "backgroundDownloadTask"));
                    newerContext.set(getPrivateField(plugin, "backgroundDownloadContext"));
                    setPrivateField(plugin, "downloadStartTimeMs", 123L);
                    updater.directUpdate = true;
                    assertTrue(updater.setNextBundle("bundleB002"));
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            };
            doAnswer((inv) -> {
                if ("before-failure".equals(replacementTiming)) {
                    replaceCheck.run();
                }
                pauseFailureRead.set("during-cleanup".equals(replacementTiming));
                throw new IllegalStateException("Test download enqueue failure");
            })
                .when(updater)
                .downloadBackground(anyString(), anyString(), anyString(), anyString(), any(), anyBoolean(), any());
            if ("during-notification".equals(replacementTiming)) {
                plugin.onDownloadFailed = replaceCheck;
            }
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            final Map<String, Object> response = new HashMap<>();
            response.put("version", "new-download");
            response.put("url", "https://example.com/update.zip");
            response.put("checksum", "checksum");
            responses.get(0).callback(response);
            final Runnable download = plugin.workers.remove(0);
            if ("during-cleanup".equals(replacementTiming)) {
                final AtomicReference<Throwable> failure = new AtomicReference<>();
                final CountDownLatch replacementStarted = new CountDownLatch(1);
                final Thread failing = new Thread(() -> {
                    try (MockedStatic<Looper> workerLooper = mockStatic(Looper.class)) {
                        // Mockito static mocks are thread-local; cleanup may notify before replacement wins.
                        workerLooper.when(Looper::getMainLooper).thenReturn(mainLooper);
                        workerLooper.when(Looper::myLooper).thenReturn(mainLooper);
                        download.run();
                    } catch (Throwable error) {
                        failure.compareAndSet(null, error);
                    }
                });
                final Thread replacing = new Thread(() -> {
                    replacementStarted.countDown();
                    try {
                        replaceCheck.run();
                    } catch (Throwable error) {
                        failure.compareAndSet(null, error);
                    }
                });
                try {
                    failing.start();
                    assertTrue(cleanupReached.await(5, TimeUnit.SECONDS));
                    replacing.start();
                    assertTrue(replacementStarted.await(5, TimeUnit.SECONDS));
                    assertBlockedOnMonitor(replacing, plugin, failing);
                } finally {
                    finishCleanup.countDown();
                    failing.join(5000);
                    replacing.join(5000);
                }
                assertFalse(failing.isAlive());
                assertFalse(replacing.isAlive());
                assertNull(failure.get());
            } else {
                download.run();
            }

            assertTrue(plugin.workers.isEmpty());
            if ("current".equals(replacementTiming)) {
                assertNull(getPrivateField(plugin, "backgroundDownloadTask"));
                assertEquals(0L, getPrivateField(plugin, "downloadStartTimeMs"));
                assertFalse(updater.directUpdate);
                assertFalse(plugin.hasSplashscreenTimeoutScheduledForTesting());
                assertTrue(plugin.hasNotifiedEvent("downloadFailed"));
                assertTrue(plugin.hasNotifiedEvent("noNeedUpdate"));
                assertTrue(plugin.hasNotifiedEvent("appReady"));
                assertNull(updater.getNextBundle());
            } else {
                assertNotNull(newerTask.get());
                assertSame(newerTask.get(), getPrivateField(plugin, "backgroundDownloadTask"));
                assertSame(newerContext.get(), getPrivateField(plugin, "backgroundDownloadContext"));
                assertEquals(123L, getPrivateField(plugin, "downloadStartTimeMs"));
                assertTrue(updater.directUpdate);
                assertEquals("bundleB002", updater.getNextBundle().getId());
                if (!"during-cleanup".equals(replacementTiming)) {
                    assertSame(timeout, getPrivateField(plugin, "splashscreenTimeoutRunnable"));
                    assertEquals("during-notification".equals(replacementTiming), plugin.hasNotifiedEvent("downloadFailed"));
                    assertFalse(plugin.hasNotifiedEvent("noNeedUpdate"));
                    assertFalse(plugin.hasNotifiedEvent("appReady"));
                }
            }
        }
    }

    @Test
    public void testFailedDownloadRegistrationCannotBeReused() throws Exception {
        try (
            MockedStatic<androidx.work.WorkManager> workManagers = mockStatic(androidx.work.WorkManager.class);
            MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class)
        ) {
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            final android.content.Context context = mock(android.content.Context.class);
            when(context.getApplicationContext()).thenReturn(context);
            doReturn(context).when(updater).context();
            doNothing().when(updater).runPreDownloadSecurityGates(anyString(), anyString(), any());
            final androidx.work.WorkManager manager = mock(androidx.work.WorkManager.class);
            workManagers.when(() -> androidx.work.WorkManager.getInstance(context)).thenReturn(manager);
            when(manager.getWorkInfosForUniqueWorkLiveData(anyString())).thenThrow(
                new IllegalStateException("Observer registration failed")
            );
            assertThrows(IllegalStateException.class, () ->
                updater.downloadBackground(
                    "https://example.com/update.zip",
                    "failed-start",
                    "",
                    "",
                    new JSONArray(),
                    true,
                    new CapgoUpdater.BackgroundDownloadContext(0, true)
                )
            );
            assertFalse(updater.reuseBackgroundDownload("failed-start", new CapgoUpdater.BackgroundDownloadContext(1, true)));
        }
    }

    @Test
    public void testConcurrentBackgroundStartsShareOneObserverBeforeWorkManagerTracksTheVersion() throws Exception {
        final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
        final android.content.Context context = mock(android.content.Context.class);
        when(context.getApplicationContext()).thenReturn(context);
        doReturn(context).when(updater).context();
        doNothing().when(updater).runPreDownloadSecurityGates(anyString(), anyString(), any());
        final Handler handler = mock(Handler.class);
        doAnswer((inv) -> {
            inv.<Runnable>getArgument(0).run();
            return true;
        })
            .when(handler)
            .post(any(Runnable.class));
        setPrivateField(updater, "mainHandler", handler);
        final androidx.work.WorkManager manager = mock(androidx.work.WorkManager.class);
        final androidx.lifecycle.LiveData<List<androidx.work.WorkInfo>> liveData = mock(androidx.lifecycle.LiveData.class);
        when(manager.getWorkInfosForUniqueWorkLiveData(anyString())).thenReturn(liveData);
        final CountDownLatch firstReachedRegistration = new CountDownLatch(1);
        final CountDownLatch finishRegistration = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicBoolean first = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer((inv) -> {
            if (inv.<Integer>getArgument(1) == 5 && first.getAndSet(false)) {
                firstReachedRegistration.countDown();
                assertTrue(finishRegistration.await(5, TimeUnit.SECONDS));
            }
            return null;
        })
            .when(updater)
            .notifyDownload(anyString(), anyInt());
        final CapgoUpdater.BackgroundDownloadContext original = new CapgoUpdater.BackgroundDownloadContext(0, true);
        final CapgoUpdater.BackgroundDownloadContext replacement = new CapgoUpdater.BackgroundDownloadContext(1, true);
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final AtomicReference<CapgoUpdater.BackgroundDownloadResult> startedResult = new AtomicReference<>();
        final AtomicReference<CapgoUpdater.BackgroundDownloadResult> reusedResult = new AtomicReference<>();
        final java.util.function.Consumer<CapgoUpdater.BackgroundDownloadContext> start = (downloadContext) -> {
            try (
                MockedStatic<androidx.work.WorkManager> workManagers = mockStatic(androidx.work.WorkManager.class);
                MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class, MockDownloadSubmission::answer)
            ) {
                workManagers.when(() -> androidx.work.WorkManager.getInstance(context)).thenReturn(manager);
                // WorkManager has not reported an active version: registration itself must deduplicate.
                downloads.when(() -> DownloadWorkerManager.isVersionDownloading(context, "concurrent-start")).thenReturn(false);
                final CapgoUpdater.BackgroundDownloadResult result = updater.downloadBackground(
                    "https://example.com/update.zip",
                    "concurrent-start",
                    "",
                    "",
                    new JSONArray(),
                    true,
                    downloadContext
                );
                (downloadContext == original ? startedResult : reusedResult).set(result);
            } catch (Throwable failure) {
                error.compareAndSet(null, failure);
            }
        };
        final Thread registering = new Thread(() -> start.accept(original));
        final Thread reusing = new Thread(() -> start.accept(replacement));
        try {
            registering.start();
            assertTrue(firstReachedRegistration.await(5, TimeUnit.SECONDS));
            reusing.start();
            assertBlockedOnMonitor(reusing, getPrivateField(updater, "backgroundDownloadRegistrationLock"), registering);
        } finally {
            finishRegistration.countDown();
            registering.join(5000);
            reusing.join(5000);
        }
        assertFalse(registering.isAlive());
        assertFalse(reusing.isAlive());
        if (error.get() != null) {
            throw new AssertionError(error.get());
        }
        assertEquals(CapgoUpdater.BackgroundDownloadResult.Status.STARTED, startedResult.get().status);
        assertNotNull(startedResult.get().bundleId);
        assertEquals(CapgoUpdater.BackgroundDownloadResult.Status.REUSED, reusedResult.get().status);
        verify(liveData, times(1)).observeForever(any());
        verify(updater, times(1)).backgroundDownloadReused(original, replacement);
        verify(updater, times(1)).notifyDownload(anyString(), eq(5));
        assertTrue(updater.reuseBackgroundDownload("concurrent-start", new CapgoUpdater.BackgroundDownloadContext(2, true)));
    }

    @SuppressWarnings("unchecked")
    private void assertOriginatingDownloadOwnership(final String outcome, final boolean expire, final boolean newer) throws Exception {
        final boolean cancelled = outcome.endsWith("cancelled");
        final boolean lateRegistration = outcome.startsWith("registration-");
        final boolean reuse = outcome.startsWith("reuse-") || lateRegistration;
        final boolean reuseAfterRetry = outcome.startsWith("reuse-after-retry");
        final boolean retryDuringCheck = outcome.contains("retry-during-check");
        final boolean failedFollowUp = outcome.startsWith("followup-");
        final boolean rejectedReplacement = outcome.contains("manual") || outcome.contains("cleanup") || outcome.contains("observer");
        final boolean checkDuringRegistration = outcome.contains("-registration-");
        final AtomicReference<Runnable> pendingReplacement = new AtomicReference<>();
        final boolean pendingFollowUp = failedFollowUp && outcome.contains("pending");
        final boolean existingQueue = failedFollowUp && outcome.contains("queued");
        final boolean completesInBackground = failedFollowUp && outcome.contains("background");
        final boolean checkAfterDispatch = failedFollowUp && outcome.contains("dispatch");
        final boolean replacement = outcome.startsWith("replacement-");
        final boolean queuedReplacement = replacement && outcome.contains("queued");
        final String replacementId = outcome.contains("builtin") ? BundleInfo.ID_BUILTIN : "bundleB002";
        final Map<String, Object> failedCheck = new HashMap<>();
        failedCheck.put("kind", "failed");
        failedCheck.put("error", outcome.contains("503") ? "http_error" : "network_error");
        failedCheck.put("statusCode", outcome.contains("503") ? 503 : 0);
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class, (handler, context) -> {
                doAnswer((inv) -> {
                    inv.<Runnable>getArgument(0).run();
                    return true;
                })
                    .when(handler)
                    .post(any(Runnable.class));
            });
            MockedStatic<CapConfig> configMock = mockStatic(CapConfig.class);
            MockedStatic<androidx.work.WorkManager> workManagers = mockStatic(androidx.work.WorkManager.class);
            MockedStatic<DownloadWorkerManager> downloads = mockStatic(DownloadWorkerManager.class, MockDownloadSubmission::answer)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            configMock.when(() -> CapConfig.loadDefault(any())).thenReturn(mock(CapConfig.class));
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            assertTrue(updater.set("bundleA001"));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", cancelled ? 0 : 10_000);
            final PluginHandle splash = mock(PluginHandle.class);
            if (cancelled) {
                final Bridge bridge = mock(Bridge.class);
                when(bridge.getPlugin("SplashScreen")).thenReturn(splash);
                plugin.setBridge(bridge);
            }
            final android.content.Context context = mock(android.content.Context.class);
            when(context.getApplicationContext()).thenReturn(context);
            final android.content.res.AssetManager assets = mock(android.content.res.AssetManager.class);
            when(context.getAssets()).thenReturn(assets);
            when(assets.open(anyString())).thenAnswer((inv) -> new java.io.ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)));
            doReturn(context).when(updater).context();
            doNothing().when(updater).runPreDownloadSecurityGates(anyString(), anyString(), any());
            doReturn(null).when(updater).getBundleInfoByName(anyString());
            final java.util.concurrent.ExecutorService io = mock(java.util.concurrent.ExecutorService.class);
            doAnswer((inv) -> {
                inv.<Runnable>getArgument(0).run();
                return null;
            })
                .when(io)
                .execute(any(Runnable.class));
            final Field ioField = CapgoUpdater.class.getDeclaredField("io");
            ioField.setAccessible(true);
            ioField.set(updater, io);

            doAnswer((inv) -> {
                plugin.scheduleDirectUpdateFinish(inv.getArgument(0), inv.getArgument(1));
                return null;
            })
                .when(updater)
                .directUpdateFinish(any(BundleInfo.class), any(CapgoUpdater.BackgroundDownloadContext.class));
            doAnswer((inv) -> {
                plugin.emitLaunchDownloadReady(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
                return null;
            })
                .when(updater)
                .backgroundDownloadSettled(any(), anyString(), any(CapgoUpdater.BackgroundDownloadContext.class));
            doAnswer((inv) -> {
                plugin.reuseBackgroundDownload(inv.getArgument(0), inv.getArgument(1));
                return null;
            })
                .when(updater)
                .backgroundDownloadReused(any(), any());
            final List<Callback> responses = new ArrayList<>();
            doAnswer((inv) -> {
                responses.add(inv.getArgument(2));
                return null;
            })
                .when(updater)
                .getLatest(any(), isNull(), any(Callback.class));
            final androidx.work.WorkManager manager = mock(androidx.work.WorkManager.class);
            workManagers.when(() -> androidx.work.WorkManager.getInstance(context)).thenReturn(manager);
            final List<androidx.lifecycle.Observer<List<androidx.work.WorkInfo>>> observers = new ArrayList<>();
            final List<String> ids = new ArrayList<>();
            when(manager.getWorkInfosForUniqueWorkLiveData(anyString())).thenAnswer((inv) -> {
                ids.add(inv.<String>getArgument(0).split("_", 3)[1]);
                final androidx.lifecycle.LiveData<List<androidx.work.WorkInfo>> liveData = mock(androidx.lifecycle.LiveData.class);
                doAnswer((observe) -> {
                    observers.add(observe.getArgument(0));
                    return null;
                })
                    .when(liveData)
                    .observeForever(any());
                return liveData;
            });

            doAnswer((inv) -> {
                if (checkDuringRegistration) {
                    // WorkManager has accepted A, but the plugin has not received its acceptance yet.
                    invokeSupersedingBackgroundDownload(plugin);
                    plugin.workers.remove(0).run();
                    if (replacement) {
                        final BundleInfo cached = updater.getBundleInfo(replacementId);
                        doReturn(cached).when(updater).getBundleInfoByName(cached.getVersionName());
                        responses
                            .remove(0)
                            .callback(
                                new HashMap<>(
                                    Map.of(
                                        "version",
                                        cached.getVersionName(),
                                        "url",
                                        "https://example.com/update.zip",
                                        "manifest",
                                        new JSONArray()
                                    )
                                )
                            );
                        assertEquals(1, plugin.reloadCalls);
                    }
                }
                plugin.acceptBackgroundUpdate(inv.getArgument(0));
                return null;
            })
                .when(updater)
                .backgroundDownloadStarted(any());

            plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
            final Runnable originalTimeout = (Runnable) getPrivateField(plugin, "splashscreenTimeoutRunnable");
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            final Map<String, Object> response = new HashMap<>();
            response.put("version", "old-download");
            response.put("url", "https://example.com/update.zip");
            response.put("manifest", new JSONArray());
            responses.remove(0).callback(response);
            if (lateRegistration) {
                final java.util.concurrent.atomic.AtomicBoolean firstStart = new java.util.concurrent.atomic.AtomicBoolean(true);
                doAnswer((inv) -> {
                    if (firstStart.getAndSet(false)) {
                        // A passed its worker ownership check, but has not registered its observer yet.
                        invokeSupersedingBackgroundDownload(plugin);
                        plugin.workers.remove(0).run();
                        responses.remove(0).callback(response);
                        assertEquals("B missed reuse and queued its own download worker", 1, plugin.workers.size());
                        assertTrue(observers.isEmpty());
                    }
                    return null;
                })
                    .when(updater)
                    .runPreDownloadSecurityGates(anyString(), anyString(), any());
            }
            plugin.workers.remove(0).run();
            assertEquals(1, observers.size());
            if (reuseAfterRetry) {
                final androidx.work.WorkInfo retry = mock(androidx.work.WorkInfo.class);
                when(retry.getProgress()).thenReturn(androidx.work.Data.EMPTY);
                when(retry.getState()).thenReturn(androidx.work.WorkInfo.State.ENQUEUED);
                when(retry.getRunAttemptCount()).thenReturn(1);
                observers.get(0).onChanged(List.of(retry));
                assertTrue(plugin.hasNotifiedEvent("appReady"));
                assertFalse(updater.directUpdate);
            }
            if (expire) {
                originalTimeout.run();
                plugin.appMovedToBackground();
                setPrivateField(plugin, "appInBackground", false);
            }
            if (failedFollowUp) {
                plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
                if (!checkAfterDispatch && !checkDuringRegistration) {
                    invokeSupersedingBackgroundDownload(plugin);
                    plugin.workers.remove(0).run();
                }
                if (rejectedReplacement) {
                    response.put("version", "rejected-replacement");
                    responses.remove(0).callback(response);
                    pendingReplacement.set(plugin.workers.remove(0));
                    if (outcome.contains("manual")) {
                        downloads.when(() -> DownloadWorkerManager.isVersionDownloading(context, "rejected-replacement")).thenReturn(true);
                        ((Map<String, String>) getPrivateField(updater, "observedDownloadVersions")).put(
                            "bundleA001",
                            "rejected-replacement"
                        );
                    } else if (outcome.contains("observer")) {
                        org.mockito.Mockito.doThrow(new IllegalStateException("Observer registration failed"))
                            .when(manager)
                            .getWorkInfosForUniqueWorkLiveData(anyString());
                    } else {
                        updater.downloadGate = () -> {
                            throw new IllegalStateException("Cleanup has not finished");
                        };
                    }
                }
                if (!pendingFollowUp) {
                    if (rejectedReplacement) pendingReplacement.get().run();
                    else responses.remove(0).callback(failedCheck);
                    assertTrue(plugin.hasNotifiedEvent("appReady"));
                }
                if (existingQueue) {
                    assertTrue(updater.setNextBundle("bundleB002"));
                }
                if (completesInBackground) {
                    plugin.appMovedToBackground();
                }
            } else if (replacement) {
                if (queuedReplacement) {
                    plugin.setAutoUpdateModeForTesting("background");
                }
                final BundleInfo replacementBundle = updater.getBundleInfo(replacementId);
                doReturn(replacementBundle).when(updater).getBundleInfoByName(replacementBundle.getVersionName());
                if (!checkDuringRegistration) {
                    invokeSupersedingBackgroundDownload(plugin);
                    plugin.workers.remove(0).run();
                    response.put("version", replacementBundle.getVersionName());
                    // Builtin cancellation needs a real application context and is covered separately.
                    doReturn(null).when(updater).context();
                    responses.remove(0).callback(response);
                }
                assertEquals(queuedReplacement ? 0 : 1, plugin.reloadCalls);
                assertEquals(queuedReplacement ? "bundleA001" : replacementId, updater.getCurrentBundle().getId());
            } else if (newer) {
                plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
                if (!lateRegistration) {
                    invokeSupersedingBackgroundDownload(plugin);
                    plugin.workers.remove(0).run();
                }
                if (retryDuringCheck) {
                    final androidx.work.WorkInfo retry = mock(androidx.work.WorkInfo.class);
                    when(retry.getProgress()).thenReturn(androidx.work.Data.EMPTY);
                    when(retry.getState()).thenReturn(androidx.work.WorkInfo.State.ENQUEUED);
                    when(retry.getRunAttemptCount()).thenReturn(1);
                    observers.get(0).onChanged(List.of(retry));
                    assertFalse("An unrelated attempt still owns the check", plugin.hasNotifiedEvent("appReady"));
                    assertTrue(updater.directUpdate);
                }
                response.put("version", reuse ? "old-download" : "new-download");
                if (reuse) {
                    downloads.when(() -> DownloadWorkerManager.isVersionDownloading(context, "old-download")).thenReturn(true);
                }
                if (!lateRegistration) {
                    responses.remove(0).callback(response);
                }
                if (!plugin.workers.isEmpty()) {
                    plugin.workers.remove(0).run();
                }
                assertEquals(reuse ? 1 : 2, observers.size());
                if (!reuse) {
                    updater.setNextBundle("bundleB002");
                    assertTrue(updater.directUpdate);
                } else if (expire || reuseAfterRetry || retryDuringCheck) {
                    assertFalse("Reusing work must not refresh its expired or retry-deferred install plan", updater.directUpdate);
                }
                if (reuseAfterRetry || retryDuringCheck) {
                    assertEquals(
                        "Each check must be released before the retry settles",
                        reuseAfterRetry ? 2 : 1,
                        ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("appReady"::equals).count()
                    );
                    assertNull(getPrivateField(plugin, "backgroundDownloadTask"));
                    assertFalse(plugin.hasSplashscreenTimeoutScheduledForTesting());
                }
            }
            Object owningTask = getPrivateField(plugin, "backgroundDownloadTask");
            if ("deferred-success".equals(outcome)) {
                ((Runnable) getPrivateField(plugin, "splashscreenTimeoutRunnable")).run();
            }
            final Object owningDeadline = getPrivateField(plugin, "splashscreenTimeoutRunnable");
            final boolean owningDirectUpdate = updater.directUpdate;
            Object owningContext = getPrivateField(plugin, "backgroundDownloadContext");
            final long readyEventsBeforeCompletion = ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames
                .stream()
                .filter("appReady"::equals)
                .count();
            doReturn(null).when(updater).context();
            final Path staging = updater.documentsDir.toPath().resolve("old-staging");
            Files.createDirectories(staging);
            staging.toFile().deleteOnExit();
            Files.write(staging.resolve("index.html"), "old update".getBytes(StandardCharsets.UTF_8)).toFile().deleteOnExit();
            final androidx.work.WorkInfo work = mock(androidx.work.WorkInfo.class);
            when(work.getProgress()).thenReturn(androidx.work.Data.EMPTY);
            when(work.getRunAttemptCount()).thenReturn(1);
            when(work.getState()).thenReturn(
                "retry".equals(outcome)
                    ? androidx.work.WorkInfo.State.ENQUEUED
                    : outcome.endsWith("failure")
                      ? androidx.work.WorkInfo.State.FAILED
                      : cancelled
                        ? androidx.work.WorkInfo.State.CANCELLED
                        : androidx.work.WorkInfo.State.SUCCEEDED
            );
            when(work.getOutputData()).thenReturn(
                new androidx.work.Data.Builder()
                    .putString(DownloadService.FILEDEST, "old-staging")
                    .putString(DownloadService.VERSION, "old-download")
                    .putBoolean(DownloadService.IS_MANIFEST, true)
                    .putString(DownloadService.SESSIONKEY, "")
                    .putString(DownloadService.CHECKSUM, "")
                    .build()
            );
            observers.get(0).onChanged(List.of(work));
            if (checkAfterDispatch) {
                assertEquals(1, plugin.workers.size());
                invokeSupersedingBackgroundDownload(plugin);
                // Keep the completion worker pending while the follow-up check starts.
                plugin.workers.remove(1).run();
                owningTask = getPrivateField(plugin, "backgroundDownloadTask");
                owningContext = getPrivateField(plugin, "backgroundDownloadContext");
            }
            if (outcome.endsWith("success")) {
                assertTrue(new File(updater.documentsDir, "versions/" + ids.get(0) + "/index.html").exists());
                assertEquals(BundleStatus.PENDING, updater.getBundleInfo(ids.get(0)).getStatus());
            }
            while (!plugin.workers.isEmpty()) {
                plugin.workers.remove(0).run();
            }
            if (completesInBackground) {
                assertEquals("The retained download must be installed without another lifecycle transition", 1, plugin.reloadCalls);
                assertEquals(ids.get(0), updater.getCurrentBundle().getId());
                assertNull(updater.getNextBundle());
                assertSame(owningContext, getPrivateField(plugin, "backgroundDownloadContext"));
            } else if (replacement) {
                assertEquals("A superseded download must not trigger another reload", queuedReplacement ? 0 : 1, plugin.reloadCalls);
                assertEquals(queuedReplacement ? "bundleA001" : replacementId, updater.getCurrentBundle().getId());
                if (queuedReplacement) {
                    assertNotNull(updater.getNextBundle());
                    assertEquals(replacementId, updater.getNextBundle().getId());
                } else {
                    assertNull("A superseded download must not be queued", updater.getNextBundle());
                }
                assertSame(owningTask, getPrivateField(plugin, "backgroundDownloadTask"));
                assertSame(owningContext, getPrivateField(plugin, "backgroundDownloadContext"));
                assertEquals(
                    readyEventsBeforeCompletion,
                    ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("appReady"::equals).count()
                );
            } else if (failedFollowUp) {
                assertEquals("A retained download must not reload the foreground app", 0, plugin.reloadCalls);
                assertEquals("bundleA001", updater.getCurrentBundle().getId());
                assertNotNull("A follow-up check must not orphan the admitted download", updater.getNextBundle());
                final String expectedNext = existingQueue ? "bundleB002" : ids.get(0);
                assertEquals(expectedNext, updater.getNextBundle().getId());
                assertSame(owningTask, getPrivateField(plugin, "backgroundDownloadTask"));
                assertSame(owningContext, getPrivateField(plugin, "backgroundDownloadContext"));
                assertSame(owningDeadline, getPrivateField(plugin, "splashscreenTimeoutRunnable"));
                assertEquals(owningDirectUpdate, updater.directUpdate);
                assertEquals(
                    "The retained completion must not release the newer check",
                    readyEventsBeforeCompletion,
                    ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("appReady"::equals).count()
                );
                if (pendingFollowUp) {
                    if (rejectedReplacement) {
                        doReturn(context).when(updater).context();
                        pendingReplacement.get().run();
                        doReturn(null).when(updater).context();
                        assertTrue(plugin.hasNotifiedEvent("downloadFailed"));
                        while (!plugin.workers.isEmpty()) plugin.workers.remove(0).run();
                    } else responses.remove(0).callback(failedCheck);
                    assertEquals(expectedNext, updater.getNextBundle().getId());
                }
                assertEquals(1, ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("appReady"::equals).count());
                plugin.appMovedToBackground();
                plugin.workers.remove(0).run();
                assertEquals(1, plugin.reloadCalls);
                assertEquals(expectedNext, updater.getCurrentBundle().getId());
                assertNull(updater.getNextBundle());
            } else if (newer && !reuse) {
                assertEquals("An old download must not reload the active bundle", 0, plugin.reloadCalls);
                assertEquals("bundleA001", updater.getCurrentBundle().getId());
                assertEquals("bundleB002", updater.getNextBundle().getId());
                assertSame(owningTask, getPrivateField(plugin, "backgroundDownloadTask"));
                assertSame(owningDeadline, getPrivateField(plugin, "splashscreenTimeoutRunnable"));
                assertEquals(owningDirectUpdate, updater.directUpdate);
                assertFalse(plugin.hasNotifiedEvent("appReady"));
                if (cancelled) verify(splash, never()).invoke(eq("hide"), any(PluginCall.class));
                final Path newerStaging = updater.documentsDir.toPath().resolve("new-staging");
                Files.createDirectories(newerStaging);
                newerStaging.toFile().deleteOnExit();
                Files.write(newerStaging.resolve("index.html"), "new update".getBytes(StandardCharsets.UTF_8)).toFile().deleteOnExit();
                when(work.getState()).thenReturn(androidx.work.WorkInfo.State.SUCCEEDED);
                when(work.getOutputData()).thenReturn(
                    new androidx.work.Data.Builder()
                        .putString(DownloadService.FILEDEST, "new-staging")
                        .putString(DownloadService.VERSION, "new-download")
                        .putBoolean(DownloadService.IS_MANIFEST, true)
                        .putString(DownloadService.SESSIONKEY, "")
                        .putString(DownloadService.CHECKSUM, "")
                        .build()
                );
                observers.get(1).onChanged(List.of(work));
                plugin.workers.remove(0).run();
                if ("deferred-success".equals(outcome)) {
                    assertEquals(ids.get(1), updater.getNextBundle().getId());
                    plugin.appMovedToBackground();
                    plugin.workers.remove(0).run();
                }
                assertEquals(1, plugin.reloadCalls);
                assertEquals(ids.get(1), updater.getCurrentBundle().getId());
                assertNull(updater.getNextBundle());
            } else if (outcome.endsWith("failure") || cancelled) {
                assertEquals(0, plugin.reloadCalls);
                assertEquals("bundleA001", updater.getCurrentBundle().getId());
                assertNull(updater.getNextBundle());
                if (outcome.endsWith("failure") || cancelled) {
                    assertTrue(plugin.hasNotifiedEvent("appReady"));
                    assertNull(getPrivateField(plugin, "backgroundDownloadTask"));
                    assertFalse(updater.directUpdate);
                    if (cancelled) {
                        assertFalse(plugin.hasSplashscreenTimeoutScheduledForTesting());
                        verify(splash, times(reuseAfterRetry ? 2 : 1)).invoke(eq("hide"), any(PluginCall.class));
                    }
                    if (reuseAfterRetry || retryDuringCheck) {
                        assertEquals(
                            "Terminal completion must not repeat the retry release",
                            reuseAfterRetry ? 2 : 1,
                            ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("appReady"::equals).count()
                        );
                    }
                }
            } else if (expire || "retry".equals(outcome) || reuseAfterRetry || retryDuringCheck) {
                if ("retry".equals(outcome)) {
                    assertTrue(plugin.hasNotifiedEvent("appReady"));
                    assertFalse(updater.directUpdate);
                    when(work.getState()).thenReturn(androidx.work.WorkInfo.State.SUCCEEDED);
                    observers.get(0).onChanged(List.of(work));
                    plugin.workers.remove(0).run();
                }
                assertEquals(0, plugin.reloadCalls);
                assertEquals("bundleA001", updater.getCurrentBundle().getId());
                assertNotNull("The retained download must remain queued for background installation", updater.getNextBundle());
                assertEquals(ids.get(0), updater.getNextBundle().getId());
                plugin.appMovedToBackground();
                plugin.workers.remove(0).run();
                assertEquals(ids.get(0), updater.getCurrentBundle().getId());
                assertNull(updater.getNextBundle());
            } else {
                assertEquals(1, plugin.reloadCalls);
                assertEquals(ids.get(0), updater.getCurrentBundle().getId());
                assertNull(updater.getNextBundle());
            }
            if (lateRegistration) {
                assertEquals(
                    "Registration reuse must release the accepted check exactly once",
                    1,
                    ((TestableCapacitorUpdaterPlugin) plugin).notifiedEventNames.stream().filter("appReady"::equals).count()
                );
            }
            if (!newer || !"retry".equals(outcome)) {
                assertFalse(
                    "Terminal work must not remain reusable",
                    updater.reuseBackgroundDownload("old-download", new CapgoUpdater.BackgroundDownloadContext(100, true))
                );
            }
        }
    }

    @Test
    public void testDirectUpdateKeepsHideDeadlineDuringReload() throws Exception {
        assertDirectUpdateTimeoutOrdering(false, false);
    }

    @Test
    public void testTimedOutDirectUpdateStaysDeferredAfterBackgroundReset() throws Exception {
        assertDirectUpdateTimeoutOrdering(true, true);
    }

    @Test
    public void testTimedOutWorkerPreservesNewerDownloadState() throws Exception {
        assertDirectUpdateTimeoutOrdering(true, true, true, false);
    }

    @Test
    public void testDelayedWorkerPreservesNewerQueuedBundle() throws Exception {
        assertDirectUpdateTimeoutOrdering(true, true, true, true);
    }

    @Test
    public void testDeferredWorkerInstallsWhenAlreadyBackgrounded() throws Exception {
        assertDeferredWorkerBackgroundCompletion(true, false, false, false);
    }

    @Test
    public void testDeferredWorkerKeepsForegroundBundleQueued() throws Exception {
        assertDeferredWorkerBackgroundCompletion(false, false, false, false);
    }

    @Test
    public void testDeferredWorkerHonoursRemainingDelayInBackground() throws Exception {
        assertDeferredWorkerBackgroundCompletion(true, true, false, false);
    }

    @Test
    public void testDeferredWorkerInstallsWhenDelayClearsDuringQueueing() throws Exception {
        assertDeferredWorkerBackgroundCompletion(true, true, true, false);
    }

    @Test
    public void testStaleDeferredWorkerDoesNotInstallNewerBackgroundBundle() throws Exception {
        assertDeferredWorkerBackgroundCompletion(true, false, false, true);
    }

    private void assertDeferredWorkerBackgroundCompletion(
        final boolean background,
        final boolean delayed,
        final boolean clearDelayOnQueue,
        final boolean stale
    ) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            final DirectUpdateDispatchPlugin plugin = new DirectUpdateDispatchPlugin();
            final ArrayList<DelayCondition> conditions = new ArrayList<>();
            if (delayed) {
                conditions.add(new DelayCondition(DelayUntilNext.kill, ""));
            }
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater() {
                @Override
                public boolean setNextBundle(final String next) {
                    final boolean result = super.setNextBundle(next);
                    if (clearDelayOnQueue) {
                        conditions.clear();
                    }
                    return result;
                }
            };
            updater.simulatePendingActiveBundleOnSet = true;
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final DelayUpdateUtils delayUtils = mock(DelayUpdateUtils.class);
            when(prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]")).thenReturn("[]");
            when(delayUtils.parseDelayConditions("[]")).thenReturn(conditions);
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.configureDirectUpdateModeForTesting("onLaunch", true);
            setPrivateField(plugin, "prefs", prefs);
            setPrivateField(plugin, "delayUpdateUtils", delayUtils);
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 10_000);
            invokePrivateVoidMethod(plugin, "scheduleSplashscreenTimeout");
            final Runnable timeout = (Runnable) getPrivateField(plugin, "splashscreenTimeoutRunnable");
            final Thread owner = new Thread();
            setPrivateField(plugin, "backgroundDownloadTask", owner);
            plugin.deferDispatch = true;
            plugin.scheduleDirectUpdateFinish(new BundleInfo("download-id", "2.0.0", BundleStatus.PENDING, new Date(), "checksum"));
            final Runnable worker = plugin.dispatchedWork;
            timeout.run();
            // The background transition resets the flag and checks an empty queue before completion.
            setPrivateField(plugin, "appInBackground", background);
            if (background) {
                setPrivateField(plugin, "autoSplashscreenTimedOut", false);
                invokePrivateVoidMethod(plugin, "installNext");
            }
            assertEquals(0, updater.setCalls);
            final Thread newerTask = new Thread();
            if (stale) {
                setPrivateField(plugin, "backgroundDownloadTask", newerTask);
                updater.nextBundle = new BundleInfo("newer-id", "3.0.0", BundleStatus.PENDING, new Date(), "checksum");
            }
            plugin.deferDispatch = false;
            plugin.beforeReload = () -> assertFalse("Reload must run outside the download-state monitor", Thread.holdsLock(plugin));
            worker.run();
            final boolean installed = background && (!delayed || clearDelayOnQueue) && !stale;
            assertEquals(installed ? 1 : 0, updater.setCalls);
            assertEquals(installed, plugin.reloadCalled);
            assertEquals(0, updater.stagePendingReloadCalls);
            assertFalse(plugin.shouldUseDirectUpdateForTesting());
            if (installed) {
                assertEquals("download-id", updater.getCurrentBundle().getId());
                assertNull(updater.getNextBundle());
                assertTrue(plugin.hasNotifiedEvent("set"));
            } else {
                assertEquals(stale ? "newer-id" : "download-id", updater.getNextBundle().getId());
                assertEquals("current-id", updater.getCurrentBundle().getId());
                assertFalse(plugin.hasNotifiedEvent("set"));
            }
            if (stale) {
                assertSame(newerTask, getPrivateField(plugin, "backgroundDownloadTask"));
                assertEquals(0, updater.setNextBundleCalls);
            }
        }
    }

    private void assertDirectUpdateTimeoutOrdering(final boolean timeoutFirst, final boolean resetAfterTimeout) throws Exception {
        assertDirectUpdateTimeoutOrdering(timeoutFirst, resetAfterTimeout, false, false);
    }

    private void assertDirectUpdateTimeoutOrdering(
        final boolean timeoutFirst,
        final boolean resetAfterTimeout,
        final boolean newerDownload,
        final boolean delayed
    ) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            final DirectUpdateDispatchPlugin plugin = new DirectUpdateDispatchPlugin();
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater();
            final BundleInfo latest = new BundleInfo("download-id", "2.0.0", BundleStatus.PENDING, new Date(), "checksum");
            updater.documentsDir = createExistingBundleDirectory("capgo-direct-timeout", latest.getId()).toFile();
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final DelayUpdateUtils delayUpdateUtils = mock(DelayUpdateUtils.class);
            when(prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]")).thenReturn("[]");
            final ArrayList<DelayCondition> delayConditions = new ArrayList<>();
            if (delayed) {
                delayConditions.add(new DelayCondition(DelayUntilNext.background, ""));
            }
            when(delayUpdateUtils.parseDelayConditions("[]")).thenReturn(delayConditions);
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.configureDirectUpdateModeForTesting("onLaunch", false);
            setPrivateField(plugin, "prefs", prefs);
            setPrivateField(plugin, "delayUpdateUtils", delayUpdateUtils);
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 10_000);
            plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
            final Runnable timeout = (Runnable) getPrivateField(plugin, "splashscreenTimeoutRunnable");
            assertNotNull(timeout);
            final Thread originalTask = new Thread();
            final Thread newerTask = new Thread();
            setPrivateField(plugin, "backgroundDownloadTask", originalTask);
            setPrivateField(plugin, "downloadStartTimeMs", 100L);
            plugin.deferDispatch = true;
            plugin.scheduleDirectUpdateFinish(latest);
            assertNotNull(plugin.dispatchedWork);
            assertFalse(plugin.reloadCalled);
            if (timeoutFirst) {
                timeout.run();
                if (resetAfterTimeout) {
                    // The background handler resets this flag before the queued worker resumes.
                    setPrivateField(plugin, "autoSplashscreenTimedOut", false);
                    if (newerDownload) {
                        setPrivateField(plugin, "backgroundDownloadTask", newerTask);
                        setPrivateField(plugin, "downloadStartTimeMs", 200L);
                        updater.directUpdate = true;
                        updater.nextBundle = new BundleInfo("newer-id", "3.0.0", BundleStatus.PENDING, new Date(), "newer-checksum");
                        plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
                    }
                }
            } else {
                plugin.beforeReload = () -> {
                    timeout.run();
                    try {
                        assertEquals(1, getPrivateField(plugin, "splashscreenInvocationToken"));
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                };
            }
            plugin.dispatchedWork.run();
            assertEquals(!timeoutFirst, plugin.reloadCalled);
            assertEquals(timeoutFirst ? 0 : 1, updater.stagePendingReloadCalls);
            assertEquals(timeoutFirst ? 0 : 1, updater.finalizePendingReloadCalls);
            assertEquals(!resetAfterTimeout, getPrivateField(plugin, "autoSplashscreenTimedOut"));
            if (newerDownload) {
                assertSame(newerTask, getPrivateField(plugin, "backgroundDownloadTask"));
                assertEquals(200L, getPrivateField(plugin, "downloadStartTimeMs"));
                assertTrue(updater.directUpdate);
                assertTrue(plugin.hasSplashscreenTimeoutScheduledForTesting());
                assertFalse(plugin.hasNotifiedEvent("appReady"));
            } else {
                assertFalse(plugin.hasSplashscreenTimeoutScheduledForTesting());
                if (timeoutFirst) {
                    assertNull(getPrivateField(plugin, "backgroundDownloadTask"));
                    assertEquals(0L, getPrivateField(plugin, "downloadStartTimeMs"));
                }
            }
            if (newerDownload) {
                assertEquals("newer-id", updater.getNextBundle().getId());
                assertEquals(0, updater.setNextBundleCalls);
            } else if (timeoutFirst) {
                assertEquals("download-id", updater.lastSetNextBundleId);
                assertEquals("download-id", updater.getNextBundle().getId());
            } else {
                assertEquals(1, updater.setNextBundleCalls);
                assertNull(updater.lastSetNextBundleId);
                assertNull(updater.getNextBundle());
            }
        }
    }

    @Test
    public void testCachedDirectUpdateDefersWhenTimeoutWinsDuringDelayCheck() throws Exception {
        assertExistingDirectUpdateTimeout(false, true, false);
    }

    @Test
    public void testCachedDirectUpdateKeepsHideDeadlineDuringReload() throws Exception {
        assertExistingDirectUpdateTimeout(false, false, false);
    }

    @Test
    public void testBuiltinDirectUpdateKeepsHideDeadlineDuringReload() throws Exception {
        assertExistingDirectUpdateTimeout(true, false, false);
    }

    @Test
    public void testBuiltinResponseStaysDeferredAfterTimeoutAndBackgroundReset() throws Exception {
        assertExistingDirectUpdateTimeout(true, true, true);
    }

    @Test
    public void testCachedResponseStaysDeferredAfterTimeoutAndBackgroundReset() throws Exception {
        assertExistingDirectUpdateTimeout(false, true, true);
    }

    private void assertExistingDirectUpdateTimeout(
        final boolean builtin,
        final boolean timeoutFirst,
        final boolean resetAfterTimeout
    ) throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);
            final DirectUpdateDispatchPlugin plugin = new DirectUpdateDispatchPlugin();
            final BundleInfo latest = new BundleInfo("cached-id", "2.0.0", BundleStatus.SUCCESS, new Date(), "checksum");
            final Runnable[] deadlineCallback = new Runnable[1];
            final ResetTrackingCapgoUpdater updater = new ResetTrackingCapgoUpdater() {
                @Override
                public void getLatest(final String updateUrl, final String channel, final Callback callback) {
                    if (resetAfterTimeout) {
                        deadlineCallback[0].run();
                        try {
                            setPrivateField(plugin, "autoSplashscreenTimedOut", false);
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        }
                    }
                    final Map<String, Object> response = new HashMap<>();
                    response.put("version", builtin ? "builtin" : "2.0.0");
                    response.put("url", "https://example.com/update.zip");
                    response.put("checksum", "checksum");
                    callback.callback(response);
                }

                @Override
                public BundleInfo getBundleInfoByName(final String version) {
                    return latest;
                }
            };
            updater.documentsDir = createExistingBundleDirectory("capgo-cached-timeout", latest.getId()).toFile();
            final SharedPreferences prefs = mock(SharedPreferences.class);
            final DelayUpdateUtils delayUpdateUtils = mock(DelayUpdateUtils.class);
            when(prefs.getString(DelayUpdateUtils.DELAY_CONDITION_PREFERENCES, "[]")).thenReturn("[]");
            when(delayUpdateUtils.parseDelayConditions("[]")).thenAnswer((invocation) -> {
                if (timeoutFirst && !resetAfterTimeout) {
                    deadlineCallback[0].run();
                }
                return new ArrayList<>();
            });
            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));
            plugin.setAutoUpdateModeForTesting("onLaunch");
            setPrivateField(plugin, "prefs", prefs);
            setPrivateField(plugin, "delayUpdateUtils", delayUpdateUtils);
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 10_000);
            plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
            deadlineCallback[0] = (Runnable) getPrivateField(plugin, "splashscreenTimeoutRunnable");
            assertNotNull(deadlineCallback[0]);
            if (!timeoutFirst) {
                plugin.beforeReload = () -> {
                    deadlineCallback[0].run();
                    // A claimed install must not be converted to a deferred download.
                    assertTrue(plugin.implementation.directUpdate);
                };
            }
            updater.directUpdate = true;
            invokeBackgroundDownload(plugin);
            assertEquals(!timeoutFirst, plugin.reloadCalled);
            assertFalse(plugin.hasNotifiedEvent("downloadFailed"));
            if (timeoutFirst) {
                assertEquals(0, updater.setCalls);
                assertFalse(updater.prepareResetStateForTransitionCalled);
                assertEquals(builtin ? BundleInfo.ID_BUILTIN : latest.getId(), updater.lastSetNextBundleId);
            } else {
                assertEquals(builtin ? 0 : 1, updater.setCalls);
                assertEquals(builtin, updater.prepareResetStateForTransitionCalled);
            }
        }
    }

    @Test
    public void testReloadUsesBackgroundDispatchPath() {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));

            final ReloadDispatchPlugin plugin = new ReloadDispatchPlugin();
            final ReloadCapgoUpdater updater = new ReloadCapgoUpdater();
            final PluginCall call = mock(PluginCall.class);

            plugin.implementation = updater;
            plugin.setLoggerForTesting(mock(Logger.class));

            plugin.reload(call);

            assertTrue(plugin.startNewThreadCalled);
            assertTrue(plugin.reloadCalled);
            verify(call).resolve();
        }
    }

    @Test
    public void testShowSplashscreenDisablesPluginAutoHide() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final PluginHandle splashScreenPlugin = mock(PluginHandle.class);

            when(bridge.getPlugin("SplashScreen")).thenReturn(splashScreenPlugin);

            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            invokePrivateVoidMethod(plugin, "showSplashscreenNow");

            final ArgumentCaptor<PluginCall> callCaptor = ArgumentCaptor.forClass(PluginCall.class);
            verify(splashScreenPlugin).invoke(eq("show"), callCaptor.capture());
            callCaptor.getValue().resolve();
            assertEquals(Boolean.FALSE, callCaptor.getValue().getBoolean("autoHide"));
            assertEquals("show", callCaptor.getValue().getMethodName());
        }
    }

    @Test
    public void testStaleSplashscreenRetryTokenSkipsInvocation() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            final Looper mainLooper = mock(Looper.class);
            looperMock.when(Looper::getMainLooper).thenReturn(mainLooper);
            looperMock.when(Looper::myLooper).thenReturn(mainLooper);

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final Bridge bridge = mock(Bridge.class);
            final PluginHandle splashScreenPlugin = mock(PluginHandle.class);

            when(bridge.getPlugin("SplashScreen")).thenReturn(splashScreenPlugin);

            plugin.setBridge(bridge);
            plugin.setLoggerForTesting(mock(Logger.class));

            invokePrivateVoidMethod(plugin, "showSplashscreenNow");
            assertFalse(plugin.isCurrentSplashscreenInvocationTokenForTesting(0));

            invokePrivateSplashMethod(plugin, "hide", new JSObject(), 1, 0);

            verify(splashScreenPlugin, never()).invoke(eq("hide"), any(PluginCall.class));
        }
    }

    @Test
    public void testReadySplashRetrySkipsNewerCheck() throws Exception {
        assertSplashRetryReadinessOwnership("owned", true);
    }

    @Test
    public void testContextlessReadySplashRetrySkipsNewerCheck() throws Exception {
        assertSplashRetryReadinessOwnership("contextless", true);
    }

    @Test
    public void testReadySplashRetryStillHidesForCurrentCheck() throws Exception {
        assertSplashRetryReadinessOwnership("owned", false);
    }

    @Test
    public void testDeadlineSplashRetryRemainsIndependentOfReadiness() throws Exception {
        assertSplashRetryReadinessOwnership("deadline", true);
    }

    private void assertSplashRetryReadinessOwnership(final String kind, final boolean replaceCheck) throws Exception {
        try (
            MockedStatic<Looper> loopers = mockStatic(Looper.class);
            MockedConstruction<Handler> handlers = mockConstruction(Handler.class)
        ) {
            final Looper main = mock(Looper.class);
            loopers.when(Looper::getMainLooper).thenReturn(main);
            loopers.when(Looper::myLooper).thenReturn(main);
            final CapgoUpdater updater = spy(persistentQueuedInstallUpdater());
            doNothing().when(updater).getLatest(any(), isNull(), any(Callback.class));
            final QueuedInstallPlugin plugin = queuedInstallPlugin(updater, new ArrayList<>());
            plugin.setAutoUpdateModeForTesting("always");
            setPrivateField(plugin, "autoSplashscreen", true);
            setPrivateField(plugin, "autoSplashscreenTimeout", 10_000);
            final Bridge bridge = mock(Bridge.class);
            final PluginHandle splash = mock(PluginHandle.class);
            plugin.setBridge(bridge);
            final List<Runnable> delayed = new ArrayList<>();
            final Handler handler = (Handler) getPrivateField(plugin, "mainHandler");
            doAnswer((inv) -> {
                delayed.add(inv.getArgument(0));
                return true;
            })
                .when(handler)
                .postDelayed(any(Runnable.class), anyLong());
            invokeBackgroundDownload(plugin);
            plugin.workers.remove(0).run();
            if ("deadline".equals(kind)) {
                plugin.scheduleLaunchSplashscreenTimeoutIfNeededForTesting();
                final Runnable deadline = (Runnable) getPrivateField(plugin, "splashscreenTimeoutRunnable");
                delayed.clear();
                deadline.run();
            } else if ("contextless".equals(kind)) {
                invokeSendReadyToJs(plugin, updater.getCurrentBundle(), "legacy ready");
            } else {
                plugin.emitLaunchDownloadReady(
                    updater.getCurrentBundle(),
                    "ready",
                    (CapgoUpdater.BackgroundDownloadContext) getPrivateField(plugin, "backgroundDownloadContext")
                );
            }
            assertEquals(1, delayed.size());
            final Runnable retry = delayed.remove(0);
            if (replaceCheck) {
                invokeSupersedingBackgroundDownload(plugin);
                plugin.workers.remove(0).run();
            }
            final Object latestContext = getPrivateField(plugin, "backgroundDownloadContext");
            when(bridge.getPlugin("SplashScreen")).thenReturn(splash);
            retry.run();
            verify(splash, times(!replaceCheck || "deadline".equals(kind) ? 1 : 0)).invoke(eq("hide"), any(PluginCall.class));
            assertSame(latestContext, getPrivateField(plugin, "backgroundDownloadContext"));
            assertTrue(delayed.isEmpty());
        }
    }

    @Test
    public void testZipEntryRejectsSiblingPrefixPathTraversal() throws Exception {
        final Path documentsDir = Files.createTempDirectory("capgo-zip-path");
        documentsDir.toFile().deleteOnExit();
        final Path zipPath = createZipWithEntry("../bundle-evil/pwned.txt");
        final Path escapedPath = documentsDir.resolve("bundle-evil").resolve("pwned.txt");

        final CapgoUpdater updater = new StatsIgnoringCapgoUpdater();
        updater.documentsDir = documentsDir.toFile();

        assertThrows(IOException.class, () -> invokeUnzip(updater, "bundle-id", zipPath, "bundle"));
        assertFalse(Files.exists(escapedPath));
    }

    @Test
    public void testUnzipNeverCreatesSymlinksOrEscapesThroughSymlinkChains() throws Exception {
        final Path parentDir = Files.createTempDirectory("capgo-zip-symlink-chain");
        final Path documentsDir = Files.createDirectories(parentDir.resolve("documents"));
        final Path zipPath = createZipWithSymlinkEntries(
            new String[][] {
                { "index.html", "<html></html>" },
                { "m", "." },
                { "l", "m/.." },
                { "abs", "/" },
                { "l/x", "owned" }
            },
            new HashSet<>(Arrays.asList("m", "l", "abs"))
        );

        final CapgoUpdater updater = new StatsIgnoringCapgoUpdater();
        updater.documentsDir = documentsDir.toFile();

        // Symlink entries are written as regular files, so "l/x" has a file as parent and extraction fails.
        assertThrows(IOException.class, () -> invokeUnzip(updater, "bundle-id", zipPath, "bundle"));
        assertFalse(Files.exists(parentDir.resolve("x")));
        assertFalse(Files.exists(documentsDir.resolve("x")));
        final Path bundleDir = documentsDir.resolve("bundle");
        for (final String name : new String[] { "m", "l", "abs" }) {
            final Path extracted = bundleDir.resolve(name);
            if (Files.exists(extracted, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                assertFalse(name + " must not be extracted as a symlink", Files.isSymbolicLink(extracted));
            }
        }
    }

    @Test
    public void testUnzipWritesSymlinkEntriesAsRegularFilesInsideTheBundle() throws Exception {
        final Path parentDir = Files.createTempDirectory("capgo-zip-symlink-file");
        final Path documentsDir = Files.createDirectories(parentDir.resolve("documents"));
        final Path zipPath = createZipWithSymlinkEntries(
            new String[][] {
                { "index.html", "<html></html>" },
                { "assets/link", "../../../../etc/hosts" }
            },
            new HashSet<>(Arrays.asList("assets/link"))
        );

        final CapgoUpdater updater = new StatsIgnoringCapgoUpdater();
        updater.documentsDir = documentsDir.toFile();

        final File extractedDir = invokeUnzip(updater, "bundle-id", zipPath, "bundle");
        final Path link = extractedDir.toPath().resolve("assets/link");
        assertFalse(Files.isSymbolicLink(link));
        assertEquals("../../../../etc/hosts", new String(Files.readAllBytes(link), StandardCharsets.UTF_8));
    }

    @Test
    public void testManifestBuiltinStripsBrotliSuffixBeforeResolvingPath() throws Exception {
        final Path builtinFolder = Files.createTempDirectory("capgo-builtin");
        try {
            final File resolved = DownloadService.resolveManifestBuiltinFile(builtinFolder.toFile(), "background-runner.js.br");
            assertEquals("background-runner.js", resolved.getName());
        } finally {
            Files.deleteIfExists(builtinFolder);
        }
    }

    @Test
    public void testBuiltinAssetPathUsesApkPublicFolderAndStripsBrotli() throws Exception {
        assertEquals("public/background-runner.js", DownloadService.resolveBuiltinAssetPath("background-runner.js.br"));
        assertEquals("public/assets/app.js", DownloadService.resolveBuiltinAssetPath("assets/app.js.br"));
        assertEquals("public/index.html", DownloadService.resolveBuiltinAssetPath("index.html"));
    }

    @Test
    public void testBuiltinAssetPathRejectsPathTraversal() {
        assertThrows(IOException.class, () -> DownloadService.resolveBuiltinAssetPath("../secret.js"));
        assertThrows(IOException.class, () -> DownloadService.resolveBuiltinAssetPath("assets/../../secret.js"));
    }

    @Test
    public void testCopyStreamIfChecksumMatchesReusesMatchingBuiltinBytes() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        final Path destDir = Files.createTempDirectory("capgo-builtin-copy");
        destDir.toFile().deleteOnExit();
        final File dest = destDir.resolve("index.js").toFile();
        final byte[] content = "store builtin js".getBytes(StandardCharsets.UTF_8);
        final File hashSource = destDir.resolve("source.js").toFile();
        Files.write(hashSource.toPath(), content);
        final String hash = CryptoCipher.calcChecksum(hashSource);

        assertTrue(DownloadService.copyStreamIfChecksumMatches(new ByteArrayInputStream(content), dest, hash));
        assertEquals("store builtin js", new String(Files.readAllBytes(dest.toPath()), StandardCharsets.UTF_8));
        assertEquals(0, leftoverAssetTemps(dest));
    }

    @Test
    public void testCopyStreamIfChecksumMatchesAcceptsOneCharacterDestName() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        final Path destDir = Files.createTempDirectory("capgo-builtin-short");
        destDir.toFile().deleteOnExit();
        final File dest = destDir.resolve("a").toFile();
        final byte[] content = "short name".getBytes(StandardCharsets.UTF_8);
        final File hashSource = destDir.resolve("source").toFile();
        Files.write(hashSource.toPath(), content);
        final String hash = CryptoCipher.calcChecksum(hashSource);

        assertTrue(DownloadService.copyStreamIfChecksumMatches(new ByteArrayInputStream(content), dest, hash));
        assertEquals("short name", new String(Files.readAllBytes(dest.toPath()), StandardCharsets.UTF_8));
        assertEquals(0, leftoverAssetTemps(dest));
    }

    @Test
    public void testCopyStreamIfChecksumMatchesLeavesMissingDestOnMismatch() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        final Path destDir = Files.createTempDirectory("capgo-builtin-mismatch");
        destDir.toFile().deleteOnExit();
        final File dest = destDir.resolve("index.js").toFile();
        final byte[] content = "store builtin js".getBytes(StandardCharsets.UTF_8);

        assertFalse(DownloadService.copyStreamIfChecksumMatches(new ByteArrayInputStream(content), dest, "deadbeef"));
        assertFalse(dest.exists());
        assertEquals(0, leftoverAssetTemps(dest));
    }

    @Test
    public void testCopyStreamIfChecksumMatchesKeepsExistingDestOnMismatch() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        final Path destDir = Files.createTempDirectory("capgo-builtin-keep");
        destDir.toFile().deleteOnExit();
        final File dest = destDir.resolve("index.js").toFile();
        Files.write(dest.toPath(), "already downloaded".getBytes(StandardCharsets.UTF_8));
        final byte[] content = "store builtin js".getBytes(StandardCharsets.UTF_8);

        assertFalse(DownloadService.copyStreamIfChecksumMatches(new ByteArrayInputStream(content), dest, "deadbeef"));
        assertEquals("already downloaded", new String(Files.readAllBytes(dest.toPath()), StandardCharsets.UTF_8));
        assertEquals(0, leftoverAssetTemps(dest));
    }

    @Test
    public void testTryCopyBuiltinFileCopiesWhenChecksumMatches() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        final Path destDir = Files.createTempDirectory("capgo-builtin-file");
        destDir.toFile().deleteOnExit();
        final File source = destDir.resolve("source.js").toFile();
        final File dest = destDir.resolve("index.js").toFile();
        final byte[] content = "disk builtin js".getBytes(StandardCharsets.UTF_8);
        Files.write(source.toPath(), content);
        final String hash = CryptoCipher.calcChecksum(source);

        assertTrue(DownloadService.tryCopyBuiltinFile(source, dest, hash));
        assertEquals("disk builtin js", new String(Files.readAllBytes(dest.toPath()), StandardCharsets.UTF_8));
        assertFalse(DownloadService.tryCopyBuiltinFile(source, dest, "deadbeef"));
        assertEquals("disk builtin js", new String(Files.readAllBytes(dest.toPath()), StandardCharsets.UTF_8));
        assertFalse(DownloadService.tryCopyBuiltinFile(destDir.resolve("missing.js").toFile(), dest, hash));
    }

    @Test
    public void applyHttpTimeoutsUpdatesSharedClientAndIgnoresNoops() {
        final int original = DownloadService.httpTimeoutMs();
        try {
            DownloadService.applyHttpTimeouts(15_000);
            assertEquals(15_000, DownloadService.httpTimeoutMs());
            assertEquals(15_000, DownloadService.sharedClient.connectTimeoutMillis());
            assertEquals(15_000, DownloadService.sharedClient.readTimeoutMillis());
            assertEquals(15_000, DownloadService.sharedClient.writeTimeoutMillis());
            final OkHttpClient beforeNoop = DownloadService.sharedClient;
            DownloadService.applyHttpTimeouts(15_000);
            assertSame(beforeNoop, DownloadService.sharedClient);
            assertEquals(15_000, DownloadService.sharedClient.connectTimeoutMillis());
        } finally {
            DownloadService.applyHttpTimeouts(original);
        }
    }

    @Test
    public void testManifestRejectsPlainAndBrotliTargetCollision() throws Exception {
        final Path destFolder = Files.createTempDirectory("capgo-manifest-dup");
        destFolder.toFile().deleteOnExit();
        final HashSet<String> seen = new HashSet<>();
        final File plain = DownloadService.resolveManifestTargetFile(destFolder.toFile(), "assets/app.js");
        final File brotli = DownloadService.resolveManifestTargetFile(destFolder.toFile(), "assets/app.js.br");

        assertEquals(plain.getCanonicalFile(), brotli.getCanonicalFile());
        assertTrue(DownloadService.rememberManifestTarget(seen, plain));
        assertFalse(DownloadService.rememberManifestTarget(seen, brotli));
    }

    @Test
    public void testManifestTargetRejectsPathTraversalAfterBrotliSuffixIsRemoved() throws Exception {
        final Path documentsDir = Files.createTempDirectory("capgo-manifest-path");
        documentsDir.toFile().deleteOnExit();
        final Path destFolder = documentsDir.resolve("bundle");
        Files.createDirectories(destFolder);

        assertThrows(IOException.class, () -> DownloadService.resolveManifestTargetFile(destFolder.toFile(), "../bundle-evil/app.js.br"));
        assertFalse(Files.exists(documentsDir.resolve("bundle-evil")));
    }

    @Test
    public void testManifestTargetAllowsNestedBrotliFileInsideBundle() throws Exception {
        final Path documentsDir = Files.createTempDirectory("capgo-manifest-valid");
        documentsDir.toFile().deleteOnExit();
        final Path destFolder = documentsDir.resolve("bundle");
        Files.createDirectories(destFolder);

        final File resolved = DownloadService.resolveManifestTargetFile(destFolder.toFile(), "assets/app.js.br");

        assertEquals(destFolder.resolve("assets").resolve("app.js").toFile().getCanonicalFile(), resolved);
    }

    @Test
    public void testResolvePathInsideDirectoryRejectsAbsolutePaths() throws Exception {
        final Path base = Files.createTempDirectory("capgo-abs-path");
        base.toFile().deleteOnExit();

        assertThrows(IOException.class, () -> CapgoUpdater.resolvePathInsideDirectory(base.toFile(), "/etc/passwd"));
    }

    @Test
    public void testResolvePathInsideDirectoryRejectsBackslashes() throws Exception {
        final Path base = Files.createTempDirectory("capgo-backslash-path");
        base.toFile().deleteOnExit();

        assertThrows(IOException.class, () -> CapgoUpdater.resolvePathInsideDirectory(base.toFile(), "assets\\app.js"));
    }

    @Test
    public void testResolvePathInsideDirectoryRejectsNullBytes() throws Exception {
        final Path base = Files.createTempDirectory("capgo-null-path");
        base.toFile().deleteOnExit();

        assertThrows(IOException.class, () -> CapgoUpdater.resolvePathInsideDirectory(base.toFile(), "assets\0app.js"));
    }

    @Test
    public void testResolvePathInsideDirectoryRejectsDotDotSegments() throws Exception {
        final Path base = Files.createTempDirectory("capgo-dotdot-path");
        base.toFile().deleteOnExit();

        assertThrows(IOException.class, () -> CapgoUpdater.resolvePathInsideDirectory(base.toFile(), "assets/../../secret.js"));
        assertThrows(IOException.class, () -> CapgoUpdater.resolvePathInsideDirectory(base.toFile(), "../secret.js"));
    }

    @Test
    public void testResolvePathInsideDirectoryRejectsDotAsBaseDirectory() throws Exception {
        final Path base = Files.createTempDirectory("capgo-dot-path");
        base.toFile().deleteOnExit();

        assertThrows(IOException.class, () -> CapgoUpdater.resolvePathInsideDirectory(base.toFile(), "."));
    }

    @Test
    public void testResolvePathInsideDirectoryAllowsNestedRelativePath() throws Exception {
        final Path base = Files.createTempDirectory("capgo-nested-path");
        base.toFile().deleteOnExit();

        final File resolved = CapgoUpdater.resolvePathInsideDirectory(base.toFile(), "assets/app.js");

        assertEquals(base.resolve("assets").resolve("app.js").toFile().getCanonicalFile(), resolved);
    }

    @Test
    public void buildUserAgentStripsNonIsoCharacters() {
        String ua = DownloadService.buildUserAgent("com.example.тест", "1.2.3🔥", "Android 14 😊");
        assertEquals("CapacitorUpdater/1.2.3 (com.example.) android/Android 14", ua);
    }

    @Test
    public void buildUserAgentFallsBackToUnknown() {
        String ua = DownloadService.buildUserAgent("", "", "");
        assertEquals("CapacitorUpdater/unknown (unknown) android/unknown", ua);
    }

    @Test
    public void persistDefaultChannelFromResponseStoresServerChannel() {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(editor.putString("CapacitorUpdater.defaultChannel", "company-a")).thenReturn(editor);

        updater.persistDefaultChannelFromResponse(
            " company-a ",
            "ok",
            editor,
            "CapacitorUpdater.defaultChannel",
            "CapacitorUpdater.defaultChannelFromSetChannel",
            ""
        );

        assertEquals("company-a", updater.defaultChannel);
        verify(editor).putString("CapacitorUpdater.defaultChannel", "company-a");
        verify(editor).apply();
    }

    @Test
    public void defaultChannelCleanupRunsWhenPersistenceDisabledDuringNativeBuildCleanup() {
        assertTrue(CapacitorUpdaterPlugin.shouldClearPersistedDefaultChannel(false, true, true, false));
    }

    @Test
    public void defaultChannelCleanupRunsForRestoredSameVersionReinstall() {
        assertTrue(CapacitorUpdaterPlugin.shouldClearPersistedDefaultChannel(false, false, false, true));
    }

    @Test
    public void defaultChannelCleanupKeepsChannelWhenPersistenceEnabled() {
        assertFalse(CapacitorUpdaterPlugin.shouldClearPersistedDefaultChannel(true, true, true, true));
    }

    @Test
    public void defaultChannelCleanupKeepsChannelWhenNativeBuildDoesNotChange() {
        assertFalse(CapacitorUpdaterPlugin.shouldClearPersistedDefaultChannel(false, true, false, false));
    }

    @Test
    public void defaultChannelCleanupKeepsChannelWhenNativeCleanupIsDisabled() {
        assertFalse(CapacitorUpdaterPlugin.shouldClearPersistedDefaultChannel(false, false, true, false));
    }

    @Test
    public void defaultChannelCleanupClearsRestoredPreviewSnapshot() {
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(editor.commit()).thenReturn(true);

        assertTrue(CapacitorUpdaterPlugin.clearPersistedDefaultChannel(editor));

        verify(editor).remove("CapacitorUpdater.defaultChannel");
        verify(editor).remove("CapacitorUpdater.previewPreviousDefaultChannel");
        verify(editor).remove("CapacitorUpdater.previewPreviousDefaultChannelWasSet");
        verify(editor).commit();
    }

    @Test
    public void defaultChannelCleanupFailurePreservesInstallMarkerRetry() throws IOException {
        final File marker = File.createTempFile("capgo-install-marker", ".tmp");
        marker.deleteOnExit();

        assertTrue(marker.exists());
        assertTrue(CapacitorUpdaterPlugin.invalidateDefaultChannelInstallMarker(marker));
        assertTrue(CapacitorUpdaterPlugin.isRestoredReinstall(marker, true));
    }

    @Test
    public void defaultChannelInstallMarkerFailureIsHandledOnce() throws IOException {
        final File nonDirectory = File.createTempFile("capgo-install-marker-parent", ".tmp");
        nonDirectory.deleteOnExit();
        final File marker = new File(nonDirectory, "marker");
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        final Logger logger = mock(Logger.class);
        when(editor.commit()).thenReturn(true);

        assertTrue(CapacitorUpdaterPlugin.isRestoredReinstall(marker, true));
        CapacitorUpdaterPlugin.prepareDefaultChannelInstallMarker(marker, true, editor, logger);

        verify(editor).remove("CapacitorUpdater.defaultChannelInstallMarkerCreated");
        verify(editor).commit();
        assertFalse(CapacitorUpdaterPlugin.isRestoredReinstall(marker, false));
    }

    @Test
    public void persistDefaultChannelFromResponseIgnoresBuiltinVersionName() {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        updater.defaultChannel = "stable";

        updater.persistDefaultChannelFromResponse(
            "builtin",
            "ok",
            editor,
            "CapacitorUpdater.defaultChannel",
            "CapacitorUpdater.defaultChannelFromSetChannel",
            ""
        );

        assertEquals("stable", updater.defaultChannel);
        verify(editor, never()).putString(anyString(), anyString());
        verify(editor, never()).apply();
    }

    @Test
    public void persistDefaultChannelFromResponseIgnoresDefaultStatus() {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        updater.defaultChannel = "dev";

        updater.persistDefaultChannelFromResponse(
            "production",
            "default",
            editor,
            "CapacitorUpdater.defaultChannel",
            "CapacitorUpdater.defaultChannelFromSetChannel",
            "stable"
        );

        assertEquals("dev", updater.defaultChannel);
        verify(editor, never()).putString(anyString(), anyString());
        verify(editor, never()).putBoolean(anyString(), anyBoolean());
        verify(editor, never()).remove(anyString());
        verify(editor, never()).apply();
    }

    @Test
    public void persistDefaultChannelFromResponseClearsStaleDefaultFallback() {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(editor.remove("CapacitorUpdater.defaultChannel")).thenReturn(editor);
        when(editor.remove("CapacitorUpdater.defaultChannelFromSetChannel")).thenReturn(editor);
        updater.defaultChannel = "production";

        updater.persistDefaultChannelFromResponse(
            "production",
            "default",
            editor,
            "CapacitorUpdater.defaultChannel",
            "CapacitorUpdater.defaultChannelFromSetChannel",
            "stable"
        );

        assertEquals("stable", updater.defaultChannel);
        verify(editor).remove("CapacitorUpdater.defaultChannel");
        verify(editor).remove("CapacitorUpdater.defaultChannelFromSetChannel");
        verify(editor).apply();
        verify(editor, never()).putString(anyString(), anyString());
    }

    @Test
    public void persistDefaultChannelFromResponsePreservesSetChannelOnDefaultStatus() {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(prefs.getBoolean("CapacitorUpdater.defaultChannelFromSetChannel", false)).thenReturn(true);
        updater.prefs = prefs;
        updater.defaultChannel = "company-a";

        updater.persistDefaultChannelFromResponse(
            "company-a",
            "default",
            editor,
            "CapacitorUpdater.defaultChannel",
            "CapacitorUpdater.defaultChannelFromSetChannel",
            "stable"
        );

        assertEquals("company-a", updater.defaultChannel);
        verify(editor, never()).remove(anyString());
        verify(editor, never()).putBoolean(anyString(), anyBoolean());
        verify(editor, never()).apply();
    }

    @Test
    public void persistDefaultChannelFromResponseKeepsSetChannelMarkerAfterOverrideRefresh() {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(prefs.getBoolean("CapacitorUpdater.defaultChannelFromSetChannel", false)).thenReturn(true);
        when(editor.putString("CapacitorUpdater.defaultChannel", "company-a")).thenReturn(editor);
        updater.prefs = prefs;
        updater.defaultChannel = "company-a";

        updater.persistDefaultChannelFromResponse(
            "company-a",
            "ok",
            editor,
            "CapacitorUpdater.defaultChannel",
            "CapacitorUpdater.defaultChannelFromSetChannel",
            "stable"
        );

        updater.persistDefaultChannelFromResponse(
            "company-a",
            "default",
            editor,
            "CapacitorUpdater.defaultChannel",
            "CapacitorUpdater.defaultChannelFromSetChannel",
            "stable"
        );

        assertEquals("company-a", updater.defaultChannel);
        verify(editor, never()).putBoolean("CapacitorUpdater.defaultChannelFromSetChannel", false);
        verify(editor, never()).remove(anyString());
    }

    @Test
    public void getLatestCompletesAfterInterruptedResponseBodyAndCanRecover() throws Exception {
        DownloadService.setHttpsOnly(false);
        final MockWebServer server = new MockWebServer();
        try {
            server.enqueue(
                new MockResponse()
                    .setBody("{\"version\":\"" + "x".repeat(4096) + "\"}")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            );
            server.enqueue(new MockResponse().setBody("{\"version\":\"recovered-v1\"}"));
            server.start();

            final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
            updater.CAP_SERVER_PATH = "server-path";
            updater.prefs = mock(SharedPreferences.class);
            when(updater.prefs.getString(eq("server-path"), anyString())).thenReturn("public");
            when(updater.prefs.getString(eq("pastVersion"), anyString())).thenReturn(BundleInfo.ID_BUILTIN);
            final CountDownLatch failed = new CountDownLatch(1);
            final AtomicInteger failureCallbacks = new AtomicInteger();
            final AtomicReference<Map<String, Object>> failure = new AtomicReference<>();
            updater.getLatest(server.url("/updates").toString(), null, (ret) -> {
                failureCallbacks.incrementAndGet();
                failure.set(ret);
                failed.countDown();
            });

            assertTrue("interrupted body must complete the update callback", failed.await(5, TimeUnit.SECONDS));
            assertEquals("network_error", failure.get().get("error"));
            assertEquals("failed", failure.get().get("kind"));

            final CountDownLatch recovered = new CountDownLatch(1);
            final AtomicReference<Map<String, Object>> response = new AtomicReference<>();
            updater.getLatest(server.url("/updates").toString(), null, (ret) -> {
                response.set(ret);
                recovered.countDown();
            });
            assertTrue("subsequent update check must recover", recovered.await(5, TimeUnit.SECONDS));
            assertEquals("recovered-v1", response.get().get("version"));
            assertEquals(1, failureCallbacks.get());
            assertEquals(2, server.getRequestCount());
        } finally {
            server.shutdown();
            DownloadService.setHttpsOnly(true);
        }
    }

    @Test
    public void getLatestPreservesRateLimitAfterInterruptedErrorBody() throws Exception {
        assertInterruptedErrorBodyPreservesStatus(429);
    }

    @Test
    public void getLatestPreservesHttpStatusAfterInterruptedErrorBody() throws Exception {
        assertInterruptedErrorBodyPreservesStatus(503);
    }

    private void assertInterruptedErrorBodyPreservesStatus(final int status) throws Exception {
        final Map<Field, Object> previousRateLimitState = new HashMap<>();
        for (final String name : List.of("rateLimitBlockedUntilMs", "rateLimitBlockedError", "rateLimitBlockedMessage")) {
            final Field field = CapgoUpdater.class.getDeclaredField(name);
            field.setAccessible(true);
            previousRateLimitState.put(field, field.get(null));
        }
        final Field blockedUntil = CapgoUpdater.class.getDeclaredField("rateLimitBlockedUntilMs");
        blockedUntil.setAccessible(true);
        blockedUntil.setLong(null, 0L);
        DownloadService.setHttpsOnly(false);
        final MockWebServer server = new MockWebServer();
        try {
            server.enqueue(
                new MockResponse()
                    .setResponseCode(status)
                    .addHeader("Retry-After", "120")
                    .setBody("x".repeat(4096))
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            );
            server.enqueue(new MockResponse().setBody("{\"version\":\"recovered-v1\"}"));
            server.start();
            final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
            updater.CAP_SERVER_PATH = "server-path";
            updater.prefs = mock(SharedPreferences.class);
            when(updater.prefs.getString(eq("server-path"), anyString())).thenReturn("public");
            when(updater.prefs.getString(eq("pastVersion"), anyString())).thenReturn(BundleInfo.ID_BUILTIN);
            final AtomicInteger callbacks = new AtomicInteger();
            final AtomicReference<Map<String, Object>> failure = new AtomicReference<>();
            final CountDownLatch failed = new CountDownLatch(1);
            updater.getLatest(server.url("/updates").toString(), null, (ret) -> {
                callbacks.incrementAndGet();
                failure.set(ret);
                failed.countDown();
            });
            assertTrue(failed.await(5, TimeUnit.SECONDS));
            assertEquals(status, failure.get().get("statusCode"));
            assertEquals(status == 429 ? "too_many_requests" : "response_error", failure.get().get("error"));
            assertEquals("failed", failure.get().get("kind"));
            if (status == 429) {
                assertTrue(
                    "Retry-After must survive the unreadable body",
                    blockedUntil.getLong(null) > System.currentTimeMillis() + 100_000L
                );
                final AtomicReference<Map<String, Object>> blocked = new AtomicReference<>();
                final CountDownLatch blockedCallback = new CountDownLatch(1);
                updater.getLatest(server.url("/updates").toString(), null, (ret) -> {
                    blocked.set(ret);
                    blockedCallback.countDown();
                });
                assertTrue(blockedCallback.await(5, TimeUnit.SECONDS));
                assertEquals("too_many_requests", blocked.get().get("error"));
                assertEquals("A blocked check must not reach the server", 1, server.getRequestCount());
                blockedUntil.setLong(null, 0L);
            }
            final CountDownLatch recovered = new CountDownLatch(1);
            final AtomicReference<Map<String, Object>> response = new AtomicReference<>();
            updater.getLatest(server.url("/updates").toString(), null, (ret) -> {
                response.set(ret);
                recovered.countDown();
            });
            assertTrue(recovered.await(5, TimeUnit.SECONDS));
            assertEquals("recovered-v1", response.get().get("version"));
            assertEquals(1, callbacks.get());
            assertEquals(2, server.getRequestCount());
        } finally {
            server.shutdown();
            DownloadService.setHttpsOnly(true);
            for (final Map.Entry<Field, Object> entry : previousRateLimitState.entrySet()) entry.getKey().set(null, entry.getValue());
        }
    }

    @Test
    public void getChannelDoesNotPersistDefaultStatusChannel() throws Exception {
        DownloadService.setHttpsOnly(false);
        final MockWebServer server = new MockWebServer();
        try {
            server.enqueue(
                new MockResponse()
                    .setResponseCode(200)
                    .setBody("{\"channel\":\"production\",\"status\":\"default\",\"allowSet\":true}")
                    .addHeader("Content-Type", "application/json")
            );
            server.start();

            final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
            updater.channelUrl = server.url("/channel").toString();
            updater.defaultChannel = "dev";
            updater.CAP_SERVER_PATH = "server-path";
            updater.prefs = mock(SharedPreferences.class);
            when(updater.prefs.getString(eq("server-path"), anyString())).thenReturn("public");
            when(updater.prefs.getString(eq("pastVersion"), anyString())).thenReturn(BundleInfo.ID_BUILTIN);

            final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
            final String defaultChannelKey = "CapacitorUpdater.defaultChannel";
            final String fromSetChannelKey = "CapacitorUpdater.defaultChannelFromSetChannel";
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<Map<String, Object>> response = new AtomicReference<>();

            updater.getChannel(
                (ret) -> {
                    response.set(ret);
                    latch.countDown();
                },
                editor,
                defaultChannelKey,
                fromSetChannelKey,
                "stable"
            );

            assertTrue("getChannel callback timed out", latch.await(5, TimeUnit.SECONDS));
            assertEquals("production", response.get().get("channel"));
            assertEquals("default", response.get().get("status"));
            assertEquals("dev", updater.defaultChannel);
            verify(editor, never()).putString(eq(defaultChannelKey), anyString());
            verify(editor, never()).remove(defaultChannelKey);
        } finally {
            server.shutdown();
            DownloadService.setHttpsOnly(true);
        }
    }

    @Test
    public void installSourceForInstallerPackageMapsKnownStores() {
        assertEquals("google_play", CapgoUpdater.installSourceForInstallerPackage("com.android.vending"));
        assertEquals("amazon_appstore", CapgoUpdater.installSourceForInstallerPackage("com.amazon.venezia"));
        assertEquals("samsung_galaxy_store", CapgoUpdater.installSourceForInstallerPackage("com.sec.android.app.samsungapps"));
        assertEquals("huawei_appgallery", CapgoUpdater.installSourceForInstallerPackage("com.huawei.appmarket"));
    }

    @Test
    public void installSourceForInstallerPackageHandlesUnknownAndMissingInstallers() {
        assertEquals("", CapgoUpdater.installSourceForInstallerPackage(null));
        assertEquals("", CapgoUpdater.installSourceForInstallerPackage(" "));
        assertEquals("", CapgoUpdater.installSourceForInstallerPackage("com.example.sideload"));
    }

    /**
     * Regression test for: NoSuchMethodError crash on Android 8.0/8.1 (API 26/27).
     * getLongVersionCode() was introduced in API 28; the plugin must use
     * PackageInfoCompat.getLongVersionCode() to support API 24-27.
     *
     * <p>The @SuppressWarnings("deprecation") is intentional: we set PackageInfo.versionCode
     * (deprecated since API 28) directly to simulate a pre-API-28 device and verify
     * that PackageInfoCompat falls back to it correctly on older Android versions.
     */
    @Test
    @SuppressWarnings("deprecation")
    public void getVersionCodeReturnsStringVersionCodeViaPackageInfoCompat() throws Exception {
        try (
            MockedStatic<Looper> looperMock = mockStatic(Looper.class);
            MockedConstruction<Handler> ignored = mockConstruction(Handler.class)
        ) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            looperMock.when(Looper::myLooper).thenReturn(mock(Looper.class));

            final TestableCapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final PackageInfo packageInfo = new PackageInfo();
            packageInfo.versionCode = 42;

            final Method getVersionCode = CapacitorUpdaterPlugin.class.getDeclaredMethod("getVersionCode", PackageInfo.class);
            getVersionCode.setAccessible(true);
            final String result = (String) getVersionCode.invoke(plugin, packageInfo);

            assertEquals("42", result);
        }
    }

    @Test
    public void shakeSettersResolveAndReportOnlyCompiledGestures() {
        try (MockedStatic<Looper> looperMock = mockStatic(Looper.class)) {
            looperMock.when(Looper::getMainLooper).thenReturn(mock(Looper.class));
            final CapacitorUpdaterPlugin plugin = new TestableCapacitorUpdaterPlugin();
            final Logger logger = mock(Logger.class);
            plugin.setLoggerForTesting(logger);
            plugin.setBridge(mock(Bridge.class));

            for (boolean enabled : new boolean[] { true, false }) {
                final PluginCall setter = mock(PluginCall.class);
                when(setter.getBoolean("enabled")).thenReturn(enabled);
                plugin.setShakeMenu(setter);
                plugin.setShakeChannelSelector(setter);
                verify(setter, times(2)).resolve();
                verify(setter, never()).reject(anyString());

                final PluginCall status = mock(PluginCall.class);
                plugin.isShakeMenuEnabled(status);
                final ArgumentCaptor<JSObject> result = ArgumentCaptor.forClass(JSObject.class);
                verify(status).resolve(result.capture());
                final boolean expected = ShakeMenuFactory.isSupported() && enabled;
                assertEquals(expected, result.getValue().getBool("enabled"));
                assertEquals("shake", result.getValue().getString("gesture"));
                assertEquals(expected, plugin.shakeChannelSelectorEnabled);

                final PluginCall selectorStatus = mock(PluginCall.class);
                plugin.isShakeChannelSelectorEnabled(selectorStatus);
                final ArgumentCaptor<JSObject> selectorResult = ArgumentCaptor.forClass(JSObject.class);
                verify(selectorStatus).resolve(selectorResult.capture());
                assertEquals(expected, selectorResult.getValue().getBool("enabled"));
            }
            verify(logger, times(ShakeMenuFactory.isSupported() ? 0 : 6)).warn(contains("keepShakeMenu"));

            final PluginCall missing = mock(PluginCall.class);
            when(missing.getBoolean("enabled")).thenReturn(null);
            plugin.setShakeMenu(missing);
            plugin.setShakeChannelSelector(missing);
            verify(missing).reject("setShakeMenu called without enabled parameter");
            verify(missing).reject("setShakeChannelSelector called without enabled parameter");
            verify(missing, never()).resolve();
        }
    }

    @Test
    public void normalizeShakeMenuGestureSupportsThreeFingerPinch() {
        assertEquals(CapacitorUpdaterPlugin.SHAKE_MENU_GESTURE_SHAKE, CapacitorUpdaterPlugin.normalizedShakeMenuGesture(null));
        assertEquals(CapacitorUpdaterPlugin.SHAKE_MENU_GESTURE_SHAKE, CapacitorUpdaterPlugin.normalizedShakeMenuGesture("shake"));
        assertEquals(CapacitorUpdaterPlugin.SHAKE_MENU_GESTURE_SHAKE, CapacitorUpdaterPlugin.normalizedShakeMenuGesture("unknown"));
        assertEquals(
            CapacitorUpdaterPlugin.SHAKE_MENU_GESTURE_THREE_FINGER_PINCH,
            CapacitorUpdaterPlugin.normalizedShakeMenuGesture("threeFingerPinch")
        );
        assertTrue(CapacitorUpdaterPlugin.isSupportedShakeMenuGesture("shake"));
        assertTrue(CapacitorUpdaterPlugin.isSupportedShakeMenuGesture("threeFingerPinch"));
        assertFalse(CapacitorUpdaterPlugin.isSupportedShakeMenuGesture(" "));
        assertFalse(CapacitorUpdaterPlugin.isSupportedShakeMenuGesture("pinch"));
    }

    @Test
    public void cleanupDownloadDirectoriesRemovesOrphanBundleFolders() throws Exception {
        final String keptId = "keptBundle1";
        final String orphanId = "orphanBndl1";
        final Path tempDir = createExistingBundleDirectory("capgo-orphan-kept", keptId);
        final Path orphanDir = tempDir.resolve("versions").resolve(orphanId);
        Files.createDirectories(orphanDir);
        Files.write(orphanDir.resolve("index.html"), "<html></html>".getBytes(StandardCharsets.UTF_8));
        orphanDir.toFile().deleteOnExit();

        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        updater.documentsDir = tempDir.toFile();
        updater.CAP_SERVER_PATH = "server-path";
        updater.prefs = prefs;
        updater.editor = editor;

        when(prefs.getString("server-path", "public")).thenReturn("public");
        when(prefs.getString("pastVersion", BundleInfo.ID_BUILTIN)).thenReturn(BundleInfo.ID_BUILTIN);
        when(prefs.getString("nextVersion", null)).thenReturn(null);
        when(prefs.getString("previewFallbackVersion", null)).thenReturn(null);
        when(prefs.getAll()).thenReturn(Map.of());
        when(editor.remove(anyString())).thenReturn(editor);

        final Set<String> allowedIds = Set.of(keptId);
        updater.cleanupDownloadDirectories(allowedIds);

        assertTrue("Kept bundle folder should remain", Files.exists(tempDir.resolve("versions").resolve(keptId)));
        assertFalse("Orphan bundle folder should be deleted", Files.exists(orphanDir));
    }

    /** Manifest staging cleanup tests cover prefixed folders and legacy bare-name migration. */
    @Test
    public void isManifestStagingFolderNameMatchesRandomDestPattern() {
        assertTrue(CapgoUpdater.isManifestStagingFolderName(CapgoUpdater.MANIFEST_STAGING_PREFIX + "aBc123XyZ0"));
        assertFalse(CapgoUpdater.isManifestStagingFolderName("aBc123XyZ0"));
        assertFalse(CapgoUpdater.isManifestStagingFolderName("versions"));
        assertFalse(CapgoUpdater.isManifestStagingFolderName("capgo_unzip_abc"));
        assertFalse(CapgoUpdater.isManifestStagingFolderName("short"));
        assertFalse(CapgoUpdater.isManifestStagingFolderName(null));
    }

    @Test
    public void cleanupOrphanedManifestStagingFoldersRemovesLeftoverDest() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-manifest-staging");
        tempDir.toFile().deleteOnExit();
        final Path orphanStaging = tempDir.resolve(CapgoUpdater.MANIFEST_STAGING_PREFIX + "orphanFl01");
        Files.createDirectories(orphanStaging.resolve("assets"));
        Files.write(orphanStaging.resolve("assets").resolve("app.js"), "console.log(1)".getBytes(StandardCharsets.UTF_8));

        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = tempDir.toFile();
        final SharedPreferences prefs = mock(SharedPreferences.class);
        updater.prefs = prefs;
        when(prefs.getAll()).thenReturn(Map.of());

        updater.cleanupOrphanedManifestStagingFolders(null);

        assertFalse("Orphan manifest staging folder should be deleted", Files.exists(orphanStaging));
    }

    @Test
    public void activeManifestStagingDestsProtectsInFlightDownloadFolder() {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final SharedPreferences prefs = mock(SharedPreferences.class);
        updater.prefs = prefs;

        final String downloadingId = "downldId01";
        when(prefs.getAll()).thenAnswer((invocation) -> {
            final Map<String, Object> all = new HashMap<>();
            all.put(downloadingId + "_info", "");
            return all;
        });
        when(prefs.getString(downloadingId + "_info", "")).thenReturn(
            new BundleInfo(downloadingId, "1.0.0", BundleStatus.DOWNLOADING, new Date(), "").toString()
        );
        when(prefs.getString(downloadingId + CapgoUpdater.MANIFEST_DEST_SUFFIX, null)).thenReturn(
            CapgoUpdater.MANIFEST_STAGING_PREFIX + "activeDg01"
        );

        final Set<String> activeDests = updater.activeManifestStagingDests();
        assertTrue(activeDests.contains(CapgoUpdater.MANIFEST_STAGING_PREFIX + "activeDg01"));
    }

    @Test
    public void cleanupLegacyBareManifestStagingFoldersRemovesBundleLikeFolders() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-legacy-staging");
        tempDir.toFile().deleteOnExit();
        final Path legacyStaging = tempDir.resolve("legacyStg1");
        Files.createDirectories(legacyStaging);
        Files.write(legacyStaging.resolve("index.html"), "<html></html>".getBytes(StandardCharsets.UTF_8));
        Files.setLastModifiedTime(legacyStaging, java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(25 * 3600)));
        final Path unrelated = tempDir.resolve("unrelated1");
        Files.createDirectories(unrelated);

        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = tempDir.toFile();
        updater.prefs = mock(SharedPreferences.class);
        when(updater.prefs.getAll()).thenReturn(Map.of());

        updater.cleanupOrphanedManifestStagingFolders(null);

        assertFalse("Legacy bare staging folder should be deleted", Files.exists(legacyStaging));
        assertTrue("Unrelated folder without bundle layout should remain", Files.exists(unrelated));
    }

    @Test
    public void deleteManifestStagingFolderAtRemovesDirectoryUnderDocuments() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-manifest-delete");
        tempDir.toFile().deleteOnExit();
        final String destName = CapgoUpdater.MANIFEST_STAGING_PREFIX + "deleteMe01";
        final Path staging = tempDir.resolve(destName);
        Files.createDirectories(staging);
        Files.write(staging.resolve("index.html"), "<html></html>".getBytes(StandardCharsets.UTF_8));

        CapgoUpdater.deleteManifestStagingFolderAt(tempDir.toFile(), destName, mock(Logger.class));

        assertFalse(Files.exists(staging));
    }

    @Test
    public void deleteMarksDeletingThenRemovesRegistryOnlyAfterFolderGone() throws Exception {
        final String id = "delBundle1";
        final Path tempDir = createExistingBundleDirectory("capgo-safe-delete", id);

        final Map<String, String> store = new HashMap<>();
        final BundleInfo initial = new BundleInfo(id, "9.9.9", BundleStatus.SUCCESS, new Date(), "checksum1");
        store.put(id + "_info", initial.toString());

        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        updater.documentsDir = tempDir.toFile();
        updater.CAP_SERVER_PATH = "server-path";
        updater.prefs = prefs;
        updater.editor = editor;
        when(prefs.edit()).thenReturn(editor);
        updater.statsUrl = "";

        when(prefs.getString(eq("server-path"), anyString())).thenReturn("public");
        when(prefs.getString(eq("pastVersion"), anyString())).thenReturn(BundleInfo.ID_BUILTIN);
        when(prefs.getString(eq("nextVersion"), isNull())).thenReturn(null);
        when(prefs.getString(eq("previewFallbackVersion"), isNull())).thenReturn(null);
        when(prefs.getString(eq(id + "_info"), anyString())).thenAnswer((inv) -> store.getOrDefault(id + "_info", ""));
        when(prefs.contains(eq(id + "_info"))).thenAnswer((inv) -> store.containsKey(id + "_info"));
        when(prefs.getAll()).thenAnswer((inv) -> {
            final Map<String, Object> all = new HashMap<>();
            all.putAll(store);
            return all;
        });
        when(editor.putString(anyString(), anyString())).thenAnswer((inv) -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return editor;
        });
        when(editor.remove(anyString())).thenAnswer((inv) -> {
            store.remove((String) inv.getArgument(0));
            return editor;
        });
        when(editor.commit()).thenReturn(true);

        assertTrue(Boolean.TRUE.equals(updater.delete(id, true)));
        assertFalse("Folder must be gone after confirmed delete", Files.exists(tempDir.resolve("versions").resolve(id)));
        assertFalse("Registry entry must be removed after confirmed delete", store.containsKey(id + "_info"));
    }

    @Test
    public void drainPendingDeletesFinishesDeletingBundles() throws Exception {
        final String id = "pendDelete";
        final Path tempDir = createExistingBundleDirectory("capgo-drain-delete", id);

        final Map<String, String> store = new HashMap<>();
        final BundleInfo deleting = new BundleInfo(id, "8.8.8", BundleStatus.DELETING, new Date(), "checksum2");
        store.put(id + "_info", deleting.toString());

        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final SharedPreferences prefs = mock(SharedPreferences.class);
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        updater.documentsDir = tempDir.toFile();
        updater.CAP_SERVER_PATH = "server-path";
        updater.prefs = prefs;
        updater.editor = editor;
        when(prefs.edit()).thenReturn(editor);
        updater.statsUrl = "";

        when(prefs.getString(eq("server-path"), anyString())).thenReturn("public");
        when(prefs.getString(eq("pastVersion"), anyString())).thenReturn(BundleInfo.ID_BUILTIN);
        when(prefs.getString(eq("nextVersion"), isNull())).thenReturn(null);
        when(prefs.getString(eq("previewFallbackVersion"), isNull())).thenReturn(null);
        when(prefs.getString(eq(id + "_info"), anyString())).thenAnswer((inv) -> store.getOrDefault(id + "_info", ""));
        when(prefs.contains(eq(id + "_info"))).thenAnswer((inv) -> store.containsKey(id + "_info"));
        when(prefs.getAll()).thenAnswer((inv) -> {
            final Map<String, Object> all = new HashMap<>();
            all.putAll(store);
            return all;
        });
        when(editor.putString(anyString(), anyString())).thenAnswer((inv) -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return editor;
        });
        when(editor.remove(anyString())).thenAnswer((inv) -> {
            store.remove((String) inv.getArgument(0));
            return editor;
        });
        when(editor.commit()).thenReturn(true);

        Thread.currentThread().interrupt();
        try {
            updater.drainPendingDeletes();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertTrue("Interrupted cleanup must leave the folder for retry", Files.exists(tempDir.resolve("versions").resolve(id)));
        assertTrue("Interrupted cleanup must preserve the delete marker", store.containsKey(id + "_info"));

        updater.drainPendingDeletes();

        assertFalse("Folder must be gone after drain", Files.exists(tempDir.resolve("versions").resolve(id)));
        assertFalse("DELETING registry entry must be cleared after drain", store.containsKey(id + "_info"));
    }

    @Test
    public void resolveBundleDirectoryRejectsAbsolutePath() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-delete-abs");
        assertThrows(IOException.class, () -> CapgoUpdater.resolveBundleDirectory(tempDir.toFile(), "/tmp/evil"));
    }

    @Test
    public void resolveBundleDirectoryRejectsPathTraversal() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-delete-traversal");
        assertThrows(IOException.class, () -> CapgoUpdater.resolveBundleDirectory(tempDir.toFile(), "../outside-target"));
    }

    @Test
    public void resolveBundleDirectoryRejectsDotAsBundleRoot() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-delete-dot");
        assertThrows(IOException.class, () -> CapgoUpdater.resolveBundleDirectory(tempDir.toFile(), "."));
    }

    @Test
    public void deleteRejectsDotBundleId() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-delete-dot-id");
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = tempDir.toFile();

        assertFalse(Boolean.TRUE.equals(updater.delete(".", true)));
    }

    @Test
    public void resolveBundleDirectoryRejectsWindowsSeparators() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-delete-windows");
        assertThrows(IOException.class, () -> CapgoUpdater.resolveBundleDirectory(tempDir.toFile(), "..\\outside-target"));
    }

    @Test
    public void deleteRejectsPathTraversalOutsideBundleRoot() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-delete-escape");
        final Path outsideTarget = tempDir.resolve("outside-target");
        Files.createDirectories(outsideTarget);
        Files.write(outsideTarget.resolve("marker.txt"), "keep".getBytes(StandardCharsets.UTF_8));

        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = tempDir.toFile();
        updater.CAP_SERVER_PATH = "server-path";
        updater.prefs = mock(SharedPreferences.class);
        updater.editor = mock(SharedPreferences.Editor.class);
        updater.statsUrl = "";

        when(updater.prefs.getString(eq("server-path"), anyString())).thenReturn("public");
        when(updater.prefs.getString(eq("pastVersion"), anyString())).thenReturn(BundleInfo.ID_BUILTIN);
        when(updater.prefs.getString(eq("nextVersion"), isNull())).thenReturn(null);
        when(updater.prefs.getString(eq("previewFallbackVersion"), isNull())).thenReturn(null);

        assertFalse(Boolean.TRUE.equals(updater.delete("../outside-target", true)));
        assertTrue("Path outside bundle root must remain untouched", Files.exists(outsideTarget.resolve("marker.txt")));
    }

    @Test
    public void deleteRejectsAbsolutePathId() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-delete-abs-id");
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = tempDir.toFile();

        assertFalse(Boolean.TRUE.equals(updater.delete("/tmp/evil", true)));
    }

    private CapgoUpdater newDeltaCacheUpdater(final Path docsDir, final File filesDir, final File cacheDir) {
        final AppCompatActivity activity = mock(AppCompatActivity.class);
        when(activity.getFilesDir()).thenReturn(filesDir);
        when(activity.getCacheDir()).thenReturn(cacheDir);

        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = docsDir.toFile();
        updater.activity = activity;
        return updater;
    }

    @Test
    public void cacheBundleFilesSkipsFilesAlreadyAvailableFromBuiltin() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        final Path docsDir = Files.createTempDirectory("capgo-delta-docs");
        final File filesDir = Files.createTempDirectory("capgo-delta-files").toFile();
        final File cacheDir = Files.createTempDirectory("capgo-delta-cache").toFile();

        final String id = "deltaCacheBundle";
        final Path bundleDir = docsDir.resolve("versions").resolve(id);
        Files.createDirectories(bundleDir);
        final byte[] shared = "<html>shared builtin content</html>".getBytes(StandardCharsets.UTF_8);
        final File sharedFile = bundleDir.resolve("index.html").toFile();
        Files.write(sharedFile.toPath(), shared);

        // Same relative path and byte-identical content in the built-in bundle.
        final Path builtinDir = filesDir.toPath().resolve("public");
        Files.createDirectories(builtinDir);
        Files.write(builtinDir.resolve("index.html"), shared);

        final CapgoUpdater updater = newDeltaCacheUpdater(docsDir, filesDir, cacheDir);
        updater.cacheBundleFiles(id);

        final String checksum = CryptoCipher.calcChecksum(sharedFile);
        final File cacheFile = new File(new File(cacheDir, "capgo_downloads"), checksum + "_index.html");
        assertFalse("Builtin-origin file must not be duplicated into the delta cache", cacheFile.exists());
    }

    @Test
    public void cacheBundleFilesStillCachesFilesNotPresentInBuiltin() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        final Path docsDir = Files.createTempDirectory("capgo-delta-docs2");
        final File filesDir = Files.createTempDirectory("capgo-delta-files2").toFile();
        final File cacheDir = Files.createTempDirectory("capgo-delta-cache2").toFile();

        final String id = "deltaCacheBundle2";
        final Path bundleDir = docsDir.resolve("versions").resolve(id);
        Files.createDirectories(bundleDir);
        final File newFile = bundleDir.resolve("new.js").toFile();
        Files.write(newFile.toPath(), "only in this bundle".getBytes(StandardCharsets.UTF_8));

        // Built-in exists but does not contain this file.
        Files.createDirectories(filesDir.toPath().resolve("public"));

        final CapgoUpdater updater = newDeltaCacheUpdater(docsDir, filesDir, cacheDir);
        updater.cacheBundleFiles(id);

        final String checksum = CryptoCipher.calcChecksum(newFile);
        final File cacheFile = new File(new File(cacheDir, "capgo_downloads"), checksum + "_new.js");
        assertTrue("Non-builtin file must be copied into the delta cache", cacheFile.exists());
    }

    @Test
    public void getMissingBundleFilesTreatsHashNamedCacheAsReusable() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        final Path docsDir = Files.createTempDirectory("capgo-missing-docs");
        final File filesDir = Files.createTempDirectory("capgo-missing-files").toFile();
        final File cacheDir = Files.createTempDirectory("capgo-missing-cache").toFile();
        Files.createDirectories(filesDir.toPath().resolve("public"));
        final File downloads = new File(cacheDir, "capgo_downloads");
        assertTrue(downloads.mkdirs());
        final String hash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        // Content does not need to match the hash: the filename is the trust source
        // (checksum was verified when the cache entry was written).
        Files.write(new File(downloads, hash + "_app.js").toPath(), "not-the-hashed-bytes".getBytes(StandardCharsets.UTF_8));

        final CapgoUpdater updater = newDeltaCacheUpdater(docsDir, filesDir, cacheDir);
        final JSONArray manifest = new JSONArray();
        final JSONObject entry = new JSONObject();
        entry.put("file_name", "app.js");
        entry.put("file_hash", hash);
        manifest.put(entry);

        final JSONArray missing = updater.getMissingBundleFiles(manifest, "");
        assertEquals(0, missing.length());
    }

    @Test
    public void getMissingBundleFilesIgnoresEmptyHashNamedCache() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        final Path docsDir = Files.createTempDirectory("capgo-missing-empty-docs");
        final File filesDir = Files.createTempDirectory("capgo-missing-empty-files").toFile();
        final File cacheDir = Files.createTempDirectory("capgo-missing-empty-cache").toFile();
        Files.createDirectories(filesDir.toPath().resolve("public"));
        final File downloads = new File(cacheDir, "capgo_downloads");
        assertTrue(downloads.mkdirs());
        final String hash = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        Files.write(new File(downloads, hash + "_app.js").toPath(), new byte[0]);

        final CapgoUpdater updater = newDeltaCacheUpdater(docsDir, filesDir, cacheDir);
        final JSONArray manifest = new JSONArray();
        final JSONObject entry = new JSONObject();
        entry.put("file_name", "app.js");
        entry.put("file_hash", hash);
        manifest.put(entry);

        final JSONArray missing = updater.getMissingBundleFiles(manifest, "");
        assertEquals(1, missing.length());
        assertEquals("app.js", missing.getJSONObject(0).getString("file_name"));
    }

    @Test
    public void getMissingBundleFilesReusesEmptyFileForEmptySha256() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        final Path docsDir = Files.createTempDirectory("capgo-missing-empty-sha-docs");
        final File filesDir = Files.createTempDirectory("capgo-missing-empty-sha-files").toFile();
        final File cacheDir = Files.createTempDirectory("capgo-missing-empty-sha-cache").toFile();
        Files.createDirectories(filesDir.toPath().resolve("public"));
        final File downloads = new File(cacheDir, "capgo_downloads");
        assertTrue(downloads.mkdirs());
        final String hash = CapgoUpdater.EMPTY_SHA256;
        Files.write(new File(downloads, hash + "_empty.txt").toPath(), new byte[0]);

        final CapgoUpdater updater = newDeltaCacheUpdater(docsDir, filesDir, cacheDir);
        final JSONArray manifest = new JSONArray();
        final JSONObject entry = new JSONObject();
        entry.put("file_name", "empty.txt");
        entry.put("file_hash", hash);
        manifest.put(entry);

        final JSONArray missing = updater.getMissingBundleFiles(manifest, "");
        assertEquals(0, missing.length());
    }

    @Test
    public void getMissingBundleFilesRejectsUnsafeCacheHash() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        final Path docsDir = Files.createTempDirectory("capgo-missing-unsafe-docs");
        final File filesDir = Files.createTempDirectory("capgo-missing-unsafe-files").toFile();
        final File cacheDir = Files.createTempDirectory("capgo-missing-unsafe-cache").toFile();
        Files.createDirectories(filesDir.toPath().resolve("public"));
        final File downloads = new File(cacheDir, "capgo_downloads");
        assertTrue(downloads.mkdirs());
        final String hash = "../evil";
        Files.write(new File(downloads, hash + "_app.js").toPath(), "payload".getBytes(StandardCharsets.UTF_8));

        final CapgoUpdater updater = newDeltaCacheUpdater(docsDir, filesDir, cacheDir);
        final JSONArray manifest = new JSONArray();
        final JSONObject entry = new JSONObject();
        entry.put("file_name", "app.js");
        entry.put("file_hash", hash);
        manifest.put(entry);

        final JSONArray missing = updater.getMissingBundleFiles(manifest, "");
        assertEquals(1, missing.length());
    }

    @Test
    public void getMissingBundleFilesDoesNotTrustCrc32CacheHash() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        final Path docsDir = Files.createTempDirectory("capgo-missing-crc-docs");
        final File filesDir = Files.createTempDirectory("capgo-missing-crc-files").toFile();
        final File cacheDir = Files.createTempDirectory("capgo-missing-crc-cache").toFile();
        Files.createDirectories(filesDir.toPath().resolve("public"));
        final File downloads = new File(cacheDir, "capgo_downloads");
        assertTrue(downloads.mkdirs());
        final String hash = "deadbeef";
        Files.write(new File(downloads, hash + "_app.js").toPath(), "payload".getBytes(StandardCharsets.UTF_8));

        final CapgoUpdater updater = newDeltaCacheUpdater(docsDir, filesDir, cacheDir);
        final JSONArray manifest = new JSONArray();
        final JSONObject entry = new JSONObject();
        entry.put("file_name", "app.js");
        entry.put("file_hash", hash);
        manifest.put(entry);

        final JSONArray missing = updater.getMissingBundleFiles(manifest, "");
        assertEquals(1, missing.length());
    }

    @Test
    public void getMissingBundleFilesTreatsLegacyBrotliCacheNameAsReusable() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        final Path docsDir = Files.createTempDirectory("capgo-missing-br-docs");
        final File filesDir = Files.createTempDirectory("capgo-missing-br-files").toFile();
        final File cacheDir = Files.createTempDirectory("capgo-missing-br-cache").toFile();
        Files.createDirectories(filesDir.toPath().resolve("public"));
        final File downloads = new File(cacheDir, "capgo_downloads");
        assertTrue(downloads.mkdirs());
        final String hash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        Files.write(new File(downloads, hash + "_app.js.br").toPath(), "legacy-brotli-cache".getBytes(StandardCharsets.UTF_8));

        final CapgoUpdater updater = newDeltaCacheUpdater(docsDir, filesDir, cacheDir);
        final JSONArray manifest = new JSONArray();
        final JSONObject entry = new JSONObject();
        entry.put("file_name", "app.js.br");
        entry.put("file_hash", hash);
        manifest.put(entry);

        final JSONArray missing = updater.getMissingBundleFiles(manifest, "");
        assertEquals(0, missing.length());
    }

    @Test
    public void testPendingStatsSurviveNewUpdaterInstance() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-pending-stats");
        final File queueFile = tempDir.resolve("capgo_pending_stats.json").toFile();
        Files.write(queueFile.toPath(), "[{\"action\":\"app_moved_to_background\",\"timestamp\":1}]".getBytes(StandardCharsets.UTF_8));

        final CapgoUpdater crashed = new CapgoUpdater(mock(Logger.class));
        crashed.documentsDir = tempDir.toFile();
        crashed.restorePendingStats();

        assertEquals(1, crashed.pendingStatsCount());
        assertTrue(queueFile.exists());

        final CapgoUpdater relaunched = new CapgoUpdater(mock(Logger.class));
        relaunched.documentsDir = tempDir.toFile();
        relaunched.restorePendingStats();

        assertEquals(1, relaunched.pendingStatsCount());
        relaunched.shutdown();
        crashed.shutdown();
    }

    @Test
    public void shutdownWithoutPersistKeepsAnotherInstanceStatsFile() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-pending-stats-handover");
        final File queueFile = tempDir.resolve("capgo_pending_stats.json").toFile();
        final String liveQueue = "[{\"action\":\"app_moved_to_foreground\",\"timestamp\":1}]";
        Files.write(queueFile.toPath(), liveQueue.getBytes(StandardCharsets.UTF_8));

        // A headless updater with an empty queue handing over to the live plugin.
        final CapgoUpdater headless = new CapgoUpdater(mock(Logger.class));
        headless.documentsDir = tempDir.toFile();
        headless.shutdown(false);

        assertEquals(liveQueue, new String(Files.readAllBytes(queueFile.toPath()), StandardCharsets.UTF_8));
    }

    private CapgoUpdater headlessWithPendingStat(final String action) throws Exception {
        final Path dir = Files.createTempDirectory("capgo-pending-stats-headless");
        Files.write(
            dir.resolve("capgo_pending_stats.json"),
            ("[{\"action\":\"" + action + "\",\"timestamp\":1}]").getBytes(StandardCharsets.UTF_8)
        );
        final CapgoUpdater headless = new CapgoUpdater(mock(Logger.class));
        headless.documentsDir = dir.toFile();
        headless.restorePendingStats();
        return headless;
    }

    @Test
    public void headlessHandoverMovesUnsentStatsToTheLivePlugin() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-pending-stats-owner");
        final File queueFile = tempDir.resolve("capgo_pending_stats.json").toFile();

        final CapgoUpdater live = new CapgoUpdater(mock(Logger.class));
        live.documentsDir = tempDir.toFile();
        live.claimStatsOwnership();
        try {
            final CapgoUpdater headless = headlessWithPendingStat("set_next");
            assertEquals(1, headless.pendingStatsCount());

            // Registration was cleared, but the plugin still owns the file.
            headless.shutdownHeadless(false);

            assertEquals(0, headless.pendingStatsCount());
            assertEquals(1, live.pendingStatsCount());
            final String persisted = new String(Files.readAllBytes(queueFile.toPath()), StandardCharsets.UTF_8);
            assertTrue(persisted.contains("set_next"));
        } finally {
            live.releaseStatsOwnership();
            live.shutdown(false);
        }
    }

    @Test
    public void statsHandedToAStoppedOwnerWaitForTheNextOwner() throws Exception {
        final CapgoUpdater stopping = new CapgoUpdater(mock(Logger.class));
        stopping.documentsDir = Files.createTempDirectory("capgo-pending-stats-stopping").toFile();
        stopping.claimStatsOwnership();
        stopping.shutdown(false);

        final CapgoUpdater headless = headlessWithPendingStat("set_next");
        headless.handOverPendingStats();
        headless.shutdown(false);
        stopping.releaseStatsOwnership();

        final CapgoUpdater next = new CapgoUpdater(mock(Logger.class));
        next.documentsDir = Files.createTempDirectory("capgo-pending-stats-next").toFile();
        next.claimStatsOwnership();
        try {
            assertEquals(0, stopping.pendingStatsCount());
            assertEquals(1, next.pendingStatsCount());
        } finally {
            next.releaseStatsOwnership();
            next.shutdown(false);
        }
    }

    @Test
    public void statsHandedOverBeforeThePluginLoadsAreAdoptedOnClaim() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-pending-stats-orphan");

        final CapgoUpdater headless = headlessWithPendingStat("set");
        headless.handOverPendingStats();
        headless.shutdown(false);

        final CapgoUpdater live = new CapgoUpdater(mock(Logger.class));
        live.documentsDir = tempDir.toFile();
        live.claimStatsOwnership();
        try {
            assertEquals(1, live.pendingStatsCount());
        } finally {
            live.releaseStatsOwnership();
            live.shutdown(false);
        }
    }

    @Test
    public void concurrentHandoverAndPersistDoesNotDeadlockOrDuplicateEvents() throws Exception {
        final Path liveDir = Files.createTempDirectory("capgo-stats-handover-deadlock");
        final CapgoUpdater live = new CapgoUpdater(mock(Logger.class));
        live.documentsDir = liveDir.toFile();
        live.claimStatsOwnership();
        CapgoUpdater.configureStatsFlushForTests(null, false);

        final CapgoUpdater headlessA = headlessWithPendingStat("handover_event_a");
        final CapgoUpdater headlessB = headlessWithPendingStat("handover_event_b");

        try {
            final CountDownLatch start = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(3);
            final AtomicReference<Throwable> failure = new AtomicReference<>();

            final java.util.function.Consumer<CapgoUpdater> handoverTask = (headless) -> {
                try {
                    start.await();
                    headless.handOverPendingStats();
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            };

            new Thread(() -> handoverTask.accept(headlessA)).start();
            new Thread(() -> handoverTask.accept(headlessB)).start();
            new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < 100; i++) {
                        live.persistPendingStats();
                    }
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            }).start();

            start.countDown();
            assertTrue("concurrent handover and persist timed out", done.await(10, TimeUnit.SECONDS));
            if (failure.get() != null) {
                throw new AssertionError(failure.get());
            }

            live.shutdown(false);

            assertEquals(0, headlessA.pendingStatsCount());
            assertEquals(0, headlessB.pendingStatsCount());
            assertEquals(2, live.pendingStatsCount());

            final String persisted = new String(Files.readAllBytes(liveDir.resolve("capgo_pending_stats.json")), StandardCharsets.UTF_8);
            assertEquals(1, countOccurrences(persisted, "handover_event_a"));
            assertEquals(1, countOccurrences(persisted, "handover_event_b"));
        } finally {
            CapgoUpdater.resetStatsFlushForTests();
            live.releaseStatsOwnership();
            live.shutdown(false);
            headlessA.shutdown(false);
            headlessB.shutdown(false);
        }
    }

    @Test
    public void deleteBurstPreservesEarlierStatsAtCapacity() {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.statsUrl = "https://example.com/stats";
        updater.prefs = mock(SharedPreferences.class);
        updater.CAP_SERVER_PATH = "server-path";
        when(updater.prefs.getString("server-path", "public")).thenReturn("public");
        CapgoUpdater.configureStatsFlushForTests(null, false);
        try {
            updater.sendStats("download_fail", "previous");
            for (int i = 0; i < 250; i++) {
                updater.sendStats("delete", "obsolete-" + i);
            }
            final List<String> actions = updater.pendingStatsActionsForTests();
            assertEquals(200, actions.size());
            assertEquals("download_fail", actions.get(0));
            assertEquals(199, java.util.Collections.frequency(actions, "delete"));
        } finally {
            updater.shutdown(false);
            CapgoUpdater.resetStatsFlushForTests();
        }
    }

    @Test
    public void rejectedAdoptionRollbackPreservesQueueOrderAndIdentity() throws Exception {
        final CapgoUpdater live = new CapgoUpdater(mock(Logger.class));
        live.documentsDir = Files.createTempDirectory("capgo-stats-adopt-rollback").toFile();
        live.claimStatsOwnership();
        final CapgoUpdater other = new CapgoUpdater(mock(Logger.class));
        CapgoUpdater.configureStatsFlushForTests(null, false);
        try {
            live.enqueuePendingStatsEventForTests("marker_keep");
            for (int i = 0; i < 199; i++) {
                live.enqueuePendingStatsEventForTests("slot_" + i);
            }
            assertEquals(200, live.pendingStatsCount());

            final JSONObject incomingA = new JSONObject();
            incomingA.put("action", "incoming_a");
            incomingA.put("timestamp", 1);
            final JSONObject incomingB = new JSONObject();
            incomingB.put("action", "incoming_b");
            incomingB.put("timestamp", 1);
            final List<JSONObject> toAdopt = Arrays.asList(incomingA, incomingB);

            final CountDownLatch hookEntered = new CountDownLatch(1);
            final CountDownLatch hookRelease = new CountDownLatch(1);
            CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = () -> {
                hookEntered.countDown();
                try {
                    assertTrue("adoption hook timed out", hookRelease.await(10, TimeUnit.SECONDS));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                live.enqueuePendingStatsEventForTests("concurrent_during_adopt");
                other.claimStatsOwnership();
            };

            final AtomicReference<Boolean> adopted = new AtomicReference<>();
            final Thread adoptThread = new Thread(() -> {
                try {
                    adopted.set(invokeAdoptPendingStats(live, toAdopt));
                } catch (final ReflectiveOperationException e) {
                    throw new RuntimeException(e);
                }
            });
            adoptThread.start();
            assertTrue("adoption hook never ran", hookEntered.await(10, TimeUnit.SECONDS));
            hookRelease.countDown();
            adoptThread.join(10_000);

            assertFalse(adopted.get());
            final List<String> actions = live.pendingStatsActionsForTests();
            assertEquals(201, actions.size());
            assertEquals("marker_keep", actions.get(0));
            assertEquals("slot_0", actions.get(1));
            assertEquals("slot_198", actions.get(199));
            assertEquals("concurrent_during_adopt", actions.get(200));
            assertFalse(actions.contains("incoming_a"));
            assertFalse(actions.contains("incoming_b"));
        } finally {
            CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = null;
            CapgoUpdater.resetStatsFlushForTests();
            other.releaseStatsOwnership();
            live.releaseStatsOwnership();
            clearStatsOwnerForTests();
            live.shutdown(false);
            other.shutdown(false);
        }
    }

    @Test
    public void rejectedAdoptionOverMaxPendingIncomingDoesNotRestoreEvictedAdoptedEvents() throws Exception {
        final CapgoUpdater live = new CapgoUpdater(mock(Logger.class));
        live.documentsDir = Files.createTempDirectory("capgo-stats-adopt-over-max").toFile();
        live.claimStatsOwnership();
        final CapgoUpdater other = new CapgoUpdater(mock(Logger.class));
        CapgoUpdater.configureStatsFlushForTests(null, false);
        try {
            assertEquals(0, live.pendingStatsCount());

            final List<JSONObject> toAdopt = new ArrayList<>();
            for (int i = 0; i < 201; i++) {
                final JSONObject event = new JSONObject();
                event.put("action", "incoming_" + i);
                event.put("timestamp", 1);
                toAdopt.add(event);
            }

            final CountDownLatch hookEntered = new CountDownLatch(1);
            final CountDownLatch hookRelease = new CountDownLatch(1);
            CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = () -> {
                hookEntered.countDown();
                try {
                    assertTrue("adoption hook timed out", hookRelease.await(10, TimeUnit.SECONDS));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                other.claimStatsOwnership();
            };

            final AtomicReference<Boolean> adopted = new AtomicReference<>();
            final Thread adoptThread = new Thread(() -> {
                try {
                    adopted.set(invokeAdoptPendingStats(live, toAdopt));
                } catch (final ReflectiveOperationException e) {
                    throw new RuntimeException(e);
                }
            });
            adoptThread.start();
            assertTrue("adoption hook never ran", hookEntered.await(10, TimeUnit.SECONDS));
            hookRelease.countDown();
            adoptThread.join(10_000);

            assertFalse(adopted.get());
            assertEquals(0, live.pendingStatsCount());
            final List<String> actions = live.pendingStatsActionsForTests();
            for (int i = 0; i < 201; i++) {
                assertFalse(actions.contains("incoming_" + i));
            }
        } finally {
            CapgoUpdater.statsAdoptionBeforeOwnerCheckForTests = null;
            CapgoUpdater.resetStatsFlushForTests();
            other.releaseStatsOwnership();
            live.releaseStatsOwnership();
            clearStatsOwnerForTests();
            live.shutdown(false);
            other.shutdown(false);
        }
    }

    private static boolean invokeAdoptPendingStats(
        final CapgoUpdater updater,
        final List<JSONObject> events
    ) throws ReflectiveOperationException {
        final Method method = CapgoUpdater.class.getDeclaredMethod("adoptPendingStats", List.class);
        method.setAccessible(true);
        return (boolean) method.invoke(updater, events);
    }

    private static void clearStatsOwnerForTests() throws ReflectiveOperationException {
        final Field owner = CapgoUpdater.class.getDeclaredField("statsOwner");
        owner.setAccessible(true);
        owner.set(null, null);
        final Field orphaned = CapgoUpdater.class.getDeclaredField("orphanedStats");
        orphaned.setAccessible(true);
        ((List<?>) orphaned.get(null)).clear();
    }

    private static int countOccurrences(final String haystack, final String needle) {
        int count = 0;
        int index = 0;
        while ((index = haystack.indexOf(needle, index)) != -1) {
            count++;
            index += needle.length();
        }
        return count;
    }

    @Test
    public void restorePendingStatsRecoversBackupWhenQueueFileMissing() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-pending-stats-bak");
        final File backup = tempDir.resolve("capgo_pending_stats.json.bak").toFile();
        Files.write(backup.toPath(), "[{\"action\":\"download_fail\",\"timestamp\":2}]".getBytes(StandardCharsets.UTF_8));

        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = tempDir.toFile();
        updater.restorePendingStats();

        assertEquals(1, updater.pendingStatsCount());
        assertTrue(tempDir.resolve("capgo_pending_stats.json").toFile().exists());
        assertFalse(backup.exists());
        updater.shutdown();
    }

    @Test
    public void persistEmptyQueueDeletesStaleStatsBackup() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-pending-stats-empty-bak");
        tempDir.toFile().deleteOnExit();
        final File queueFile = tempDir.resolve("capgo_pending_stats.json").toFile();
        final File backup = tempDir.resolve("capgo_pending_stats.json.bak").toFile();
        queueFile.deleteOnExit();
        backup.deleteOnExit();
        Files.write(queueFile.toPath(), "[{\"action\":\"fresh\",\"timestamp\":1}]".getBytes(StandardCharsets.UTF_8));
        Files.write(backup.toPath(), "[{\"action\":\"stale\",\"timestamp\":2}]".getBytes(StandardCharsets.UTF_8));

        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = tempDir.toFile();
        updater.persistPendingStats();

        assertTrue(queueFile.exists());
        assertEquals("[]", new String(Files.readAllBytes(queueFile.toPath()), StandardCharsets.UTF_8));
        assertFalse(backup.exists());
        updater.restorePendingStats();
        assertEquals(0, updater.pendingStatsCount());
        updater.shutdown();
    }

    @Test
    public void restorePendingStatsIgnoresStaleBackupWhenQueueFileExists() throws Exception {
        final Path tempDir = Files.createTempDirectory("capgo-pending-stats-stale-bak");
        tempDir.toFile().deleteOnExit();
        final File queueFile = tempDir.resolve("capgo_pending_stats.json").toFile();
        final File backup = tempDir.resolve("capgo_pending_stats.json.bak").toFile();
        queueFile.deleteOnExit();
        backup.deleteOnExit();
        Files.write(queueFile.toPath(), "[{\"action\":\"fresh\",\"timestamp\":1}]".getBytes(StandardCharsets.UTF_8));
        Files.write(
            backup.toPath(),
            "[{\"action\":\"stale\",\"timestamp\":2},{\"action\":\"stale-2\",\"timestamp\":3}]".getBytes(StandardCharsets.UTF_8)
        );

        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        updater.documentsDir = tempDir.toFile();
        updater.restorePendingStats();

        assertEquals(1, updater.pendingStatsCount());
        assertTrue(queueFile.exists());
        assertFalse(backup.exists());
        updater.shutdown();
    }

    @Test
    public void ioBuffersAre256KiBForChecksumAndCopy() {
        assertEquals(256 * 1024, CryptoCipher.ioBufferBytes());
        assertEquals(256 * 1024, CryptoCipher.checksumBufferBytes());
        assertEquals(256 * 1024, CryptoCipher.copyBufferBytes());
    }

    @Test
    public void manifestConcurrencyIsFixedAt32() {
        assertEquals(32, DownloadService.manifestMaxConcurrentFiles());
    }

    @Test
    public void decompressBrotliStreamsEmptyWrapperAndRealPayload() throws Exception {
        DownloadService.setLogger(mock(Logger.class));
        final Path dir = Files.createTempDirectory("capgo-brotli");
        File emptyOut = dir.resolve("empty.txt").toFile();
        File emptyIn = dir.resolve("empty.br").toFile();
        Files.write(emptyIn.toPath(), new byte[] { 0x1B, 0x00, 0x06 });
        DownloadService.decompressBrotli(emptyIn, emptyOut, "empty.br");
        assertEquals(0, emptyOut.length());

        File wrappedIn = dir.resolve("hello.br").toFile();
        File wrappedOut = dir.resolve("hello.txt").toFile();
        byte[] wrapped = new byte[] { 0x0b, 0x02, (byte) 0x80, 'h', 'e', 'l', 'l', 'o', 0x03 };
        Files.write(wrappedIn.toPath(), wrapped);
        DownloadService.decompressBrotli(wrappedIn, wrappedOut, "hello.br");
        assertEquals("hello", new String(Files.readAllBytes(wrappedOut.toPath()), StandardCharsets.UTF_8));

        File realIn = dir.resolve("payload.br").toFile();
        File realOut = dir.resolve("payload.txt").toFile();
        Files.write(
            realIn.toPath(),
            hexToBytes("1ba702f88d94abed6831a46e4b75213df69d8b08871d5db158a9b062f007672bc101c92bf781d73386bfc50a00")
        );
        DownloadService.decompressBrotli(realIn, realOut, "payload.br");
        String expected = "Capgo stream brotli test payload. ".repeat(20);
        assertEquals(expected, new String(Files.readAllBytes(realOut.toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void writeFileAtomicHashesDuringWrite() throws Exception {
        CryptoCipher.setLogger(mock(Logger.class));
        DownloadService.setLogger(mock(Logger.class));
        final Path dir = Files.createTempDirectory("capgo-hash-write");
        byte[] payload = "hash-while-write-payload".repeat(1000).getBytes(StandardCharsets.UTF_8);
        String expected = CryptoCipher.calcChecksum(new ByteArrayInputStream(payload));
        File dest = dir.resolve("dest.bin").toFile();
        DownloadService.writeFileAtomic(dest, new ByteArrayInputStream(payload), expected);
        assertArrayEquals(payload, Files.readAllBytes(dest.toPath()));
        assertEquals(expected, CryptoCipher.calcChecksum(dest));

        File bad = dir.resolve("bad.bin").toFile();
        try {
            DownloadService.writeFileAtomic(
                bad,
                new ByteArrayInputStream(payload),
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            );
            fail("expected checksum mismatch");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("Checksum verification failed"));
            assertFalse(bad.exists());
        }

        File existing = dir.resolve("existing.bin").toFile();
        Files.write(existing.toPath(), "keep-me".getBytes(StandardCharsets.UTF_8));
        try {
            DownloadService.writeFileAtomic(
                existing,
                new ByteArrayInputStream(payload),
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            );
            fail("expected checksum mismatch");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("Checksum verification failed"));
            assertEquals("keep-me", new String(Files.readAllBytes(existing.toPath()), StandardCharsets.UTF_8));
        }
    }

    @Test
    public void writeHttpBodyReplacesOn200AndAppendsOn206() throws Exception {
        DownloadService.setLogger(mock(Logger.class));
        final Path dir = Files.createTempDirectory("capgo-range-merge");
        byte[] full = new byte[64 * 1024];
        for (int i = 0; i < full.length; i++) {
            full[i] = (byte) i;
        }
        byte[] first = Arrays.copyOfRange(full, 0, 24 * 1024);
        byte[] second = Arrays.copyOfRange(full, 24 * 1024, full.length);
        File dest = dir.resolve("partial.bin").toFile();

        DownloadService.writeHttpBody(dest, new ByteArrayInputStream(first), 200, 0);
        assertArrayEquals(first, Files.readAllBytes(dest.toPath()));

        DownloadService.writeHttpBody(dest, new ByteArrayInputStream(second), 206, first.length);
        assertArrayEquals(full, Files.readAllBytes(dest.toPath()));

        byte[] other = "replaced-full-body".getBytes(StandardCharsets.UTF_8);
        DownloadService.writeHttpBody(dest, new ByteArrayInputStream(other), 200, dest.length());
        assertArrayEquals(other, Files.readAllBytes(dest.toPath()));

        assertFalse(DownloadService.shouldAppendHttpBody(200, 100));
        assertTrue(DownloadService.shouldAppendHttpBody(206, 100));
        assertFalse(DownloadService.shouldAppendHttpBody(206, 0));
    }

    @Test
    public void writeHttpBodyHonorsStopSignalAndKeepsPartial() throws Exception {
        DownloadService.setLogger(mock(Logger.class));
        final Path dir = Files.createTempDirectory("capgo-stop-partial");
        File dest = dir.resolve("partial.bin").toFile();
        byte[] first = "partial-body".getBytes(StandardCharsets.UTF_8);
        Files.write(dest.toPath(), first);

        BooleanSupplier stopAfterFirstChunk = new BooleanSupplier() {
            private int calls;

            @Override
            public boolean getAsBoolean() {
                // Pre-open, before read, after read, then stop before the next read.
                return ++calls > 3;
            }
        };

        byte[] resumeData = new byte[CryptoCipher.ioBufferBytes() + 1024];
        Arrays.fill(resumeData, (byte) 'x');

        try {
            DownloadService.writeHttpBody(dest, new ByteArrayInputStream(resumeData), 206, first.length, stopAfterFirstChunk, null);
            fail("expected stop to abort write");
        } catch (IOException e) {
            assertEquals("download_stopped", e.getMessage());
        }

        byte[] kept = Files.readAllBytes(dest.toPath());
        assertTrue(kept.length > first.length);
        assertArrayEquals(first, Arrays.copyOf(kept, first.length));
    }

    @Test
    public void planZipResumeWriteAppendsOnlyOnMatching206() {
        DownloadService.ZipWritePlan append = DownloadService.planZipResumeWrite(206, 1024, "bytes 1024-2047/4096");
        assertEquals(206, append.statusCode);
        assertEquals(1024, append.writeOffset);

        DownloadService.ZipWritePlan restartOn200 = DownloadService.planZipResumeWrite(200, 1024, null);
        assertEquals(200, restartOn200.statusCode);
        assertEquals(0, restartOn200.writeOffset);

        try {
            DownloadService.planZipResumeWrite(206, 1024, "bytes 512-1023/4096");
            fail("expected invalid content range to retry");
        } catch (DownloadService.DownloadRetryException e) {
            assertEquals("invalid_content_range", e.getMessage());
        }
    }

    @Test
    public void writeHttpBodyStopsBeforeTruncatingOn200() throws Exception {
        DownloadService.setLogger(mock(Logger.class));
        final Path dir = Files.createTempDirectory("capgo-stop-before-truncate");
        File dest = dir.resolve("partial.bin").toFile();
        byte[] existing = "keep-this-partial".getBytes(StandardCharsets.UTF_8);
        Files.write(dest.toPath(), existing);

        try {
            DownloadService.writeHttpBody(
                dest,
                new ByteArrayInputStream("replacement".getBytes(StandardCharsets.UTF_8)),
                200,
                dest.length(),
                () -> true,
                null
            );
            fail("expected stop before truncate");
        } catch (IOException e) {
            assertEquals("download_stopped", e.getMessage());
        }

        assertArrayEquals(existing, Files.readAllBytes(dest.toPath()));
    }

    @Test
    public void parseContentRangeStartReadsByteOffset() {
        assertEquals(1024, DownloadService.parseContentRangeStart("bytes 1024-2047/4096"));
        assertEquals(0, DownloadService.parseContentRangeStart("bytes 0-1023/*"));
        assertEquals(-1, DownloadService.parseContentRangeStart("invalid"));
    }

    @Test
    public void parseContentRangeReadsStartEndAndTotal() {
        DownloadService.ContentRangeInfo range = DownloadService.parseContentRange("bytes 1024-2047/4096");
        assertNotNull(range);
        assertEquals(1024, range.start);
        assertEquals(2047, range.end);
        assertEquals(4096, range.total);

        DownloadService.ContentRangeInfo unknown = DownloadService.parseContentRange("bytes 0-1023/*");
        assertNotNull(unknown);
        assertEquals(-1, unknown.total);
    }

    @Test
    public void validateZipDownloadCompleteAcceptsMatching206() throws Exception {
        final Path dir = Files.createTempDirectory("capgo-zip-complete");
        File dest = dir.resolve("bundle.zip").toFile();
        byte[] payload = new byte[4096];
        Files.write(dest.toPath(), payload);
        DownloadService.validateZipDownloadComplete(dest, 206, "bytes 0-4095/4096", 0, payload.length);
    }

    @Test
    public void validateZipDownloadCompleteRetriesIncomplete206() throws Exception {
        final Path dir = Files.createTempDirectory("capgo-zip-incomplete");
        File dest = dir.resolve("bundle.zip").toFile();
        Files.write(dest.toPath(), new byte[2048]);
        try {
            DownloadService.validateZipDownloadComplete(dest, 206, "bytes 0-2047/4096", 0, 2048);
            fail("expected incomplete download retry");
        } catch (DownloadService.DownloadRetryException e) {
            assertEquals("incomplete_download", e.getMessage());
        }
    }

    @Test
    public void validateZipDownloadCompleteRetriesUnknownTotal() throws Exception {
        final Path dir = Files.createTempDirectory("capgo-zip-unknown-total");
        File dest = dir.resolve("bundle.zip").toFile();
        Files.write(dest.toPath(), new byte[1024]);
        try {
            DownloadService.validateZipDownloadComplete(dest, 206, "bytes 0-1023/*", 0, 1024);
            fail("expected unknown total retry");
        } catch (DownloadService.DownloadRetryException e) {
            assertEquals("unknown_content_range_total", e.getMessage());
        }
    }

    @Test
    public void writeHttpBodyStopsAfterEofReadBeforeSuccess() throws Exception {
        DownloadService.setLogger(mock(Logger.class));
        final Path dir = Files.createTempDirectory("capgo-stop-after-eof");
        File dest = dir.resolve("partial.bin").toFile();
        final int[] calls = { 0 };

        try {
            DownloadService.writeHttpBody(dest, new ByteArrayInputStream(new byte[] { 1 }), 200, 0, () -> ++calls[0] > 4, null);
            fail("expected stop after eof read");
        } catch (IOException e) {
            assertEquals("download_stopped", e.getMessage());
        }

        assertEquals(1, dest.length());
    }

    @Test
    public void isRetryableHttpStatusMarksTransientCodes() {
        assertTrue(DownloadService.isRetryableHttpStatus(500));
        assertTrue(DownloadService.isRetryableHttpStatus(408));
        assertTrue(DownloadService.isRetryableHttpStatus(429));
        assertFalse(DownloadService.isRetryableHttpStatus(404));
        assertFalse(DownloadService.isRetryableHttpStatus(416));
    }

    @Test
    public void manifestPartialFileUsesStableHashAndPath() throws Exception {
        final Path dir = Files.createTempDirectory("capgo-partial-name");
        String hash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        File nested = DownloadService.manifestPartialFile(dir.toFile(), "bundle-a", hash, "nested/app.js");
        File root = DownloadService.manifestPartialFile(dir.toFile(), "bundle-a", hash, "app.js");
        File vendor = DownloadService.manifestPartialFile(dir.toFile(), "bundle-a", hash, "vendor/app.js");
        assertNotEquals(nested.getName(), root.getName());
        assertNotEquals(nested.getName(), vendor.getName());
        assertEquals(nested.getName(), DownloadService.manifestPartialFile(dir.toFile(), "bundle-a", hash, "nested/app.js").getName());
        // Concurrent downloads of the same file never share a partial.
        assertNotEquals(nested.getName(), DownloadService.manifestPartialFile(dir.toFile(), "bundle-b", hash, "nested/app.js").getName());
        assertTrue(nested.getName().startsWith("partial_"));
        assertTrue(nested.getName().contains("_" + hash + "_"));
        assertTrue(nested.getName().length() < 255);
        assertTrue(nested.getName().endsWith(".tmp"));
        File unsafe = DownloadService.manifestPartialFile(dir.toFile(), "../../escape", "../evil", "app.js");
        assertTrue(unsafe.getName().startsWith("partial_"));
        assertEquals(dir.toFile(), unsafe.getParentFile());
        assertEquals(unsafe.getName(), DownloadService.manifestPartialFile(dir.toFile(), "../../escape", "../evil", "app.js").getName());
    }

    @Test
    public void decryptAesFileStreamsRoundTrip() throws Exception {
        final Path dir = Files.createTempDirectory("capgo-aes");
        File file = dir.resolve("cipher.bin").toFile();
        byte[] iv = new byte[16];
        byte[] keyBytes = new byte[16];
        for (int i = 0; i < 16; i++) {
            iv[i] = (byte) i;
            keyBytes[i] = (byte) (31 - i);
        }
        javax.crypto.SecretKey key = new javax.crypto.spec.SecretKeySpec(keyBytes, "AES");
        byte[] plain = new byte[CryptoCipher.ioBufferBytes() * 2 + 1];
        for (int i = 0; i < plain.length; i++) {
            plain[i] = (byte) (i * 31);
        }
        javax.crypto.Cipher enc = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
        enc.init(javax.crypto.Cipher.ENCRYPT_MODE, key, new javax.crypto.spec.IvParameterSpec(iv));
        Files.write(file.toPath(), enc.doFinal(plain));
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        CryptoCipher.decryptAesFile(file, file, key, iv, false, null, digest);
        assertArrayEquals(plain, Files.readAllBytes(file.toPath()));
        assertEquals(CryptoCipher.calcChecksum(file), CryptoCipher.digestToHex(digest));

        File emptyPlain = dir.resolve("empty-plain.bin").toFile();
        enc.init(javax.crypto.Cipher.ENCRYPT_MODE, key, new javax.crypto.spec.IvParameterSpec(iv));
        Files.write(emptyPlain.toPath(), enc.doFinal(new byte[0]));
        byte[] emptyCipher = Files.readAllBytes(emptyPlain.toPath());
        try {
            CryptoCipher.decryptAesFile(emptyPlain, key, iv);
            fail("expected empty plaintext to be rejected");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("Empty decrypted data"));
            assertArrayEquals(emptyCipher, Files.readAllBytes(emptyPlain.toPath()));
        }
    }

    @Test
    public void decryptAesFileRejectsNullKeyWithoutNpe() throws Exception {
        final Path dir = Files.createTempDirectory("capgo-aes-null-key");
        File file = dir.resolve("cipher.bin").toFile();
        byte[] iv = new byte[16];
        Files.write(file.toPath(), new byte[] { 1, 2, 3, 4, 5, 6, 7, 8 });
        try {
            CryptoCipher.decryptAesFile(file, null, iv);
            fail("expected null session key to be rejected");
        } catch (NullPointerException e) {
            fail("null session key must not cause NPE");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("missing session key"));
        }
    }

    @Test
    public void decryptAesFileRejectsBadKeyWithoutNpe() throws Exception {
        final Path dir = Files.createTempDirectory("capgo-aes-bad-key");
        File file = dir.resolve("cipher.bin").toFile();
        byte[] iv = new byte[16];
        byte[] keyBytes = new byte[16];
        for (int i = 0; i < 16; i++) {
            iv[i] = (byte) i;
            keyBytes[i] = (byte) (31 - i);
        }
        javax.crypto.SecretKey encryptKey = new javax.crypto.spec.SecretKeySpec(keyBytes, "AES");
        javax.crypto.SecretKey decryptKey = new javax.crypto.spec.SecretKeySpec(new byte[16], "AES");
        byte[] plain = "capgo-aes-failure".getBytes(StandardCharsets.UTF_8);
        javax.crypto.Cipher enc = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
        enc.init(javax.crypto.Cipher.ENCRYPT_MODE, encryptKey, new javax.crypto.spec.IvParameterSpec(iv));
        byte[] cipherBytes = enc.doFinal(plain);
        Files.write(file.toPath(), cipherBytes);
        byte[] originalCipher = Files.readAllBytes(file.toPath());
        try {
            CryptoCipher.decryptAesFile(file, decryptKey, iv);
            fail("expected AES decrypt failure");
        } catch (NullPointerException e) {
            fail("AES decrypt failure must not cause NPE");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("AES file decryption failed"));
            assertArrayEquals(originalCipher, Files.readAllBytes(file.toPath()));
        }
    }

    @Test
    public void decryptFileFailsWhenPublicKeyIsUnusable() throws Exception {
        final Path dir = Files.createTempDirectory("capgo-aes-unusable-key");
        final File file = dir.resolve("cipher.bin").toFile();
        final byte[] cipherBytes = new byte[32];
        Arrays.fill(cipherBytes, (byte) 7);
        Files.write(file.toPath(), cipherBytes);
        try {
            CryptoCipher.decryptFile(file, "not-a-public-key", "aXY=:c2Vzc2lvbg==", CryptoCipher.calcChecksum(file));
            fail("an unusable public key must not leave the bundle encrypted silently");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("AES file decryption failed"));
        }
        assertArrayEquals(cipherBytes, Files.readAllBytes(file.toPath()));
    }

    @Test
    public void decryptAesFileRejectsCorruptedPaddingAndUnalignedCiphertext() throws Exception {
        final Path dir = Files.createTempDirectory("capgo-aes-strict");
        final byte[] iv = new byte[16];
        final byte[] keyBytes = new byte[16];
        for (int i = 0; i < 16; i++) {
            iv[i] = (byte) (i + 3);
            keyBytes[i] = (byte) (i * 7);
        }
        final javax.crypto.SecretKey key = new javax.crypto.spec.SecretKeySpec(keyBytes, "AES");
        // A final block claiming 4 bytes of padding whose padding bytes do not all match.
        final byte[] badPadding = new byte[16];
        Arrays.fill(badPadding, (byte) 'A');
        badPadding[12] = 1;
        badPadding[13] = 4;
        badPadding[14] = 4;
        badPadding[15] = 4;
        final javax.crypto.Cipher raw = javax.crypto.Cipher.getInstance("AES/CBC/NoPadding");
        raw.init(javax.crypto.Cipher.ENCRYPT_MODE, key, new javax.crypto.spec.IvParameterSpec(iv));
        final byte[] badPaddingCipher = raw.doFinal(badPadding);

        final javax.crypto.Cipher enc = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
        enc.init(javax.crypto.Cipher.ENCRYPT_MODE, key, new javax.crypto.spec.IvParameterSpec(iv));
        final byte[] valid = enc.doFinal("capgo-strict-aes".getBytes(StandardCharsets.UTF_8));
        final byte[] unaligned = Arrays.copyOf(valid, valid.length + 3);

        for (final byte[] cipherBytes : new byte[][] { badPaddingCipher, unaligned }) {
            final File file = Files.createTempFile(dir, "cipher", ".bin").toFile();
            Files.write(file.toPath(), cipherBytes);
            try {
                CryptoCipher.decryptAesFile(file, key, iv);
                fail("corrupted AES ciphertext must be rejected");
            } catch (IOException e) {
                assertTrue(e.getMessage().contains("AES file decryption failed"));
            }
            assertArrayEquals(cipherBytes, Files.readAllBytes(file.toPath()));
        }
    }

    @Test
    public void decryptAESRejectsFailureWithoutNull() throws Exception {
        byte[] iv = new byte[16];
        byte[] keyBytes = new byte[16];
        javax.crypto.SecretKey key = new javax.crypto.spec.SecretKeySpec(keyBytes, "AES");
        try {
            CryptoCipher.decryptAES(new byte[] { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15 }, key, iv);
            fail("expected AES decrypt failure");
        } catch (java.security.GeneralSecurityException e) {
            assertNotNull(e.getMessage());
        }
    }

    @Test
    public void unsetChannelClearsOverrideWhenAllowed() {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(editor.remove("CapacitorUpdater.defaultChannel")).thenReturn(editor);

        updater.defaultChannel = "beta";
        final Map<String, Object>[] resultHolder = new Map[1];

        updater.unsetChannel(editor, "CapacitorUpdater.defaultChannel", "stable", true, (res) -> {
            resultHolder[0] = res;
        });

        assertNotNull(resultHolder[0]);
        assertEquals("ok", resultHolder[0].get("status"));
        assertEquals("Channel override removed", resultHolder[0].get("message"));
        assertEquals("stable", updater.defaultChannel);
        verify(editor).remove("CapacitorUpdater.defaultChannel");
        verify(editor).apply();
    }

    @Test
    public void unsetChannelRejectsWhenDisabledByConfig() {
        final CapgoUpdater updater = new CapgoUpdater(mock(Logger.class));
        final SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);

        updater.defaultChannel = "beta";
        final Map<String, Object>[] resultHolder = new Map[1];

        updater.unsetChannel(editor, "CapacitorUpdater.defaultChannel", "stable", false, (res) -> {
            resultHolder[0] = res;
        });

        assertNotNull(resultHolder[0]);
        assertEquals("disabled_by_config", resultHolder[0].get("error"));
        assertEquals("unsetChannel is disabled by configuration", resultHolder[0].get("message"));
        assertEquals("beta", updater.defaultChannel);
        verify(editor, never()).remove(anyString());
        verify(editor, never()).apply();
    }

    private static byte[] hexToBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static int leftoverAssetTemps(final File dest) {
        final File[] leftovers = dest.getParentFile().listFiles((dir, name) -> name.startsWith("capgo_asset_") && name.endsWith(".tmp"));
        return leftovers == null ? 0 : leftovers.length;
    }
}
