/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package ee.forgr.capacitor_updater;

import android.content.Context;
import android.os.Build;
import android.os.ext.SdkExtensions;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.Call;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;

/**
 * HTTP/3 for bundle and manifest downloads.
 *
 * <p>Where the device has the platform {@code android.net.http.HttpEngine} (Android 14+, or Android 12 and 13
 * with the S extension at level 7), https downloads tagged with {@link #markDownload} run on one shared engine.
 * The engine speaks HTTP/3 when the server advertises it through Alt-Svc and falls back to HTTP/2 on its own when
 * QUIC is blocked. Its storage path and {@code HTTP_CACHE_DISK_NO_HTTP} cache keep the Alt-Svc entries across
 * launches without caching any response, so the next process goes straight to HTTP/3 (finding from
 * https://github.com/Cap-go/capacitor-updater/issues/1027, credit autopylotben).
 *
 * <p>Everything else stays on OkHttp: API calls, requests with a body, plain http, devices without HttpEngine,
 * an engine that failed to start, and apps that set {@code http3: false}.
 */
final class Http3 {

    /** Request tag for downloads allowed to run on HttpEngine. */
    static final class Download {

        static final Download TAG = new Download();

        private Download() {}
    }

    /** Request tag on responses HttpEngine served, so a caller can tell an engine body from an OkHttp one. */
    static final class ServedByEngine {

        static final ServedByEngine TAG = new ServedByEngine();

        private ServedByEngine() {}
    }

    /** Request tag marking requests that require {@code Accept-Encoding: identity} (routed to OkHttp). */
    static final class IdentityEncoding {

        static final IdentityEncoding TAG = new IdentityEncoding();

        private IdentityEncoding() {}
    }

    static boolean servedByEngine(@Nullable Response response) {
        return response != null && response.request().tag(ServedByEngine.class) != null;
    }

    /** Runs one tagged download outside OkHttp's network stack. */
    interface Transport {
        @NonNull
        Response execute(@NonNull Request request, int connectTimeoutMs, int readTimeoutMs, @Nullable Call call) throws IOException;
    }

    interface TransportFactory {
        @NonNull
        Transport create(@NonNull Context context, @Nullable Logger logger);
    }

    /**
     * The engine made no progress at all (no callback for any request) for {@link #STALL_MS} while a download
     * waited on it. Seen on an Android 16 emulator (HttpEngine 133): right after a large receive burst the QUIC session
     * stops answering, and the engine only gives up on it after its own 6 to 40 s timeout.
     */
    static final class EngineStalledException extends SocketTimeoutException {

        EngineStalledException(String message) {
            super(message);
        }
    }

    /**
     * No response headers within the full header-wait budget, without an engine stall (a cold host still setting up
     * its connection). Nothing reached the caller, so the download retries once on OkHttp, but HTTP/3 stays on for
     * other downloads: a slow handshake to one host is not an engine failure.
     */
    static final class EngineHeaderTimeoutException extends SocketTimeoutException {

        EngineHeaderTimeoutException(String message) {
            super(message);
        }
    }

    /**
     * How long the whole engine may stay silent, while downloads wait on it, before they move to OkHttp. A live
     * connection with requests in flight answers in a few round trips, far below this.
     */
    static final long STALL_MS = 500;
    /** After a stall, new downloads skip the engine for this long instead of each paying the stall again. */
    static final long STALL_COOLDOWN_MS = 60_000;
    private static final String ACCEPT_ENCODING_HEADER = "Accept-Encoding";
    private static final String IDENTITY_ENCODING = "identity";

    private static volatile Transport transport;
    private static volatile boolean enabled = true;
    // System.nanoTime() until which downloads skip the engine after a stall; only read while stalledOnce is true.
    private static volatile long suspendedUntilNanos;
    private static volatile boolean stalledOnce;
    // Same cooldown, but set only by a confirmed engine stall (no progress while requests waited on it). Only this
    // arms early cancellation of bodies already streaming; an ordinary body read timeout just reroutes new requests.
    private static volatile long stallConfirmedUntilNanos;
    private static volatile boolean stallConfirmedOnce;
    // Serializes cooldown writes so a delayed writer never replaces a later deadline with an earlier one.
    private static final Object COOLDOWN_LOCK = new Object();
    // True once the plugin or the headless worker applied the http3 config in this process.
    private static volatile boolean configured;
    // Guards the configured check plus the enabled write, kept apart from init() so it never waits on engine setup.
    private static final Object OPTION_LOCK = new Object();
    private static boolean initialized;

    private Http3() {}

    /** The http3 config value, applied by plugin load and the headless worker. Wins over saved job values. */
    static void setEnabled(boolean value) {
        synchronized (OPTION_LOCK) {
            enabled = value;
            configured = true;
        }
    }

    /**
     * The http3 value saved with a WorkManager job. Only used when this process has not loaded the config yet
     * (a job resumed in a fresh process), so a stale job never overrides the current config.
     */
    static void restoreSavedOption(boolean value) {
        synchronized (OPTION_LOCK) {
            if (!configured) {
                enabled = value;
            }
        }
    }

    static boolean isEnabled() {
        return enabled;
    }

    /** HttpEngine is public API from 34, and ships to 31-33 through the S extension at level 7. */
    static boolean isHttpEngineAvailable(int sdkInt, int sExtensionVersion) {
        return sdkInt >= 34 || (sdkInt >= 31 && sExtensionVersion >= 7);
    }

    private static int sExtensionVersion() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return 0;
        }
        return SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S);
    }

    /** Builds the shared engine once per process. Safe to call before every download. */
    static void init(@NonNull Context context, @Nullable Logger logger) {
        init(context, logger, enabled);
    }

    static void init(Context context, Logger logger, boolean allowed) {
        if (transport != null || !allowed) {
            return;
        }
        int sdkInt = Build.VERSION.SDK_INT;
        int extension;
        try {
            extension = sExtensionVersion();
        } catch (RuntimeException e) {
            extension = 0;
        }
        initializeEngine(context, logger, sdkInt, extension, HttpEngineTransport::create);
    }

    static synchronized void init(
        @NonNull Context context,
        @Nullable Logger logger,
        int sdkInt,
        int sExtensionVersion,
        @NonNull TransportFactory factory
    ) {
        if (enabled) initializeEngine(context, logger, sdkInt, sExtensionVersion, factory);
    }

    private static synchronized void initializeEngine(
        Context context,
        Logger logger,
        int sdkInt,
        int sExtensionVersion,
        TransportFactory factory
    ) {
        if (initialized) {
            return;
        }
        initialized = true;
        if (!isHttpEngineAvailable(sdkInt, sExtensionVersion)) {
            debug(logger, "HttpEngine not available (API " + sdkInt + "), downloads stay on OkHttp");
            return;
        }
        try {
            transport = factory.create(context.getApplicationContext() != null ? context.getApplicationContext() : context, logger);
            debug(logger, "HttpEngine ready, HTTP/3 enabled for bundle downloads");
        } catch (RuntimeException | LinkageError e) {
            // LinkageError: a device that reports the extension but cannot load the engine classes.
            transport = null;
            if (logger != null) {
                logger.warn("HttpEngine failed to start, downloads stay on OkHttp: " + e.getMessage());
            }
        }
    }

    @Nullable
    static Transport transport() {
        return transport;
    }

    /** Called when the engine stalled: downloads use OkHttp for {@link #STALL_COOLDOWN_MS}. */
    static void suspendAfterStall(long nowNanos) {
        long until = nowNanos + TimeUnit.MILLISECONDS.toNanos(STALL_COOLDOWN_MS);
        synchronized (COOLDOWN_LOCK) {
            extendSuspension(until);
            if (!stallConfirmedOnce || until - stallConfirmedUntilNanos > 0) {
                stallConfirmedUntilNanos = until;
            }
            stallConfirmedOnce = true;
        }
    }

    /**
     * Called when a body read timed out: new downloads use OkHttp for {@link #STALL_COOLDOWN_MS}, but bodies already
     * streaming on the engine keep their normal read timeout, because one slow response does not prove the engine stalled.
     */
    static void suspendAfterBodyTimeout(long nowNanos) {
        long until = nowNanos + TimeUnit.MILLISECONDS.toNanos(STALL_COOLDOWN_MS);
        synchronized (COOLDOWN_LOCK) {
            extendSuspension(until);
        }
    }

    /** Keeps the later reroute deadline; callers hold {@link #COOLDOWN_LOCK}. */
    private static void extendSuspension(long untilNanos) {
        if (!stalledOnce || untilNanos - suspendedUntilNanos > 0) {
            suspendedUntilNanos = untilNanos;
        }
        stalledOnce = true;
    }

    /** Whether new downloads skip the engine (after a confirmed stall or a body read timeout). */
    static boolean isSuspended(long nowNanos) {
        return stalledOnce && nowNanos - suspendedUntilNanos < 0;
    }

    /** Whether a confirmed engine stall is recent enough to cancel silent bodies early. */
    static boolean isStallConfirmed(long nowNanos) {
        return stallConfirmedOnce && nowNanos - stallConfirmedUntilNanos < 0;
    }

    /** Test hook: forget the engine so the next init() starts over. */
    static synchronized void resetForTest() {
        transport = null;
        initialized = false;
        stalledOnce = false;
        stallConfirmedOnce = false;
        synchronized (OPTION_LOCK) {
            enabled = true;
            configured = false;
        }
    }

    @NonNull
    static Request.Builder markDownload(@NonNull Request.Builder builder) {
        return builder.tag(Download.class, Download.TAG);
    }

    @NonNull
    static Request.Builder markIdentityEncoding(@NonNull Request.Builder builder) {
        return builder.tag(IdentityEncoding.class, IdentityEncoding.TAG).header(ACCEPT_ENCODING_HEADER, IDENTITY_ENCODING);
    }

    /**
     * Cronet-backed {@code HttpEngine} silently ignores {@code Accept-Encoding} headers added via
     * {@code UrlRequest.Builder.addHeader} and transparently decodes {@code gzip}/{@code br} responses.
     * Identity-sensitive requests (explicit {@code Accept-Encoding: identity}, pre-compressed {@code .br}
     * assets, and encrypted binary streams) must therefore run on OkHttp, which honors explicit
     * {@code Accept-Encoding: identity}.
     */
    static boolean requiresIdentityEncoding(@NonNull Request request) {
        if (request.tag(IdentityEncoding.class) != null) {
            return true;
        }
        String acceptEncoding = request.header(ACCEPT_ENCODING_HEADER);
        if (acceptEncoding != null) {
            for (String token : acceptEncoding.split(",")) {
                String coding = token.split(";", 2)[0].trim();
                if (IDENTITY_ENCODING.equalsIgnoreCase(coding)) {
                    return true;
                }
            }
            return false;
        }
        String path = request.url().encodedPath().toLowerCase(Locale.ROOT);
        return path.endsWith(".br") || path.endsWith(".enc");
    }

    static boolean shouldUseEngine(@NonNull Request request) {
        DownloadService.ManifestTransport policy = request.tag(DownloadService.ManifestTransport.class);
        return (
            (policy == null ? enabled : policy.http3) &&
            request.tag(Download.class) != null &&
            "GET".equals(request.method()) &&
            request.body() == null &&
            // HTTP/3 only exists over TLS, so plain http (local dev servers) keeps the OkHttp path.
            request.isHttps() &&
            !requiresIdentityEncoding(request) &&
            !isSuspended(System.nanoTime())
        );
    }

    /**
     * Last application interceptor on the shared client, so User-Agent and the httpsOnly gate already ran.
     * The engine follows redirects itself, and checks every hop with {@link #redirectError}.
     */
    static final class EngineInterceptor implements Interceptor {

        @NonNull
        @Override
        public Response intercept(@NonNull Chain chain) throws IOException {
            Request request = chain.request();
            Transport current = transport;
            if (current == null || !shouldUseEngine(request)) {
                if (requiresIdentityEncoding(request) && request.header(ACCEPT_ENCODING_HEADER) == null) {
                    request = request.newBuilder().header(ACCEPT_ENCODING_HEADER, IDENTITY_ENCODING).build();
                }
                Response response = chain.proceed(request);
                if (request.tag(Download.class) != null) {
                    logProtocol("OkHttp", response.protocol().toString(), request.url(), response.code());
                }
                return response;
            }
            try {
                return current.execute(request, chain.connectTimeoutMillis(), chain.readTimeoutMillis(), chain.call());
            } catch (EngineStalledException stall) {
                // No response headers yet, so nothing reached the caller: retry this download on OkHttp right away.
                suspendAfterStall(System.nanoTime());
                Logger logger = DownloadService.logger();
                if (logger != null) {
                    logger.warn("HttpEngine stalled, download moved to OkHttp: " + stall.getMessage());
                }
                Response response = chain.proceed(request);
                logProtocol("OkHttp", response.protocol().toString(), request.url(), response.code());
                return response;
            } catch (SocketTimeoutException timeout) {
                // Same recovery for a cold host that never answered, without suspending HTTP/3 for other downloads.
                Logger logger = DownloadService.logger();
                if (logger != null) {
                    logger.warn("HttpEngine header timeout, download moved to OkHttp: " + timeout.getMessage());
                }
                Response response = chain.proceed(request);
                logProtocol("OkHttp", response.protocol().toString(), request.url(), response.code());
                return response;
            }
        }
    }

    /** Maps HttpEngine's ALPN name (h3, h2, http/1.1, quic/1+spdy/3...) to the closest OkHttp protocol. */
    @NonNull
    static Protocol protocolFor(@Nullable String negotiated) {
        if (negotiated == null) {
            return Protocol.HTTP_1_1;
        }
        String value = negotiated.toLowerCase(Locale.ROOT);
        if (value.equals("h2")) {
            return Protocol.HTTP_2;
        }
        if (value.equals("h3") || value.matches("h3-[0-9]+") || value.equals("quic") || value.equals("quic/1+spdy/3")) {
            return Protocol.QUIC;
        }
        if (value.equals("http/1.0")) {
            return Protocol.HTTP_1_0;
        }
        return Protocol.HTTP_1_1;
    }

    /**
     * HttpEngine always negotiates gzip/br and hands back the decoded body, but keeps the encoded headers. Drop
     * Content-Encoding and Content-Length then, as OkHttp does after transparent gzip, so callers see an unknown
     * length instead of a wrong one (the checksum still verifies the bytes).
     */
    @NonNull
    static Headers responseHeaders(@NonNull List<Map.Entry<String, String>> fields) {
        boolean decoded = false;
        for (Map.Entry<String, String> field : fields) {
            if (field.getKey() != null && field.getKey().equalsIgnoreCase("Content-Encoding") && isContentCoding(field.getValue())) {
                decoded = true;
                break;
            }
        }
        Headers.Builder headers = new Headers.Builder();
        for (Map.Entry<String, String> field : fields) {
            String name = field.getKey();
            if (name == null || field.getValue() == null) {
                continue;
            }
            if (decoded && (name.equalsIgnoreCase("Content-Encoding") || name.equalsIgnoreCase("Content-Length"))) {
                continue;
            }
            headers.addUnsafeNonAscii(name, field.getValue());
        }
        return headers.build();
    }

    /** {@code identity} (or an empty value) means no coding was applied, so the Content-Length stays valid. */
    private static boolean isContentCoding(@Nullable String value) {
        if (value == null) {
            return false;
        }
        String coding = value.trim();
        return !coding.isEmpty() && !coding.equalsIgnoreCase("identity");
    }

    /** Host only, for log and error messages: a signed download URL carries credentials in its query. */
    @NonNull
    static String safeHost(@Nullable String url) {
        HttpUrl parsed = url == null ? null : HttpUrl.parse(url);
        return parsed != null ? parsed.host() : "unknown host";
    }

    /**
     * Connection identity for warmth tracking: scheme, host and effective port, so a redirect to another port of the
     * same host is judged as a new connection. Logs keep {@link #safeHost(String)}.
     */
    static String connectionKey(@Nullable String url) {
        HttpUrl parsed = url == null ? null : HttpUrl.parse(url);
        return parsed != null ? parsed.scheme() + "://" + parsed.host() + ":" + parsed.port() : "unknown";
    }

    /** Same policy as the shared client's network interceptor, for redirects the engine follows itself. */
    @Nullable
    static IOException redirectError(@Nullable String from, @Nullable String to) {
        return redirectError(from, to, DownloadService.httpsOnly, DownloadService.isAllowHttpsToHttpRedirect());
    }

    @Nullable
    static IOException redirectError(@Nullable String from, @Nullable String to, boolean httpsOnly, boolean allowHttpsToHttp) {
        HttpUrl target = to == null ? null : HttpUrl.parse(to);
        if (target == null) {
            return new IOException("Invalid redirect location");
        }
        if (httpsOnly && !target.isHttps()) {
            return new IOException(CapgoUpdater.httpsOnlyMessage(to));
        }
        HttpUrl source = from == null ? null : HttpUrl.parse(from);
        if (source != null && source.isHttps() && !target.isHttps() && !allowHttpsToHttp) {
            return new DownloadService.BlockedRedirectException();
        }
        return null;
    }

    static void logProtocol(String transportName, @Nullable String protocol, @NonNull HttpUrl url, int code) {
        Logger logger = DownloadService.logger();
        if (logger != null) {
            logger.debug(
                "Download protocol " +
                    (protocol == null || protocol.isEmpty() ? "unknown" : protocol) +
                    " via " +
                    transportName +
                    " (HTTP " +
                    code +
                    ") " +
                    url.host() +
                    url.encodedPath()
            );
        }
    }

    private static void debug(@Nullable Logger logger, String message) {
        if (logger != null) {
            logger.debug(message);
        }
    }
}
