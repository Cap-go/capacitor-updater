/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package ee.forgr.capacitor_updater;

import android.app.ActivityManager;
import android.content.Context;
import android.content.res.AssetManager;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.work.Data;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import com.getcapacitor.CapConfig;
import com.getcapacitor.PluginConfig;
import com.google.common.util.concurrent.ListenableFuture;
import java.io.*;
import java.io.FileInputStream;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.function.ToLongFunction;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.ConnectionPool;
import okhttp3.CookieJar;
import okhttp3.Dispatcher;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;
import org.brotli.dec.BrotliInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

public class DownloadService extends Worker {

    /** A refused HTTPS to HTTP redirect. Permanent for the given URL, so downloads must not retry it. */
    static final class BlockedRedirectException extends IOException {

        BlockedRedirectException() {
            super("Blocked HTTPS to HTTP redirect; set allowHttpsToHttpRedirect to true to allow it");
        }
    }

    static class DownloadRetryException extends RuntimeException {

        final boolean resumeRejected;
        /** The body stopped before the advertised length: the connection dropped, not a server answer. */
        final boolean bodyCut;

        DownloadRetryException(String message) {
            this(message, null, false);
        }

        DownloadRetryException(String message, Throwable cause) {
            this(message, cause, false);
        }

        DownloadRetryException(String message, Throwable cause, boolean resumeRejected) {
            this(message, cause, resumeRejected, false);
        }

        private DownloadRetryException(String message, Throwable cause, boolean resumeRejected, boolean bodyCut) {
            super(message, cause);
            this.resumeRejected = resumeRejected;
            this.bodyCut = bodyCut;
        }

        static DownloadRetryException incompleteBody(boolean bodyCut) {
            return new DownloadRetryException("incomplete_download", null, false, bodyCut);
        }
    }

    private static final class ManifestDownloadRetryException extends DownloadRetryException {

        final Map<String, String> failureSummary;

        ManifestDownloadRetryException(String message, Map<String, String> failureSummary) {
            super(message);
            this.failureSummary = failureSummary;
        }
    }

    private static final class InsufficientDiskSpaceException extends RuntimeException {

        InsufficientDiskSpaceException() {
            super("insufficient_disk_space");
        }

        InsufficientDiskSpaceException(Throwable cause) {
            super("insufficient_disk_space", cause);
        }
    }

    /** Thrown when manifest download worker tasks did not finish before shutdown grace timeout. */
    static final class IncompleteShutdownException extends RuntimeException {

        IncompleteShutdownException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    static final class ZipWritePlan {

        final int statusCode;
        final long writeOffset;

        ZipWritePlan(int statusCode, long writeOffset) {
            this.statusCode = statusCode;
            this.writeOffset = writeOffset;
        }
    }

    static final class ContentRangeInfo {

        final long start;
        final long end;
        final long total;

        ContentRangeInfo(long start, long end, long total) {
            this.start = start;
            this.end = end;
            this.total = total;
        }
    }

    private static volatile Logger logger;
    private static final Object LOGGER_LOCK = new Object();

    @androidx.annotation.Nullable
    static Logger logger() {
        return logger;
    }

    private static void debugManifestFile(String prefix, String value) {
        final Logger log = logger;
        if (log == null) return;
        final Logger.LogLevel level = log.level;
        // Custom loggers can override debug() independently of the built-in level filter.
        if (level == null || level == Logger.LogLevel.debug || log.getClass() != Logger.class) {
            log.debug(prefix + value);
        }
    }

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

    public static final String URL = "URL";
    public static final String ID = "id";
    public static final String PERCENT = "percent";
    public static final String FILEDEST = "filendest";
    public static final String DOCDIR = "docdir";
    /** Output flag: the worker refused before requesting any byte (the attempt never transferred). */
    public static final String PRE_REQUEST_REFUSAL = "pre_request_refusal";
    /** Output flag: manifest worker tasks did not finish draining before shutdown timeout; defer staging cleanup. */
    public static final String INCOMPLETE_DRAIN = "incomplete_drain";

    /** A refusal raised before the HTTP request is made. */
    static final class PreRequestRefusalException extends RuntimeException {

        PreRequestRefusalException(final String message) {
            super(message);
        }
    }

    /** Minimum free space before a ZIP request: twice the 50MB default size estimate. */
    static final long MIN_ZIP_FREE_BYTES = 2L * 50 * 1024 * 1024;
    private static final long MANIFEST_FILE_DISK_ESTIMATE_BYTES = 100L * 1024L;
    private static final long MIN_MANIFEST_DISK_ESTIMATE_BYTES = 50L * 1024L * 1024L;

    /**
     * Conservative free-space threshold for a manifest update (100 KB per file, 50 MB floor, doubled),
     * matching iOS {@code manifestDiskEstimate(fileCount:) * 2}.
     */
    static long manifestMinFreeBytes(int fileCount) {
        long clampedCount = Math.max(0L, fileCount);
        long estimate = Math.max(clampedCount * MANIFEST_FILE_DISK_ESTIMATE_BYTES, MIN_MANIFEST_DISK_ESTIMATE_BYTES);
        return estimate > Long.MAX_VALUE / 2L ? Long.MAX_VALUE : estimate * 2L;
    }

    /**
     * Flushes pending async bundle/cache deletions before manifest file writes when free space on
     * {@code targetDir} is below the conservative manifest threshold, observing cancellation via {@code stopped}.
     */
    static boolean drainPendingDeletionsIfLowSpaceForManifest(File targetDir, int fileCount, java.util.function.BooleanSupplier stopped) {
        if (targetDir == null || !targetDir.exists() || !CapgoUpdater.hasPendingBundleDeletions()) {
            return false;
        }
        if (targetDir.getUsableSpace() >= manifestMinFreeBytes(fileCount)) {
            return false;
        }
        CapgoUpdater.drainPendingBundleDeletions(CapgoUpdater.DEFAULT_ASYNC_DELETE_DRAIN_TIMEOUT_MS, stopped);
        if (stopped != null && stopped.getAsBoolean()) {
            throw new DownloadRetryException(DOWNLOAD_STOPPED_ERROR);
        }
        return true;
    }

    /**
     * Checks usable space on {@code directory} for a ZIP download, draining pending async deletions when below
     * {@code requiredBytes}. Throws {@link DownloadRetryException} if stopped during the drain so callers keep
     * any resumable partial files intact instead of deleting them as an insufficient-space failure.
     */
    static long checkZipSpaceWithDrain(File directory, long requiredBytes, java.util.function.BooleanSupplier stopped) {
        long availableSpace = usableSpaceBytes(directory);
        if (requiredBytes > 0 && availableSpace < requiredBytes) {
            if (CapgoUpdater.hasPendingBundleDeletions()) {
                CapgoUpdater.drainPendingBundleDeletions(CapgoUpdater.DEFAULT_ASYNC_DELETE_DRAIN_TIMEOUT_MS, stopped);
                if (stopped != null && stopped.getAsBoolean()) {
                    throw new DownloadRetryException("download_stopped");
                }
            }
            // Always re-sample on the low-space path: an unlink may have finished after the first reading.
            availableSpace = usableSpaceBytes(directory);
        }
        return availableSpace;
    }

    public static final String ERROR = "error";
    public static final String VERSION = "version";
    public static final String SESSIONKEY = "sessionkey";
    public static final String CHECKSUM = "checksum";
    public static final String PUBLIC_KEY = "publickey";
    public static final String IS_MANIFEST = "is_manifest";
    public static final String APP_ID = "app_id";
    public static final String pluginVersion = "plugin_version";
    public static final String INSTALL_SOURCE = "install_source";
    public static final String STATS_URL = "stats_url";
    public static final String STREAMED_SHA256 = "streamed_sha256";
    static final int MANIFEST_INLINE_MAX_BYTES = 256 * 1024;
    public static final String DEVICE_ID = "device_id";
    public static final String CUSTOM_ID = "custom_id";
    public static final String VERSION_BUILD = "version_build";
    static final String QUEUED_PREVIEW = "queued_preview";
    static final String QUEUED_HTTPS_ONLY = "queued_https_only";
    static final String QUEUED_ALLOW_DOWNGRADE = "queued_allow_downgrade";
    static final String NATIVE_UPDATE_TIME = "native_update_time";
    public static final String VERSION_CODE = "version_code";
    public static final String VERSION_OS = "version_os";
    public static final String DEFAULT_CHANNEL = "default_channel";
    public static final String IS_PROD = "is_prod";
    public static final String IS_EMULATOR = "is_emulator";
    public static final String HTTP3 = "http3";
    // 32 files in flight on every device to start. Fewer leaves 2-core phones waiting on per-request latency;
    // capping by CPU count (8 on 4 cores) was 2-4x slower on emulators limited to 2, 4 and 8 cores.
    // ManifestConcurrency raises a run to 256 once its host answers over HTTP/2 or HTTP/3. Manifest files use
    // synchronous calls, which the dispatcher limits below do not apply to; they keep async API calls bounded.
    static final int MANIFEST_MAX_CONCURRENT_FILES = 32;
    static final int MANIFEST_LOW_RAM_CONCURRENT_FILES = 6;
    static final int MAX_ZIP_WORK_RETRIES = 4;
    static final int MAX_ZIP_INLINE_RETRIES = 2;
    static final long ZIP_INLINE_RETRY_BASE_DELAY_MS = 250L;
    static volatile int zipInlineRetryMaxRetries = MAX_ZIP_INLINE_RETRIES;
    static volatile long zipInlineRetryBaseDelayMs = ZIP_INLINE_RETRY_BASE_DELAY_MS;
    static volatile ToLongFunction<File> zipUsableSpaceProvider = null;
    static volatile Call.Factory zipCallFactoryOverride = null;
    static final String ZIP_PARTIAL_PREFIX = "partial_zip_";
    static final String ZIP_PARTIAL_SUFFIX = ".tmp";
    static final String ZIP_PARTIAL_META_SUFFIX = ".meta";
    /** Keep at least two recent ZIP partials (for up to two days) so a second version does not evict a waiting retry. */
    static final int MAX_ZIP_PARTIALS = 2;
    static final long ZIP_PARTIAL_MAX_AGE_MS = 2L * 24L * 60L * 60L * 1000L;
    static final int MAX_SETTLEMENT_RETRIES = 3;
    // WorkManager retains this count across process restarts even if preferences lose the
    // settlement counter. Leave room for transfer retries and waits for an old executor.
    static final int SETTLEMENT_RUN_LIMIT = 64;
    static final long MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES = 512L * 1024L * 1024L;
    private static final int SHARED_MAX_REQUESTS = 64;
    private static final String UPDATE_FILE = "update.dat";
    private static final ConcurrentHashMap<String, Set<ExecutorService>> ACTIVE_MANIFEST_EXECUTORS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, AtomicInteger> ACTIVE_MANIFEST_STAGING_RUNS = new ConcurrentHashMap<>();

    // A replacement run of the same UUID may start while stopped tasks are still draining.
    private static final Set<File> ACTIVE_MANIFEST_PARTIALS = ConcurrentHashMap.newKeySet();
    private static final Set<String> ACTIVE_ZIP_PARTIALS = ConcurrentHashMap.newKeySet();
    private static final Object ZIP_PARTIALS_LOCK = new Object();

    // Only the terminal cancellation observer requests deletion. WorkManager also
    // stops workers for rescheduling, in which case the partials must survive.
    private static final ConcurrentHashMap<String, File> CANCELLED_STAGING = new ConcurrentHashMap<>();

    static void deleteCancelledStaging(File root, String dest) {
        if (root == null || !CapgoUpdater.isManifestStagingFolderName(dest)) return;
        CANCELLED_STAGING.put(dest, root);
        drainCancelledStaging(dest);
    }

    private static void drainCancelledStaging(String dest) {
        if (!CANCELLED_STAGING.containsKey(dest) || hasActiveManifestStagingDest(dest)) return;
        File root = CANCELLED_STAGING.remove(dest);
        if (root != null) CapgoUpdater.deleteManifestStagingFolderAt(root, dest, logger);
    }

    static void registerManifestStagingRun(final String dest) {
        if (dest == null || dest.isEmpty()) {
            return;
        }
        ACTIVE_MANIFEST_STAGING_RUNS.compute(dest, (key, existing) -> {
            if (existing == null) {
                return new AtomicInteger(1);
            }
            existing.incrementAndGet();
            return existing;
        });
    }

    static void unregisterManifestStagingRun(final String dest) {
        if (dest == null || dest.isEmpty()) {
            return;
        }
        ACTIVE_MANIFEST_STAGING_RUNS.computeIfPresent(dest, (key, existing) -> existing.decrementAndGet() > 0 ? existing : null);
        drainCancelledStaging(dest);
    }

    static void registerManifestExecutor(final String dest, final ExecutorService executor) {
        if (dest == null || dest.isEmpty() || executor == null) {
            return;
        }
        ACTIVE_MANIFEST_EXECUTORS.compute(dest, (key, existing) -> {
            final Set<ExecutorService> executors = existing != null ? existing : ConcurrentHashMap.newKeySet();
            executors.add(executor);
            return executors;
        });
    }

    static void unregisterManifestExecutorIfTerminated(final String dest, final ExecutorService executor) {
        if (dest == null || dest.isEmpty() || executor == null || !executor.isTerminated()) {
            return;
        }
        unregisterManifestExecutor(dest, executor);
    }

    private static void unregisterManifestExecutor(String dest, ExecutorService executor) {
        ACTIVE_MANIFEST_EXECUTORS.computeIfPresent(dest, (key, existing) -> {
            existing.remove(executor);
            return existing.isEmpty() ? null : existing;
        });
        drainCancelledStaging(dest);
    }

    static Set<String> getActiveManifestStagingDests() {
        final Set<String> activeDests = new HashSet<>();
        for (final String dest : new ArrayList<>(ACTIVE_MANIFEST_EXECUTORS.keySet())) {
            ACTIVE_MANIFEST_EXECUTORS.computeIfPresent(dest, (key, existing) -> {
                existing.removeIf(ExecutorService::isTerminated);
                if (!existing.isEmpty()) {
                    activeDests.add(key);
                    return existing;
                }
                return null;
            });
        }
        for (final Map.Entry<String, AtomicInteger> entry : ACTIVE_MANIFEST_STAGING_RUNS.entrySet()) {
            if (entry.getValue().get() > 0) {
                activeDests.add(entry.getKey());
            }
        }
        return activeDests;
    }

    static boolean hasActiveManifestStagingDest(final String dest) {
        if (dest == null || dest.isEmpty()) {
            return false;
        }
        final AtomicInteger activeRuns = ACTIVE_MANIFEST_STAGING_RUNS.get(dest);
        if (activeRuns != null && activeRuns.get() > 0) {
            return true;
        }
        return hasActiveManifestExecutor(dest);
    }

    private static boolean hasActiveManifestExecutor(String dest) {
        final AtomicBoolean active = new AtomicBoolean(false);
        ACTIVE_MANIFEST_EXECUTORS.computeIfPresent(dest, (key, existing) -> {
            existing.removeIf(ExecutorService::isTerminated);
            if (!existing.isEmpty()) {
                active.set(true);
                return existing;
            }
            return null;
        });
        return active.get();
    }

    // Shared OkHttpClient to prevent resource leaks
    protected static volatile OkHttpClient sharedClient;
    private static final Object HTTP_CLIENT_LOCK = new Object();
    // Match CapgoUpdater.timeout / responseTimeout default (20s). OkHttp's 10s
    // defaults were unused by the plugin config and aborted slow manifest GETs.
    private static volatile int httpTimeoutMs = 20_000;
    // Off by default: a redirect must never downgrade updater traffic from HTTPS to plain HTTP.
    private static volatile boolean allowHttpsToHttpRedirect = false;
    // Config httpsOnly (default true): every request and every redirect hop through sharedClient must be https.
    // When true it overrides allowHttpsToHttpRedirect: an https -> http redirect is rejected even if that flag is set.
    static volatile boolean httpsOnly = true;
    private static volatile String currentAppId = "unknown";
    private static volatile String currentPluginVersion = "unknown";
    private static volatile String currentVersionOs = "unknown";

    // OkHttp retains typed tags on redirects. A resumed transfer must never publish its
    // queued options to other workers, or inherit another worker's later initialization.
    static final class ManifestTransport {

        final boolean httpsOnly;
        final boolean allowDowngrade;
        final boolean http3;
        final int timeoutSeconds;
        final String userAgent;

        final String configuredStatsUrl;
        final boolean persistModifyUrl;

        ManifestTransport(Data inputs, PluginConfig config) {
            configuredStatsUrl = config.getString("statsUrl", CapacitorUpdaterPlugin.statsUrlDefault);
            persistModifyUrl = config.getBoolean("persistModifyUrl", false);
            httpsOnly = inputs.getBoolean(QUEUED_HTTPS_ONLY, true) || config.getBoolean("httpsOnly", true);
            allowDowngrade = inputs.getBoolean(QUEUED_ALLOW_DOWNGRADE, false) && config.getBoolean("allowHttpsToHttpRedirect", false);
            http3 = inputs.getBoolean(HTTP3, true) && config.getBoolean("http3", true);
            userAgent = buildUserAgent(inputs.getString(APP_ID), inputs.getString(pluginVersion), inputs.getString(VERSION_OS));
            int seconds = config.getInt("responseTimeout", 20);
            timeoutSeconds = responseTimeoutSeconds(seconds);
        }
    }

    static int responseTimeoutSeconds(int seconds) {
        return seconds > 0 ? Math.min(seconds, 600) : 20;
    }

    private ManifestTransport recoveredTransport;
    private volatile boolean workManagerRetry = false;

    // A recovered request must never redirect queued identifiers to a different recipient.
    // Recheck persisted overrides at send time, including changes during a long transfer.
    static boolean permitsRecoveredStats(String queued, ManifestTransport transport, android.content.SharedPreferences prefs) {
        String current = transport.configuredStatsUrl;
        if (transport.persistModifyUrl) current = prefs.getString(CapacitorUpdaterPlugin.STATS_URL_PREF_KEY, current);
        if (current == null || current.trim().isEmpty() || !current.trim().equals(queued)) return false;
        synchronized (CapacitorUpdaterPlugin.INSTANCE_LOADED_LOCK) {
            CapacitorUpdaterPlugin plugin = CapacitorUpdaterPlugin.currentPlugin();
            if (plugin == null) return !CapacitorUpdaterPlugin.instanceLoaded;
            return plugin.implementation != null && queued.equals(plugin.implementation.statsUrl);
        }
    }

    static boolean requiresHttps(Request request) {
        ManifestTransport policy = request.tag(ManifestTransport.class);
        return policy == null ? httpsOnly : policy.httpsOnly;
    }

    static boolean allowsDowngrade(Request request) {
        ManifestTransport policy = request.tag(ManifestTransport.class);
        return policy == null ? allowHttpsToHttpRedirect : policy.allowDowngrade;
    }

    // Initialize shared client with User-Agent interceptor
    static {
        Dispatcher dispatcher = new Dispatcher();
        dispatcher.setMaxRequests(SHARED_MAX_REQUESTS);
        dispatcher.setMaxRequestsPerHost(MANIFEST_MAX_CONCURRENT_FILES);
        sharedClient = new OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(new ConnectionPool(MANIFEST_MAX_CONCURRENT_FILES, 5, TimeUnit.MINUTES))
            .protocols(Arrays.asList(Protocol.HTTP_2, Protocol.HTTP_1_1))
            // Never share cookies with Capgo endpoints: the app's java.net.CookieHandler default is
            // Capacitor's WebView cookie manager, and it must not see (or be fed by) plugin traffic.
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(httpTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(httpTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(httpTimeoutMs, TimeUnit.MILLISECONDS)
            .addInterceptor((chain) -> {
                Request originalRequest = chain.request();
                // Reject plain http before OkHttp opens a connection (the network interceptor below covers redirect hops).
                assertHttpsAllowed(originalRequest);
                ManifestTransport policy = originalRequest.tag(ManifestTransport.class);
                String userAgent = policy == null ? buildUserAgent(currentAppId, currentPluginVersion, currentVersionOs) : policy.userAgent;
                Request requestWithUserAgent = originalRequest.newBuilder().header("User-Agent", userAgent).build();
                // Apply the cold worker's configuration before HTTP/3 or OkHttp opens a connection.
                if (policy != null) {
                    chain = chain
                        .withConnectTimeout(policy.timeoutSeconds, TimeUnit.SECONDS)
                        .withReadTimeout(policy.timeoutSeconds, TimeUnit.SECONDS)
                        .withWriteTimeout(policy.timeoutSeconds, TimeUnit.SECONDS);
                }
                return chain.proceed(requestWithUserAgent);
            })
            // Last application interceptor: tagged https downloads go over HttpEngine (HTTP/3) when available.
            .addInterceptor(new Http3.EngineInterceptor())
            .addNetworkInterceptor((chain) -> {
                // Network interceptor: runs once per hop, so a redirect to http is rejected here too.
                assertHttpsAllowed(chain.request());
                Response response = chain.proceed(chain.request());
                // Record serial hops even if a later hop fails and the response chain never reaches the worker.
                ManifestConcurrency concurrency = chain.request().tag(ManifestConcurrency.class);
                if (concurrency != null && !ManifestConcurrency.isMultiplexed(response.protocol())) {
                    concurrency.observe(response.protocol());
                }
                if (isHttpsToHttpRedirect(response)) {
                    if (requiresHttps(chain.request())) {
                        String location = response.header("Location");
                        response.close();
                        throw new IOException(CapgoUpdater.httpsOnlyMessage(location));
                    }
                    if (!allowsDowngrade(chain.request())) {
                        response.close();
                        throw new BlockedRedirectException();
                    }
                }
                return response;
            })
            .build();
    }

    static void setAllowHttpsToHttpRedirect(boolean allow) {
        allowHttpsToHttpRedirect = allow;
    }

    static boolean isAllowHttpsToHttpRedirect() {
        return allowHttpsToHttpRedirect;
    }

    static void setHttpsOnly(boolean enabled) {
        httpsOnly = enabled;
    }

    /** httpsOnly gate shared by both interceptors; throws for any non-https request when enabled. */
    static void assertHttpsAllowed(Request request) throws IOException {
        if (requiresHttps(request) && !request.isHttps()) {
            String message = CapgoUpdater.httpsOnlyMessage(request.url().toString());
            if (logger != null) {
                logger.error(message);
            }
            throw new IOException(message);
        }
    }

    static boolean isHttpsToHttpRedirect(Response response) {
        if (!response.isRedirect() || !response.request().isHttps()) {
            return false;
        }
        String location = response.header("Location");
        if (location == null) {
            return false;
        }
        HttpUrl target = response.request().url().resolve(location);
        return target != null && !target.isHttps();
    }

    static int httpTimeoutMs() {
        return httpTimeoutMs;
    }

    static void applyHttpTimeouts(int timeoutMs) {
        // OkHttp treats 0 as infinite; keep plugin responseTimeout floor (20s default).
        int ms = timeoutMs > 0 ? timeoutMs : 20_000;
        synchronized (HTTP_CLIENT_LOCK) {
            if (
                sharedClient.connectTimeoutMillis() == ms &&
                sharedClient.readTimeoutMillis() == ms &&
                sharedClient.writeTimeoutMillis() == ms
            ) {
                httpTimeoutMs = ms;
                return;
            }
            sharedClient = sharedClient
                .newBuilder()
                .connectTimeout(ms, TimeUnit.MILLISECONDS)
                .readTimeout(ms, TimeUnit.MILLISECONDS)
                .writeTimeout(ms, TimeUnit.MILLISECONDS)
                .build();
            httpTimeoutMs = ms;
        }
    }

    static int manifestMaxConcurrentFiles() {
        return MANIFEST_MAX_CONCURRENT_FILES;
    }

    static int manifestMaxConcurrentFiles(boolean lowRamDevice) {
        return lowRamDevice ? MANIFEST_LOW_RAM_CONCURRENT_FILES : MANIFEST_MAX_CONCURRENT_FILES;
    }

    static int manifestDecodePermits(int availableProcessors) {
        return Math.min(4, Math.max(2, availableProcessors));
    }

    // Waiting for a previous worker to release a partial is not a failed transfer.
    private static final class ManifestTransferBusyException extends DownloadRetryException {

        ManifestTransferBusyException() {
            super("manifest_transfer_busy");
        }
    }

    private boolean shouldRetryDownload(DownloadRetryException failure) {
        return failure instanceof ManifestTransferBusyException || shouldRetryWorkAttempt(getRunAttemptCount());
    }

    static boolean shouldRetryWorkAttempt(int runAttemptCount) {
        return runAttemptCount < MAX_ZIP_WORK_RETRIES;
    }

    private boolean isLowRamDevice() {
        try {
            ActivityManager am = (ActivityManager) getApplicationContext().getSystemService(Context.ACTIVITY_SERVICE);
            return am != null && am.isLowRamDevice();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static String buildUserAgent(String appId, String pluginVersion, String versionOs) {
        return (
            "CapacitorUpdater/" +
            sanitizeUserAgentValue(pluginVersion) +
            " (" +
            sanitizeUserAgentValue(appId) +
            ") android/" +
            sanitizeUserAgentValue(versionOs)
        );
    }

    private static String sanitizeUserAgentValue(String value) {
        if (value == null || value.isEmpty()) {
            return "unknown";
        }

        StringBuilder sanitized = new StringBuilder();
        value.codePoints().forEach((cp) -> {
            boolean isVisibleAscii = cp >= 0x20 && cp <= 0x7E;
            boolean isIso88591 = cp >= 0xA0 && cp <= 0xFF;
            if (isVisibleAscii || isIso88591) {
                sanitized.appendCodePoint(cp);
            }
        });

        String result = sanitized.toString().trim();
        return result.isEmpty() ? "unknown" : result;
    }

    // Method to update User-Agent values
    public static void updateUserAgent(String appId, String pluginVersion, String versionOs) {
        currentAppId = sanitizeUserAgentValue(appId);
        currentPluginVersion = sanitizeUserAgentValue(pluginVersion);
        currentVersionOs = sanitizeUserAgentValue(versionOs);
        if (logger != null) {
            logger.debug("Updated User-Agent: " + buildUserAgent(currentAppId, currentPluginVersion, currentVersionOs));
        }
    }

    private int lastProgressPercent = -1;
    private int sentProgressPercent = -1;
    private boolean progressWriting;
    private volatile Set<Call> activeCalls = ConcurrentHashMap.newKeySet();
    // The manifest run in progress on this worker; null outside handleManifestDownload.
    private volatile ManifestConcurrency manifestConcurrency;
    long manifestShutdownGraceTimeoutMs = 10_000L;

    public DownloadService(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
        // Use shared client - no need to create new instances

        // Clean up old temporary files on service initialization
        cleanupOldTempFiles(getApplicationContext().getCacheDir());
        cleanupOldTempFiles(new File(getApplicationContext().getCacheDir(), "capgo_downloads"));
    }

    private Set<Call> activeCalls() {
        Set<Call> calls = activeCalls;
        if (calls == null) {
            synchronized (this) {
                calls = activeCalls;
                if (calls == null) {
                    calls = ConcurrentHashMap.newKeySet();
                    activeCalls = calls;
                }
            }
        }
        return calls;
    }

    @Override
    public void onStopped() {
        super.onStopped();
        cancelActiveCalls();
        // Last: this can wait for a progress write that is being queued.
        resetProgress(Integer.MAX_VALUE);
    }

    private void cancelActiveCalls() {
        Set<Call> calls = activeCalls;
        if (calls == null) {
            return;
        }
        for (Call call : calls) {
            try {
                call.cancel();
            } catch (Exception ignored) {
                // Best-effort cancellation of in-flight calls on worker stop.
            }
        }
        calls.clear();
    }

    private static final class TrackedResponseBody extends ResponseBody {

        private final ResponseBody delegate;
        private final Runnable onClose;
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private volatile BufferedSource wrappedSource;

        TrackedResponseBody(ResponseBody delegate, Runnable onClose) {
            this.delegate = delegate;
            this.onClose = onClose;
        }

        private void releaseOnce() {
            if (closed.compareAndSet(false, true)) {
                onClose.run();
            }
        }

        @Nullable
        @Override
        public MediaType contentType() {
            return delegate.contentType();
        }

        @Override
        public long contentLength() {
            return delegate.contentLength();
        }

        @NonNull
        @Override
        public BufferedSource source() {
            BufferedSource current = wrappedSource;
            if (current == null) {
                synchronized (this) {
                    current = wrappedSource;
                    if (current == null) {
                        current = Okio.buffer(
                            new ForwardingSource(delegate.source()) {
                                @Override
                                public void close() throws IOException {
                                    try {
                                        super.close();
                                    } finally {
                                        releaseOnce();
                                    }
                                }
                            }
                        );
                        wrappedSource = current;
                    }
                }
            }
            return current;
        }

        @Override
        public void close() {
            try {
                delegate.close();
            } finally {
                releaseOnce();
            }
        }
    }

    static final String DOWNLOAD_STOPPED_ERROR = "download_stopped";

    private Response executeTrackedCall(Call call) throws IOException {
        return executeTrackedCall(call, () -> false);
    }

    private Response executeTrackedCall(Call call, BooleanSupplier shouldStop) throws IOException {
        if (isStopped() || shouldStop.getAsBoolean()) {
            call.cancel();
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        Set<Call> calls = activeCalls();
        calls.add(call);
        boolean ownershipTransferred = false;
        boolean shouldCloseResponse = false;
        Response response = null;
        try {
            if (isStopped() || shouldStop.getAsBoolean()) {
                call.cancel();
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            response = call.execute();
            shouldCloseResponse = true;
            if (isStopped() || shouldStop.getAsBoolean()) {
                call.cancel();
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            ResponseBody body = response.body();
            if (body == null) {
                shouldCloseResponse = false;
                return response;
            }
            Response tracked = response
                .newBuilder()
                .body(new TrackedResponseBody(body, () -> calls.remove(call)))
                .build();
            ownershipTransferred = true;
            shouldCloseResponse = false;
            return tracked;
        } finally {
            if (shouldCloseResponse && response != null) {
                try {
                    response.close();
                } catch (Exception ignored) {
                    // Best-effort close on aborted response.
                }
            }
            if (!ownershipTransferred) {
                calls.remove(call);
            }
        }
    }

    private synchronized void setProgress(int percent) {
        if (percent <= lastProgressPercent) return;
        lastProgressPercent = percent;
        if (!progressWriting) writeProgress();
    }

    // WorkManager writes progress on the serial queue that also settles the job, one or more fsyncs per row on
    // low-RAM phones. Keep a single write in flight, so a finished download never waits behind old percentages.
    private synchronized void writeProgress() {
        progressWriting = true;
        sentProgressPercent = lastProgressPercent;
        final ListenableFuture<Void> write = setProgressAsync(new Data.Builder().putInt(PERCENT, sentProgressPercent).build());
        if (write == null) {
            // No future to wait on (a custom or test ProgressUpdater): never block later writes or the download.
            progressWriting = false;
            return;
        }
        write.addListener(this::onProgressWritten, Runnable::run);
    }

    // Also runs for failed and cancelled writes, and inline for a write that is already complete.
    private synchronized void onProgressWritten() {
        progressWriting = false;
        if (lastProgressPercent > sentProgressPercent) writeProgress();
    }

    private synchronized void resetProgress(int percent) {
        lastProgressPercent = percent;
        sentProgressPercent = percent;
    }

    private Result createFailureResult(String error) {
        return createFailureResult(error, null, null, false);
    }

    private Result createFailureResult(String error, String version, String dest, boolean isManifest) {
        return createFailureResult(error, version, dest, isManifest, false);
    }

    private Result createFailureResult(String error, String version, String dest, boolean isManifest, boolean preRequestRefusal) {
        return createFailureResult(error, version, dest, isManifest, preRequestRefusal, false);
    }

    private Result createFailureResult(
        String error,
        String version,
        String dest,
        boolean isManifest,
        boolean preRequestRefusal,
        boolean incompleteDrain
    ) {
        Data.Builder builder = new Data.Builder().putString(ERROR, error);
        if (preRequestRefusal) {
            builder.putBoolean(PRE_REQUEST_REFUSAL, true);
        }
        if (incompleteDrain) {
            builder.putBoolean(INCOMPLETE_DRAIN, true);
        }
        if (version != null) {
            builder.putString(VERSION, version);
        }
        if (dest != null) {
            builder.putString(FILEDEST, dest);
        }
        if (isManifest) {
            builder.putBoolean(IS_MANIFEST, true);
        }
        return Result.failure(builder.build());
    }

    private Result createSuccessResult(String dest, String version, String sessionKey, String checksum, boolean isManifest) {
        return createSuccessResult(dest, version, sessionKey, checksum, isManifest, null);
    }

    private Result createSuccessResult(
        String dest,
        String version,
        String sessionKey,
        String checksum,
        boolean isManifest,
        String streamedSha256
    ) {
        Data.Builder output = new Data.Builder()
            .putString(FILEDEST, dest)
            .putString(VERSION, version)
            .putString(SESSIONKEY, sessionKey)
            .putString(CHECKSUM, checksum)
            .putBoolean(IS_MANIFEST, isManifest);
        if (streamedSha256 != null && !streamedSha256.isEmpty()) {
            output.putString(STREAMED_SHA256, streamedSha256);
        }
        return Result.success(output.build());
    }

    static File resolveManifestTargetFile(final File destFolder, final String fileName) throws IOException {
        final boolean isBrotli = fileName.endsWith(".br");
        final String targetFileName = isBrotli ? fileName.substring(0, fileName.length() - 3) : fileName;
        return CapgoUpdater.resolvePathInsideDirectory(destFolder, targetFileName);
    }

    static File resolveManifestBuiltinFile(final File builtinFolder, final String fileName) throws IOException {
        final boolean isBrotli = fileName.endsWith(".br");
        final String resolvedName = isBrotli ? fileName.substring(0, fileName.length() - 3) : fileName;
        return CapgoUpdater.resolvePathInsideDirectory(builtinFolder, resolvedName);
    }

    /** APK web assets live in assets/public/; strip .br so store files match. */
    static String resolveBuiltinAssetPath(final String fileName) throws IOException {
        final File base = new File("/capgo-builtin-assets");
        final File resolved = resolveManifestBuiltinFile(base, fileName);
        final String basePath = base.getCanonicalPath();
        final String resolvedPath = resolved.getCanonicalPath();
        final String normalizedBasePath = basePath.endsWith(File.separator) ? basePath : basePath + File.separator;
        if (!resolvedPath.startsWith(normalizedBasePath)) {
            throw new IOException("Invalid manifest file path: " + fileName);
        }
        return "public/" + resolvedPath.substring(normalizedBasePath.length()).replace(File.separatorChar, '/');
    }

    static boolean shouldStopTransfer(final BooleanSupplier shouldStop) {
        return Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean());
    }

    // Only fresh APK assets report their remaining uncompressed length. Zero can also mean unknown.
    private static long builtinAssetSizeHint(InputStream input) {
        try {
            int remaining = input.available();
            return remaining > 0 ? remaining : -1;
        } catch (IOException ignored) {
            return -1;
        }
    }

    static boolean copyStreamIfChecksumMatches(final InputStream input, final File dest, final String expectedHash) throws IOException {
        return copyStreamIfChecksumMatches(input, dest, expectedHash, null);
    }

    static boolean copyStreamIfChecksumMatches(
        final InputStream input,
        final File dest,
        final String expectedHash,
        final BooleanSupplier shouldStop
    ) throws IOException {
        return copyStreamIfChecksumMatches(input, dest, expectedHash, shouldStop, -1);
    }

    private static boolean copyStreamIfChecksumMatches(
        final InputStream input,
        final File dest,
        final String expectedHash,
        final BooleanSupplier shouldStop,
        final long sizeHint
    ) throws IOException {
        if (shouldStopTransfer(shouldStop)) {
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        if (expectedHash == null || expectedHash.isEmpty()) {
            return false;
        }
        final File parent = dest.getParentFile();
        if (parent == null) {
            throw new IOException("Destination has no parent: " + dest.getAbsolutePath());
        }
        if (!parent.exists() && !parent.mkdirs()) {
            throw new IOException("Failed to create parent directory: " + parent.getAbsolutePath());
        }

        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 algorithm not available", e);
        }

        final File tempFile = File.createTempFile("capgo_asset_", ".tmp", parent);
        try {
            try (FileOutputStream outStream = new FileOutputStream(tempFile)) {
                final byte[] buffer = new byte[CryptoCipher.ioBufferBytes(sizeHint)];
                int length;
                while ((length = input.read(buffer)) != -1) {
                    if (shouldStopTransfer(shouldStop)) {
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    digest.update(buffer, 0, length);
                    outStream.write(buffer, 0, length);
                }
            }
            if (shouldStopTransfer(shouldStop)) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            if (!expectedHash.equalsIgnoreCase(sha256Hex(digest))) {
                return false;
            }
            if (shouldStopTransfer(shouldStop)) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            return replaceFile(tempFile, dest);
        } finally {
            deleteQuietly(tempFile);
        }
    }

    private static String sha256Hex(final MessageDigest digest) {
        final byte[] hash = digest.digest();
        final StringBuilder hexString = new StringBuilder(hash.length * 2);
        for (final byte b : hash) {
            final String hex = Integer.toHexString(0xff & b);
            if (hex.length() == 1) {
                hexString.append('0');
            }
            hexString.append(hex);
        }
        return hexString.toString();
    }

    private static void deleteQuietly(final File file) {
        if (file.exists() && !file.delete()) {
            file.deleteOnExit();
        }
    }

    static boolean replaceFile(final File tempFile, final File dest) {
        if (tempFile.renameTo(dest)) {
            return true;
        }
        final File parent = dest.getParentFile();
        if (parent == null) {
            return false;
        }
        final File backup = new File(parent, ".capgo_bak_" + UUID.randomUUID());
        deleteQuietly(backup);
        if (dest.exists() && !dest.renameTo(backup)) {
            return false;
        }
        if (!tempFile.renameTo(dest)) {
            if (backup.exists()) {
                backup.renameTo(dest);
            }
            return false;
        }
        deleteQuietly(backup);
        return true;
    }

    static boolean rememberManifestTarget(final Set<String> seenTargets, final File targetFile) throws IOException {
        return seenTargets.add(targetFile.getCanonicalPath());
    }

    static final class ManifestDownloadTask {

        final String fileName;
        final String finalFileHash;
        /** SHA-256 of the encrypted bytes from the signed file_hash; {@code null} for unencrypted manifests. */
        final String ciphertextHash;
        final String downloadUrl;
        final boolean isBrotli;
        final File targetFile;
        final File builtinFile;
        final File cacheFile;
        final File legacyCacheFile;

        ManifestDownloadTask(
            final String fileName,
            final String finalFileHash,
            final String ciphertextHash,
            final String downloadUrl,
            final boolean isBrotli,
            final File targetFile,
            final File builtinFile,
            final File cacheFile,
            final File legacyCacheFile
        ) {
            this.fileName = fileName;
            this.finalFileHash = finalFileHash;
            this.ciphertextHash = ciphertextHash;
            this.downloadUrl = downloadUrl;
            this.isBrotli = isBrotli;
            this.targetFile = targetFile;
            this.builtinFile = builtinFile;
            this.cacheFile = cacheFile;
            this.legacyCacheFile = legacyCacheFile;
        }
    }

    /**
     * Content-addressed singleflight key for coalescing duplicate manifest entries within a run.
     * Coalescing requires an exact 64-hex SHA-256 hash, identical download URL, session key,
     * signed ciphertext hash (when encrypted), and Brotli mode.
     */
    static final class ManifestSingleflightKey {

        final String normalizedHash;
        final String downloadUrl;
        final String sessionKey;
        final String ciphertextHash;
        final boolean isBrotli;

        private ManifestSingleflightKey(
            final String normalizedHash,
            final String downloadUrl,
            final String sessionKey,
            final String ciphertextHash,
            final boolean isBrotli
        ) {
            this.normalizedHash = normalizedHash;
            this.downloadUrl = downloadUrl;
            this.sessionKey = sessionKey;
            this.ciphertextHash = ciphertextHash;
            this.isBrotli = isBrotli;
        }

        @Nullable
        static ManifestSingleflightKey create(
            @Nullable final String expectedHash,
            @Nullable final String downloadUrl,
            @Nullable final String sessionKey,
            @Nullable final String ciphertextHash,
            final boolean isBrotli,
            final boolean isEncrypted
        ) {
            if (expectedHash == null || expectedHash.length() != 64 || !CapgoUpdater.isSafeCacheHash(expectedHash)) {
                return null;
            }
            if (downloadUrl == null || downloadUrl.isEmpty()) {
                return null;
            }
            if (isEncrypted && !CryptoCipher.isValidSessionKey(sessionKey)) {
                return null;
            }
            final String normalizedSessionKey = sessionKey == null ? "" : sessionKey;
            final String normalizedCiphertextHash = ciphertextHash == null ? "" : ciphertextHash.toLowerCase(java.util.Locale.US);
            return new ManifestSingleflightKey(
                expectedHash.toLowerCase(java.util.Locale.US),
                downloadUrl,
                normalizedSessionKey,
                normalizedCiphertextHash,
                isBrotli
            );
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof ManifestSingleflightKey)) return false;
            final ManifestSingleflightKey other = (ManifestSingleflightKey) obj;
            return (
                isBrotli == other.isBrotli &&
                normalizedHash.equals(other.normalizedHash) &&
                downloadUrl.equals(other.downloadUrl) &&
                sessionKey.equals(other.sessionKey) &&
                ciphertextHash.equals(other.ciphertextHash)
            );
        }

        @Override
        public int hashCode() {
            return Objects.hash(normalizedHash, downloadUrl, sessionKey, ciphertextHash, isBrotli);
        }
    }

    static List<List<ManifestDownloadTask>> groupManifestTasks(
        final List<ManifestDownloadTask> tasks,
        @Nullable final String sessionKey,
        final boolean isEncrypted
    ) {
        final List<List<ManifestDownloadTask>> groups = new ArrayList<>(tasks.size());
        final Map<ManifestSingleflightKey, List<ManifestDownloadTask>> groupsByKey = new LinkedHashMap<>();
        for (final ManifestDownloadTask task : tasks) {
            final ManifestSingleflightKey key = ManifestSingleflightKey.create(
                task.finalFileHash,
                task.downloadUrl,
                sessionKey,
                task.ciphertextHash,
                task.isBrotli,
                isEncrypted
            );
            if (key == null) {
                final List<ManifestDownloadTask> singleton = new ArrayList<>(1);
                singleton.add(task);
                groups.add(singleton);
                continue;
            }
            List<ManifestDownloadTask> group = groupsByKey.get(key);
            if (group == null) {
                group = new ArrayList<>(1);
                groupsByKey.put(key, group);
                groups.add(group);
            }
            group.add(task);
        }
        return groups;
    }

    // Precomputed builtin hashes: `public/ota-builtin-hashes.json` (written by the Capacitor sync hook).
    // Loaded lazily once per process; missing or invalid JSON is cached as an empty map.
    static final String BUILTIN_HASHES_ASSET = "public/ota-builtin-hashes.json";
    private static volatile Map<String, BuiltinHashEntry> builtinHashes;
    private static final Object BUILTIN_HASHES_LOCK = new Object();

    static final class BuiltinHashEntry {

        final String hash;
        /** {@code -1} when the manifest entry has no size (legacy string entries). */
        final long size;

        BuiltinHashEntry(final String hash, final long size) {
            this.hash = hash;
            this.size = size;
        }
    }

    static boolean isSha256Hex(final String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            final char c = value.charAt(i);
            if ((c < '0' || c > '9') && (c < 'a' || c > 'f') && (c < 'A' || c > 'F')) {
                return false;
            }
        }
        return true;
    }

    static Map<String, BuiltinHashEntry> builtinHashes(final AssetManager assets) {
        Map<String, BuiltinHashEntry> hashes = builtinHashes;
        if (hashes != null) {
            return hashes;
        }
        synchronized (BUILTIN_HASHES_LOCK) {
            if (builtinHashes != null) {
                return builtinHashes;
            }
            final Map<String, BuiltinHashEntry> loaded = new HashMap<>();
            try (InputStream in = assets.open(BUILTIN_HASHES_ASSET)) {
                final ByteArrayOutputStream out = new ByteArrayOutputStream();
                final byte[] buffer = new byte[64 * 1024];
                int length;
                while ((length = in.read(buffer)) != -1) {
                    out.write(buffer, 0, length);
                }
                final JSONObject files = new JSONObject(out.toString("UTF-8")).getJSONObject("files");
                final Iterator<String> keys = files.keys();
                while (keys.hasNext()) {
                    final String key = keys.next();
                    final Object raw = files.opt(key);
                    if (raw instanceof String) {
                        final String hash = (String) raw;
                        if (isSha256Hex(hash)) {
                            loaded.put(key, new BuiltinHashEntry(hash, -1L));
                        }
                        continue;
                    }
                    if (!(raw instanceof JSONObject)) {
                        continue;
                    }
                    final JSONObject obj = (JSONObject) raw;
                    final String hash = obj.optString("sha256", "");
                    if (!isSha256Hex(hash)) {
                        continue;
                    }
                    final long size;
                    if (!obj.has("size") || obj.isNull("size")) {
                        size = -1L;
                    } else {
                        final Object rawSize = obj.get("size");
                        if (!(rawSize instanceof Integer || rawSize instanceof Long)) {
                            continue;
                        }
                        final long parsedSize = ((Number) rawSize).longValue();
                        if (parsedSize < 0) {
                            continue;
                        }
                        size = parsedSize;
                    }
                    loaded.put(key, new BuiltinHashEntry(hash, size));
                }
            } catch (Exception ignored) {
                loaded.clear();
                // No table (older build): every lookup falls back to hashing.
            }
            builtinHashes = loaded;
            return loaded;
        }
    }

    private static final Object COMPRESSED_EXT_LOCK = new Object();
    private static volatile java.lang.ref.WeakReference<AssetManager> compressedExtAssetsRef;
    private static volatile Set<String> compressedAssetExtensions = java.util.Collections.emptySet();

    private static String assetExtensionKey(final String assetPath) {
        if (assetPath == null) {
            return null;
        }
        final int slash = assetPath.lastIndexOf('/');
        final int dot = assetPath.lastIndexOf('.');
        if (dot <= slash || dot + 1 >= assetPath.length()) {
            return "";
        }
        return assetPath.substring(dot + 1).toLowerCase(java.util.Locale.US);
    }

    private static boolean isKnownCompressedExtension(final AssetManager assets, final String ext) {
        if (assets == null || ext == null) {
            return false;
        }
        final java.lang.ref.WeakReference<AssetManager> ref = compressedExtAssetsRef;
        return ref != null && ref.get() == assets && compressedAssetExtensions.contains(ext);
    }

    private static void markCompressedExtension(final AssetManager assets, final String ext) {
        if (assets == null || ext == null) {
            return;
        }
        synchronized (COMPRESSED_EXT_LOCK) {
            final java.lang.ref.WeakReference<AssetManager> ref = compressedExtAssetsRef;
            if (ref == null || ref.get() != assets) {
                compressedExtAssetsRef = new java.lang.ref.WeakReference<>(assets);
                compressedAssetExtensions = java.util.concurrent.ConcurrentHashMap.newKeySet();
            }
            compressedAssetExtensions.add(ext);
        }
    }

    private static long streamAssetLength(final InputStream in) throws IOException {
        final long fromAvailable = in.available();
        if (fromAvailable > 0) {
            return fromAvailable;
        }
        final int first = in.read();
        if (first == -1) {
            return 0L;
        }
        long total = 1L;
        final byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
        }
        return total;
    }

    static long builtinAssetLength(final AssetManager assets, final String assetPath) throws IOException {
        final String ext = assetExtensionKey(assetPath);
        if (!isKnownCompressedExtension(assets, ext)) {
            try (android.content.res.AssetFileDescriptor afd = assets.openFd(assetPath)) {
                return afd.getLength();
            } catch (IOException openFdFailed) {
                // Compressed APK assets cannot use openFd(); length is still the uncompressed byte count.
                try (InputStream in = assets.open(assetPath)) {
                    markCompressedExtension(assets, ext);
                    return streamAssetLength(in);
                }
            }
        }
        try (InputStream in = assets.open(assetPath)) {
            return streamAssetLength(in);
        }
    }

    static Boolean builtinHashVerdictForEntry(
        final AssetManager assets,
        final String assetPath,
        final BuiltinHashEntry entry,
        final String expectedHash
    ) {
        if (entry == null || expectedHash == null) {
            return null;
        }
        if (entry.size >= 0) {
            try {
                if (builtinAssetLength(assets, assetPath) != entry.size) {
                    return null;
                }
            } catch (IOException e) {
                return null;
            }
        }
        return entry.hash.equalsIgnoreCase(expectedHash) ? Boolean.TRUE : Boolean.FALSE;
    }

    /** TRUE/FALSE from the table, or null when the table cannot answer. */
    static Boolean builtinHashVerdict(final AssetManager assets, final String assetPath, final String expectedHash) {
        if (assets == null || assetPath == null || !assetPath.startsWith("public/") || expectedHash == null) {
            return null;
        }
        final BuiltinHashEntry known = builtinHashes(assets).get(assetPath.substring("public/".length()));
        return known == null ? null : builtinHashVerdictForEntry(assets, assetPath, known, expectedHash);
    }

    static boolean copyStreamUnchecked(final InputStream input, final File dest) throws IOException {
        return copyStreamUnchecked(input, dest, null);
    }

    static boolean copyStreamUnchecked(final InputStream input, final File dest, final BooleanSupplier shouldStop) throws IOException {
        return copyStreamUnchecked(input, dest, shouldStop, -1);
    }

    static boolean copyStreamUnchecked(
        final InputStream input,
        final File dest,
        final BooleanSupplier shouldStop,
        final long sizeHint
    ) throws IOException {
        if (shouldStopTransfer(shouldStop)) {
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        final File parent = dest.getParentFile();
        if (parent == null) {
            throw new IOException("Destination has no parent: " + dest.getAbsolutePath());
        }
        if (!parent.exists() && !parent.mkdirs()) {
            throw new IOException("Failed to create parent directory: " + parent.getAbsolutePath());
        }
        final File tempFile = File.createTempFile("capgo_asset_", ".tmp", parent);
        try {
            try (FileOutputStream outStream = new FileOutputStream(tempFile)) {
                final byte[] buffer = new byte[CryptoCipher.ioBufferBytes(sizeHint)];
                int length;
                while ((length = input.read(buffer)) != -1) {
                    if (shouldStopTransfer(shouldStop)) {
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    outStream.write(buffer, 0, length);
                }
            }
            if (shouldStopTransfer(shouldStop)) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            return replaceFile(tempFile, dest);
        } finally {
            deleteQuietly(tempFile);
        }
    }

    static boolean tryCopyBuiltinAsset(final AssetManager assets, final String fileName, final File dest, final String expectedHash) {
        return tryCopyBuiltinAsset(assets, fileName, dest, expectedHash, null);
    }

    private static boolean isBuiltinHashMismatch(
        final AssetManager assets,
        final String assetPath,
        final BuiltinHashEntry entry,
        final String expectedHash
    ) {
        if (entry == null || expectedHash == null || entry.hash.equalsIgnoreCase(expectedHash)) {
            return false;
        }
        final boolean knownCompressed = isKnownCompressedExtension(assets, assetExtensionKey(assetPath));
        return (
            (entry.size < 0 || !knownCompressed) && Boolean.FALSE.equals(builtinHashVerdictForEntry(assets, assetPath, entry, expectedHash))
        );
    }

    static boolean tryCopyBuiltinAsset(
        final AssetManager assets,
        final String fileName,
        final File dest,
        final String expectedHash,
        final BooleanSupplier shouldStop
    ) {
        if (assets == null || fileName == null || dest == null || shouldStopTransfer(shouldStop)) {
            return false;
        }
        try {
            final String assetPath = resolveBuiltinAssetPath(fileName);
            final BuiltinHashEntry entry = builtinHashes(assets).get(assetPath.substring("public/".length()));
            if (isBuiltinHashMismatch(assets, assetPath, entry, expectedHash)) {
                return false;
            }
            try (InputStream in = assets.open(assetPath)) {
                final long sizeHint = entry != null && entry.size < 0 ? -1 : builtinAssetSizeHint(in);
                if (entry != null && expectedHash != null && (entry.size < 0 || (entry.size > 0 && sizeHint == entry.size))) {
                    return entry.hash.equalsIgnoreCase(expectedHash) && copyStreamUnchecked(in, dest, shouldStop, entry.size);
                }
                return copyStreamIfChecksumMatches(in, dest, expectedHash, shouldStop, sizeHint);
            }
        } catch (IOException e) {
            return false;
        }
    }

    static boolean builtinAssetMatches(final AssetManager assets, final String fileName, final String expectedHash) {
        if (assets == null || fileName == null || expectedHash == null || expectedHash.isEmpty()) {
            return false;
        }
        try {
            final String assetPath = resolveBuiltinAssetPath(fileName);
            final BuiltinHashEntry entry = builtinHashes(assets).get(assetPath.substring("public/".length()));
            if (isBuiltinHashMismatch(assets, assetPath, entry, expectedHash)) {
                return false;
            }
            try (InputStream in = assets.open(assetPath)) {
                // An unreadable length (-1) never trusts a sized table entry: the asset is hashed instead.
                final long length = builtinAssetSizeHint(in);
                if (entry != null && (entry.size < 0 || (entry.size > 0 && length == entry.size))) {
                    return entry.hash.equalsIgnoreCase(expectedHash);
                }
                return expectedHash.equalsIgnoreCase(CryptoCipher.calcChecksum(in, length));
            }
        } catch (IOException e) {
            return false;
        }
    }

    // A persisted manifest may outlive the native build that admitted it.
    private void restoreManifestPolicy(
        String version,
        String queuedPublicKey
    ) throws android.content.pm.PackageManager.NameNotFoundException {
        Context context = getApplicationContext();
        android.content.pm.PackageInfo installed = HeadlessUpdateWorker.getPackageInfo(context);
        if (getInputData().getLong(NATIVE_UPDATE_TIME, -1) != installed.lastUpdateTime) {
            throw new PreRequestRefusalException("Native installation changed");
        }
        synchronized (CapacitorUpdaterPlugin.INSTANCE_LOADED_LOCK) {
            CapacitorUpdaterPlugin plugin = CapacitorUpdaterPlugin.currentPlugin();
            if (plugin == null && CapacitorUpdaterPlugin.instanceLoaded) {
                throw new PreRequestRefusalException("Bridge configuration unavailable");
            }
            PluginConfig config =
                plugin == null ? CapConfig.loadDefault(context).getPluginConfiguration("CapacitorUpdater") : plugin.getConfig();
            String currentKey = CapacitorUpdaterPlugin.normalizeConfiguredPublicKey(config.getString("publicKey", ""));
            if (!currentKey.equals(CapacitorUpdaterPlugin.normalizeConfiguredPublicKey(queuedPublicKey))) {
                throw new PreRequestRefusalException("Manifest public key changed");
            }
            if (CapacitorUpdaterPlugin.builtinMinimumFromConfig(config, config.getBoolean("allowPreview", false))) {
                String floor = config.getString("version", installed.versionName);
                int comparison = CapgoUpdater.compareCoreVersionStrings(version, floor);
                if (comparison != Integer.MIN_VALUE && comparison < 0) {
                    throw new PreRequestRefusalException(
                        "Bundle version " + version + " is below native version " + floor + " (builtinMinimum)"
                    );
                }
            }
            recoveredTransport = new ManifestTransport(getInputData(), config);
        }
    }

    private String getInputString(String key, String fallback) {
        String value = getInputData().getString(key);
        return value != null ? value : fallback;
    }

    @NonNull
    @Override
    public Result doWork() {
        resetProgress(-1);
        try {
            return runDownload();
        } finally {
            // Nothing may be queued behind the result: drop the waiting percentage and ignore late ones.
            resetProgress(Integer.MAX_VALUE);
        }
    }

    private Result runDownload() {
        if (logger == null) {
            setLoggerIfAbsent(new Logger("CapgoUpdater", new Logger.Options(true)));
        }
        CryptoCipher.setLoggerIfAbsent(logger);
        final String documentsDir = getInputData().getString(DOCDIR);
        final String dest = getInputData().getString(FILEDEST);
        final String version = getInputData().getString(VERSION);
        final String id = getInputData().getString(ID);
        final boolean isManifest = getInputData().getBoolean(IS_MANIFEST, false);
        // Every bundle download runs here, possibly in a fresh process where no config was loaded yet:
        // fall back to the http3 option saved with the job (absent on older jobs, keep the default), then
        // build the shared HttpEngine once. A config already loaded in this process always wins.
        if (getInputData().getString(DataManager.MANIFEST_DIGEST) == null && getInputData().hasKeyWithValueOfType(HTTP3, Boolean.class)) {
            Http3.restoreSavedOption(getInputData().getBoolean(HTTP3, true));
        }
        CapgoUpdater owner = null;
        boolean registeredManifestRun = false;
        boolean deleteManifestStagingAfterUnregister = false;
        if (isManifest && dest != null && !dest.isEmpty()) {
            registerManifestStagingRun(dest);
            registeredManifestRun = true;
        }
        try {
            String url = getInputData().getString(URL);
            String sessionKey = getInputData().getString(SESSIONKEY);
            String checksum = getInputData().getString(CHECKSUM);
            String publicKey = getInputData().getString(PUBLIC_KEY);

            if (logger != null) {
                logger.debug("doWork isManifest: " + isManifest);
            }

            if (isManifest) {
                workManagerRetry = getRunAttemptCount() > 0;
                String digest = getInputData().getString(DataManager.MANIFEST_DIGEST);
                String receipt = null;
                JSONArray manifest = DataManager.getInstance().queuedManifest(id, digest, getId(), version);
                if (manifest == null && digest != null) {
                    // The original observer cannot settle a charge after process death. Recover the
                    // matching scope by attempt ID before any policy check can refuse this run.
                    Context context = getApplicationContext();
                    owner = new CapgoUpdater(logger);
                    owner.recoveryRequestId = getId();
                    owner.recoveryProcess = getInputData().getString(CapgoUpdater.RESET_STAGING_PROCESS);
                    owner.recoveryGeneration = getInputData().getLong(CapgoUpdater.RESET_GENERATION, 0);
                    owner.appContext = context;
                    owner.documentsDir = context.getFilesDir();
                    owner.CAP_SERVER_PATH = com.getcapacitor.plugin.WebView.CAP_SERVER_PATH;
                    owner.prefs = context.getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE);
                    // First attempts have no retry charge. Older requests can still recover scope from a charge.
                    owner.previewSession =
                        getInputData().getBoolean(QUEUED_PREVIEW, false) ||
                        (id != null && id.equals(owner.pendingRetryChargeAttempt("preview:" + version)));
                    if (!context.getFilesDir().getCanonicalFile().equals(new File(documentsDir).getCanonicalFile())) {
                        throw new IOException("Unexpected recovery directory");
                    }
                    if (owner.hasPendingFailureSettlement(id, dest)) {
                        if (isStopped() || hasActiveManifestExecutor(dest)) return Result.retry();
                        if (!owner.failRecoveredManifest(id, dest, version, false, false)) return retryFailureSettlement(
                            owner,
                            version,
                            dest
                        );
                        deleteManifestStagingAfterUnregister = true;
                        reportSettledManifestFailure(owner, version, publicKey);
                        return createFailureResult("Recovered manifest failed", version, dest, true);
                    }
                    // A cold worker cannot re-establish the original preview session.
                    // Never publish its files as a regular, version-reusable bundle.
                    if (owner.previewSession) throw new PreRequestRefusalException("Preview session ended");
                    if (getInputData().getBoolean(DataManager.LIVE_ONLY, false)) throw new PreRequestRefusalException(
                        "Live manifest unavailable"
                    );
                    // A committed publication needs no bridge, transfer or activation. Only an exact
                    // receipt may return early. Reauthorize all unfinished work before loading its manifest.
                    receipt = getId() + ":" + dest + ":" + digest;
                    if (owner.acknowledgeManifestPublication(id, dest, version, receipt)) {
                        return createSuccessResult(dest, version, sessionKey, checksum, true);
                    }
                    restoreManifestPolicy(version, publicKey);
                    manifest = DataManager.getInstance().loadManifest(getApplicationContext(), id, digest);
                }
                Http3.init(getApplicationContext(), logger, recoveredTransport == null ? Http3.isEnabled() : recoveredTransport.http3);
                // Keep the manifest in DataManager until CapgoUpdater observes terminal completion or cancels it,
                // so a stop/retry after the final stop check never loses the manifest before WorkManager accepts it.
                if (manifest != null) {
                    if (owner == null) {
                        try {
                            // The observer retains the payload until cancellation settles, even after reset.
                            if (
                                getInputData().getLong(CapgoUpdater.RESET_GENERATION, 0) !=
                                CapgoUpdater.manifestGeneration(getApplicationContext())
                            ) {
                                throw new PreRequestRefusalException("Manifest superseded by reset");
                            }
                            handleManifestDownload(id, documentsDir, dest, version, sessionKey, publicKey, manifest);
                        } catch (Exception failure) {
                            if (
                                digest != null &&
                                !isStopped() &&
                                (!(failure instanceof DownloadRetryException retry) || !shouldRetryDownload(retry)) &&
                                !DataManager.getInstance().reserveManifestPublication(id, getId()) &&
                                !(failure instanceof IncompleteShutdownException)
                            ) return Result.retry();
                            throw failure;
                        }
                        // Shutdown during transfer handed publication to the recovery path.
                        if (
                            digest != null && !isStopped() && !DataManager.getInstance().reserveManifestPublication(id, getId())
                        ) return Result.retry();
                    } else {
                        // This run is already registered. Only prior runs or draining executors block recovery.
                        if (registeredManifestRun) {
                            AtomicInteger runs = ACTIVE_MANIFEST_STAGING_RUNS.get(dest);
                            if ((runs != null && runs.get() > 1) || hasActiveManifestExecutor(dest)) return Result.retry();
                        }
                        owner.setPublicKey(publicKey);
                        final JSONArray recovered = manifest;
                        owner.recoverManifestDownload(
                            id,
                            dest,
                            version,
                            sessionKey,
                            receipt,
                            () -> handleManifestDownload(id, documentsDir, dest, version, sessionKey, publicKey, recovered, true),
                            this::isStopped
                        );
                    }
                    return createSuccessResult(dest, version, sessionKey, checksum, true);
                } else if (isStopped()) {
                    deleteManifestStagingAfterUnregister = true;
                    return createFailureResult("download_cancelled", version, dest, true);
                } else {
                    if (logger != null) {
                        logger.error("Manifest is null");
                    }
                    deleteManifestStagingAfterUnregister =
                        owner == null || isStopped() || owner.failRecoveredManifest(id, dest, version, false, false);
                    if (!deleteManifestStagingAfterUnregister) return retryFailureSettlement(owner, version, dest);
                    return createFailureResult("Manifest is null", version, dest, true);
                }
            } else {
                Http3.init(getApplicationContext(), logger);
                String streamedSha256 = handleSingleFileDownload(url, id, documentsDir, dest, version, sessionKey, checksum, publicKey);
                return createSuccessResult(dest, version, sessionKey, checksum, false, streamedSha256);
            }
        } catch (DownloadRetryException e) {
            if (!shouldRetryDownload(e)) {
                if (isManifest && isStopped()) return Result.retry();
                if (owner != null && e instanceof ManifestDownloadRetryException retry) {
                    owner.recoveryFailureDetail = new JSONObject(retry.failureSummary).toString();
                }
                boolean settled = owner == null || owner.failRecoveredManifest(id, dest, version, false, false);
                if (logger != null) {
                    logger.error("Download exceeded max WorkManager retries (" + MAX_ZIP_WORK_RETRIES + "): " + e.getMessage());
                }
                if (isManifest) {
                    if (!settled) return retryFailureSettlement(owner, version, dest);
                    if (e instanceof ManifestDownloadRetryException manifestRetry && !isStopped()) {
                        sendStatsAsync("download_manifest_file_fail", version, manifestRetry.failureSummary);
                    }
                    deleteManifestStagingAfterUnregister = settled;
                } else if (documentsDir != null && id != null && !isStopped()) {
                    deleteZipTempFiles(new File(documentsDir, "temp_" + id + ".tmp"), new File(documentsDir, "update_" + id + ".dat"));
                }
                return createFailureResult(
                    e.getMessage() != null ? e.getMessage() : "download_retry_exhausted",
                    version,
                    dest,
                    isManifest,
                    false
                );
            }
            if (logger != null) {
                logger.debug("Download will retry: " + e.getMessage());
            }
            return Result.retry();
        } catch (Exception e) {
            final boolean incompleteDrain = isManifest && e instanceof IncompleteShutdownException;
            if (isManifest) {
                if (!incompleteDrain) {
                    deleteManifestStagingAfterUnregister = true;
                } else if (logger != null) {
                    logger.warn("Deferring manifest staging cleanup because worker tasks are still stopping");
                }
            } else if (documentsDir != null && id != null && !isStopped()) {
                deleteZipTempFiles(new File(documentsDir, "temp_" + id + ".tmp"), new File(documentsDir, "update_" + id + ".dat"));
            }
            // Only the first run of this work request is a confirmed pre-request refusal: a WorkManager retry run
            // follows a run that already passed this check and sent the ZIP request, so its charge is kept.
            final boolean preRequestRefusal = e instanceof PreRequestRefusalException && getRunAttemptCount() == 0;
            if (owner != null && e instanceof InsufficientDiskSpaceException) owner.recoveryFailureDetail = "insufficient_disk_space";
            if (owner != null && !isStopped() && !owner.failRecoveredManifest(id, dest, version, preRequestRefusal, incompleteDrain)) {
                deleteManifestStagingAfterUnregister = false;
                return retryFailureSettlement(owner, version, dest);
            }
            return createFailureResult(e.getMessage(), version, dest, isManifest, preRequestRefusal, incompleteDrain);
        } finally {
            if (registeredManifestRun) {
                unregisterManifestStagingRun(dest);
            }
            if (deleteManifestStagingAfterUnregister) {
                CapgoUpdater.deleteManifestStagingFolderAt(documentsDir != null ? new File(documentsDir) : null, dest, logger);
            }
        }
    }

    private void reportSettledManifestFailure(CapgoUpdater owner, String version, String publicKey) {
        String detail = owner.recoveryFailureDetail;
        if (owner.previewSession || detail == null || !detail.startsWith("{") || isStopped()) return;
        try {
            // Settlement runs bypass transfer setup. Reauthorize the original destination before sending.
            restoreManifestPolicy(version, publicKey);
            JSONObject json = new JSONObject(detail);
            Map<String, String> summary = new HashMap<>();
            for (Iterator<String> keys = json.keys(); keys.hasNext(); ) {
                String key = keys.next();
                summary.put(key, json.getString(key));
            }
            sendStatsAsync("download_manifest_file_fail", version, summary);
        } catch (Exception ignored) {
            if (logger != null) logger.warn("Cannot restore recovered manifest statistics");
        }
    }

    private Result retryFailureSettlement(CapgoUpdater owner, String version, String dest) {
        if (owner.failedSettlements <= MAX_SETTLEMENT_RETRIES && getRunAttemptCount() < SETTLEMENT_RUN_LIMIT) return Result.retry();
        // Keep the staging inputs for launch reconciliation if storage stays unavailable.
        return createFailureResult("Unable to persist manifest failure", version, dest, true);
    }

    private int calcTotalPercent(long downloadedBytes, long contentLength) {
        if (contentLength <= 0) {
            return 0;
        }
        int percent = (int) (((double) downloadedBytes / contentLength) * 100);
        percent = Math.max(10, percent);
        percent = Math.min(70, percent);
        return percent;
    }

    private void sendStatsAsync(String action, String version) {
        sendStatsAsync(action, version, null);
    }

    private void sendStatsAsync(String action, String version, Map<String, String> metadata) {
        try {
            if (getInputData().getBoolean(QUEUED_PREVIEW, false)) return;
            String statsUrl = getInputData().getString(STATS_URL);
            if (statsUrl == null || statsUrl.isEmpty()) {
                return;
            }

            if (recoveredTransport == null) {
                CapacitorUpdaterPlugin plugin = CapacitorUpdaterPlugin.currentPlugin();
                CapgoUpdater impl = plugin == null ? null : plugin.implementation;
                if (impl != null && statsUrl.equals(impl.statsUrl)) {
                    if (impl.previewSession) {
                        return;
                    }
                    try {
                        if (
                            impl.enqueueStats(action, version != null ? version : "", "", metadata, null, getInputData().getString(APP_ID))
                        ) {
                            return;
                        }
                    } catch (RuntimeException ignored) {
                        // Fall back to direct send if the live implementation is not fully initialized.
                    }
                }
            }

            if (recoveredTransport != null) {
                CapacitorUpdaterPlugin plugin = CapacitorUpdaterPlugin.currentPlugin();
                var ready = plugin == null ? null : plugin.statsDestinationReady;
                if (ready != null && !ready.isDone()) {
                    // Recheck both persisted and live destinations after initialization, outside the registration lock.
                    ready.thenAccept((initialized) -> {
                        if (initialized && CapacitorUpdaterPlugin.currentPlugin() == plugin) sendStatsAsync(action, version, metadata);
                    });
                    return;
                }
                if (ready != null && !ready.getNow(false)) return;
            }
            if (
                recoveredTransport != null &&
                !permitsRecoveredStats(
                    statsUrl,
                    recoveredTransport,
                    getApplicationContext().getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, Context.MODE_PRIVATE)
                )
            ) return;

            JSONObject json = new JSONObject();
            json.put("platform", "android");
            json.put("app_id", getInputString(APP_ID, "unknown"));
            json.put("plugin_version", getInputString(pluginVersion, "unknown"));
            json.put("install_source", getInputString(INSTALL_SOURCE, ""));
            json.put("version_name", version != null ? version : "");
            json.put("old_version_name", "");
            json.put("action", action);
            if (metadata != null) json.put("metadata", new JSONObject(metadata));
            json.put("device_id", getInputString(DEVICE_ID, ""));
            json.put("custom_id", getInputString(CUSTOM_ID, ""));
            json.put("version_build", getInputString(VERSION_BUILD, ""));
            json.put("version_code", getInputString(VERSION_CODE, ""));
            json.put("version_os", getInputString(VERSION_OS, currentVersionOs));
            json.put("defaultChannel", getInputString(DEFAULT_CHANNEL, ""));
            json.put("is_prod", getInputData().getBoolean(IS_PROD, true));
            json.put("is_emulator", getInputData().getBoolean(IS_EMULATOR, false));

            Request request = new Request.Builder()
                .url(statsUrl)
                .tag(ManifestTransport.class, recoveredTransport)
                .post(RequestBody.create(json.toString(), MediaType.get("application/json")))
                .build();

            sharedClient.newCall(request).enqueue(
                new Callback() {
                    @Override
                    public void onFailure(@NonNull Call call, @NonNull IOException e) {
                        if (logger != null) {
                            logger.error("Failed to send stats: " + e.getMessage());
                        }
                    }

                    @Override
                    public void onResponse(@NonNull Call call, @NonNull Response response) {
                        try (ResponseBody body = response.body()) {
                            // nothing else to do, just closing body
                        } catch (Exception ignored) {
                        } finally {
                            response.close();
                        }
                    }
                }
            );
        } catch (Exception e) {
            if (logger != null) {
                logger.error("sendStatsAsync error: " + e.getMessage());
            }
        }
    }

    private static boolean isLaunchWaitingForUpdate() {
        CapacitorUpdaterPlugin plugin = CapacitorUpdaterPlugin.currentPlugin();
        return plugin != null && plugin.isLaunchWaitingForUpdate();
    }

    private void handleManifestDownload(
        String id,
        String documentsDir,
        String dest,
        String version,
        String sessionKey,
        String publicKey,
        JSONArray manifest
    ) {
        handleManifestDownload(id, documentsDir, dest, version, sessionKey, publicKey, manifest, false);
    }

    private void handleManifestDownload(
        String id,
        String documentsDir,
        String dest,
        String version,
        String sessionKey,
        String publicKey,
        JSONArray manifest,
        boolean recoveredFromProcessDeath
    ) {
        final long started = android.os.SystemClock.elapsedRealtime();
        final AtomicLong completedFiles = new AtomicLong(0);
        final AtomicLong failedFiles = new AtomicLong(0);
        final Map<String, String> summary = new HashMap<>();
        summary.put("attempt_id", id);
        boolean executorTerminated = true;
        try {
            if (logger != null) {
                logger.debug("handleManifestDownload");
            }

            if (manifest == null || manifest.length() == 0) {
                throw new IOException("Manifest is empty");
            }

            if (publicKey != null && !publicKey.isEmpty() && !CryptoCipher.isValidSessionKey(sessionKey)) {
                if (logger != null) {
                    logger.error("Public key present but no valid session key provided");
                }
                sendStatsAsync("session_key_required", version);
                throw new IOException("Session key required when public key is present");
            }

            PublicKey parsedPublicKey = null;
            if (publicKey != null && !publicKey.isEmpty()) {
                try {
                    parsedPublicKey = CryptoCipher.stringToPublicKey(publicKey);
                } catch (Exception e) {
                    if (logger != null) {
                        logger.error("Invalid public key for manifest download: " + e.getMessage());
                    }
                    throw new IOException("Invalid public key: " + e.getMessage(), e);
                }
            }

            // Send stats for manifest download start only on the initial WorkManager attempt
            if (safeRunAttemptCount() == 0) {
                sendStatsAsync("download_manifest_start", version, java.util.Collections.singletonMap("attempt_id", id));
            }

            File documentsRoot = new File(documentsDir);
            File cacheDir = getApplicationContext().getCacheDir();
            // Flush pending async bundle/cache deletions on low-storage devices before writing manifest files.
            drainPendingDeletionsIfLowSpaceForManifest(documentsRoot, manifest.length(), this::isStopped);
            drainPendingDeletionsIfLowSpaceForManifest(cacheDir, manifest.length(), this::isStopped);
            if (this.isStopped()) {
                throw new DownloadRetryException(DOWNLOAD_STOPPED_ERROR);
            }

            File destFolder = new File(documentsDir, dest);
            File cacheFolder = new File(cacheDir, "capgo_downloads");
            File builtinFolder = new File(getApplicationContext().getFilesDir(), "public");
            final File currentBundle = currentBundleRoot(getApplicationContext(), new File(documentsDir));
            AssetManager assets = getApplicationContext().getAssets();

            // Ensure directories are created
            final boolean freshDest = !destFolder.exists() && destFolder.mkdirs();
            if (!freshDest && !destFolder.isDirectory()) {
                throw new IOException("Failed to create destination directory: " + destFolder.getAbsolutePath());
            }
            if (!freshDest) {
                cleanupOrphanedAssetTemps(destFolder);
            }
            final boolean freshCache = !cacheFolder.exists() && cacheFolder.mkdirs();
            if (!freshCache && !cacheFolder.isDirectory()) {
                throw new IOException("Failed to create cache directory: " + cacheFolder.getAbsolutePath());
            }

            if (!freshCache && (recoveredFromProcessDeath || workManagerRetry || !freshDest)) {
                recoverPlainTransfers(cacheFolder, getId().toString());
            }
            final File canonicalDest = destFolder.getCanonicalFile();
            final boolean hasBuiltinFolder = builtinFolder.isDirectory();
            final File canonicalBuiltin = hasBuiltinFolder ? builtinFolder.getCanonicalFile() : null;
            int totalFiles = manifest.length();
            final AtomicBoolean hasError = new AtomicBoolean(false);
            final AtomicBoolean diskFull = new AtomicBoolean(false);
            final AtomicBoolean hasRetryableError = new AtomicBoolean(false);
            final AtomicBoolean hasPermanentError = new AtomicBoolean(false);
            final AtomicBoolean busyPartial = new AtomicBoolean(false);
            final List<ManifestDownloadTask> tasks = new ArrayList<>();
            final Set<String> seenTargets = new HashSet<>();
            CryptoCipher.BatchChecksumResult[] decryptedChecksums = null;
            if (publicKey != null && !publicKey.isEmpty() && CryptoCipher.isValidSessionKey(sessionKey) && totalFiles > 0) {
                final String[] rawHashes = new String[totalFiles];
                for (int i = 0; i < totalFiles; i++) {
                    final JSONObject entry = manifest.optJSONObject(i);
                    rawHashes[i] = entry != null ? entry.optString("file_hash", "") : "";
                }
                decryptedChecksums = CryptoCipher.decryptBundleChecksumsBatch(rawHashes, parsedPublicKey);
            }

            for (int i = 0; i < totalFiles; i++) {
                JSONObject entry = manifest.getJSONObject(i);
                String fileName = entry.getString("file_name");
                String fileHash = entry.optString("file_hash", "");
                String downloadUrl = entry.getString("download_url");
                String ciphertextHash = null;

                if (fileHash.isEmpty()) {
                    logger.error("Missing file_hash for manifest entry: " + fileName);
                    recordManifestFileFailure(summary, failedFiles, fileName, "prepare_or_schedule", new IOException("Missing file hash"));
                    hasError.set(true);
                    continue;
                }

                if (publicKey != null && !publicKey.isEmpty()) {
                    if (!CryptoCipher.isValidSessionKey(sessionKey)) {
                        if (logger != null) {
                            logger.error("Public key present but no valid session key provided");
                        }
                        sendStatsAsync("session_key_required", version);
                        recordManifestFileFailure(
                            summary,
                            failedFiles,
                            fileName,
                            "prepare_or_schedule",
                            new IOException("Invalid session key")
                        );
                        hasError.set(true);
                        continue;
                    }
                    try {
                        final CryptoCipher.BatchChecksumResult batchResult = decryptedChecksums != null ? decryptedChecksums[i] : null;
                        final CryptoCipher.BundleChecksum signed;
                        if (batchResult != null) {
                            if (batchResult.error != null) {
                                throw batchResult.error;
                            }
                            signed = batchResult.checksum;
                        } else {
                            signed = CryptoCipher.decryptBundleChecksum(fileHash, parsedPublicKey);
                        }
                        fileHash = signed.plain;
                        ciphertextHash = signed.ciphertext;
                    } catch (Exception e) {
                        if (logger != null) {
                            logger.error("Error decrypting checksum for " + fileName + "fileHash: " + fileHash);
                        }
                        recordManifestFileFailure(summary, failedFiles, fileName, "prepare_or_schedule", e);
                        hasError.set(true);
                        continue;
                    }
                }

                final String finalFileHash = fileHash;

                // Check if file is a Brotli file and remove .br extension from target
                boolean isBrotli = fileName.endsWith(".br");
                String targetFileName = isBrotli ? fileName.substring(0, fileName.length() - 3) : fileName;

                File targetFile;
                File builtinFile;
                try {
                    targetFile = freshDest
                        ? CapgoUpdater.resolveInsideFreshCanonicalBase(canonicalDest, targetFileName)
                        : CapgoUpdater.resolveInsideCanonicalBase(canonicalDest, targetFileName);
                    builtinFile = hasBuiltinFolder ? CapgoUpdater.resolveInsideCanonicalBase(canonicalBuiltin, targetFileName) : null;
                    if (!seenTargets.add(targetFile.getPath())) {
                        logger.error("Duplicate manifest target path: " + fileName);
                        sendStatsAsync("manifest_path_fail", version + ":" + fileName);
                        recordManifestFileFailure(
                            summary,
                            failedFiles,
                            fileName,
                            "prepare_or_schedule",
                            new IOException("Duplicate target path")
                        );
                        hasError.set(true);
                        continue;
                    }
                } catch (IOException e) {
                    logger.error("Invalid manifest file path: " + fileName);
                    sendStatsAsync("manifest_path_fail", version + ":" + fileName);
                    recordManifestFileFailure(summary, failedFiles, fileName, "prepare_or_schedule", e);
                    hasError.set(true);
                    continue;
                }
                String cacheBaseName = new File(isBrotli ? targetFileName : fileName).getName();
                final File cacheFile = CapgoUpdater.isSafeCacheHash(finalFileHash)
                    ? new File(cacheFolder, finalFileHash + "_" + cacheBaseName)
                    : null;
                final File legacyCacheFile =
                    isBrotli && cacheFile != null ? new File(cacheFolder, finalFileHash + "_" + new File(fileName).getName()) : null;

                tasks.add(
                    new ManifestDownloadTask(
                        fileName,
                        finalFileHash,
                        ciphertextHash,
                        downloadUrl,
                        isBrotli,
                        targetFile,
                        builtinFile,
                        cacheFile,
                        legacyCacheFile
                    )
                );
            }

            if (hasError.get()) {
                throw new IOException("Manifest contains invalid or duplicate file paths");
            }

            Set<File> preparedParents = new HashSet<>();
            for (final ManifestDownloadTask task : tasks) {
                File parent = Objects.requireNonNull(task.targetFile.getParentFile());
                if (preparedParents.add(parent) && !parent.isDirectory() && !parent.mkdirs()) {
                    logger.error("Failed to create parent directory for: " + task.targetFile.getAbsolutePath());
                    throw new IOException("Failed to create parent directory for: " + task.targetFile.getAbsolutePath());
                }
            }

            CryptoCipher.DecryptionSession decryptionSession = new CryptoCipher.DecryptionSession(publicKey, sessionKey, parsedPublicKey);
            final List<List<ManifestDownloadTask>> taskGroups = groupManifestTasks(tasks, sessionKey, decryptionSession.isEncrypted());
            final Semaphore decodeSemaphore = new Semaphore(manifestDecodePermits(Runtime.getRuntime().availableProcessors()));
            final AtomicBoolean runCancelled = new AtomicBoolean(false);
            final BooleanSupplier shouldStop = () -> isStopped() || runCancelled.get();
            final ManifestConcurrency concurrency = new ManifestConcurrency(isLowRamDevice(), taskGroups.size(), (terminatedExecutor) -> {
                // This may run after the worker's bounded shutdown wait expired.
                if (dest != null && !dest.isEmpty()) unregisterManifestExecutor(dest, terminatedExecutor);
            });
            ExecutorService executor = concurrency.executor();
            manifestConcurrency = concurrency;
            // A WorkManager retry already waited between runs, so only the first run waits out an outage itself.
            final ManifestRetries retries = new ManifestRetries(
                !workManagerRetry,
                hasError::get,
                DownloadService::isLaunchWaitingForUpdate
            );
            registerManifestExecutor(dest, executor);
            List<Future<?>> futures = new ArrayList<>(taskGroups.size());
            boolean interrupted = false;
            try {
                for (final List<ManifestDownloadTask> group : taskGroups) {
                    if (shouldStop.getAsBoolean() || hasError.get()) {
                        break;
                    }
                    Future<?> future = executor.submit(() -> {
                        if (shouldStopTransfer(shouldStop)) {
                            hasError.set(true);
                            return;
                        }
                        if (hasError.get()) {
                            return;
                        }
                        final ManifestDownloadTask[] activeTask = new ManifestDownloadTask[] { group.get(0) };
                        try {
                            executeManifestTaskGroup(
                                group,
                                activeTask,
                                concurrency,
                                assets,
                                currentBundle,
                                decryptionSession,
                                decodeSemaphore,
                                shouldStop,
                                hasError,
                                completedFiles,
                                totalFiles,
                                retries
                            );
                        } catch (Exception e) {
                            if (e instanceof ManifestTransferBusyException) {
                                busyPartial.set(true);
                                return;
                            }
                            if (isNoSpaceError(e)) {
                                diskFull.set(true);
                                hasPermanentError.set(true);
                                hasError.set(true);
                                if (runCancelled.compareAndSet(false, true)) {
                                    cancelActiveCalls();
                                }
                                return;
                            }
                            if ((isStopped() || runCancelled.get()) && isDownloadStoppedError(e)) {
                                return;
                            }
                            // Only the first terminal failure owns the diagnostic. Cancel peers even if
                            // the coordinator is still waiting on an earlier file in submission order.
                            if (isStopped() || !runCancelled.compareAndSet(false, true)) return;
                            final String failedName = activeTask[0].fileName;
                            if (logger != null) logger.error("Error processing file: " + failedName + " " + e.getMessage());
                            recordManifestFileFailure(summary, failedFiles, failedName, "process_file", e);
                            if (isWorkManagerRetryableManifestError(e)) {
                                hasRetryableError.set(true);
                            } else {
                                hasPermanentError.set(true);
                            }
                            hasError.set(true);
                            cancelActiveCalls();
                        }
                    });
                    futures.add(future);
                }

                // Wait for all downloads to complete
                for (int i = 0; i < futures.size(); i++) {
                    Future<?> future = futures.get(i);
                    try {
                        future.get();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        runCancelled.set(true);
                        cancelActiveCalls();
                        for (int j = i; j < futures.size(); j++) {
                            futures.get(j).cancel(true);
                        }
                        interrupted = true;
                        break;
                    } catch (Exception e) {
                        if (logger != null) logger.error("Error waiting for download " + e.getMessage());
                        hasPermanentError.set(true);
                        hasError.set(true);
                    }
                }

                if (!interrupted) {
                    executor.shutdown();
                    if (!awaitExecutorTermination(executor, 60_000L)) {
                        runCancelled.set(true);
                        cancelActiveCalls();
                        executor.shutdownNow();
                        executorTerminated = awaitExecutorTermination(executor, manifestShutdownGraceTimeoutMs);
                    }
                }
            } finally {
                if (!executor.isTerminated()) {
                    runCancelled.set(true);
                    cancelActiveCalls();
                    executor.shutdownNow();
                    executorTerminated = awaitExecutorTermination(executor, manifestShutdownGraceTimeoutMs);
                }
                unregisterManifestExecutorIfTerminated(dest, executor);
                if (manifestConcurrency == concurrency) manifestConcurrency = null;
            }

            if (!executorTerminated) {
                throw new IncompleteShutdownException(
                    "Manifest download tasks did not terminate within shutdown grace period",
                    new IOException(DOWNLOAD_STOPPED_ERROR)
                );
            }

            if (isStopped()) {
                throw new DownloadRetryException(DOWNLOAD_STOPPED_ERROR);
            }

            if (diskFull.get()) {
                throw new InsufficientDiskSpaceException();
            }

            if (interrupted) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }

            if (hasError.get()) {
                if (logger != null) logger.error("One or more files failed to download");
                if (hasRetryableError.get() && !hasPermanentError.get()) {
                    Map<String, String> failureSummary = snapshotManifestFailureSummary(
                        summary,
                        completedFiles.get(),
                        failedFiles.get(),
                        manifest.length(),
                        started,
                        new IOException("One or more files failed to download")
                    );
                    throw new ManifestDownloadRetryException("One or more files failed to download", failureSummary);
                }
                throw new IOException("One or more files failed to download");
            }

            if (busyPartial.get()) throw new ManifestTransferBusyException();
            // Send stats for manifest download complete
            sendStatsAsync("download_manifest_complete", version, java.util.Collections.singletonMap("attempt_id", id));
        } catch (IncompleteShutdownException | DownloadRetryException | InsufficientDiskSpaceException e) {
            if (logger != null) logger.error("Error in handleManifestDownload " + e.getMessage());
            throw e;
        } catch (Exception e) {
            if (isNoSpaceError(e)) {
                if (logger != null) logger.error("Error in handleManifestDownload " + e.getMessage());
                throw new InsufficientDiskSpaceException(e);
            }
            int totalManifestEntries = manifest != null ? manifest.length() : 0;
            Map<String, String> failureSummary = snapshotManifestFailureSummary(
                summary,
                completedFiles.get(),
                failedFiles.get(),
                totalManifestEntries,
                started,
                e
            );
            sendStatsAsync("download_manifest_file_fail", version, failureSummary);
            if (logger != null) logger.error("Error in handleManifestDownload " + e.getMessage());
            if (!executorTerminated) {
                throw new IncompleteShutdownException("Manifest download tasks did not terminate within shutdown grace period", e);
            }
            throw new RuntimeException(e.getLocalizedMessage(), e);
        }
    }

    private void executeManifestTaskGroup(
        final List<ManifestDownloadTask> group,
        final ManifestDownloadTask[] activeTask,
        final ManifestConcurrency concurrency,
        final AssetManager assets,
        @Nullable final File currentBundle,
        final CryptoCipher.DecryptionSession decryptionSession,
        final Semaphore decodeSemaphore,
        final BooleanSupplier shouldStop,
        final AtomicBoolean hasError,
        final AtomicLong completedFiles,
        final int totalFiles,
        final ManifestRetries retries
    ) throws Exception {
        int materializedIndex = -1;
        boolean fromCache = false;
        boolean fromNetwork = false;

        // Keep local work at the base width. The network path may acquire its own install slot.
        concurrency.acquireLocalWork(shouldStop);
        try {
            // A previous attempt may have left a verified file in place for any task of the group.
            for (int i = 0; i < group.size(); i++) {
                if (shouldStopTransfer(shouldStop)) {
                    throw new IOException(DOWNLOAD_STOPPED_ERROR);
                }
                final ManifestDownloadTask task = group.get(i);
                if (isVerifiedManifestTarget(task.targetFile, task.finalFileHash, shouldStop)) {
                    debugManifestFile("already staged ", task.fileName);
                    materializedIndex = i;
                    break;
                }
            }

            for (int i = 0; materializedIndex < 0 && i < group.size(); i++) {
                if (shouldStopTransfer(shouldStop)) {
                    throw new IOException(DOWNLOAD_STOPPED_ERROR);
                }
                final ManifestDownloadTask task = group.get(i);
                if (
                    tryCopyFromCache(task.cacheFile, task.targetFile, task.finalFileHash, shouldStop) ||
                    (!shouldStopTransfer(shouldStop) &&
                        task.legacyCacheFile != null &&
                        tryCopyFromCache(task.legacyCacheFile, task.targetFile, task.finalFileHash, shouldStop))
                ) {
                    debugManifestFile("already cached ", task.fileName);
                    materializedIndex = i;
                    fromCache = true;
                    break;
                }
            }

            if (materializedIndex < 0) {
                for (int i = 0; i < group.size(); i++) {
                    if (shouldStopTransfer(shouldStop)) {
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    final ManifestDownloadTask task = group.get(i);
                    if (tryCopyBuiltinAsset(assets, task.fileName, task.targetFile, task.finalFileHash, shouldStop)) {
                        debugManifestFile("using builtin asset ", task.fileName);
                        materializedIndex = i;
                        break;
                    }
                    if (shouldStopTransfer(shouldStop)) {
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    if (tryCopyBuiltinFile(task.builtinFile, task.targetFile, task.finalFileHash, shouldStop)) {
                        debugManifestFile("using builtin file ", task.fileName);
                        materializedIndex = i;
                        break;
                    }
                }
            }

            if (materializedIndex < 0) {
                for (int i = 0; i < group.size(); i++) {
                    if (shouldStopTransfer(shouldStop)) {
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    final ManifestDownloadTask task = group.get(i);
                    if (
                        tryCopyCurrentBundleFile(
                            currentBundle,
                            task.fileName,
                            task.targetFile,
                            task.cacheFile,
                            task.finalFileHash,
                            shouldStop
                        )
                    ) {
                        debugManifestFile("using current bundle file ", task.fileName);
                        materializedIndex = i;
                        break;
                    }
                }
            }
        } finally {
            concurrency.releaseLocalWork();
        }

        if (materializedIndex < 0) {
            if (shouldStopTransfer(shouldStop)) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            final ManifestDownloadTask leader = group.get(0);
            activeTask[0] = leader;
            downloadAndVerify(
                leader.downloadUrl,
                leader.targetFile,
                leader.cacheFile,
                leader.finalFileHash,
                leader.ciphertextHash,
                decryptionSession,
                leader.isBrotli,
                leader.fileName,
                decodeSemaphore,
                shouldStop,
                retries
            );
            materializedIndex = 0;
            fromNetwork = true;
        }

        setProgress(calcTotalPercent(completedFiles.incrementAndGet(), totalFiles));

        if (group.size() <= 1) {
            return;
        }

        concurrency.acquireLocalWork(shouldStop);
        try {
            final ManifestDownloadTask sourceTask = group.get(materializedIndex);
            final boolean populateFollowerCache = fromNetwork || fromCache;
            final Set<File> populatedCaches = populateFollowerCache ? new HashSet<>() : null;
            if (populatedCaches != null && sourceTask.cacheFile != null) {
                populatedCaches.add(sourceTask.cacheFile);
            }

            for (int i = 0; i < group.size(); i++) {
                if (i == materializedIndex) {
                    continue;
                }
                if (shouldStopTransfer(shouldStop)) {
                    throw new IOException(DOWNLOAD_STOPPED_ERROR);
                }
                if (hasError.get()) {
                    return;
                }
                final ManifestDownloadTask follower = group.get(i);
                activeTask[0] = follower;
                if (follower.targetFile.isFile() && isVerifiedManifestTarget(follower.targetFile, follower.finalFileHash, shouldStop)) {
                    debugManifestFile("already staged ", follower.fileName);
                    setProgress(calcTotalPercent(completedFiles.incrementAndGet(), totalFiles));
                    continue;
                }
                linkOrCopyImmutableFile(sourceTask.targetFile, follower.targetFile, shouldStop);
                if (populatedCaches != null && follower.cacheFile != null && populatedCaches.add(follower.cacheFile)) {
                    try {
                        linkOrCopyImmutableFile(follower.targetFile, follower.cacheFile, shouldStop);
                    } catch (IOException error) {
                        if (logger != null) logger.debug("Delta cache write failed: " + error.getMessage());
                    }
                }
                if (logger != null) {
                    logger.debug((fromCache ? "already cached " : "deduplicated manifest file ") + follower.fileName);
                }
                setProgress(calcTotalPercent(completedFiles.incrementAndGet(), totalFiles));
            }
        } finally {
            concurrency.releaseLocalWork();
        }
    }

    private Map<String, String> snapshotManifestFailureSummary(
        Map<String, String> summary,
        long completed,
        long failed,
        int totalManifestEntries,
        long started,
        Throwable fallbackError
    ) {
        synchronized (summary) {
            if (!summary.containsKey("error_type")) {
                summary.put("failure_stage", "prepare_or_schedule");
                recordManifestError(summary, fallbackError);
            }
            summary.put("files_completed", String.valueOf(completed));
            summary.put("files_total", String.valueOf(totalManifestEntries));
            summary.put(
                "last_percent",
                String.valueOf(completed == 0 || totalManifestEntries == 0 ? 0 : calcTotalPercent(completed, totalManifestEntries))
            );
            summary.put("files_failed", String.valueOf(failed));
            summary.put("elapsed_ms", String.valueOf(android.os.SystemClock.elapsedRealtime() - started));
            return new HashMap<>(summary);
        }
    }

    static boolean isVerifiedManifestTarget(File targetFile, String expectedHash, BooleanSupplier shouldStop) {
        if (
            targetFile == null ||
            expectedHash == null ||
            expectedHash.isEmpty() ||
            !targetFile.isFile() ||
            targetFile.length() > MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES ||
            shouldStopTransfer(shouldStop)
        ) {
            return false;
        }
        try {
            String actual = CryptoCipher.calcChecksumOrThrow(targetFile, shouldStop);
            return expectedHash.equalsIgnoreCase(actual);
        } catch (IOException e) {
            return false;
        }
    }

    static boolean awaitExecutorTermination(ExecutorService executor, long timeoutMs) {
        if (executor.isTerminated()) {
            return true;
        }
        boolean wasInterrupted = Thread.interrupted();
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        try {
            while (!executor.isTerminated()) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return executor.isTerminated();
                }
                try {
                    if (executor.awaitTermination(remainingNanos, TimeUnit.NANOSECONDS)) {
                        return true;
                    }
                } catch (InterruptedException e) {
                    wasInterrupted = true;
                }
            }
            return true;
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void recordManifestFileFailure(
        Map<String, String> summary,
        AtomicLong failedFiles,
        String fileName,
        String stage,
        Exception error
    ) {
        synchronized (summary) {
            if (failedFiles.incrementAndGet() == 1) {
                summary.put("first_file", fileName);
                summary.put("failure_stage", stage);
                recordManifestError(summary, error);
            }
        }
    }

    static void recordManifestError(Map<String, String> summary, Throwable error) {
        while (error.getCause() != null && error != error.getCause()) error = error.getCause();
        summary.put("error_type", error.getClass().getSimpleName());
        String message = error.getMessage();
        if (message != null && message.matches("Unexpected response code: [0-9]{3}")) {
            summary.put("http_status", message.substring(message.length() - 3));
        }
    }

    private int safeRunAttemptCount() {
        try {
            return getRunAttemptCount();
        } catch (NullPointerException ignored) {
            return 0;
        }
    }

    /** Downloads and verifies a single zip bundle archive while reporting progress from 10% to 70%. */
    private String handleSingleFileDownload(
        String url,
        String id,
        String documentsDir,
        String dest,
        String version,
        String sessionKey,
        String checksum,
        String publicKey
    ) {
        if (publicKey != null && !publicKey.isEmpty() && !CryptoCipher.isValidSessionKey(sessionKey)) {
            logger.error("Public key present but no valid session key provided");
            sendStatsAsync("session_key_required", version);
            throw new RuntimeException("Session key required when public key is present");
        }
        if (checksum == null || checksum.isEmpty()) {
            logger.error("No checksum provided");
            sendStatsAsync("checksum_required", version);
            throw new RuntimeException("Checksum required");
        }

        // Send stats for zip download start only on the initial WorkManager attempt
        if (safeRunAttemptCount() == 0) {
            sendStatsAsync("download_zip_start", version, java.util.Collections.singletonMap("attempt_id", id));
        }

        File target = new File(documentsDir, dest);
        // Legacy per-attempt temp files (retained for in-flight jobs across upgrade and direct unit tests).
        File legacyInfoFile = new File(documentsDir, "update_" + id + ".dat");
        File legacyTempFile = new File(documentsDir, "temp_" + id + ".tmp");
        File partialDir = zipPartialDirectory(documentsDir);

        Response response = null;
        InputStream inputStream = null;
        boolean completed = false;
        boolean retryableFailure = false;
        File keyedPartial = null;
        File tempFile = legacyTempFile;
        File infoFile = legacyInfoFile;

        try {
            HttpUrl zipUrl = url != null ? HttpUrl.parse(url) : null;
            if (zipUrl == null) {
                throw new MalformedURLException("Expected an http or https URL");
            }

            boolean useLegacyTempFiles = legacyTempFile.exists() && legacyInfoFile.exists();
            String expectedWireSha256 = resolveExpectedZipWireSha256(checksum, sessionKey, publicKey);
            if (!useLegacyTempFiles && expectedWireSha256 != null) {
                keyedPartial = claimZipPartial(partialDir, zipUrl, version, expectedWireSha256);
                if (keyedPartial != null) {
                    tempFile = keyedPartial;
                    infoFile = zipPartialMetaFile(keyedPartial);
                }
            }

            // Check available disk space after claiming this partial so prune cannot delete it.
            long availableSpace = checkZipSpaceWithDrain(target.getParentFile(), MIN_ZIP_FREE_BYTES, this::isStopped);
            if (availableSpace < MIN_ZIP_FREE_BYTES) {
                pruneZipPartials(partialDir, 0);
                availableSpace = usableSpaceBytes(target.getParentFile());
                if (availableSpace < MIN_ZIP_FREE_BYTES && keyedPartial != null && keyedPartial.isFile()) {
                    deleteZipTempFiles(keyedPartial, infoFile);
                    availableSpace = usableSpaceBytes(target.getParentFile());
                }
                if (availableSpace < MIN_ZIP_FREE_BYTES) {
                    deleteZipTempFiles(legacyTempFile, legacyInfoFile);
                    throw new PreRequestRefusalException("insufficient_disk_space");
                }
            }

            // Reading progress file (if exist)
            long downloadedBytes = 0;
            boolean allowEngine = true;
            String entityTag = null;

            if (keyedPartial != null) {
                if (tempFile.isFile() && tempFile.length() > 0) {
                    downloadedBytes = tempFile.length();
                    ZipResumeMetadata meta = readZipResumeMetadata(infoFile);
                    if (meta != null && (meta.version == null || meta.version.equals(version))) {
                        allowEngine = meta.allowEngine;
                        entityTag = meta.entityTag;
                    }
                } else {
                    deleteZipTempFiles(tempFile, infoFile);
                }
            } else if (useLegacyTempFiles) {
                ZipResumeMetadata meta = readZipResumeMetadata(infoFile);
                if (meta != null && meta.version != null && !meta.version.equals(version)) {
                    clearDownloadData(documentsDir, id);
                } else {
                    downloadedBytes = tempFile.length();
                    if (meta != null) {
                        // An earlier attempt's engine body failed: resume this download on OkHttp, even after the
                        // process-wide cooldown expired, so the retry cannot hit the same engine failure again.
                        allowEngine = meta.allowEngine;
                        entityTag = meta.entityTag;
                    }
                }
            } else {
                clearDownloadData(documentsDir, id);
            }

            boolean restartedCleanAfterBadResume = false;
            boolean resumedFromPartial = false;
            int inlineRetriesUsed = 0;
            final long inlineBudgetMs = Math.min(600_000L, Math.max(httpTimeoutMs, 60_000) * 3L);
            final long inlineDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(inlineBudgetMs);

            while (true) {
                if (isStopped()) {
                    throw new DownloadRetryException("download_stopped");
                }
                if ((inlineRetriesUsed > 0 || restartedCleanAfterBadResume) && System.nanoTime() >= inlineDeadlineNanos) {
                    throw new DownloadRetryException("inline_retry_budget_exhausted");
                }
                if (response != null) {
                    try {
                        response.close();
                    } catch (Exception ignored) {}
                    response = null;
                }

                try {
                    if (inlineRetriesUsed > 0 || restartedCleanAfterBadResume) {
                        long remainingInlineMs = TimeUnit.NANOSECONDS.toMillis(inlineDeadlineNanos - System.nanoTime());
                        if (remainingInlineMs <= 0L) {
                            throw new DownloadRetryException("inline_retry_budget_exhausted");
                        }
                        // Deadline-bound follow-ups stay on OkHttp so callTimeout covers the remaining inline budget.
                        response = executeTrackedCall(newZipCall(zipUrl, downloadedBytes, false, entityTag, remainingInlineMs));
                    } else {
                        response = executeTrackedCall(newZipCall(zipUrl, downloadedBytes, allowEngine, entityTag));
                    }
                } catch (BlockedRedirectException | MalformedURLException e) {
                    throw e;
                } catch (IOException e) {
                    if ("download_stopped".equals(e.getMessage()) || isStopped()) {
                        throw new DownloadRetryException("download_stopped", e);
                    }
                    if (isPermanentZipIOException(e)) {
                        if (isNoSpaceError(e)) {
                            throw new RuntimeException("insufficient_disk_space", e);
                        }
                        throw new RuntimeException(e.getMessage(), e);
                    }
                    if (canInlineRetryZip(inlineRetriesUsed, inlineDeadlineNanos)) {
                        inlineRetriesUsed++;
                        sleepZipInlineBackoff(inlineRetriesUsed, inlineDeadlineNanos);
                        downloadedBytes = tempFile.isFile() ? tempFile.length() : 0;
                        continue;
                    }
                    throw new DownloadRetryException(e.getMessage(), e);
                }
                int responseCode = response.code();

                // A truncated clean GET may itself resume. All rejected resumes share one restart per attempt.
                boolean canRestartClean =
                    !restartedCleanAfterBadResume &&
                    !hasRetryAfterHeader(response.header("Retry-After")) &&
                    System.nanoTime() < inlineDeadlineNanos;
                if (responseCode == 416 && downloadedBytes > 0) {
                    long totalLength = parseUnsatisfiedContentRangeTotal(response.header("Content-Range"));
                    if (totalLength >= 0 && downloadedBytes == totalLength && tempFile.length() == totalLength) {
                        if (isStopped()) {
                            throw new DownloadRetryException("download_stopped");
                        }
                        String verifiedSha256 = null;
                        if (keyedPartial != null && expectedWireSha256 != null) {
                            String fullSha256 = CryptoCipher.calcChecksumOrThrow(tempFile, this::isStopped);
                            if (!expectedWireSha256.equalsIgnoreCase(fullSha256)) {
                                response.close();
                                response = null;
                                deleteZipTempFiles(tempFile, infoFile);
                                if (canRestartClean && System.nanoTime() < inlineDeadlineNanos) {
                                    if (logger != null) {
                                        logger.warn("Resumed zip partial failed checksum after 416; restarting cleanly from byte 0");
                                    }
                                    restartedCleanAfterBadResume = true;
                                    downloadedBytes = 0;
                                    entityTag = null;
                                    resumedFromPartial = false;
                                    continue;
                                }
                                throw new DownloadRetryException("resumed_checksum_mismatch");
                            }
                            verifiedSha256 = fullSha256;
                        }
                        final File finalArchive = new File(documentsDir, dest);
                        moveZipFileToDestination(tempFile, finalArchive, this::isStopped);
                        if (isStopped()) {
                            finalArchive.delete();
                            throw new DownloadRetryException("download_stopped");
                        }
                        infoFile.delete();
                        completed = true;
                        sendStatsAsync("download_zip_complete", version, java.util.Collections.singletonMap("attempt_id", id));
                        return verifiedSha256;
                    }
                    response.close();
                    response = null;
                    deleteZipTempFiles(tempFile, infoFile);
                    if (canRestartClean && System.nanoTime() < inlineDeadlineNanos) {
                        downloadedBytes = 0;
                        entityTag = null;
                        resumedFromPartial = false;
                        restartedCleanAfterBadResume = true;
                        continue;
                    }
                    throw new DownloadRetryException("HTTP error: 416");
                }

                if (responseCode == HttpURLConnection.HTTP_OK || responseCode == HttpURLConnection.HTTP_PARTIAL) {
                    ResponseBody responseBody = response.body();
                    if (responseBody == null) {
                        throw new IOException("Response body is null");
                    }
                    String contentRangeHeader = response.header("Content-Range");
                    String contentEncodingHeader = response.header("Content-Encoding");
                    String responseEtag = validStrongEntityTag(response.header("ETag"));
                    long responseBodyLength = responseBody.contentLength();

                    if (responseCode == HttpURLConnection.HTTP_PARTIAL) {
                        boolean unusableContinuation = isNonIdentityContentEncoding(contentEncodingHeader);
                        if (
                            !unusableContinuation &&
                            downloadedBytes > 0 &&
                            entityTag != null &&
                            responseEtag != null &&
                            !entityTag.equals(responseEtag)
                        ) {
                            unusableContinuation = true;
                        }
                        if (!unusableContinuation && downloadedBytes > 0) {
                            ContentRangeInfo range = parseContentRange(contentRangeHeader);
                            if (range == null || range.total <= 0L) {
                                unusableContinuation = true;
                            } else if (
                                keyedPartial != null && !isValidZipContinuation(downloadedBytes, contentRangeHeader, responseBodyLength)
                            ) {
                                unusableContinuation = true;
                            }
                        }
                        if (unusableContinuation) {
                            response.close();
                            response = null;
                            deleteZipTempFiles(tempFile, infoFile);
                            if (canRestartClean && System.nanoTime() < inlineDeadlineNanos) {
                                if (logger != null) {
                                    logger.warn("Unusable 206 continuation for bundle download; restarting cleanly from byte 0");
                                }
                                restartedCleanAfterBadResume = true;
                                downloadedBytes = 0;
                                entityTag = null;
                                resumedFromPartial = false;
                                continue;
                            }
                            throw new DownloadRetryException("invalid_content_range");
                        }
                    }

                    ZipWritePlan writePlan;
                    try {
                        writePlan = planZipResumeWrite(responseCode, downloadedBytes, contentRangeHeader);
                    } catch (DownloadRetryException planError) {
                        response.close();
                        response = null;
                        deleteZipTempFiles(tempFile, infoFile);
                        if (canRestartClean && System.nanoTime() < inlineDeadlineNanos) {
                            restartedCleanAfterBadResume = true;
                            downloadedBytes = 0;
                            entityTag = null;
                            resumedFromPartial = false;
                            continue;
                        }
                        throw planError;
                    }

                    boolean append = shouldAppendHttpBody(writePlan.statusCode, writePlan.writeOffset);
                    long contentLength = append
                        ? responseBodyLength >= 0
                            ? responseBodyLength + writePlan.writeOffset
                            : -1
                        : responseBodyLength;

                    // Recheck usable space now so space reclaimed by deleting a stale 416 partial is reflected.
                    long requiredSpace = requiredZipDiskSpaceBytes(contentLength, append, writePlan.writeOffset);
                    availableSpace = checkZipSpaceWithDrain(new File(documentsDir), requiredSpace, this::isStopped);
                    // Check if we have enough space for the remaining zip bytes plus extraction.
                    if (requiredSpace > 0L && availableSpace < requiredSpace) {
                        pruneZipPartials(partialDir, 0);
                        availableSpace = usableSpaceBytes(new File(documentsDir));
                        if (availableSpace < requiredSpace) {
                            throw new RuntimeException("insufficient_disk_space");
                        }
                    }

                    String activeEntityTag = writePlan.writeOffset == 0 ? responseEtag : responseEtag != null ? responseEtag : entityTag;
                    entityTag = activeEntityTag;

                    try {
                        inputStream = responseBody.byteStream();

                        if (writePlan.writeOffset == 0 || !infoFile.exists() || activeEntityTag != null) {
                            writeZipResumeMetadata(infoFile, version, allowEngine, activeEntityTag);
                        }

                        final int[] lastNotifiedPercent = { 0 };
                        final long totalContentLength = contentLength;
                        boolean freshFullBody =
                            writePlan.writeOffset == 0 && !shouldAppendHttpBody(writePlan.statusCode, writePlan.writeOffset);
                        if (freshFullBody) {
                            resumedFromPartial = false;
                        } else {
                            resumedFromPartial = true;
                        }
                        LongConsumer progressCallback = (written) -> {
                            int percent = calcTotalPercent(written, totalContentLength);
                            if (percent > lastNotifiedPercent[0]) {
                                lastNotifiedPercent[0] = percent;
                                setProgress(percent);
                            }
                        };
                        String streamedSha256 = null;
                        if (freshFullBody) {
                            streamedSha256 = writeHttpBodyHashed(
                                tempFile,
                                inputStream,
                                writePlan.statusCode,
                                writePlan.writeOffset,
                                this::isStopped,
                                progressCallback,
                                -1L
                            );
                        } else {
                            writeHttpBody(
                                tempFile,
                                inputStream,
                                writePlan.statusCode,
                                writePlan.writeOffset,
                                this::isStopped,
                                progressCallback
                            );
                        }

                        inputStream.close();
                        inputStream = null;

                        validateZipDownloadComplete(tempFile, responseCode, contentRangeHeader, writePlan.writeOffset, responseBodyLength);

                        if (resumedFromPartial && keyedPartial != null && expectedWireSha256 != null) {
                            String fullSha256 = CryptoCipher.calcChecksumOrThrow(tempFile, this::isStopped);
                            if (!expectedWireSha256.equalsIgnoreCase(fullSha256)) {
                                response.close();
                                response = null;
                                deleteZipTempFiles(tempFile, infoFile);
                                if (canRestartClean && System.nanoTime() < inlineDeadlineNanos) {
                                    if (logger != null) {
                                        logger.warn("Resumed zip partial failed checksum; restarting cleanly from byte 0");
                                    }
                                    restartedCleanAfterBadResume = true;
                                    downloadedBytes = 0;
                                    entityTag = null;
                                    resumedFromPartial = false;
                                    continue;
                                }
                                throw new DownloadRetryException("resumed_checksum_mismatch");
                            } else {
                                streamedSha256 = fullSha256;
                            }
                        }

                        // Rename the temp file with the final name (dest), never after a stop request: cleanup of a
                        // cancelled attempt may already have checked that no archive exists.
                        if (isStopped()) {
                            throw new IOException("download_stopped");
                        }
                        final File finalArchive = new File(documentsDir, dest);
                        moveZipFileToDestination(tempFile, finalArchive, this::isStopped);
                        if (isStopped()) {
                            // Stopped during the rename: remove the archive this cancelled attempt just produced.
                            finalArchive.delete();
                            throw new IOException("download_stopped");
                        }
                        infoFile.delete();
                        completed = true;

                        // Send stats for zip download complete
                        sendStatsAsync("download_zip_complete", version, java.util.Collections.singletonMap("attempt_id", id));
                        return streamedSha256;
                    } catch (DownloadRetryException e) {
                        if (Http3.servedByEngine(response)) {
                            allowEngine = false;
                            markZipOkHttpFallback(infoFile, version, entityTag);
                        }
                        if (inputStream != null) {
                            try {
                                inputStream.close();
                            } catch (Exception ignored) {}
                            inputStream = null;
                        }
                        if (response != null) {
                            try {
                                response.close();
                            } catch (Exception ignored) {}
                            response = null;
                        }
                        if (
                            !"download_stopped".equals(e.getMessage()) &&
                            !"resumed_checksum_mismatch".equals(e.getMessage()) &&
                            !isStopped() &&
                            canInlineRetryZip(inlineRetriesUsed, inlineDeadlineNanos)
                        ) {
                            inlineRetriesUsed++;
                            sleepZipInlineBackoff(inlineRetriesUsed, inlineDeadlineNanos);
                            downloadedBytes = tempFile.isFile() ? tempFile.length() : 0;
                            continue;
                        }
                        throw e;
                    } catch (OutOfMemoryError e) {
                        if (logger != null) logger.error("Out of memory during download: " + e.getMessage());
                        // Try to free some memory
                        System.gc();
                        throw new RuntimeException("low_mem_fail");
                    } catch (IOException e) {
                        if ("download_stopped".equals(e.getMessage()) || isStopped()) {
                            throw new DownloadRetryException("download_stopped", e);
                        }
                        if (isPermanentZipIOException(e)) {
                            if (isNoSpaceError(e)) {
                                throw new RuntimeException("insufficient_disk_space", e);
                            }
                            throw new RuntimeException(e.getMessage(), e);
                        }
                        if (Http3.servedByEngine(response)) {
                            allowEngine = false;
                            markZipOkHttpFallback(infoFile, version, entityTag);
                        }
                        if (inputStream != null) {
                            try {
                                inputStream.close();
                            } catch (Exception ignored) {}
                            inputStream = null;
                        }
                        if (response != null) {
                            try {
                                response.close();
                            } catch (Exception ignored) {}
                            response = null;
                        }
                        if (canInlineRetryZip(inlineRetriesUsed, inlineDeadlineNanos)) {
                            inlineRetriesUsed++;
                            sleepZipInlineBackoff(inlineRetriesUsed, inlineDeadlineNanos);
                            downloadedBytes = tempFile.isFile() ? tempFile.length() : 0;
                            continue;
                        }
                        throw new DownloadRetryException(e.getMessage(), e);
                    } finally {
                        if (inputStream != null) {
                            try {
                                inputStream.close();
                            } catch (Exception ignored) {}
                            inputStream = null;
                        }
                    }
                } else if (isInlineRetryableHttpStatus(responseCode)) {
                    boolean hasRetryAfter = hasRetryAfterHeader(response.header("Retry-After"));
                    response.close();
                    response = null;
                    if (!hasRetryAfter && canInlineRetryZip(inlineRetriesUsed, inlineDeadlineNanos)) {
                        inlineRetriesUsed++;
                        sleepZipInlineBackoff(inlineRetriesUsed, inlineDeadlineNanos);
                        downloadedBytes = tempFile.isFile() ? tempFile.length() : 0;
                        continue;
                    }
                    throw new DownloadRetryException("HTTP error: " + responseCode);
                } else if (isRetryableHttpStatus(responseCode)) {
                    throw new DownloadRetryException("HTTP error: " + responseCode);
                } else {
                    throw new RuntimeException("HTTP error: " + responseCode);
                }
            }
        } catch (DownloadRetryException e) {
            retryableFailure = true;
            throw e;
        } catch (OutOfMemoryError e) {
            if (logger != null) logger.error("Critical memory error: " + e.getMessage());
            System.gc(); // Suggest garbage collection
            throw new RuntimeException("low_mem_fail");
        } catch (SecurityException e) {
            if (logger != null) logger.error("Security error during download: " + e.getMessage());
            throw new RuntimeException("security_error: " + e.getMessage());
        } catch (MalformedURLException e) {
            if (logger != null) logger.error("Invalid download URL: " + e.getMessage());
            throw new RuntimeException("invalid_url: " + e.getMessage());
        } catch (BlockedRedirectException e) {
            if (logger != null) logger.error("Download error: " + e.getMessage());
            throw new RuntimeException("blocked_redirect: " + e.getMessage());
        } catch (IOException e) {
            if (logger != null) logger.error("Download error: " + e.getMessage());
            if (isPermanentZipIOException(e)) {
                if (isNoSpaceError(e)) {
                    throw new RuntimeException("insufficient_disk_space", e);
                }
                throw new RuntimeException(e.getMessage(), e);
            }
            retryableFailure = true;
            throw new DownloadRetryException(e.getMessage(), e);
        } catch (PreRequestRefusalException e) {
            throw e;
        } catch (Exception e) {
            if (logger != null) logger.error("Download error: " + e.getMessage());
            throw new RuntimeException(e.getMessage(), e);
        } finally {
            // Ensure connection is closed
            if (response != null) {
                try {
                    response.close();
                } catch (Exception ignored) {}
            }
            if (!completed && (!retryableFailure || !tempFile.isFile() || (keyedPartial != null && tempFile.length() == 0))) {
                deleteZipTempFiles(tempFile, infoFile);
            }
            if (keyedPartial != null) {
                releaseZipPartial(keyedPartial);
            }
        }
    }

    private static long usableSpaceBytes(@Nullable File dir) {
        ToLongFunction<File> provider = zipUsableSpaceProvider;
        if (provider != null) {
            return provider.applyAsLong(dir);
        }
        return dir != null ? dir.getUsableSpace() : 0L;
    }

    static long requiredZipDiskSpaceBytes(long contentLength, boolean append, long writeOffset) {
        if (contentLength <= 0L) {
            return 0L;
        }
        long alreadyWritten = append && writeOffset > 0L ? Math.min(writeOffset, contentLength) : 0L;
        long remainingZipBytes = contentLength - alreadyWritten;
        if (remainingZipBytes > Long.MAX_VALUE - contentLength) {
            return Long.MAX_VALUE;
        }
        return contentLength + remainingZipBytes;
    }

    static boolean hasRetryAfterHeader(@Nullable String retryAfterHeader) {
        return retryAfterHeader != null && !retryAfterHeader.trim().isEmpty();
    }

    static long computeZipInlineRetryDelayMs(long baseDelayMs, int retryAttempt) {
        if (baseDelayMs <= 0L || retryAttempt <= 0) {
            return 0L;
        }
        long nominalMs = baseDelayMs * retryAttempt;
        // Bounded +/-20% jitter so devices do not synchronize retries during transient blips.
        long jitterRangeMs = Math.max(1L, nominalMs / 5L);
        long jitterOffsetMs = ThreadLocalRandom.current().nextLong(-jitterRangeMs, jitterRangeMs + 1L);
        return Math.max(1L, nominalMs + jitterOffsetMs);
    }

    private boolean canInlineRetryZip(int inlineRetriesUsed, long inlineDeadlineNanos) {
        return !isStopped() && inlineRetriesUsed < Math.max(0, zipInlineRetryMaxRetries) && System.nanoTime() < inlineDeadlineNanos;
    }

    private void sleepZipInlineBackoff(int retryAttempt, long inlineDeadlineNanos) {
        long delayMs = computeZipInlineRetryDelayMs(Math.max(0L, zipInlineRetryBaseDelayMs), retryAttempt);
        long remainingBudgetMs = TimeUnit.NANOSECONDS.toMillis(inlineDeadlineNanos - System.nanoTime());
        if (remainingBudgetMs <= 0L || delayMs > remainingBudgetMs) {
            throw new DownloadRetryException("inline_retry_budget_exhausted");
        }
        if (delayMs <= 0L) {
            if (isStopped() || Thread.currentThread().isInterrupted()) {
                throw new DownloadRetryException("download_stopped");
            }
            return;
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs);
        while (true) {
            if (isStopped() || Thread.currentThread().isInterrupted()) {
                throw new DownloadRetryException("download_stopped");
            }
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0L) {
                return;
            }
            try {
                Thread.sleep(Math.min(50L, remainingMs));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DownloadRetryException("download_stopped", e);
            }
        }
    }

    private static void moveZipFileToDestination(File tempFile, File finalArchive, BooleanSupplier shouldStop) throws IOException {
        if (tempFile.renameTo(finalArchive)) {
            return;
        }
        // Cross-filesystem fallback (e.g. cacheDir on a separate mount from filesDir).
        copyFileChannel(tempFile, finalArchive, shouldStop);
        if (tempFile.exists() && !tempFile.delete()) {
            tempFile.deleteOnExit();
        }
    }

    private File zipPartialDirectory(String documentsDir) {
        Context ctx = getApplicationContext();
        File cacheDir = ctx != null ? ctx.getCacheDir() : null;
        if (cacheDir != null) {
            File dir = new File(cacheDir, "capgo_downloads");
            if (dir.isDirectory() || dir.mkdirs()) {
                return dir;
            }
        }
        return new File(documentsDir);
    }

    static boolean isZipPartialFileName(@Nullable String fileName) {
        return (
            fileName != null &&
            fileName.startsWith(ZIP_PARTIAL_PREFIX) &&
            (fileName.endsWith(ZIP_PARTIAL_SUFFIX) || fileName.endsWith(ZIP_PARTIAL_META_SUFFIX))
        );
    }

    static String zipPartialFileName(HttpUrl url, String version, String wireSha256) {
        String strippedUrl = url.newBuilder().query(null).fragment(null).build().toString();
        String key = (version != null ? version : "") + "\n" + strippedUrl + "\n" + wireSha256.toLowerCase(java.util.Locale.ROOT);
        byte[] keyBytes = key.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(keyBytes);
            return ZIP_PARTIAL_PREFIX + CryptoCipher.digestToHex(digest) + ZIP_PARTIAL_SUFFIX;
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }

    static File zipPartialMetaFile(File partialFile) {
        String name = partialFile.getName();
        String base = name.endsWith(ZIP_PARTIAL_SUFFIX) ? name.substring(0, name.length() - ZIP_PARTIAL_SUFFIX.length()) : name;
        return new File(partialFile.getParentFile(), base + ZIP_PARTIAL_META_SUFFIX);
    }

    @Nullable
    static String resolveExpectedZipWireSha256(String checksum, String sessionKey, String publicKey) {
        if (checksum == null || checksum.isEmpty()) {
            return null;
        }
        if (publicKey != null && !publicKey.isEmpty()) {
            if (!CryptoCipher.isValidSessionKey(sessionKey)) {
                return null;
            }
            try {
                CryptoCipher.BundleChecksum signed = CryptoCipher.decryptBundleChecksum(checksum, publicKey);
                return CryptoCipher.isSha256Hex(signed.ciphertext) ? signed.ciphertext.toLowerCase(java.util.Locale.ROOT) : null;
            } catch (Exception ignored) {
                return null;
            }
        }
        return CryptoCipher.isSha256Hex(checksum) ? checksum.toLowerCase(java.util.Locale.ROOT) : null;
    }

    @Nullable
    static File claimZipPartial(File dir, HttpUrl url, String version, String wireSha256) {
        if (dir == null || url == null || wireSha256 == null || wireSha256.isEmpty()) {
            return null;
        }
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return null;
        }
        String name = zipPartialFileName(url, version, wireSha256);
        synchronized (ZIP_PARTIALS_LOCK) {
            if (!ACTIVE_ZIP_PARTIALS.add(name)) {
                return null;
            }
            File partial = new File(dir, name);
            File meta = zipPartialMetaFile(partial);
            long cutoff = System.currentTimeMillis() - ZIP_PARTIAL_MAX_AGE_MS;
            if (partial.exists() && partial.lastModified() < cutoff) {
                deleteZipTempFiles(partial, meta);
            }
            pruneIdleZipPartialsLocked(dir, Math.max(0, MAX_ZIP_PARTIALS - 1));
            return partial;
        }
    }

    static void releaseZipPartial(@Nullable File partial) {
        if (partial == null) {
            return;
        }
        synchronized (ZIP_PARTIALS_LOCK) {
            ACTIVE_ZIP_PARTIALS.remove(partial.getName());
            File meta = zipPartialMetaFile(partial);
            if (!partial.isFile() || partial.length() == 0) {
                deleteZipTempFiles(partial, meta);
            } else {
                pruneIdleZipPartialsLocked(partial.getParentFile(), MAX_ZIP_PARTIALS);
            }
        }
    }

    static int pruneZipPartials(@Nullable File dir, int keeping) {
        if (dir == null || !dir.isDirectory()) {
            return 0;
        }
        synchronized (ZIP_PARTIALS_LOCK) {
            return pruneIdleZipPartialsLocked(dir, keeping);
        }
    }

    private static int pruneIdleZipPartialsLocked(@Nullable File dir, int keeping) {
        if (dir == null || !dir.isDirectory()) {
            return 0;
        }
        File[] entries = dir.listFiles((d, name) -> isZipPartialFileName(name));
        if (entries == null || entries.length == 0) {
            return 0;
        }
        long cutoff = System.currentTimeMillis() - ZIP_PARTIAL_MAX_AGE_MS;
        List<File> idlePartials = new ArrayList<>();
        List<File> metaFiles = new ArrayList<>();
        for (File entry : entries) {
            String name = entry.getName();
            if (name.endsWith(ZIP_PARTIAL_SUFFIX)) {
                if (!ACTIVE_ZIP_PARTIALS.contains(name)) {
                    idlePartials.add(entry);
                }
            } else if (name.endsWith(ZIP_PARTIAL_META_SUFFIX)) {
                metaFiles.add(entry);
            }
        }
        idlePartials.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        int deleted = 0;
        int limit = Math.max(0, keeping);
        for (int i = 0; i < idlePartials.size(); i++) {
            File partial = idlePartials.get(i);
            if (i >= limit || partial.lastModified() < cutoff) {
                deleteZipTempFiles(partial, zipPartialMetaFile(partial));
                deleted++;
            }
        }
        // Remove orphaned .meta sidecars whose .tmp no longer exists and is not active.
        for (File meta : metaFiles) {
            String metaName = meta.getName();
            String tmpName = metaName.substring(0, metaName.length() - ZIP_PARTIAL_META_SUFFIX.length()) + ZIP_PARTIAL_SUFFIX;
            if (!ACTIVE_ZIP_PARTIALS.contains(tmpName) && !new File(dir, tmpName).exists()) {
                meta.delete();
            }
        }
        return deleted;
    }

    /** If-Range only accepts one strong ETag: a quoted string of visible ASCII without quotes inside. */
    static boolean isStrongEntityTag(@Nullable String entityTag) {
        if (entityTag == null) {
            return false;
        }
        int len = entityTag.length();
        if (len < 2 || len > 1024 || entityTag.charAt(0) != '"' || entityTag.charAt(len - 1) != '"') {
            return false;
        }
        for (int i = 1; i < len - 1; i++) {
            char c = entityTag.charAt(i);
            if (c == '"' || c < 0x21 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    @Nullable
    static String validStrongEntityTag(@Nullable String entityTag) {
        return isStrongEntityTag(entityTag) ? entityTag : null;
    }

    static boolean isNonIdentityContentEncoding(@Nullable String contentEncoding) {
        if (contentEncoding == null) {
            return false;
        }
        String trimmed = contentEncoding.trim();
        return !trimmed.isEmpty() && !"identity".equalsIgnoreCase(trimmed);
    }

    static boolean isValidZipContinuation(long downloadedBytes, @Nullable String contentRangeHeader, long contentLength) {
        ContentRangeInfo range = parseContentRange(contentRangeHeader);
        if (range == null) {
            return false;
        }
        if (range.start != downloadedBytes && range.start != 0L) {
            return false;
        }
        long expectedSpan = range.end - range.start + 1L;
        if (contentLength >= 0L && contentLength != expectedSpan) {
            return false;
        }
        return range.total > 0L && range.total == range.end + 1L;
    }

    static final class ZipResumeMetadata {

        @Nullable
        final String version;

        final boolean allowEngine;

        @Nullable
        final String entityTag;

        ZipResumeMetadata(@Nullable String version, boolean allowEngine, @Nullable String entityTag) {
            this.version = version;
            this.allowEngine = allowEngine;
            this.entityTag = entityTag;
        }
    }

    @Nullable
    static ZipResumeMetadata readZipResumeMetadata(@Nullable File infoFile) {
        if (infoFile == null || !infoFile.isFile()) {
            return null;
        }
        try (BufferedReader reader = new BufferedReader(new FileReader(infoFile))) {
            String version = reader.readLine();
            String second = reader.readLine();
            String third = reader.readLine();
            boolean allowEngine = !ZIP_OKHTTP_FALLBACK.equals(second);
            String entityTag = validStrongEntityTag(third);
            return new ZipResumeMetadata(version, allowEngine, entityTag);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Zip bundle request on the shared client (no cookies, same User-Agent), resuming from
     * {@code downloadedBytes} with a Range header. The caller closes the response.
     */
    static Response executeZipRequest(HttpUrl url, long downloadedBytes) throws IOException {
        return executeZipRequest(url, downloadedBytes, true);
    }

    /** Same request; {@code allowEngine} false keeps it on OkHttp (a retry after an engine body failed). */
    static Response executeZipRequest(HttpUrl url, long downloadedBytes, boolean allowEngine) throws IOException {
        return newZipCall(url, downloadedBytes, allowEngine, null).execute();
    }

    static Call newZipCall(HttpUrl url, long downloadedBytes, boolean allowEngine) {
        return newZipCall(url, downloadedBytes, allowEngine, null);
    }

    static Call newZipCall(HttpUrl url, long downloadedBytes, boolean allowEngine, @Nullable String entityTag) {
        return newZipCall(url, downloadedBytes, allowEngine, entityTag, Long.MAX_VALUE);
    }

    static Call newZipCall(HttpUrl url, long downloadedBytes, boolean allowEngine, @Nullable String entityTag, long callTimeoutMs) {
        Request request = zipRequest(url, downloadedBytes, allowEngine, entityTag);
        Call.Factory override = zipCallFactoryOverride;
        if (override != null) {
            return override.newCall(request);
        }
        // Zip can stall longer than a JSON API call; keep a floor so
        // responseTimeout cannot shrink large-bundle downloads.
        int zipTimeoutMs = Math.max(httpTimeoutMs, 60_000);
        OkHttpClient.Builder zipClient = sharedClient
            .newBuilder()
            .connectTimeout(zipTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(zipTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(zipTimeoutMs, TimeUnit.MILLISECONDS);
        if (callTimeoutMs > 0L && callTimeoutMs < Long.MAX_VALUE) {
            zipClient.callTimeout(Math.max(1L, callTimeoutMs), TimeUnit.MILLISECONDS);
        }
        return zipClient.build().newCall(request);
    }

    static long parseUnsatisfiedContentRangeTotal(String contentRange) {
        if (contentRange == null || contentRange.isEmpty()) {
            return -1;
        }
        String trimmed = contentRange.trim();
        if (!trimmed.regionMatches(true, 0, "bytes */", 0, "bytes */".length())) {
            return -1;
        }
        String totalPart = trimmed.substring("bytes */".length()).trim();
        if (totalPart.isEmpty() || "*".equals(totalPart)) {
            return -1;
        }
        return parseStrictNonNegativeLong(totalPart);
    }

    static boolean isNoSpaceError(Throwable error) {
        Set<Throwable> seen = new HashSet<>();
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof android.system.ErrnoException) {
                if (((android.system.ErrnoException) cause).errno == android.system.OsConstants.ENOSPC) {
                    return true;
                }
            }
            String message = cause.getMessage();
            if (message != null && (message.contains("No space left on device") || message.contains("ENOSPC"))) {
                return true;
            }
        }
        return false;
    }

    static boolean isPermanentTlsException(Throwable cause) {
        return (
            cause instanceof javax.net.ssl.SSLHandshakeException ||
            cause instanceof javax.net.ssl.SSLPeerUnverifiedException ||
            cause instanceof javax.net.ssl.SSLKeyException ||
            cause instanceof java.security.cert.CertificateException
        );
    }

    static boolean isPermanentZipIOException(Throwable error) {
        Set<Throwable> seen = new HashSet<>();
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof BlockedRedirectException || isPermanentTlsException(cause) || cause instanceof MalformedURLException) {
                return true;
            }
            if (cause instanceof android.system.ErrnoException) {
                if (((android.system.ErrnoException) cause).errno == android.system.OsConstants.ENOSPC) {
                    return true;
                }
            }
            String message = cause.getMessage();
            if (
                message != null &&
                (message.contains("httpsOnly is enabled") ||
                    message.contains("Invalid redirect location") ||
                    message.contains("No space left on device") ||
                    message.contains("ENOSPC"))
            ) {
                return true;
            }
        }
        return false;
    }

    private static void deleteZipTempFiles(File tempFile, File infoFile) {
        if (tempFile != null && tempFile.exists()) {
            tempFile.delete();
        }
        if (infoFile != null && infoFile.exists()) {
            infoFile.delete();
        }
    }

    static Request zipRequest(HttpUrl url, long downloadedBytes, boolean allowEngine) {
        return zipRequest(url, downloadedBytes, allowEngine, null);
    }

    static Request zipRequest(HttpUrl url, long downloadedBytes, boolean allowEngine, @Nullable String entityTag) {
        Request.Builder builder = new Request.Builder().url(url);
        if (allowEngine) {
            Http3.markDownload(builder);
        }
        if (downloadedBytes > 0) {
            builder.header("Range", "bytes=" + downloadedBytes + "-");
            // Offsets are only valid on unencoded wire bytes, and Cronet HttpEngine ignores Accept-Encoding.
            Http3.markIdentityEncoding(builder);
            if (isStrongEntityTag(entityTag)) {
                builder.header("If-Range", entityTag);
            }
        }
        return builder.build();
    }

    /** Progress-file line that sends this download's later attempts to OkHttp. */
    static final String ZIP_OKHTTP_FALLBACK = "okhttp";

    /** Writes ZIP resume metadata with version and current transport selection. */
    static void writeZipResumeMetadata(File infoFile, String version, boolean allowEngine) throws IOException {
        writeZipResumeMetadata(infoFile, version, allowEngine, null);
    }

    /** Writes ZIP resume metadata with version, transport selection, and optional strong ETag. */
    static void writeZipResumeMetadata(File infoFile, String version, boolean allowEngine, @Nullable String entityTag) throws IOException {
        String validTag = validStrongEntityTag(entityTag);
        try (BufferedWriter out = new BufferedWriter(new FileWriter(infoFile))) {
            out.write(String.valueOf(version));
            if (!allowEngine || validTag != null) {
                out.newLine();
                if (!allowEngine) {
                    out.write(ZIP_OKHTTP_FALLBACK);
                }
                if (validTag != null) {
                    out.newLine();
                    out.write(validTag);
                }
            }
        }
    }

    /** Records, next to the partial ZIP, that its retries must skip the engine. Best effort: a failed write keeps the engine. */
    static void markZipOkHttpFallback(File infoFile, String version) {
        markZipOkHttpFallback(infoFile, version, null);
    }

    static void markZipOkHttpFallback(File infoFile, String version, @Nullable String entityTag) {
        try {
            writeZipResumeMetadata(infoFile, version, false, entityTag);
        } catch (IOException e) {
            if (logger != null) {
                logger.debug("Cannot record the OkHttp fallback for the zip retry: " + e.getMessage());
            }
        }
    }

    static boolean isInlineRetryableHttpStatus(int responseCode) {
        return responseCode >= 500 || responseCode == 408;
    }

    static boolean isRetryableHttpStatus(int responseCode) {
        return responseCode >= 500 || responseCode == 408 || responseCode == 429;
    }

    private static long parseStrictNonNegativeLong(String text) {
        if (text == null || text.isEmpty()) {
            return -1L;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return -1L;
            }
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    static long parseContentRangeStart(String contentRange) {
        ContentRangeInfo range = parseContentRange(contentRange);
        return range == null ? -1 : range.start;
    }

    static ContentRangeInfo parseContentRange(String contentRange) {
        if (contentRange == null || contentRange.isEmpty()) {
            return null;
        }
        String trimmed = contentRange.trim();
        if (!trimmed.regionMatches(true, 0, "bytes ", 0, "bytes ".length())) {
            return null;
        }
        int slash = trimmed.indexOf('/');
        if (slash < 0 || trimmed.indexOf('/', slash + 1) >= 0) {
            return null;
        }
        int dash = trimmed.indexOf('-', 6);
        if (dash < 0 || dash >= slash || (trimmed.indexOf('-', dash + 1) >= 0 && trimmed.indexOf('-', dash + 1) < slash)) {
            return null;
        }
        long start = parseStrictNonNegativeLong(trimmed.substring(6, dash));
        long end = parseStrictNonNegativeLong(trimmed.substring(dash + 1, slash));
        if (start < 0 || end < start) {
            return null;
        }
        String totalPart = trimmed.substring(slash + 1);
        long total;
        if ("*".equals(totalPart)) {
            total = -1L;
        } else {
            total = parseStrictNonNegativeLong(totalPart);
            if (total <= 0L || end >= total) {
                return null;
            }
        }
        return new ContentRangeInfo(start, end, total);
    }

    static void validateZipDownloadComplete(
        File tempFile,
        int responseCode,
        String contentRangeHeader,
        long writeOffset,
        long responseBodyLength
    ) {
        long fileLen = tempFile.length();
        if (responseCode == HttpURLConnection.HTTP_PARTIAL) {
            ContentRangeInfo range = parseContentRange(contentRangeHeader);
            if (range == null || range.total < 0) {
                throw new DownloadRetryException("unknown_content_range_total");
            }
            if (range.start != writeOffset) {
                throw new DownloadRetryException("content_range_mismatch");
            }
            long advertisedSpan = range.end - range.start + 1;
            long receivedSpan = fileLen - writeOffset;
            if (receivedSpan != advertisedSpan) {
                throw new DownloadRetryException("incomplete_content_range");
            }
            if (fileLen != range.total) {
                throw new DownloadRetryException("incomplete_download");
            }
            return;
        }
        if (responseBodyLength >= 0 && fileLen != responseBodyLength) {
            throw new DownloadRetryException("incomplete_download");
        }
    }

    static ZipWritePlan planZipResumeWrite(int responseCode, long downloadedBytes, String contentRange) {
        if (responseCode == HttpURLConnection.HTTP_PARTIAL) {
            long rangeStart = parseContentRangeStart(contentRange);
            if (rangeStart == downloadedBytes) {
                return new ZipWritePlan(HttpURLConnection.HTTP_PARTIAL, downloadedBytes);
            }
            if (rangeStart == 0) {
                // Keep HTTP_PARTIAL so completeness validation still enforces Content-Range total bytes,
                // while writeOffset 0 causes shouldAppendHttpBody() to overwrite from byte 0.
                return new ZipWritePlan(HttpURLConnection.HTTP_PARTIAL, 0);
            }
            throw new DownloadRetryException("invalid_content_range");
        }
        if (responseCode == HttpURLConnection.HTTP_OK && downloadedBytes > 0) {
            return new ZipWritePlan(HttpURLConnection.HTTP_OK, 0);
        }
        return new ZipWritePlan(responseCode, downloadedBytes);
    }

    private void clearDownloadData(String docDir, String id) {
        File tempFile = new File(docDir, "temp_" + id + ".tmp");
        File infoFile = new File(docDir, "update_" + id + ".dat");
        try {
            tempFile.delete();
            infoFile.delete();
            infoFile.createNewFile();
            tempFile.createNewFile();
        } catch (IOException e) {
            logger.error("Error in clearDownloadData " + e.getMessage());
            // not a fatal error, so we don't throw an exception
        }
    }

    // Helper methods

    /**
     * Atomically try to copy a file from cache - returns true if successful, false if file doesn't exist or copy failed.
     * This handles the race condition where OS can delete cache files between exists() check and copy.
     */
    private boolean tryCopyFromCache(File source, File dest, String expectedHash, BooleanSupplier shouldStop) {
        if (shouldStopTransfer(shouldStop)) {
            return false;
        }
        // First quick check - if file doesn't exist or was truncated, don't bother
        if (!CapgoUpdater.isReusableCacheFile(source, expectedHash)) {
            return false;
        }

        // Hash is in the cache file name and was verified when written.
        // Re-hashing here would re-read every reused file on low-RAM devices.
        try {
            linkOrCopyImmutableFile(source, dest, shouldStop);
            return true;
        } catch (IOException e) {
            // File was deleted between check and copy, or other IO error - caller should download instead
            logger.debug("Cache copy failed (likely OS eviction): " + e.getMessage());
            return false;
        }
    }

    // Only updater-owned verified bundle/cache files, which are never rewritten in place.
    static void linkOrCopyImmutableFile(File source, File dest) throws IOException {
        linkOrCopyImmutableFile(source, dest, MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES, null);
    }

    static void linkOrCopyImmutableFile(File source, File dest, BooleanSupplier shouldStop) throws IOException {
        linkOrCopyImmutableFile(source, dest, MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES, shouldStop);
    }

    static void linkOrCopyImmutableFile(File source, File dest, long maxBytes, BooleanSupplier shouldStop) throws IOException {
        if (shouldStopTransfer(shouldStop)) {
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        String linkSource = source.getPath();
        long sourceSize;
        try {
            android.system.StructStat stat = android.system.Os.lstat(linkSource);
            if (android.system.OsConstants.S_ISLNK(stat.st_mode)) {
                linkSource = source.getCanonicalPath();
                sourceSize = source.length();
            } else {
                sourceSize = stat.st_size;
            }
        } catch (Throwable unavailable) {
            sourceSize = source.length();
            linkSource = source.getCanonicalPath();
        }
        if (maxBytes > 0 && sourceSize > maxBytes) {
            throw new IOException("File exceeds maximum uncompressed size (" + maxBytes + " bytes)");
        }
        try {
            android.system.Os.link(linkSource, dest.getPath());
            return;
        } catch (Exception unavailable) {
            // Missing parent, existing destination, or cross-filesystem link handled below.
        }
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("Cannot create cache directory");
        try {
            android.system.Os.link(linkSource, dest.getAbsolutePath());
            return;
        } catch (Exception unavailable) {
            // Existing destinations require an atomic replacement. Other filesystems may only support copying.
        }
        File temp = new File(parent, "capgo-link-" + UUID.randomUUID() + ".tmp");
        try {
            try {
                android.system.Os.link(linkSource, temp.getAbsolutePath());
            } catch (Exception unsupported) {
                try (FileInputStream input = new FileInputStream(source)) {
                    writeFileAtomic(dest, input, null, maxBytes, shouldStop);
                }
                return;
            }
            if (shouldStopTransfer(shouldStop)) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            CryptoCipher.replaceFile(temp, dest);
        } finally {
            if (temp.exists() && !temp.delete()) temp.deleteOnExit();
        }
    }

    private void copyFile(File source, File dest) throws IOException {
        copyFileChannel(source, dest);
    }

    static void copyFileChannel(final File source, final File dest) throws IOException {
        copyFileChannel(source, dest, null);
    }

    static void copyFileChannel(final File source, final File dest, final BooleanSupplier shouldStop) throws IOException {
        if (shouldStopTransfer(shouldStop)) {
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        final File parent = dest.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Failed to create parent directory: " + parent.getAbsolutePath());
        }

        final File tempFile = File.createTempFile("capgo-", ".tmp", parent);
        try {
            try (
                FileInputStream inStream = new FileInputStream(source);
                FileOutputStream outStream = new FileOutputStream(tempFile);
                FileChannel inChannel = inStream.getChannel();
                FileChannel outChannel = outStream.getChannel()
            ) {
                long size = inChannel.size();
                long pos = 0;
                while (pos < size) {
                    if (shouldStopTransfer(shouldStop)) {
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    long transferred = inChannel.transferTo(pos, size - pos, outChannel);
                    if (transferred <= 0) {
                        throw new IOException("Failed to copy file: " + source.getAbsolutePath());
                    }
                    pos += transferred;
                }
            }
            if (shouldStopTransfer(shouldStop)) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            CryptoCipher.replaceFile(tempFile, dest);
        } finally {
            if (tempFile.exists()) {
                tempFile.delete();
            }
        }
    }

    private void downloadAndVerify(
        String downloadUrl,
        File targetFile,
        File cacheFile,
        String expectedHash,
        String expectedCiphertextHash,
        CryptoCipher.DecryptionSession decryptionSession,
        boolean isBrotli,
        String relativeName
    ) throws Exception {
        downloadAndVerify(
            downloadUrl,
            targetFile,
            cacheFile,
            expectedHash,
            expectedCiphertextHash,
            decryptionSession,
            isBrotli,
            relativeName,
            null
        );
    }

    private void downloadAndVerify(
        String downloadUrl,
        File targetFile,
        File cacheFile,
        String expectedHash,
        String expectedCiphertextHash,
        CryptoCipher.DecryptionSession decryptionSession,
        boolean isBrotli,
        String relativeName,
        Semaphore decodeSemaphore
    ) throws Exception {
        downloadAndVerify(
            downloadUrl,
            targetFile,
            cacheFile,
            expectedHash,
            expectedCiphertextHash,
            decryptionSession,
            isBrotli,
            relativeName,
            decodeSemaphore,
            this::isStopped,
            new ManifestRetries(true, () -> false, () -> false)
        );
    }

    private void downloadAndVerify(
        String downloadUrl,
        File targetFile,
        File cacheFile,
        String expectedHash,
        String expectedCiphertextHash,
        CryptoCipher.DecryptionSession decryptionSession,
        boolean isBrotli,
        String relativeName,
        Semaphore decodeSemaphore,
        BooleanSupplier shouldStop,
        ManifestRetries retries
    ) throws Exception {
        Exception lastError = null;
        boolean usedCleanRetry = false;
        boolean allowEngine = true;
        for (int attempt = 1; ; attempt++) {
            if (shouldStopTransfer(shouldStop)) throw new IOException(DOWNLOAD_STOPPED_ERROR);
            if (!retries.beforeRequest(shouldStop)) {
                // Retryable, so a WorkManager re-run can still pick the download up.
                throw lastError != null ? lastError : new DownloadRetryException(ManifestRetries.NETWORK_OUTAGE_ERROR);
            }
            boolean[] engineBodyFailed = new boolean[] { false };
            try {
                downloadAndVerifyOnce(
                    downloadUrl,
                    targetFile,
                    cacheFile,
                    expectedHash,
                    expectedCiphertextHash,
                    decryptionSession,
                    isBrotli,
                    relativeName,
                    decodeSemaphore,
                    MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES,
                    shouldStop,
                    allowEngine,
                    engineBodyFailed,
                    retries
                );
                return;
            } catch (Exception error) {
                if (engineBodyFailed[0]) {
                    allowEngine = false;
                }
                boolean retryable = isRetryableManifestError(error) || (engineBodyFailed[0] && canRetryAfterEngineBodyFailure(error));
                boolean cleanRetry = attempt >= ManifestRetries.QUICK_ATTEMPTS && !usedCleanRetry && isResumedManifestRejection(error);
                usedCleanRetry |= cleanRetry;
                if (!retries.await(attempt, retryable, isNetworkDrop(error), cleanRetry, shouldStop)) throw error;
                lastError = error;
            } catch (Error error) {
                retries.abandon();
                throw error;
            }
        }
    }

    static boolean canRetryAfterEngineBodyFailure(Throwable error) {
        if (isNoSpaceError(error) || isDownloadStoppedError(error)) return false;
        Set<Throwable> seen = new HashSet<>();
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof BlockedRedirectException) return false;
            String message = cause.getMessage();
            if (message != null && message.contains("exceeds maximum uncompressed size")) return false;
        }
        return true;
    }

    static boolean isDownloadStoppedError(Throwable error) {
        Set<Throwable> seen = new HashSet<>();
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (DOWNLOAD_STOPPED_ERROR.equals(cause.getMessage())) return true;
        }
        return false;
    }

    static boolean isHttp429Error(Throwable error) {
        Set<Throwable> seen = new HashSet<>();
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if ("Unexpected response code: 429".equals(cause.getMessage())) return true;
        }
        return false;
    }

    static boolean isResumedManifestRejection(Throwable error) {
        Set<Throwable> seen = new HashSet<>();
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof DownloadRetryException retry && retry.resumeRejected) return true;
        }
        return false;
    }

    static boolean isWorkManagerRetryableManifestError(Throwable error) {
        return !isNoSpaceError(error) && !isDownloadStoppedError(error) && (isRetryableManifestError(error) || isHttp429Error(error));
    }

    static boolean isRetryableManifestError(Throwable error) {
        Set<Throwable> seen = new HashSet<>();
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (
                cause instanceof BlockedRedirectException ||
                isPermanentTlsException(cause) ||
                isNoSpaceError(cause) ||
                DOWNLOAD_STOPPED_ERROR.equals(cause.getMessage()) ||
                cause instanceof InterruptedException ||
                cause instanceof MalformedURLException
            ) return false;
        }
        seen.clear();
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (
                cause instanceof DownloadRetryException ||
                cause instanceof javax.net.ssl.SSLException ||
                cause instanceof java.net.SocketException ||
                cause instanceof java.net.SocketTimeoutException ||
                cause instanceof java.net.UnknownHostException ||
                cause instanceof java.net.ProtocolException ||
                cause instanceof java.io.EOFException ||
                cause instanceof okhttp3.internal.http2.StreamResetException ||
                cause instanceof okhttp3.internal.http2.ConnectionShutdownException ||
                (cause instanceof java.io.InterruptedIOException &&
                    cause.getMessage() != null &&
                    cause.getMessage().toLowerCase(java.util.Locale.US).contains("timeout"))
            ) return true;
        }
        return false;
    }

    /** A TLS read or write that failed because the connection dropped underneath it. */
    private static boolean isTlsConnectionDrop(String message) {
        if (message == null) return false;
        final String lower = message.toLowerCase(java.util.Locale.US);
        return lower.contains("connection reset") || lower.contains("connection abort") || lower.contains("broken pipe");
    }

    /** True when a request got no answer: timeout, reset or closed connection, no route, unknown host, cut body. HTTP errors are not. */
    static boolean isNetworkDrop(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            // An HTTP status or a rejected resume is an answer from the server; a cut body is not.
            if (cause instanceof DownloadRetryException) return ((DownloadRetryException) cause).bodyCut;
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (
                cause instanceof java.net.SocketException ||
                cause instanceof java.net.SocketTimeoutException ||
                cause instanceof java.net.UnknownHostException ||
                cause instanceof java.io.EOFException ||
                cause instanceof okhttp3.internal.http2.ConnectionShutdownException ||
                (cause instanceof java.io.InterruptedIOException &&
                    cause.getMessage() != null &&
                    cause.getMessage().toLowerCase(java.util.Locale.US).contains("timeout")) ||
                // Conscrypt reports a connection reset during TLS reads as a bare SSLException.
                (cause instanceof javax.net.ssl.SSLException &&
                    !(cause instanceof javax.net.ssl.SSLHandshakeException) &&
                    isTlsConnectionDrop(cause.getMessage())) ||
                // A body cut short by a dropped connection.
                (cause instanceof java.net.ProtocolException &&
                    cause.getMessage() != null &&
                    cause.getMessage().contains("unexpected end of stream"))
            ) return true;
        }
        return false;
    }

    /**
     * True when a short transfer stopped before the length the server advertised for this response.
     * A 206 that carries its whole advertised range but less than the full file is a server answer.
     */
    static boolean isManifestBodyCut(
        long actualTotalBytes,
        int responseCode,
        String contentRangeHeader,
        long writeOffset,
        long responseBodyLength
    ) {
        if (responseCode == HttpURLConnection.HTTP_PARTIAL) {
            ContentRangeInfo range = parseContentRange(contentRangeHeader);
            if (range != null) {
                return actualTotalBytes - writeOffset < range.end - range.start + 1;
            }
            return responseBodyLength >= 0 && actualTotalBytes - writeOffset < responseBodyLength;
        }
        return responseBodyLength >= 0 && actualTotalBytes < responseBodyLength;
    }

    static int classifyManifestTransferCompleteness(
        long actualTotalBytes,
        int responseCode,
        String contentRangeHeader,
        long writeOffset,
        long responseBodyLength
    ) {
        if (responseCode == HttpURLConnection.HTTP_PARTIAL) {
            ContentRangeInfo range = parseContentRange(contentRangeHeader);
            if (range != null) {
                if (range.start != writeOffset) {
                    return 1;
                }
                long advertisedSpan = range.end - range.start + 1;
                long receivedSpan = actualTotalBytes - writeOffset;
                if (receivedSpan > advertisedSpan || (range.total >= 0 && actualTotalBytes > range.total)) {
                    return 1;
                }
                if (receivedSpan < advertisedSpan || (range.total >= 0 && actualTotalBytes < range.total)) {
                    return -1;
                }
                return 0;
            }
            if (responseBodyLength >= 0) {
                long received = actualTotalBytes - writeOffset;
                if (received < responseBodyLength) return -1;
                if (received > responseBodyLength) return 1;
            }
            return 0;
        }
        if (responseBodyLength >= 0) {
            if (actualTotalBytes < responseBodyLength) return -1;
            if (actualTotalBytes > responseBodyLength) return 1;
        }
        return 0;
    }

    private void downloadAndVerifyOnce(
        String downloadUrl,
        File targetFile,
        File cacheFile,
        String expectedHash,
        String expectedCiphertextHash,
        CryptoCipher.DecryptionSession decryptionSession,
        boolean isBrotli,
        String relativeName
    ) throws Exception {
        downloadAndVerifyOnce(
            downloadUrl,
            targetFile,
            cacheFile,
            expectedHash,
            expectedCiphertextHash,
            decryptionSession,
            isBrotli,
            relativeName,
            null
        );
    }

    private void downloadAndVerifyOnce(
        String downloadUrl,
        File targetFile,
        File cacheFile,
        String expectedHash,
        String expectedCiphertextHash,
        CryptoCipher.DecryptionSession decryptionSession,
        boolean isBrotli,
        String relativeName,
        Semaphore decodeSemaphore
    ) throws Exception {
        downloadAndVerifyOnce(
            downloadUrl,
            targetFile,
            cacheFile,
            expectedHash,
            expectedCiphertextHash,
            decryptionSession,
            isBrotli,
            relativeName,
            decodeSemaphore,
            MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES
        );
    }

    private void downloadAndVerifyOnce(
        String downloadUrl,
        File targetFile,
        File cacheFile,
        String expectedHash,
        String expectedCiphertextHash,
        CryptoCipher.DecryptionSession decryptionSession,
        boolean isBrotli,
        String relativeName,
        Semaphore decodeSemaphore,
        long maxUncompressedBytes
    ) throws Exception {
        downloadAndVerifyOnce(
            downloadUrl,
            targetFile,
            cacheFile,
            expectedHash,
            expectedCiphertextHash,
            decryptionSession,
            isBrotli,
            relativeName,
            decodeSemaphore,
            maxUncompressedBytes,
            this::isStopped
        );
    }

    /**
     * Maximum wire bytes permitted for a manifest file transfer before writing to disk.
     * Uncompressed unencrypted files are bounded directly by {@code maxUncompressedBytes};
     * uncompressed encrypted files (AES/CBC/PKCS5Padding, 16-byte blocks, IV carried in sessionKey)
     * are bounded by {@code maxUncompressedBytes} rounded up for 1..16 bytes of PKCS5 padding.
     * Brotli-compressed files keep wire-byte accounting separate from decoded-byte accounting.
     */
    static long maxManifestTransferBytes(final boolean isBrotli, final boolean isEncrypted, final long maxUncompressedBytes) {
        if (isBrotli || maxUncompressedBytes <= 0) {
            return -1L;
        }
        if (!isEncrypted) {
            return maxUncompressedBytes;
        }
        final long padding = 16L - (maxUncompressedBytes % 16L);
        return maxUncompressedBytes > Long.MAX_VALUE - padding ? Long.MAX_VALUE : maxUncompressedBytes + padding;
    }

    private void downloadAndVerifyOnce(
        String downloadUrl,
        File targetFile,
        File cacheFile,
        String expectedHash,
        String expectedCiphertextHash,
        CryptoCipher.DecryptionSession decryptionSession,
        boolean isBrotli,
        String relativeName,
        Semaphore decodeSemaphore,
        long maxUncompressedBytes,
        BooleanSupplier shouldStop
    ) throws Exception {
        downloadAndVerifyOnce(
            downloadUrl,
            targetFile,
            cacheFile,
            expectedHash,
            expectedCiphertextHash,
            decryptionSession,
            isBrotli,
            relativeName,
            decodeSemaphore,
            maxUncompressedBytes,
            shouldStop,
            true,
            null,
            null
        );
    }

    private void downloadAndVerifyOnce(
        String downloadUrl,
        File targetFile,
        File cacheFile,
        String expectedHash,
        String expectedCiphertextHash,
        CryptoCipher.DecryptionSession decryptionSession,
        boolean isBrotli,
        String relativeName,
        Semaphore decodeSemaphore,
        long maxUncompressedBytes,
        BooleanSupplier shouldStop,
        boolean allowEngine,
        boolean[] engineBodyFailed,
        ManifestRetries retries
    ) throws Exception {
        debugManifestFile("downloadAndVerify ", downloadUrl);

        File finalTargetFile = targetFile;
        File cacheFolder = new File(getApplicationContext().getCacheDir(), "capgo_downloads");
        if (!cacheFolder.exists() && !cacheFolder.mkdirs()) {
            throw new IOException("Failed to create cache directory: " + cacheFolder.getAbsolutePath());
        }
        File partial = manifestPartialFileForOwner(cacheFolder, manifestPartialOwner(), expectedHash, relativeName);
        File workFile = null;
        MessageDigest plainDigest = null;
        File fresh = null;
        byte[] inlineBytes = null;
        boolean keepPartial = partial.isFile();
        // True while the bytes on disk come from more than one response; a bad result then earns a clean GET.
        boolean resumed = false;
        final long transferMaxBytes = maxManifestTransferBytes(isBrotli, decryptionSession.isEncrypted(), maxUncompressedBytes);
        final ManifestConcurrency concurrency = manifestConcurrency;
        int memoryHeld = 0;
        if (!ACTIVE_MANIFEST_PARTIALS.add(partial)) throw new ManifestTransferBusyException();
        try {
            long existing = partial.isFile() ? partial.length() : 0;
            if (transferMaxBytes > 0 && existing > transferMaxBytes) {
                keepPartial = false;
                throw new IOException("File exceeds maximum uncompressed size (" + transferMaxBytes + " bytes)");
            }
            Request.Builder builder = new Request.Builder()
                .url(downloadUrl)
                .tag(ManifestTransport.class, recoveredTransport)
                .tag(ManifestConcurrency.class, concurrency);
            if (allowEngine) {
                Http3.markDownload(builder);
            }
            if (isBrotli || decryptionSession.isEncrypted()) {
                Http3.markIdentityEncoding(builder);
            }
            if (existing > 0) {
                builder.header("Range", "bytes=" + existing + "-");
            }
            Call call = sharedClient.newCall(builder.build());
            try (
                ManifestRetries.ProbeTimeout watchdog = retries == null ? null : retries.watchProbe(call::cancel);
                Response response = executeTrackedCall(call, shouldStop)
            ) {
                final boolean servedByEngine = Http3.servedByEngine(response);
                int code = response.code();
                if (concurrency != null) concurrency.observeResponse(response);
                if (code == 416 && existing > 0) {
                    if (logger != null) logger.debug("Range not satisfiable, using existing partial " + partial.getName());
                    keepPartial = true;
                    resumed = true;
                } else if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    // Reported once after the last attempt by the task catch in handleManifestDownload.
                    if (code != 429 && isRetryableHttpStatus(code)) {
                        throw new DownloadRetryException("Unexpected response code: " + code);
                    }
                    throw new IOException("Unexpected response code: " + code);
                } else {
                    ResponseBody responseBody = response.body();
                    if (responseBody == null) {
                        throw new IOException("Response body is null");
                    }
                    int writeCode = code;
                    if (code == HttpURLConnection.HTTP_PARTIAL && existing > 0) {
                        long rangeStart = parseContentRangeStart(response.header("Content-Range"));
                        if (rangeStart == 0) {
                            writeCode = HttpURLConnection.HTTP_OK;
                        } else if (rangeStart == existing) {
                            resumed = true;
                        } else {
                            keepPartial = false;
                            throw new DownloadRetryException("invalid_content_range", null, true);
                        }
                    }
                    long contentLength = responseBody.contentLength();
                    String contentRangeHeader = response.header("Content-Range");
                    long writeOffset = shouldAppendHttpBody(writeCode, existing) ? existing : 0L;
                    long projectedTotal = shouldAppendHttpBody(writeCode, existing)
                        ? contentLength >= 0
                            ? existing + contentLength
                            : -1L
                        : contentLength;
                    if (transferMaxBytes > 0 && projectedTotal > transferMaxBytes) {
                        keepPartial = false;
                        throw new IOException("File exceeds maximum uncompressed size (" + transferMaxBytes + " bytes)");
                    }
                    // Never wait for memory with the response open: an unread HTTP/2 stream keeps buffering in OkHttp.
                    // A body the budget cannot cover streams straight to disk through a small buffer instead.
                    boolean canInline =
                        existing == 0 &&
                        !resumed &&
                        writeCode == HttpURLConnection.HTTP_OK &&
                        (contentLength < 0 || contentLength <= MANIFEST_INLINE_MAX_BYTES);
                    boolean leanBody = false;
                    if (concurrency != null) {
                        int cost = ManifestConcurrency.transferCost(contentLength, canInline);
                        if (concurrency.tryReserveMemory(cost)) {
                            memoryHeld = cost;
                        } else {
                            leanBody = true;
                        }
                    }
                    try {
                        InputStream body = responseBody.byteStream();
                        boolean freshTransfer = !shouldAppendHttpBody(writeCode, existing);
                        if (canInline && !leanBody) {
                            final File[] spilledFresh = new File[1];
                            final MessageDigest[] spilledDigest = new MessageDigest[1];
                            final byte[] inlineBuf;
                            try {
                                inlineBuf = readInlineOrSpill(
                                    body,
                                    contentLength,
                                    transferMaxBytes,
                                    shouldStop,
                                    (spilledBytes, spilledLen) -> {
                                        // Spill to disk when the response exceeds the inline cap.
                                        File spillDest;
                                        if (!isBrotli && !decryptionSession.isEncrypted()) {
                                            spilledFresh[0] = newPlainTransfer(partial);
                                            spillDest = spilledFresh[0];
                                        } else {
                                            spillDest = partial;
                                        }
                                        spilledDigest[0] = CryptoCipher.acquireSha256();
                                        return new SpillTarget(spillDest, spilledDigest[0]);
                                    }
                                );
                            } finally {
                                // Hand ownership to finishPlainTransfer even when the spill fails.
                                fresh = spilledFresh[0];
                            }
                            plainDigest = spilledDigest[0];
                            if (inlineBuf != null) {
                                inlineBytes = inlineBuf;
                                keepPartial = false;
                            } else {
                                keepPartial = true;
                            }
                        } else {
                            if (freshTransfer) {
                                if (!isBrotli && !decryptionSession.isEncrypted()) {
                                    // A previous attempt can still hold an open descriptor to partial.
                                    fresh = newPlainTransfer(partial);
                                }
                                plainDigest = CryptoCipher.acquireSha256();
                                body = new java.security.DigestInputStream(body, plainDigest);
                            }
                            writeHttpBody(
                                fresh == null ? partial : fresh,
                                body,
                                writeCode,
                                existing,
                                shouldStop,
                                null,
                                transferMaxBytes,
                                leanBody ? ManifestConcurrency.LEAN_BUFFER_BYTES : CryptoCipher.ioBufferBytes()
                            );
                            keepPartial = true;
                        }
                    } catch (Exception e) {
                        if (servedByEngine && !isDownloadStoppedError(e) && engineBodyFailed != null) {
                            engineBodyFailed[0] = true;
                        }
                        String msg = e.getMessage();
                        if (e instanceof DownloadRetryException || (msg != null && msg.contains("exceeds maximum uncompressed size"))) {
                            keepPartial = false;
                        } else if (e instanceof InlineTransferFailedException inlineFailure) {
                            // Preserve bytes buffered in memory on disk so the next retry can resume via Range.
                            if (inlineFailure.buffered != null && inlineFailure.length > 0 && !isNoSpaceError(e)) {
                                try (FileOutputStream fos = new FileOutputStream(partial, false)) {
                                    fos.write(inlineFailure.buffered, 0, inlineFailure.length);
                                    keepPartial = true;
                                } catch (IOException ignored) {
                                    keepPartial = false;
                                }
                            } else {
                                keepPartial = false;
                            }
                            throw inlineFailure.cause;
                        } else {
                            keepPartial = true;
                        }
                        throw e;
                    }
                    long actualTotalBytes = inlineBytes != null ? inlineBytes.length : (fresh == null ? partial : fresh).length();
                    int completeness = classifyManifestTransferCompleteness(
                        actualTotalBytes,
                        code,
                        contentRangeHeader,
                        writeOffset,
                        contentLength
                    );
                    if (completeness < 0) {
                        if (servedByEngine && engineBodyFailed != null) {
                            engineBodyFailed[0] = true;
                        }
                        if (inlineBytes != null) {
                            if (inlineBytes.length > 0) {
                                flushInlinePartial(partial, inlineBytes);
                                keepPartial = partial.isFile() && partial.length() > 0;
                            } else {
                                keepPartial = false;
                            }
                            inlineBytes = null;
                        } else {
                            keepPartial = true;
                        }
                        throw DownloadRetryException.incompleteBody(
                            isManifestBodyCut(actualTotalBytes, code, contentRangeHeader, writeOffset, contentLength)
                        );
                    } else if (completeness > 0) {
                        if (servedByEngine && engineBodyFailed != null) {
                            engineBodyFailed[0] = true;
                        }
                        inlineBytes = null;
                        keepPartial = false;
                        throw new DownloadRetryException("corrupt_content_range", null, true);
                    }
                }
            } catch (IOException error) {
                if (call.isCanceled() && retries != null && retries.remainingProbeMillis() == 0) {
                    throw new DownloadRetryException(ManifestRetries.NETWORK_OUTAGE_ERROR, error);
                }
                throw error;
            }

            if (retries != null && !retries.succeeded()) throw new DownloadRetryException(ManifestRetries.NETWORK_OUTAGE_ERROR);
            if (inlineBytes == null && memoryHeld > 0) {
                // The body is on disk: decoding reads it with its own bounded buffers.
                concurrency.releaseMemory(memoryHeld);
                memoryHeld = 0;
            }

            if (inlineBytes != null) {
                // Complete HTTP 200 body fits in memory (response already closed): skip partial/workFile round-trips.
                String wireSha256 = CryptoCipher.sha256Hex(inlineBytes, 0, inlineBytes.length);
                try {
                    keepPartial = handleInlineManifestBytes(
                        inlineBytes,
                        wireSha256,
                        partial,
                        finalTargetFile,
                        cacheFile,
                        expectedHash,
                        expectedCiphertextHash,
                        decryptionSession,
                        isBrotli,
                        targetFile.getName(),
                        decodeSemaphore,
                        maxUncompressedBytes,
                        shouldStop
                    );
                } catch (Exception e) {
                    keepPartial = DOWNLOAD_STOPPED_ERROR.equals(e.getMessage()) && partial.isFile();
                    throw e;
                }
                return;
            }

            if (shouldStopTransfer(shouldStop)) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }

            boolean needDecrypt = decryptionSession.isEncrypted();
            boolean permitAcquired = false;
            if (decodeSemaphore != null && (needDecrypt || isBrotli)) {
                try {
                    decodeSemaphore.acquire();
                    permitAcquired = true;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(DOWNLOAD_STOPPED_ERROR, e);
                }
            }
            try {
                if (shouldStopTransfer(shouldStop)) {
                    throw new IOException(DOWNLOAD_STOPPED_ERROR);
                }
                File source = fresh == null ? partial : fresh;
                String streamedWireSha256 = plainDigest != null ? CryptoCipher.digestToHex(plainDigest) : null;
                if (needDecrypt) {
                    if (!isBrotli && streamedWireSha256 != null) {
                        // Single-pass decrypt + plaintext SHA-256 directly to finalTargetFile (no workFile or ciphertext re-read).
                        MessageDigest decryptedDigest = CryptoCipher.acquireSha256();
                        try {
                            if (logger != null) logger.debug("Decrypting file " + targetFile.getName());
                            decryptionSession.decryptFile(
                                partial,
                                finalTargetFile,
                                expectedCiphertextHash,
                                true,
                                shouldStop,
                                decryptedDigest,
                                streamedWireSha256
                            );
                        } catch (Exception e) {
                            if (!DOWNLOAD_STOPPED_ERROR.equals(e.getMessage())) {
                                keepPartial = false;
                                if (isNoSpaceError(e)) {
                                    throw e;
                                }
                                if (resumed) throw new DownloadRetryException("resumed_partial_failed_decryption", e, true);
                                if (CryptoCipher.CIPHERTEXT_CHECKSUM_MISMATCH.equals(e.getMessage())) {
                                    sendStatsAsync(
                                        "download_manifest_checksum_fail",
                                        getInputData().getString(VERSION) + ":" + finalTargetFile.getName()
                                    );
                                }
                            }
                            throw e;
                        }
                        if (maxUncompressedBytes > 0 && finalTargetFile.length() > maxUncompressedBytes) {
                            deleteQuietly(finalTargetFile);
                            keepPartial = false;
                            throw new IOException("File exceeds maximum uncompressed size (" + maxUncompressedBytes + " bytes)");
                        }
                        String actualPlain = CryptoCipher.digestToHex(decryptedDigest);
                        if (!actualPlain.equalsIgnoreCase(expectedHash)) {
                            deleteQuietly(finalTargetFile);
                            if (resumed) {
                                keepPartial = false;
                                throw new DownloadRetryException(
                                    "resumed_partial_failed_verification",
                                    new IOException(
                                        "Checksum verification failed expected: " + expectedHash + " calculated: " + actualPlain
                                    ),
                                    true
                                );
                            }
                            sendStatsAsync(
                                "download_manifest_checksum_fail",
                                getInputData().getString(VERSION) + ":" + finalTargetFile.getName()
                            );
                            keepPartial = false;
                            throw new IOException("Checksum verification failed expected: " + expectedHash + " calculated: " + actualPlain);
                        }
                        CryptoCipher.logChecksumInfo("Calculated checksum", expectedHash);
                        CryptoCipher.logChecksumInfo("Expected checksum", expectedHash);
                        if (cacheFile != null) {
                            try {
                                linkOrCopyImmutableFile(finalTargetFile, cacheFile);
                            } catch (IOException error) {
                                if (logger != null) logger.debug("Delta cache write failed: " + error.getMessage());
                            }
                        }
                        keepPartial = false;
                        return;
                    }
                    workFile = new File(cacheFolder, "work_" + UUID.randomUUID() + "_" + targetFile.getName() + ".tmp");
                    try {
                        if (logger != null) logger.debug("Decrypting file " + targetFile.getName());
                        if (streamedWireSha256 != null) {
                            decryptionSession.decryptFile(
                                partial,
                                workFile,
                                expectedCiphertextHash,
                                true,
                                shouldStop,
                                null,
                                streamedWireSha256
                            );
                        } else {
                            decryptionSession.decryptManifestFile(partial, workFile, expectedCiphertextHash, shouldStop);
                        }
                        source = workFile;
                    } catch (Exception e) {
                        if (!DOWNLOAD_STOPPED_ERROR.equals(e.getMessage())) {
                            keepPartial = false;
                            if (isNoSpaceError(e)) {
                                throw e;
                            }
                            if (resumed) throw new DownloadRetryException("resumed_partial_failed_decryption", e, true);
                            if (CryptoCipher.CIPHERTEXT_CHECKSUM_MISMATCH.equals(e.getMessage())) {
                                sendStatsAsync(
                                    "download_manifest_checksum_fail",
                                    getInputData().getString(VERSION) + ":" + finalTargetFile.getName()
                                );
                            }
                        }
                        throw e;
                    }
                }

                // Resumes and failed renames copy through writeFileAtomic after the body budget is released.
                boolean boundInstall = !isBrotli && concurrency != null;
                if (boundInstall) concurrency.acquireLocalWork(shouldStop);
                try {
                    if (isBrotli) {
                        decompressBrotli(source, finalTargetFile, targetFile.getName(), expectedHash, maxUncompressedBytes, shouldStop);
                    } else if (streamedWireSha256 != null) {
                        installPlainManifestFileWithDigest(
                            source,
                            finalTargetFile,
                            expectedHash,
                            maxUncompressedBytes,
                            shouldStop,
                            streamedWireSha256
                        );
                    } else {
                        installPlainManifestFile(source, finalTargetFile, expectedHash, maxUncompressedBytes, shouldStop, null);
                    }
                } catch (IOException e) {
                    String msg = e.getMessage();
                    boolean checksumFailed = msg != null && msg.contains("Checksum verification failed");
                    boolean brotliFailed = isBrotli && msg != null && msg.toLowerCase(java.util.Locale.US).contains("brotli");
                    boolean sizeLimitExceeded = msg != null && msg.contains("exceeds maximum uncompressed size");
                    // Only bad bytes earn a clean GET; local storage errors stay permanent.
                    if (resumed && (checksumFailed || brotliFailed)) {
                        keepPartial = false;
                        throw new DownloadRetryException("resumed_partial_failed_verification", e, true);
                    }
                    if (checksumFailed) {
                        sendStatsAsync(
                            "download_manifest_checksum_fail",
                            getInputData().getString(VERSION) + ":" + finalTargetFile.getName()
                        );
                        keepPartial = false;
                    } else if (brotliFailed) {
                        sendStatsAsync(
                            "download_manifest_brotli_fail",
                            getInputData().getString(VERSION) + ":" + finalTargetFile.getName()
                        );
                        keepPartial = false;
                    } else if (sizeLimitExceeded || isNoSpaceError(e)) {
                        keepPartial = false;
                    }
                    throw e;
                } finally {
                    if (boundInstall) concurrency.releaseLocalWork();
                }
            } finally {
                if (permitAcquired) {
                    decodeSemaphore.release();
                }
            }

            CryptoCipher.logChecksumInfo("Calculated checksum", expectedHash);
            CryptoCipher.logChecksumInfo("Expected checksum", expectedHash);

            if (cacheFile != null) {
                try {
                    linkOrCopyImmutableFile(finalTargetFile, cacheFile);
                } catch (IOException error) {
                    if (logger != null) logger.debug("Delta cache write failed: " + error.getMessage());
                }
            }
            keepPartial = false;
        } catch (Exception e) {
            throw new IOException("Error in downloadAndVerify: " + e.getMessage(), e);
        } finally {
            try {
                finishPlainTransfer(fresh, partial, keepPartial);
                if (workFile != null && workFile.exists() && !workFile.delete()) {
                    if (logger != null) logger.debug("Failed to delete decrypt work file");
                }
                if (!keepPartial && partial.exists() && !partial.delete()) {
                    if (logger != null) logger.debug("Failed to delete manifest partial " + partial.getName());
                }
            } finally {
                ACTIVE_MANIFEST_PARTIALS.remove(partial);
                if (memoryHeld > 0) concurrency.releaseMemory(memoryHeld);
            }
        }
    }

    static String safePartialToken(String fileName) {
        return CryptoCipher.shortPathKey(fileName);
    }

    // Cancellation can also arrive after the body closes, while waiting for a decode permit.
    private void finishPlainTransfer(File fresh, File partial, boolean keepPartial) {
        if (fresh == null || !fresh.exists()) return;
        if (keepPartial) {
            // A failed rename leaves the private cache file available for startup recovery.
            if (!fresh.renameTo(partial) && logger != null) logger.debug("Deferring manifest partial recovery");
        } else if (!fresh.delete()) {
            fresh.deleteOnExit();
        }
    }

    static File newPlainTransfer(File partial) throws IOException {
        return File.createTempFile(partial.getName() + ".fresh-", ".tmp", partial.getParentFile());
    }

    // A killed worker cannot run its catch/finally. Recover its private transfers once before dispatching
    // this download's tasks. Resumed bytes always go through the isolated copy and checksum path.
    static void recoverPlainTransfers(File cacheFolder, String requestId) throws IOException {
        String prefix = "partial_" + CryptoCipher.shortPathKey(requestId) + "_";
        File[] transfers = cacheFolder.listFiles(
            (dir, name) -> name.startsWith(prefix) && name.contains(".tmp.fresh-") && name.endsWith(".tmp")
        );
        if (transfers == null) return;
        for (File transfer : transfers) {
            String name = transfer.getName();
            File partial = new File(cacheFolder, name.substring(0, name.indexOf(".fresh-")));
            if (!ACTIVE_MANIFEST_PARTIALS.add(partial)) continue;
            try {
                if (!transfer.renameTo(partial) && transfer.exists()) {
                    throw new IOException("Cannot recover interrupted manifest transfer");
                }
            } finally {
                ACTIVE_MANIFEST_PARTIALS.remove(partial);
            }
        }
    }

    // Only the private, freshly written file can be promoted. Resumed files need an isolated verified copy.
    static void installPlainManifestFile(
        File source,
        File target,
        String expectedHash,
        long maxBytes,
        BooleanSupplier shouldStop,
        MessageDigest digest
    ) throws IOException {
        if (maxBytes > 0 && source.length() > maxBytes) {
            throw new IOException("File exceeds maximum uncompressed size (" + maxBytes + " bytes)");
        }
        if (digest == null) {
            try (FileInputStream input = new FileInputStream(source)) {
                writeFileAtomic(target, input, expectedHash, maxBytes, shouldStop);
            }
            return;
        }
        String actual = CryptoCipher.digestToHex(digest);
        installPlainManifestFileWithDigest(source, target, expectedHash, maxBytes, shouldStop, actual);
    }

    static void installPlainManifestFileWithDigest(
        File source,
        File target,
        String expectedHash,
        long maxBytes,
        BooleanSupplier shouldStop,
        String actual
    ) throws IOException {
        if (maxBytes > 0 && source.length() > maxBytes) {
            throw new IOException("File exceeds maximum uncompressed size (" + maxBytes + " bytes)");
        }
        if (actual == null || !actual.equalsIgnoreCase(expectedHash)) {
            throw new IOException("Checksum verification failed expected: " + expectedHash + " calculated: " + actual);
        }
        if (shouldStopTransfer(shouldStop)) throw new IOException(DOWNLOAD_STOPPED_ERROR);
        if (!source.renameTo(target)) {
            try (FileInputStream input = new FileInputStream(source)) {
                writeFileAtomic(target, input, expectedHash, maxBytes, shouldStop);
            }
        }
    }

    static final class SpillTarget {

        final File file;
        final MessageDigest digest;

        SpillTarget(File file, MessageDigest digest) {
            this.file = file;
            this.digest = digest;
        }
    }

    @FunctionalInterface
    interface SpillOpener {
        SpillTarget open(byte[] buffered, int length) throws IOException;
    }

    static final class InlineTransferFailedException extends IOException {

        final byte[] buffered;
        final int length;
        final Exception cause;

        InlineTransferFailedException(byte[] buffered, int length, Exception cause) {
            super(cause.getMessage(), cause);
            this.buffered = buffered;
            this.length = length;
            this.cause = cause;
        }
    }

    static byte[] readInlineOrSpill(
        InputStream body,
        long contentLength,
        long maxBytes,
        BooleanSupplier shouldStop,
        SpillOpener spillOpener
    ) throws IOException {
        int initialCap = contentLength >= 0 ? (int) Math.min(contentLength, MANIFEST_INLINE_MAX_BYTES) : 4 * 1024;
        byte[] buf = new byte[initialCap];
        int len = 0;
        boolean spilled = false;
        try {
            while (true) {
                if (shouldStopTransfer(shouldStop)) {
                    throw new IOException(DOWNLOAD_STOPPED_ERROR);
                }
                if (len < buf.length) {
                    int n = body.read(buf, len, buf.length - len);
                    if (shouldStopTransfer(shouldStop)) {
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    if (n == -1) {
                        return len == buf.length ? buf : Arrays.copyOf(buf, len);
                    }
                    if (maxBytes > 0 && (long) len + n > maxBytes) {
                        throw new IOException("File exceeds maximum uncompressed size (" + maxBytes + " bytes)");
                    }
                    len += n;
                    continue;
                }
                int extra = body.read();
                if (shouldStopTransfer(shouldStop)) {
                    throw new IOException(DOWNLOAD_STOPPED_ERROR);
                }
                if (extra == -1) {
                    return buf;
                }
                if (maxBytes > 0 && (long) len + 1 > maxBytes) {
                    throw new IOException("File exceeds maximum uncompressed size (" + maxBytes + " bytes)");
                }
                if (len >= MANIFEST_INLINE_MAX_BYTES) {
                    SpillTarget target = spillOpener.open(buf, len);
                    spilled = true;
                    try (FileOutputStream fos = new FileOutputStream(target.file, false)) {
                        if (len > 0) {
                            fos.write(buf, 0, len);
                            target.digest.update(buf, 0, len);
                        }
                        byte extraByte = (byte) extra;
                        fos.write(extraByte);
                        target.digest.update(extraByte);
                        long written = (long) len + 1;
                        byte[] diskBuf = new byte[CryptoCipher.ioBufferBytes()];
                        while (true) {
                            if (shouldStopTransfer(shouldStop)) {
                                throw new IOException(DOWNLOAD_STOPPED_ERROR);
                            }
                            int m = body.read(diskBuf);
                            if (shouldStopTransfer(shouldStop)) {
                                throw new IOException(DOWNLOAD_STOPPED_ERROR);
                            }
                            if (m == -1) break;
                            written += m;
                            if (maxBytes > 0 && written > maxBytes) {
                                throw new IOException("File exceeds maximum uncompressed size (" + maxBytes + " bytes)");
                            }
                            fos.write(diskBuf, 0, m);
                            target.digest.update(diskBuf, 0, m);
                        }
                    }
                    return null;
                }
                int nextCap = Math.min(MANIFEST_INLINE_MAX_BYTES, Math.max(Math.max(buf.length * 2, 4 * 1024), len + 1));
                buf = Arrays.copyOf(buf, nextCap);
                buf[len++] = (byte) extra;
            }
        } catch (IOException e) {
            if (spilled) throw e;
            throw new InlineTransferFailedException(buf, len, e);
        } catch (RuntimeException e) {
            if (spilled) throw e;
            throw new InlineTransferFailedException(buf, len, e);
        }
    }

    boolean handleInlineManifestBytes(
        byte[] wireBytes,
        String wireSha256,
        File partial,
        File finalTargetFile,
        File cacheFile,
        String expectedHash,
        String expectedCiphertextHash,
        CryptoCipher.DecryptionSession decryptionSession,
        boolean isBrotli,
        String fileName,
        Semaphore decodeSemaphore,
        long maxUncompressedBytes,
        BooleanSupplier shouldStop
    ) throws Exception {
        if (shouldStopTransfer(shouldStop)) {
            flushInlinePartial(partial, wireBytes);
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        boolean needDecrypt = decryptionSession.isEncrypted();
        boolean permitAcquired = false;
        if (decodeSemaphore != null && (needDecrypt || isBrotli)) {
            try {
                decodeSemaphore.acquire();
                permitAcquired = true;
            } catch (InterruptedException e) {
                flushInlinePartial(partial, wireBytes);
                Thread.currentThread().interrupt();
                throw new IOException(DOWNLOAD_STOPPED_ERROR, e);
            }
        }
        try {
            if (shouldStopTransfer(shouldStop)) {
                flushInlinePartial(partial, wireBytes);
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            byte[] plainBytes = wireBytes;
            String plainSha256 = wireSha256;
            if (needDecrypt) {
                try {
                    if (logger != null) logger.debug("Decrypting file " + fileName);
                    MessageDigest plainDigest = CryptoCipher.acquireSha256();
                    plainBytes = decryptionSession.decryptBytes(
                        wireBytes,
                        wireBytes.length,
                        expectedCiphertextHash,
                        wireSha256,
                        true,
                        plainDigest
                    );
                    plainSha256 = CryptoCipher.digestToHex(plainDigest);
                } catch (Exception e) {
                    if (CryptoCipher.CIPHERTEXT_CHECKSUM_MISMATCH.equals(e.getMessage())) {
                        sendStatsAsync(
                            "download_manifest_checksum_fail",
                            getInputData().getString(VERSION) + ":" + finalTargetFile.getName()
                        );
                    }
                    throw e;
                }
            }
            try {
                if (isBrotli) {
                    decompressBrotliBytes(plainBytes, finalTargetFile, fileName, expectedHash, maxUncompressedBytes, shouldStop);
                } else {
                    if (maxUncompressedBytes > 0 && plainBytes.length > maxUncompressedBytes) {
                        throw new IOException("File exceeds maximum uncompressed size (" + maxUncompressedBytes + " bytes)");
                    }
                    if (!plainSha256.equalsIgnoreCase(expectedHash)) {
                        throw new IOException("Checksum verification failed expected: " + expectedHash + " calculated: " + plainSha256);
                    }
                    if (shouldStopTransfer(shouldStop)) {
                        flushInlinePartial(partial, wireBytes);
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    writeBytesAtomic(finalTargetFile, plainBytes, shouldStop);
                }
            } catch (IOException e) {
                String msg = e.getMessage();
                boolean checksumFailed = msg != null && msg.contains("Checksum verification failed");
                boolean brotliFailed = isBrotli && msg != null && msg.toLowerCase(java.util.Locale.US).contains("brotli");
                if (DOWNLOAD_STOPPED_ERROR.equals(msg)) {
                    flushInlinePartial(partial, wireBytes);
                } else if (checksumFailed) {
                    sendStatsAsync("download_manifest_checksum_fail", getInputData().getString(VERSION) + ":" + finalTargetFile.getName());
                } else if (brotliFailed) {
                    sendStatsAsync("download_manifest_brotli_fail", getInputData().getString(VERSION) + ":" + finalTargetFile.getName());
                }
                throw e;
            }
        } finally {
            if (permitAcquired) {
                decodeSemaphore.release();
            }
        }
        CryptoCipher.logChecksumInfo("Calculated checksum", expectedHash);
        CryptoCipher.logChecksumInfo("Expected checksum", expectedHash);
        if (cacheFile != null) {
            try {
                linkOrCopyImmutableFile(finalTargetFile, cacheFile);
            } catch (IOException error) {
                if (logger != null) logger.debug("Delta cache write failed: " + error.getMessage());
            }
        }
        return false;
    }

    private static void flushInlinePartial(File partial, byte[] wireBytes) {
        if (wireBytes == null || wireBytes.length == 0) return;
        try (FileOutputStream fos = new FileOutputStream(partial, false)) {
            fos.write(wireBytes);
        } catch (IOException ignored) {}
    }

    private static void writeBytesAtomic(File dest, byte[] data, BooleanSupplier shouldStop) throws IOException {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Failed to create parent directory: " + parent.getAbsolutePath());
        }
        File temp = File.createTempFile("capgo-mf-", ".tmp", parent);
        try {
            try (FileOutputStream fos = new FileOutputStream(temp)) {
                fos.write(data);
            }
            if (shouldStopTransfer(shouldStop)) {
                throw new IOException(DOWNLOAD_STOPPED_ERROR);
            }
            CryptoCipher.replaceFile(temp, dest);
            temp = null;
        } finally {
            if (temp != null && temp.exists()) deleteQuietly(temp);
        }
    }

    static void decompressBrotliBytes(
        byte[] input,
        File output,
        String fileName,
        String expectedChecksum,
        long maxBytes,
        BooleanSupplier shouldStop
    ) throws IOException {
        File parent = output.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        int length = input.length;
        if (length == 0 || (length == 3 && input[0] == 0x1B && input[1] == 0x00 && input[2] == 0x06)) {
            writeFileAtomic(output, new ByteArrayInputStream(new byte[0]), expectedChecksum, maxBytes, shouldStop);
            return;
        }
        if (length > 3 && input[length - 1] == 0x03) {
            boolean emptyWrapper = input[0] == 0x1B && input[1] == 0x00 && input[2] == 0x06;
            boolean qualityZeroWrapper = input[0] == 0x0b && input[1] == 0x02 && input[2] == (byte) 0x80;
            if (emptyWrapper || qualityZeroWrapper) {
                writeFileAtomic(output, new ByteArrayInputStream(input, 3, length - 4), expectedChecksum, maxBytes, shouldStop);
                return;
            }
        }
        try (BrotliInputStream brotliInputStream = new BrotliInputStream(new ByteArrayInputStream(input))) {
            writeFileAtomic(output, brotliInputStream, expectedChecksum, maxBytes, shouldStop);
        } catch (IOException e) {
            String msg = e.getMessage();
            if (
                (msg != null &&
                    (msg.contains("Checksum verification failed") ||
                        msg.contains("exceeds maximum uncompressed size") ||
                        "download_stopped".equals(msg))) ||
                isNoSpaceError(e)
            ) {
                throw e;
            }
            throw new IOException("Brotli process failed for " + fileName + ": " + msg, e);
        }
    }

    /**
     * Streams a fresh full HTTP body to {@code dest} in 256 KiB blocks while hashing SHA-256 on a side thread
     * (overlapping network reads, disk writes, and SHA-256 with two recycled buffers).
     */
    static String writeHttpBodyHashed(
        File dest,
        InputStream body,
        int statusCode,
        long existingBytes,
        BooleanSupplier shouldStop,
        LongConsumer onProgress,
        long maxBytes
    ) throws IOException {
        if (shouldStopTransfer(shouldStop)) {
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        final int blockSize = CryptoCipher.ioBufferBytes();
        final MessageDigest digest = CryptoCipher.acquireSha256();
        final byte[] wakeSentinel = new byte[0];
        final java.util.concurrent.ArrayBlockingQueue<Object> work = new java.util.concurrent.ArrayBlockingQueue<>(3);
        final java.util.concurrent.ArrayBlockingQueue<byte[]> free = new java.util.concurrent.ArrayBlockingQueue<>(3);
        free.add(new byte[blockSize]);
        free.add(new byte[blockSize]);
        final Object doneToken = new Object();
        final java.util.concurrent.atomic.AtomicReference<Throwable> hashError = new java.util.concurrent.atomic.AtomicReference<>();
        Thread hashThread = null;
        try {
            hashThread = new Thread(() -> {
                try {
                    while (true) {
                        Object item = work.take();
                        if (item == doneToken) break;
                        Object[] pair = (Object[]) item;
                        byte[] data = (byte[]) pair[0];
                        int len = (Integer) pair[1];
                        digest.update(data, 0, len);
                        free.put(data);
                    }
                } catch (Throwable error) {
                    hashError.compareAndSet(null, error);
                } finally {
                    if (hashError.get() != null) {
                        work.clear();
                        free.offer(wakeSentinel);
                    }
                }
            }, "capgo-zip-sha256");
            hashThread.setDaemon(true);
            hashThread.start();
        } catch (Throwable spawnFailed) {
            hashThread = null;
        }
        long written = 0;
        boolean finishedCleanly = false;
        try (FileOutputStream fos = new FileOutputStream(dest, false)) {
            byte[] current = hashThread != null ? free.poll() : new byte[blockSize];
            if (current == null) current = new byte[blockSize];
            int filled = 0;
            boolean flushPartialOnExit = true;
            try {
                while (true) {
                    if (shouldStopTransfer(shouldStop)) {
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    int n = body.read(current, filled, blockSize - filled);
                    if (shouldStopTransfer(shouldStop)) {
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    if (n == -1) {
                        if (filled > 0) {
                            int count = filled;
                            filled = 0;
                            fos.write(current, 0, count);
                            if (hashThread != null) {
                                work.put(new Object[] { current, count });
                            } else {
                                digest.update(current, 0, count);
                            }
                        }
                        flushPartialOnExit = false;
                        break;
                    }
                    if (maxBytes > 0 && written + n > maxBytes) {
                        flushPartialOnExit = false;
                        throw new IOException("File exceeds maximum uncompressed size (" + maxBytes + " bytes)");
                    }
                    filled += n;
                    written += n;
                    if (onProgress != null) {
                        onProgress.accept(written);
                    }
                    if (filled == blockSize) {
                        int count = filled;
                        filled = 0;
                        fos.write(current, 0, count);
                        if (hashThread != null) {
                            Throwable err = hashError.get();
                            if (err != null) {
                                hashThread = null;
                                digest.update(current, 0, count);
                            } else {
                                work.put(new Object[] { current, count });
                                byte[] next = free.take();
                                if (next == wakeSentinel || hashError.get() != null) {
                                    hashThread = null;
                                    current = new byte[blockSize];
                                } else {
                                    current = next;
                                }
                            }
                        } else {
                            digest.update(current, 0, count);
                        }
                    }
                }
            } finally {
                if (flushPartialOnExit && filled > 0) {
                    try {
                        fos.write(current, 0, filled);
                    } catch (IOException ignored) {}
                }
            }
            if (hashThread != null) {
                work.put(doneToken);
                while (hashThread.isAlive()) {
                    if (shouldStopTransfer(shouldStop)) {
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    hashThread.join(100L);
                }
                finishedCleanly = hashError.get() == null;
            } else {
                finishedCleanly = hashError.get() == null;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException(DOWNLOAD_STOPPED_ERROR, ie);
        } finally {
            if (hashThread != null && hashThread.isAlive()) {
                hashThread.interrupt();
                try {
                    hashThread.join(2000L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        return finishedCleanly ? CryptoCipher.digestToHex(digest) : null;
    }

    // WorkManager retains its UUID across retries. Bundle IDs can be shared across versions.
    private String partialOwner;

    // Only network transfers need a partial. Concurrent manifest downloads share this WorkRequest ID.
    private synchronized String manifestPartialOwner() {
        if (partialOwner == null) partialOwner = CryptoCipher.shortPathKey(getId().toString());
        return partialOwner;
    }

    static File manifestPartialFile(File cacheDir, String requestId, String hash, String fileName) {
        return manifestPartialFileForOwner(cacheDir, CryptoCipher.shortPathKey(requestId), hash, fileName);
    }

    private static File manifestPartialFileForOwner(File cacheDir, String owner, String hash, String fileName) {
        String token = safePartialToken(fileName);
        if (CapgoUpdater.isSafeCacheHash(hash) && hash.length() == 64) {
            return new File(cacheDir, "partial_" + owner + "_" + hash + "_" + token + ".tmp");
        }
        String digest = CryptoCipher.shortPathKey((hash == null ? "" : hash) + "\0" + (fileName == null ? "" : fileName));
        return new File(cacheDir, "partial_" + owner + "_" + digest + "_" + token + ".tmp");
    }

    static boolean shouldAppendHttpBody(int statusCode, long existingBytes) {
        return existingBytes > 0 && statusCode == HttpURLConnection.HTTP_PARTIAL;
    }

    static void writeHttpBody(File dest, InputStream body, int statusCode, long existingBytes) throws IOException {
        writeHttpBody(dest, body, statusCode, existingBytes, null, null);
    }

    static void writeHttpBody(
        File dest,
        InputStream body,
        int statusCode,
        long existingBytes,
        BooleanSupplier shouldStop,
        LongConsumer onProgress
    ) throws IOException {
        writeHttpBody(dest, body, statusCode, existingBytes, shouldStop, onProgress, -1L);
    }

    static void writeHttpBody(
        File dest,
        InputStream body,
        int statusCode,
        long existingBytes,
        BooleanSupplier shouldStop,
        LongConsumer onProgress,
        long maxBytes
    ) throws IOException {
        writeHttpBody(dest, body, statusCode, existingBytes, shouldStop, onProgress, maxBytes, CryptoCipher.ioBufferBytes());
    }

    static void writeHttpBody(
        File dest,
        InputStream body,
        int statusCode,
        long existingBytes,
        BooleanSupplier shouldStop,
        LongConsumer onProgress,
        long maxBytes,
        int bufferBytes
    ) throws IOException {
        if (shouldStopTransfer(shouldStop)) {
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        boolean append = shouldAppendHttpBody(statusCode, existingBytes);
        long written = append ? existingBytes : 0;
        if (maxBytes > 0 && written > maxBytes) {
            throw new IOException("File exceeds maximum uncompressed size (" + maxBytes + " bytes)");
        }
        byte[] buffer = new byte[bufferBytes];
        try (FileOutputStream fos = new FileOutputStream(dest, append)) {
            int n;
            while (true) {
                if (shouldStopTransfer(shouldStop)) {
                    throw new IOException(DOWNLOAD_STOPPED_ERROR);
                }
                n = body.read(buffer);
                if (shouldStopTransfer(shouldStop)) {
                    throw new IOException(DOWNLOAD_STOPPED_ERROR);
                }
                if (n == -1) {
                    break;
                }
                written += n;
                if (maxBytes > 0 && written > maxBytes) {
                    throw new IOException("File exceeds maximum uncompressed size (" + maxBytes + " bytes)");
                }
                fos.write(buffer, 0, n);
                if (onProgress != null) {
                    onProgress.accept(written);
                }
            }
        }
    }

    static boolean tryCopyBuiltinFile(final File builtinFile, final File dest, final String expectedHash) {
        return tryCopyBuiltinFile(builtinFile, dest, expectedHash, null);
    }

    static boolean tryCopyBuiltinFile(
        final File builtinFile,
        final File dest,
        final String expectedHash,
        final BooleanSupplier shouldStop
    ) {
        if (
            builtinFile == null ||
            dest == null ||
            expectedHash == null ||
            expectedHash.isEmpty() ||
            !builtinFile.isFile() ||
            shouldStopTransfer(shouldStop)
        ) {
            return false;
        }
        try {
            if (!expectedHash.equalsIgnoreCase(CryptoCipher.calcChecksumOrThrow(builtinFile, shouldStop))) {
                return false;
            }
            copyFileChannel(builtinFile, dest, shouldStop);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Persisted state only: a recovered worker has no live plugin. */
    private static File currentBundleRoot(final Context context, final File documentsDir) {
        try {
            final android.content.SharedPreferences prefs = context.getSharedPreferences(
                com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME,
                Context.MODE_PRIVATE
            );
            return resolveCurrentBundleRoot(documentsDir, prefs.getString(com.getcapacitor.plugin.WebView.CAP_SERVER_PATH, null));
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** Canonical directory of the installed bundle, or {@code null} for builtin, missing, or foreign paths. */
    static File resolveCurrentBundleRoot(final File documentsDir, final String serverPath) {
        if (documentsDir == null || serverPath == null || !new File(serverPath).isAbsolute()) {
            return null;
        }
        try {
            final File stored = new File(serverPath);
            final File root = CapgoUpdater.resolveBundleDirectory(documentsDir, stored.getName());
            return root.equals(stored.getCanonicalFile()) && root.isDirectory() ? root : null;
        } catch (IOException invalid) {
            return null;
        }
    }

    /**
     * Regular file at the manifest path inside the installed bundle, or {@code null}. Symlinks are never followed.
     * Files over the manifest size limit are rejected here, so the size API and the update agree on what is reusable.
     */
    static File resolveCurrentBundleFile(final File bundleRoot, final String fileName) {
        if (bundleRoot == null || fileName == null) {
            return null;
        }
        try {
            final String name = fileName.endsWith(".br") ? fileName.substring(0, fileName.length() - 3) : fileName;
            final File resolved = CapgoUpdater.resolveInsideCanonicalBase(bundleRoot, name);
            final boolean reusable =
                resolved.equals(new File(bundleRoot, name)) &&
                resolved.isFile() &&
                resolved.length() <= MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES;
            return reusable ? resolved : null;
        } catch (IOException invalid) {
            return null;
        }
    }

    private static final int CURRENT_BUNDLE_HASH_BUFFER_BYTES = 64 * 1024;
    static final String REUSE_TEMP_INSTANCE = UUID.randomUUID().toString().substring(0, 8);
    private static final AtomicLong REUSE_TEMP_SEQ = new AtomicLong();
    private static final ThreadLocal<java.lang.ref.SoftReference<byte[]>> CURRENT_BUNDLE_HASH_BUFFER = new ThreadLocal<>();
    static volatile Runnable currentBundleAfterHashHookForTesting;

    private static String nextReuseTempName(final String prefix) {
        return prefix + "-" + REUSE_TEMP_INSTANCE + "-" + Long.toHexString(REUSE_TEMP_SEQ.incrementAndGet()) + ".tmp";
    }

    private static final class FileIdentity {

        final long dev;
        final long ino;
        final long size;
        final long mtimeSec;
        final long mtimeNsec;

        FileIdentity(final long dev, final long ino, final long size, final long mtimeSec, final long mtimeNsec) {
            this.dev = dev;
            this.ino = ino;
            this.size = size;
            this.mtimeSec = mtimeSec;
            this.mtimeNsec = mtimeNsec;
        }

        boolean matches(final FileIdentity other) {
            return (
                other != null &&
                dev == other.dev &&
                ino == other.ino &&
                size == other.size &&
                mtimeSec == other.mtimeSec &&
                mtimeNsec == other.mtimeNsec
            );
        }
    }

    private static byte[] acquireCurrentBundleHashBuffer() {
        final java.lang.ref.SoftReference<byte[]> ref = CURRENT_BUNDLE_HASH_BUFFER.get();
        byte[] buffer = ref != null ? ref.get() : null;
        if (buffer == null) {
            buffer = new byte[CURRENT_BUNDLE_HASH_BUFFER_BYTES];
            CURRENT_BUNDLE_HASH_BUFFER.set(new java.lang.ref.SoftReference<>(buffer));
        }
        return buffer;
    }

    private static boolean digestMatchesHex(final byte[] digest, final String expectedHex) {
        if (digest == null || expectedHex == null || expectedHex.length() != digest.length * 2) {
            return false;
        }
        for (int i = 0; i < digest.length; i++) {
            final int hi = Character.digit(expectedHex.charAt(i * 2), 16);
            final int lo = Character.digit(expectedHex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0 || ((hi << 4) | lo) != (digest[i] & 0xff)) {
                return false;
            }
        }
        return true;
    }

    private static FileIdentity fileIdentityFromStat(final android.system.StructStat stat) {
        if (stat == null || !android.system.OsConstants.S_ISREG(stat.st_mode) || stat.st_size < 0) {
            return null;
        }
        final long mtimeNsec =
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1 && stat.st_mtim != null ? stat.st_mtim.tv_nsec : 0L;
        return new FileIdentity(stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime, mtimeNsec);
    }

    private static FileIdentity readUnixFileIdentity(final java.nio.file.Path path) {
        try {
            final Map<String, Object> attrs = java.nio.file.Files.readAttributes(
                path,
                "unix:dev,ino,size,lastModifiedTime,isRegularFile",
                java.nio.file.LinkOption.NOFOLLOW_LINKS
            );
            if (!Boolean.TRUE.equals(attrs.get("isRegularFile"))) {
                return null;
            }
            final Object devObj = attrs.get("dev");
            final Object inoObj = attrs.get("ino");
            final Object sizeObj = attrs.get("size");
            final Object mtimeObj = attrs.get("lastModifiedTime");
            if (!(devObj instanceof Number) || !(inoObj instanceof Number) || !(sizeObj instanceof Number)) {
                return null;
            }
            final long size = ((Number) sizeObj).longValue();
            if (size < 0) {
                return null;
            }
            long mtimeSec = 0L;
            long mtimeNsec = 0L;
            if (mtimeObj instanceof java.nio.file.attribute.FileTime) {
                final java.time.Instant instant = ((java.nio.file.attribute.FileTime) mtimeObj).toInstant();
                mtimeSec = instant.getEpochSecond();
                mtimeNsec = instant.getNano();
            }
            return new FileIdentity(((Number) devObj).longValue(), ((Number) inoObj).longValue(), size, mtimeSec, mtimeNsec);
        } catch (Throwable unavailable) {
            return null;
        }
    }

    private static FileIdentity readPathIdentity(final File file) {
        try {
            final android.system.StructStat stat = android.system.Os.lstat(file.getPath());
            if (stat != null && stat.st_ino != 0L) {
                return fileIdentityFromStat(stat);
            }
        } catch (android.system.ErrnoException missing) {
            return null;
        } catch (Throwable unavailable) {
            // Fall through to POSIX NIO attributes when Os.lstat is stubbed in JVM tests.
        }
        return readUnixFileIdentity(file.toPath());
    }

    private static FileIdentity readFdIdentity(final FileDescriptor fd, final File fallbackFile) {
        if (fd != null) {
            try {
                final android.system.StructStat stat = android.system.Os.fstat(fd);
                if (stat != null && stat.st_ino != 0L) {
                    return fileIdentityFromStat(stat);
                }
            } catch (android.system.ErrnoException invalid) {
                return null;
            } catch (Throwable unavailable) {
                // Fall through to POSIX NIO attributes when Os.fstat is stubbed in JVM tests.
            }
        }
        return readUnixFileIdentity(fallbackFile.toPath());
    }

    private static long hashOpenSource(
        final FileInputStream fis,
        final byte[] buffer,
        final String expectedHash,
        final BooleanSupplier shouldStop
    ) throws IOException {
        final MessageDigest digest = CryptoCipher.acquireSha256();
        long totalRead = 0L;
        int read;
        while ((read = fis.read(buffer)) != -1) {
            if (shouldStopTransfer(shouldStop)) {
                return -1L;
            }
            totalRead += read;
            if (totalRead > MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES) {
                return -1L;
            }
            digest.update(buffer, 0, read);
        }
        if (shouldStopTransfer(shouldStop)) {
            return -1L;
        }
        return digestMatchesHex(digest.digest(), expectedHash) ? totalRead : -1L;
    }

    private static boolean copyVerifiedFromOpenSource(
        final FileInputStream fis,
        final byte[] buffer,
        final File tempFile,
        final File dest,
        final String expectedHash,
        final BooleanSupplier shouldStop
    ) throws IOException {
        fis.getChannel().position(0L);
        final MessageDigest digest = CryptoCipher.acquireSha256();
        long copied = 0L;
        try (FileOutputStream out = new FileOutputStream(tempFile)) {
            int read;
            while ((read = fis.read(buffer)) != -1) {
                if (shouldStopTransfer(shouldStop)) {
                    return false;
                }
                copied += read;
                if (copied > MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES) {
                    return false;
                }
                digest.update(buffer, 0, read);
                out.write(buffer, 0, read);
            }
        }
        if (shouldStopTransfer(shouldStop) || !digestMatchesHex(digest.digest(), expectedHash)) {
            return false;
        }
        return replaceFile(tempFile, dest);
    }

    private static boolean tryDirectHardlink(final File source, final File dest) throws android.system.ErrnoException {
        android.system.Os.link(source.getPath(), dest.getPath());
        return dest.exists();
    }

    private static void repopulateDeltaCacheBestEffort(final File verifiedDest, final File cacheFile, final String expectedHash) {
        if (cacheFile == null) {
            return;
        }
        try {
            if (tryDirectHardlink(verifiedDest, cacheFile)) {
                return;
            }
        } catch (android.system.ErrnoException e) {
            if (e.errno == android.system.OsConstants.ENOENT) {
                final File cacheParent = cacheFile.getParentFile();
                if (cacheParent == null || (!cacheParent.isDirectory() && !cacheParent.mkdirs())) {
                    return;
                }
                try {
                    if (tryDirectHardlink(verifiedDest, cacheFile)) {
                        return;
                    }
                } catch (Throwable ignored) {
                    // Fall through to EEXIST / best-effort handling below.
                }
            }
            if (CapgoUpdater.isReusableCacheFile(cacheFile, expectedHash)) {
                return;
            }
        } catch (Throwable ignored) {
            return;
        }
        if (CapgoUpdater.isReusableCacheFile(cacheFile, expectedHash)) {
            return;
        }
        final File cacheParent = cacheFile.getParentFile();
        if (cacheParent == null || (!cacheParent.isDirectory() && !cacheParent.mkdirs())) {
            return;
        }
        final File cacheTemp = new File(cacheParent, nextReuseTempName("capgo-cache"));
        try {
            if (tryDirectHardlink(verifiedDest, cacheTemp)) {
                replaceFile(cacheTemp, cacheFile);
            }
        } catch (Throwable ignored) {
            // Best-effort cache repopulation: never fail bundle installation.
        } finally {
            deleteQuietly(cacheTemp);
        }
    }

    private static FileIdentity readKernelLstatIdentity(final File file) {
        try {
            final android.system.StructStat stat = android.system.Os.lstat(file.getPath());
            if (stat != null && stat.st_ino != 0L) {
                return fileIdentityFromStat(stat);
            }
        } catch (Throwable unavailable) {
            // Stubbed in JVM tests; rely on resolveCurrentBundleFile + fd identity below.
        }
        return null;
    }

    /**
     * Reuses a file of the installed bundle when the delta cache lost it. Hashes the open read-only source first so
     * modified files return immediately without creating temp files or writing to flash. On checksum match, hardlinks
     * with inode verification (falling back to a verified copy from the open descriptor) and best-effort repopulates
     * the delta cache.
     */
    static boolean tryCopyCurrentBundleFile(
        final File bundleRoot,
        final String fileName,
        final File dest,
        final String expectedHash,
        final BooleanSupplier shouldStop
    ) {
        return tryCopyCurrentBundleFile(bundleRoot, fileName, dest, null, expectedHash, shouldStop);
    }

    static boolean tryCopyCurrentBundleFile(
        final File bundleRoot,
        final String fileName,
        final File dest,
        final File cacheFile,
        final String expectedHash,
        final BooleanSupplier shouldStop
    ) {
        if (!CryptoCipher.isSha256Hex(expectedHash) || dest == null || shouldStopTransfer(shouldStop)) {
            return false;
        }
        final File source = resolveCurrentBundleFile(bundleRoot, fileName);
        if (source == null) {
            return false;
        }
        final FileIdentity preOpenIdentity = readKernelLstatIdentity(source);
        if (preOpenIdentity != null && preOpenIdentity.size > MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES) {
            return false;
        }
        if (preOpenIdentity == null && source.length() > MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES) {
            return false;
        }

        try (FileInputStream fis = new FileInputStream(source)) {
            final byte[] buffer = acquireCurrentBundleHashBuffer();
            final long totalRead = hashOpenSource(fis, buffer, expectedHash, shouldStop);
            if (totalRead < 0L) {
                return false;
            }

            final FileIdentity fdIdentity = readFdIdentity(fis.getFD(), source);
            if (fdIdentity != null) {
                if (fdIdentity.size != totalRead || fdIdentity.size > MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES) {
                    return false;
                }
                if (preOpenIdentity != null && !fdIdentity.matches(preOpenIdentity)) {
                    return false;
                }
            }

            final Runnable afterHashHook = currentBundleAfterHashHookForTesting;
            if (afterHashHook != null) {
                afterHashHook.run();
            }

            final File parent = dest.getParentFile();
            if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) {
                return false;
            }
            final File temp = new File(parent, nextReuseTempName("capgo-reuse"));
            boolean installed = false;
            try {
                boolean linked = false;
                try {
                    android.system.Os.link(source.getPath(), temp.getPath());
                    linked = temp.exists();
                } catch (Throwable unsupported) {
                    linked = false;
                }

                if (linked) {
                    final FileIdentity tempIdentity = readPathIdentity(temp);
                    if (fdIdentity != null && tempIdentity != null) {
                        if (!tempIdentity.matches(fdIdentity)) {
                            return false;
                        }
                        if (shouldStopTransfer(shouldStop)) {
                            return false;
                        }
                        installed = replaceFile(temp, dest);
                    } else {
                        deleteQuietly(temp);
                        installed = copyVerifiedFromOpenSource(fis, buffer, temp, dest, expectedHash, shouldStop);
                    }
                } else {
                    installed = copyVerifiedFromOpenSource(fis, buffer, temp, dest, expectedHash, shouldStop);
                }
            } finally {
                deleteQuietly(temp);
            }

            if (installed) {
                repopulateDeltaCacheBestEffort(dest, cacheFile, expectedHash);
            }
            return installed;
        } catch (IOException e) {
            return false;
        }
    }

    static void decompressBrotli(File input, File output, String fileName) throws IOException {
        decompressBrotli(input, output, fileName, null, MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES);
    }

    static void decompressBrotli(File input, File output, String fileName, String expectedChecksum) throws IOException {
        decompressBrotli(input, output, fileName, expectedChecksum, MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES);
    }

    static void decompressBrotli(File input, File output, String fileName, String expectedChecksum, long maxBytes) throws IOException {
        decompressBrotli(input, output, fileName, expectedChecksum, maxBytes, null);
    }

    static void decompressBrotli(
        File input,
        File output,
        String fileName,
        String expectedChecksum,
        long maxBytes,
        BooleanSupplier shouldStop
    ) throws IOException {
        File parent = output.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        long length = input.length();
        if (length == 0) {
            writeFileAtomic(output, new ByteArrayInputStream(new byte[0]), expectedChecksum, maxBytes, shouldStop);
            return;
        }

        byte[] head = new byte[(int) Math.min(3, length)];
        byte last = 0;
        try (RandomAccessFile raf = new RandomAccessFile(input, "r")) {
            raf.readFully(head);
            if (length >= 1) {
                raf.seek(length - 1);
                last = raf.readByte();
            }
        }

        if (length == 3 && head[0] == 0x1B && head[1] == 0x00 && head[2] == 0x06) {
            writeFileAtomic(output, new ByteArrayInputStream(new byte[0]), expectedChecksum, maxBytes, shouldStop);
            return;
        }

        if (length > 3 && last == 0x03) {
            boolean emptyWrapper = head[0] == 0x1B && head[1] == 0x00 && head[2] == 0x06;
            boolean qualityZeroWrapper = head[0] == 0x0b && head[1] == 0x02 && head[2] == (byte) 0x80;
            if (emptyWrapper || qualityZeroWrapper) {
                try (FileInputStream fis = new FileInputStream(input)) {
                    long skipped = 0;
                    while (skipped < 3) {
                        long n = fis.skip(3 - skipped);
                        if (n <= 0) {
                            break;
                        }
                        skipped += n;
                    }
                    writeFileAtomic(output, new BoundedInputStream(fis, length - 4), expectedChecksum, maxBytes, shouldStop);
                }
                return;
            }
        }

        try (FileInputStream fis = new FileInputStream(input); BrotliInputStream brotliInputStream = new BrotliInputStream(fis)) {
            writeFileAtomic(output, brotliInputStream, expectedChecksum, maxBytes, shouldStop);
        } catch (IOException e) {
            String msg = e.getMessage();
            // Do not misclassify checksum, stop/cancellation, disk-full, or size-cap failures as Brotli decode errors.
            if (
                (msg != null &&
                    (msg.contains("Checksum verification failed") ||
                        msg.contains("exceeds maximum uncompressed size") ||
                        "download_stopped".equals(msg))) ||
                isNoSpaceError(e)
            ) {
                throw e;
            }
            final Logger log = logger;
            if (log != null) {
                log.error("Error: Brotli process failed for " + fileName + ". Status: " + msg);
                StringBuilder hexDump = new StringBuilder();
                try (FileInputStream peek = new FileInputStream(input)) {
                    byte[] prefix = new byte[(int) Math.min(32, length)];
                    int n = peek.read(prefix);
                    for (int i = 0; i < n; i++) {
                        hexDump.append(String.format("%02x ", prefix[i]));
                    }
                } catch (Exception ignored) {
                    hexDump.append("<unreadable>");
                }
                log.error("Error: Raw data (" + fileName + "): " + hexDump);
            }
            throw new IOException("Brotli process failed for " + fileName + ": " + msg, e);
        }
    }

    private static final class BoundedInputStream extends FilterInputStream {

        private long remaining;

        BoundedInputStream(InputStream in, long remaining) {
            super(in);
            this.remaining = remaining;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int value = super.read();
            if (value >= 0) {
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int capped = (int) Math.min(len, remaining);
            int n = super.read(b, off, capped);
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }
    }

    /**
     * Atomically write a stream starting with an 8 KiB buffer. Grow to 256 KiB after a full read
     * brings the total written to at least 16 KiB.
     * When expectedChecksum is set, SHA-256 is hashed during the write.
     */
    static void writeFileAtomic(File targetFile, InputStream inputStream, String expectedChecksum) throws IOException {
        writeFileAtomic(targetFile, inputStream, expectedChecksum, MAX_MANIFEST_FILE_UNCOMPRESSED_BYTES);
    }

    static void writeFileAtomic(File targetFile, InputStream inputStream, String expectedChecksum, long maxBytes) throws IOException {
        writeFileAtomic(targetFile, inputStream, expectedChecksum, maxBytes, null);
    }

    static void writeFileAtomic(
        File targetFile,
        InputStream inputStream,
        String expectedChecksum,
        long maxBytes,
        BooleanSupplier shouldStop
    ) throws IOException {
        if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
            throw new IOException(DOWNLOAD_STOPPED_ERROR);
        }
        File tempFile = File.createTempFile("capgo-", ".tmp", targetFile.getParentFile());

        try {
            // Wait for a second full read so an exact 8 KiB file stays small through EOF.
            final int initialBufferSize = 8 * 1024;
            byte[] buffer = new byte[initialBufferSize];
            MessageDigest digest = null;
            if (expectedChecksum != null && !expectedChecksum.isEmpty()) {
                try {
                    digest = MessageDigest.getInstance("SHA-256");
                } catch (java.security.NoSuchAlgorithmException e) {
                    throw new IOException("SHA-256 algorithm not available", e);
                }
            }
            long totalWritten = 0;
            try (FileOutputStream fos = new FileOutputStream(tempFile)) {
                int n;
                while ((n = inputStream.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                        throw new IOException(DOWNLOAD_STOPPED_ERROR);
                    }
                    totalWritten += n;
                    if (maxBytes > 0 && totalWritten > maxBytes) {
                        throw new IOException("File exceeds maximum uncompressed size (" + maxBytes + " bytes)");
                    }
                    if (digest != null) {
                        digest.update(buffer, 0, n);
                    }
                    fos.write(buffer, 0, n);
                    if (buffer.length == initialBufferSize && n == initialBufferSize && totalWritten >= 2L * initialBufferSize) {
                        buffer = new byte[CryptoCipher.ioBufferBytes()];
                    }
                }
            }
            if (Thread.currentThread().isInterrupted() || (shouldStop != null && shouldStop.getAsBoolean())) {
                throw new IOException("download_stopped");
            }

            if (digest != null) {
                String actualChecksum = CryptoCipher.digestToHex(digest);
                if (!expectedChecksum.equalsIgnoreCase(actualChecksum)) {
                    throw new IOException("Checksum verification failed expected: " + expectedChecksum + " calculated: " + actualChecksum);
                }
            }

            // Atomic rename (on same filesystem). renameTo works on API 24; Files.move does not.
            CryptoCipher.replaceFile(tempFile, targetFile);
        } catch (IOException e) {
            if (tempFile.exists()) {
                tempFile.delete();
            }
            throw e;
        } catch (Exception e) {
            if (tempFile.exists()) {
                tempFile.delete();
            }
            throw new IOException("Failed to write file atomically: " + e.getMessage(), e);
        }
    }

    /**
     * Clean up old temporary files (both .tmp and update_*.dat files).
     * Keyed resumable ZIP partials have their own two-day expiry and count cap.
     */
    private void cleanupOldTempFiles(File directory) {
        if (directory == null || !directory.exists()) return;

        File[] tempFiles = directory.listFiles(
            (dir, name) -> !isZipPartialFileName(name) && (name.endsWith(".tmp") || (name.startsWith("update_") && name.endsWith(".dat")))
        );
        if (tempFiles != null) {
            long oneHourAgo = System.currentTimeMillis() - 3600000;
            for (File tempFile : tempFiles) {
                if (tempFile.lastModified() < oneHourAgo) {
                    tempFile.delete();
                }
            }
        }
        pruneZipPartials(directory, MAX_ZIP_PARTIALS);
    }

    // A temporary file older than this process belongs to a killed run: no live copy can still use it.
    private static final long PROCESS_LOADED_AT = System.currentTimeMillis();

    private void cleanupOrphanedAssetTemps(final File directory) {
        if (directory == null || !directory.isDirectory()) {
            return;
        }
        final File[] children = directory.listFiles();
        if (children == null) {
            return;
        }
        final long orphanedBefore = Math.max(PROCESS_LOADED_AT, System.currentTimeMillis() - 3600000);
        for (final File child : children) {
            if (child.isDirectory()) {
                cleanupOrphanedAssetTemps(child);
                continue;
            }
            final String name = child.getName();
            final boolean orphanedAssetTemp = name.startsWith("capgo_asset_") && name.endsWith(".tmp");
            // Hardlinked reuse temps inherit the source file's old mtime, so use the per-process instance token
            // rather than lastModified to distinguish dead-process orphans from live in-flight reuse temps.
            final boolean orphanedReuseTemp =
                name.startsWith("capgo-reuse-") && name.endsWith(".tmp") && !name.startsWith("capgo-reuse-" + REUSE_TEMP_INSTANCE + "-");
            final boolean orphanedBackup = name.startsWith(".capgo_bak_");
            if (orphanedReuseTemp || ((orphanedAssetTemp || orphanedBackup) && child.lastModified() < orphanedBefore)) {
                child.delete();
            }
        }
    }
}
