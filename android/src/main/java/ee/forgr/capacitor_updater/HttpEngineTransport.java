/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package ee.forgr.capacitor_updater;

import android.content.Context;
import android.net.http.HttpEngine;
import android.net.http.HttpException;
import android.net.http.NetworkException;
import android.net.http.UrlRequest;
import android.net.http.UrlResponseInfo;
import android.os.Build;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresExtension;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.Call;
import okhttp3.Headers;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Okio;

/**
 * {@link Http3.Transport} on the platform HttpEngine. Uses the UrlRequest callback API rather than the engine's
 * HttpURLConnection so every redirect hop goes through the updater's https policy, timeouts are enforced (the
 * engine ignores connect timeouts), and the negotiated protocol can be logged.
 */
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
final class HttpEngineTransport implements Http3.Transport {

    static final String STORAGE_DIR = "capgo_httpengine";
    // Room for Alt-Svc, QUIC server info and host cache only: DISK_NO_HTTP never stores a response body.
    private static final long STORAGE_BYTES = 1024 * 1024;
    private static final int READ_BUFFER_BYTES = 32 * 1024;
    // Cap pooled off-heap read buffers at 32 * 32 KiB = 1 MiB to avoid per-stream DirectByteBuffer/Cleaner churn.
    static final int READ_BUFFER_POOL_MAX = 32;
    private static final ArrayBlockingQueue<ByteBuffer> READ_BUFFER_POOL = new ArrayBlockingQueue<>(READ_BUFFER_POOL_MAX);
    // Poll slice so a cancelled OkHttp call (WorkManager stop) stops waiting promptly and a stall is seen within
    // 50 ms of the stall window.
    private static final long POLL_MS = 50;

    @NonNull
    static ByteBuffer acquireReadBuffer() {
        ByteBuffer pooled = READ_BUFFER_POOL.poll();
        if (pooled != null) {
            pooled.clear();
            return pooled;
        }
        return ByteBuffer.allocateDirect(READ_BUFFER_BYTES);
    }

    static void releaseReadBuffer(@Nullable ByteBuffer buffer) {
        if (buffer == null || !buffer.isDirect() || buffer.capacity() != READ_BUFFER_BYTES) {
            return;
        }
        buffer.clear();
        READ_BUFFER_POOL.offer(buffer);
    }

    static int readBufferPoolSizeForTest() {
        return READ_BUFFER_POOL.size();
    }

    static void clearReadBufferPoolForTest() {
        READ_BUFFER_POOL.clear();
    }

    private final HttpEngine engine;
    private final Executor callbackExecutor;
    private final Liveness liveness = new Liveness();

    /** Time source and event wait. Tests replace it so stall timing never depends on thread scheduling. */
    interface Clock {
        long nanoTime();

        /** Waits up to {@code timeoutMs} for the next event, null when none arrived. */
        @Nullable
        Object poll(@NonNull BlockingQueue<Object> events, long timeoutMs) throws InterruptedException;
    }

    static final Clock SYSTEM_CLOCK = new Clock() {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Nullable
        @Override
        public Object poll(@NonNull BlockingQueue<Object> events, long timeoutMs) throws InterruptedException {
            return events.poll(timeoutMs, TimeUnit.MILLISECONDS);
        }
    };

    private HttpEngineTransport(HttpEngine engine, Executor callbackExecutor) {
        this.engine = engine;
        this.callbackExecutor = callbackExecutor;
    }

    @NonNull
    static Http3.Transport create(@NonNull Context context, @Nullable Logger logger) {
        // noBackupFilesDir: kept across launches (unlike a cache dir the OS may clear) and never restored onto
        // another device or network by Auto Backup.
        File storage = new File(context.getNoBackupFilesDir(), STORAGE_DIR);
        if (!storage.isDirectory() && !storage.mkdirs()) {
            throw new IllegalStateException("cannot create " + storage.getAbsolutePath());
        }
        HttpEngine engine = new HttpEngine.Builder(context)
            .setStoragePath(storage.getAbsolutePath())
            .setEnableHttpCache(HttpEngine.Builder.HTTP_CACHE_DISK_NO_HTTP, STORAGE_BYTES)
            .setEnableQuic(true)
            .setEnableHttp2(true)
            .build();
        ExecutorService executor = Executors.newSingleThreadExecutor((runnable) -> {
            Thread thread = new Thread(runnable, "capgo-httpengine");
            thread.setDaemon(true);
            return thread;
        });
        return new HttpEngineTransport(engine, executor);
    }

    @NonNull
    @Override
    public Response execute(@NonNull Request request, int connectTimeoutMs, int readTimeoutMs, @Nullable Call call) throws IOException {
        EngineCall engineCall = new EngineCall(request.url().toString(), call, liveness, Http3.STALL_MS, request);
        UrlRequest.Builder builder = engine.newUrlRequestBuilder(request.url().toString(), callbackExecutor, engineCall);
        builder.setHttpMethod("GET");
        Headers headers = request.headers();
        for (int i = 0; i < headers.size(); i++) {
            builder.addHeader(headers.name(i), headers.value(i));
        }
        UrlRequest urlRequest = builder.build();
        engineCall.start(urlRequest);
        // OkHttp: connect timeout for the connection, then read timeout for the response headers.
        UrlResponseInfo info = engineCall.awaitResponse(headerWaitBudgetMs(connectTimeoutMs, readTimeoutMs));
        try {
            String negotiated = info.getNegotiatedProtocol();
            Http3.logProtocol("HttpEngine", negotiated, request.url(), info.getHttpStatusCode());

            Headers responseHeaders = Http3.responseHeaders(info.getHeaders().getAsList());
            String contentType = responseHeaders.get("Content-Type");
            String contentLength = responseHeaders.get("Content-Length");
            long length = -1;
            if (contentLength != null) {
                try {
                    length = Long.parseLong(contentLength.trim());
                } catch (NumberFormatException ignored) {}
            }
            String message = info.getHttpStatusText();
            Request.Builder finalRequest = request.newBuilder().tag(Http3.ServedByEngine.class, Http3.ServedByEngine.TAG);
            String finalUrl = info.getUrl();
            if (finalUrl != null && !finalUrl.equals(request.url().toString())) {
                okhttp3.HttpUrl parsed = okhttp3.HttpUrl.parse(finalUrl);
                if (parsed != null) {
                    finalRequest.url(parsed);
                }
            }
            InputStream body = engineCall.bodyStream(readTimeoutMs);
            return new Response.Builder()
                .request(finalRequest.build())
                .protocol(Http3.protocolFor(negotiated))
                .code(info.getHttpStatusCode())
                .message(message != null ? message : "")
                .headers(responseHeaders)
                .body(
                    ResponseBody.create(Okio.buffer(Okio.source(body)), contentType != null ? MediaType.parse(contentType) : null, length)
                )
                .build();
        } catch (RuntimeException e) {
            engineCall.cancel();
            throw e;
        }
    }

    static IOException translate(@NonNull HttpException error) {
        if (error instanceof NetworkException) {
            return networkError(((NetworkException) error).getErrorCode(), error.getMessage(), error);
        }
        return new IOException("HttpEngine request failed: " + error.getMessage(), error);
    }

    /**
     * Maps HttpEngine network errors onto the java.net exceptions OkHttp throws for the same failure, so the
     * download retry logic ({@link DownloadService#isRetryableManifestError}) treats them the same way.
     * TLS and any other engine error stay a plain IOException, which is not retried.
     */
    @NonNull
    static IOException networkError(int errorCode, @Nullable String message, @Nullable Throwable cause) {
        String text = "HttpEngine request failed: " + message;
        IOException mapped;
        switch (errorCode) {
            case NetworkException.ERROR_HOSTNAME_NOT_RESOLVED:
                mapped = new UnknownHostException(text);
                break;
            case NetworkException.ERROR_TIMED_OUT:
            case NetworkException.ERROR_CONNECTION_TIMED_OUT:
                mapped = new SocketTimeoutException(text);
                break;
            case NetworkException.ERROR_CONNECTION_REFUSED:
                mapped = new ConnectException(text);
                break;
            case NetworkException.ERROR_INTERNET_DISCONNECTED:
            case NetworkException.ERROR_NETWORK_CHANGED:
            case NetworkException.ERROR_CONNECTION_CLOSED:
            case NetworkException.ERROR_CONNECTION_RESET:
            case NetworkException.ERROR_ADDRESS_UNREACHABLE:
            case NetworkException.ERROR_QUIC_PROTOCOL_FAILED:
                mapped = new SocketException(text);
                break;
            default:
                return new IOException(text, cause);
        }
        if (cause != null) {
            mapped.initCause(cause);
        }
        return mapped;
    }

    /** Longest wait for response headers, whatever the configured timeouts add up to (AGENTS.md: 10 minutes max). */
    static final long MAX_HEADER_WAIT_MS = 600_000;

    /** OkHttp waits connect timeout then read timeout for headers; the engine has one wait, so it gets the sum, capped. */
    static long headerWaitBudgetMs(int connectTimeoutMs, int readTimeoutMs) {
        // 0 means no timeout in OkHttp.
        if (connectTimeoutMs <= 0 || readTimeoutMs <= 0) {
            return 0;
        }
        return Math.min(MAX_HEADER_WAIT_MS, (long) connectTimeoutMs + (long) readTimeoutMs);
    }

    /** Wait for each body chunk: the read timeout, capped like the header wait (AGENTS.md: 10 minutes max). */
    static int bodyReadTimeoutMs(int readTimeoutMs) {
        // 0 means no timeout in OkHttp.
        if (readTimeoutMs <= 0) {
            return 0;
        }
        return (int) Math.min(MAX_HEADER_WAIT_MS, readTimeoutMs);
    }

    /**
     * Last time any request on the shared engine got a callback (one engine, one picture of whether it is alive),
     * and the last time per connection (scheme, host, port), which tells a request on a warm connection from one still setting up a new one.
     */
    static final class Liveness {

        private final AtomicLong lastNanos = new AtomicLong();
        // A handful of download hosts per process (update server, CDN, redirect targets), so this stays tiny.
        private final ConcurrentHashMap<String, Long> hostNanos = new ConcurrentHashMap<>();
        // False until the first callback: a new engine has not proven it is alive, so nothing can stall yet.
        private volatile boolean seen;
        final Clock clock;

        Liveness() {
            this(SYSTEM_CLOCK);
        }

        Liveness(@NonNull Clock clock) {
            this.clock = clock;
        }

        void mark(@NonNull String host) {
            long now = clock.nanoTime();
            lastNanos.set(now);
            hostNanos.put(host, now);
            seen = true;
        }

        /** Last callback for a request to {@code host}, or null when the engine has not talked to it yet. */
        @Nullable
        Long lastNanos(@NonNull String host) {
            return hostNanos.get(host);
        }

        boolean seen() {
            return seen;
        }

        long lastNanos() {
            return lastNanos.get();
        }
    }

    /** Bridges the engine callbacks to a blocking response and body stream. */
    static final class EngineCall implements UrlRequest.Callback {

        private static final Object SUCCEEDED = new Object();

        private static final class Started {

            final UrlResponseInfo info;

            Started(UrlResponseInfo info) {
                this.info = info;
            }
        }

        private static final class ReadDone {

            final ByteBuffer buffer;

            ReadDone(ByteBuffer buffer) {
                this.buffer = buffer;
            }
        }

        private static final class Failed {

            final IOException error;

            Failed(IOException error) {
                this.error = error;
            }
        }

        private final BlockingQueue<Object> events = new LinkedBlockingQueue<>();
        private final String url;

        @Nullable
        private final Call call;

        private volatile UrlRequest request;
        private volatile String currentUrl;
        // Warmth key of the current hop (scheme, host, port); see Http3.connectionKey.
        private volatile String currentConnection;
        // When the current hop started: set on each followed redirect, so a redirect target is judged warm or cold
        // from the redirect, not from the start of the whole header wait. Guarded by the liveness monitor.
        private long hopStartNanos;
        private boolean redirected;
        // Warm/cold verdict for the hop that started at warmHopStart, decided once from activity recorded before that
        // hop: callbacks of the hop itself must never turn a cold hop warm mid-wait. Guarded by the liveness monitor.
        private boolean warmDecided;
        private long warmHopStart;
        private boolean hopWarm;
        private volatile IOException redirectError;

        private final Liveness liveness;
        private final long stallNanos;
        private final DownloadService.ManifestTransport policy;
        private final ManifestConcurrency concurrency;

        EngineCall(String url, @Nullable Call call) {
            this(url, call, new Liveness(), Http3.STALL_MS);
        }

        EngineCall(String url, @Nullable Call call, @NonNull Liveness liveness, long stallMs) {
            this(url, call, liveness, stallMs, null);
        }

        EngineCall(String url, @Nullable Call call, @NonNull Liveness liveness, long stallMs, @Nullable Request original) {
            this.policy = original == null ? null : original.tag(DownloadService.ManifestTransport.class);
            this.concurrency = original == null ? null : original.tag(ManifestConcurrency.class);
            this.url = url;
            this.currentUrl = url;
            this.currentConnection = Http3.connectionKey(url);
            this.call = call;
            this.liveness = liveness;
            this.stallNanos = TimeUnit.MILLISECONDS.toNanos(stallMs);
        }

        void start(UrlRequest urlRequest) {
            this.request = urlRequest;
            urlRequest.start();
        }

        @Override
        public void onRedirectReceived(@NonNull UrlRequest urlRequest, @NonNull UrlResponseInfo info, @NonNull String newLocationUrl) {
            // HttpEngine exposes only the final protocol. Pin before following, even if OkHttp later retries.
            if (concurrency != null) concurrency.observe(null);
            // Same monitor as the stall check, so it never sees a host mark without the matching global mark.
            synchronized (liveness) {
                liveness.mark(currentConnection);
            }
            IOException error =
                policy == null
                    ? Http3.redirectError(currentUrl, newLocationUrl)
                    : Http3.redirectError(currentUrl, newLocationUrl, policy.httpsOnly, policy.allowDowngrade);
            if (error != null) {
                redirectError = error;
                urlRequest.cancel();
                return;
            }
            currentUrl = newLocationUrl;
            synchronized (liveness) {
                currentConnection = Http3.connectionKey(newLocationUrl);
                hopStartNanos = liveness.clock.nanoTime();
                redirected = true;
                // Decide now, before the target can answer: only activity before the redirect counts.
                decideHopWarmth(hopStartNanos);
            }
            urlRequest.followRedirect();
        }

        @Override
        public void onResponseStarted(@NonNull UrlRequest urlRequest, @NonNull UrlResponseInfo info) {
            publish(new Started(info));
        }

        @Override
        public void onReadCompleted(@NonNull UrlRequest urlRequest, @NonNull UrlResponseInfo info, @NonNull ByteBuffer byteBuffer) {
            publish(new ReadDone(byteBuffer));
        }

        @Override
        public void onSucceeded(@NonNull UrlRequest urlRequest, @NonNull UrlResponseInfo info) {
            publish(SUCCEEDED);
        }

        @Override
        public void onFailed(@NonNull UrlRequest urlRequest, @Nullable UrlResponseInfo info, @NonNull HttpException error) {
            publish(new Failed(translate(error)));
        }

        @Override
        public void onCanceled(@NonNull UrlRequest urlRequest, @Nullable UrlResponseInfo info) {
            IOException error = redirectError;
            events.offer(new Failed(error != null ? error : new IOException("Canceled")));
        }

        /**
         * Marks progress and queues an event under the liveness lock, so a stall decision either sees the event or
         * finishes before it was published, never in between.
         */
        private void publish(@NonNull Object event) {
            synchronized (liveness) {
                liveness.mark(currentConnection);
                events.offer(event);
            }
        }

        /**
         * Next callback event, or null on timeout (0 waits forever). Cancels the request when OkHttp's call is.
         * Throws {@link Http3.EngineStalledException} when the whole engine went silent for the stall window: always
         * while waiting for headers (the caller can still retry on OkHttp) if the engine was busy just before, and
         * while reading a body only once a stall is already confirmed, so a slow single body never trips it.
         */
        @Nullable
        private Object next(long timeoutMs, boolean waitingForHeaders) throws IOException {
            Clock clock = liveness.clock;
            long start;
            synchronized (liveness) {
                start = clock.nanoTime();
                // Decide the first hop's warmth with its boundary, under the lock: a mark from another request on this
                // host between the two would otherwise replace the earlier activity the verdict needs. A followed
                // redirect was already decided when it arrived.
                if (!redirected) {
                    decideHopWarmth(start);
                }
            }
            long deadline = timeoutMs > 0 ? start + TimeUnit.MILLISECONDS.toNanos(timeoutMs) : Long.MAX_VALUE;
            try {
                while (true) {
                    if (call != null && call.isCanceled()) {
                        cancel();
                        throw new IOException("Canceled");
                    }
                    // An event already queued is progress, even if this thread resumed late: hand it over instead
                    // of cancelling a request whose response already arrived.
                    Object ready = pollOrDetectStall(start, waitingForHeaders);
                    if (ready != null) {
                        return ready;
                    }
                    long remainingNanos;
                    synchronized (liveness) {
                        // Decide the deadline in nanoseconds and under the publish lock: a sub-millisecond budget is
                        // still a budget, and a callback published right at the deadline is handed over, not dropped.
                        remainingNanos = timeoutMs > 0 ? deadline - clock.nanoTime() : TimeUnit.MILLISECONDS.toNanos(POLL_MS);
                        if (remainingNanos <= 0) {
                            return events.poll();
                        }
                    }
                    // Round up so the last partial millisecond is waited for instead of read as zero.
                    long waitMs = Math.min(POLL_MS, Math.max(1, (remainingNanos + 999_999L) / 1_000_000L));
                    Object event = clock.poll(events, waitMs);
                    if (event != null) {
                        return event;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancel();
                throw new InterruptedIOException("interrupted");
            }
        }

        /**
         * A queued event, else null when the engine is not stalled. The queue check and the stall decision run under
         * the same lock as {@link #publish}, so a callback can never land between them and be dropped as a stall.
         */
        @Nullable
        private Object pollOrDetectStall(long waitStartNanos, boolean waitingForHeaders) throws Http3.EngineStalledException {
            long silentMs;
            synchronized (liveness) {
                Object ready = events.poll();
                if (ready != null) {
                    return ready;
                }
                long now = liveness.clock.nanoTime();
                boolean seen = liveness.seen();
                long last = seen ? liveness.lastNanos() : waitStartNanos;
                // Headers: only when the engine was talking to this same host right before this wait, so the request
                // rides a warm connection. The first request of a process, a lone one after a quiet period, and one to
                // a host the engine has not reached recently (a redirect target, another CDN) pay a full handshake
                // that can take longer on a slow network, and keep the normal timeout instead of suspending HTTP/3.
                // Judge the current hop: after a followed redirect (before or during this wait), the target must have
                // been active within the stall window before the redirect, not merely at some point since. The verdict
                // is fixed once per hop, so later callbacks cannot make a cold host warm. Silence and the deadline still
                // count from the wait start.
                long hopStart = redirected ? hopStartNanos : waitStartNanos;
                if (!warmDecided || warmHopStart != hopStart) {
                    decideHopWarmth(hopStart);
                }
                boolean armed = waitingForHeaders ? hopWarm : Http3.isStallConfirmed(now);
                long silentSince = last - waitStartNanos >= 0 ? last : waitStartNanos;
                if (!armed || now - silentSince < stallNanos) {
                    return null;
                }
                silentMs = TimeUnit.NANOSECONDS.toMillis(now - silentSince);
            }
            // Outside the lock: cancelling posts onCanceled to the callback executor.
            cancel();
            throw new Http3.EngineStalledException("HttpEngine made no progress for " + silentMs + " ms on " + Http3.safeHost(url));
        }

        /** Caller holds the liveness monitor. Warm only for activity on currentConnection within the stall window before hopStart. */
        private void decideHopWarmth(long hopStart) {
            Long hostLast = liveness.lastNanos(currentConnection);
            hopWarm = hostLast != null && hostLast - (hopStart - stallNanos) >= 0 && hopStart - hostLast >= 0;
            warmHopStart = hopStart;
            warmDecided = true;
        }

        UrlResponseInfo awaitResponse(long timeoutMs) throws IOException {
            Object event = next(timeoutMs, true);
            if (event instanceof Started) {
                return ((Started) event).info;
            }
            if (event instanceof Failed) {
                throw ((Failed) event).error;
            }
            cancel();
            // No headers yet: the interceptor can still retry this request on OkHttp (see EngineHeaderTimeoutException).
            throw new Http3.EngineHeaderTimeoutException("HttpEngine timeout waiting for response headers from " + Http3.safeHost(url));
        }

        InputStream bodyStream(int readTimeoutMs) {
            return new BodyStream(readTimeoutMs);
        }

        void cancel() {
            UrlRequest current = request;
            if (current != null && !current.isDone()) {
                current.cancel();
            }
        }

        private final class BodyStream extends InputStream {

            private final int readTimeoutMs;
            // Guards buffer ownership, in-flight UrlRequest.read() tracking, and single-return pooling.
            private final Object bufferLock = new Object();

            @Nullable
            private ByteBuffer buffer;

            @Nullable
            private IOException terminalError;

            private boolean reading;
            private boolean readInFlight;
            private boolean done;
            private volatile boolean closed;

            BodyStream(int readTimeoutMs) {
                this.readTimeoutMs = bodyReadTimeoutMs(readTimeoutMs);
                ByteBuffer acquired = acquireReadBuffer();
                acquired.limit(0);
                this.buffer = acquired;
            }

            private void releaseBufferLocked() {
                if (buffer == null || reading) {
                    return;
                }
                ByteBuffer toRelease = buffer;
                buffer = null;
                // Only pool when no UrlRequest.read(buffer) callback can still write into the buffer.
                if (!readInFlight) {
                    releaseReadBuffer(toRelease);
                }
            }

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n == -1 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(@NonNull byte[] target, int offset, int length) throws IOException {
                ByteBuffer buf;
                synchronized (bufferLock) {
                    if (closed) {
                        throw new IOException("closed");
                    }
                    if (length == 0) {
                        return 0;
                    }
                    if (terminalError != null) {
                        throw terminalError;
                    }
                    if (done && (buffer == null || !buffer.hasRemaining())) {
                        return -1;
                    }
                    if (buffer == null) {
                        throw new IOException("closed");
                    }
                    reading = true;
                    buf = buffer;
                }

                try {
                    while (!buf.hasRemaining()) {
                        if (done) {
                            return -1;
                        }
                        // Drain any already-queued terminal/read event before calling request.read(),
                        // which throws IllegalStateException if the request already completed/failed.
                        Object event = events.poll();
                        if (event == null) {
                            buf.clear();
                            synchronized (bufferLock) {
                                readInFlight = true;
                            }
                            try {
                                request.read(buf);
                            } catch (IllegalStateException e) {
                                synchronized (bufferLock) {
                                    readInFlight = false;
                                }
                                event = events.poll();
                                if (event == null) {
                                    try {
                                        event = liveness.clock.poll(events, POLL_MS);
                                    } catch (InterruptedException ie) {
                                        Thread.currentThread().interrupt();
                                        done = true;
                                        buf.limit(0);
                                        cancel();
                                        throw new InterruptedIOException("interrupted");
                                    }
                                }
                                if (event == null) {
                                    done = true;
                                    buf.limit(0);
                                    throw new IOException("HttpEngine read failed: " + e.getMessage(), e);
                                }
                            }
                            if (event == null) {
                                try {
                                    event = next(readTimeoutMs, false);
                                } catch (IOException | RuntimeException e) {
                                    // Keep readInFlight true and do not touch buf: HttpEngine may still hold it.
                                    // Mark the stream failed so later reads cannot return stale pooled bytes.
                                    synchronized (bufferLock) {
                                        done = true;
                                        terminalError = e instanceof IOException ? (IOException) e : new IOException(e);
                                    }
                                    throw e;
                                }
                                if (event != null) {
                                    synchronized (bufferLock) {
                                        readInFlight = false;
                                    }
                                }
                            }
                        }
                        if (event instanceof ReadDone) {
                            buf.flip();
                        } else if (event == SUCCEEDED) {
                            done = true;
                            buf.limit(0);
                        } else if (event instanceof Failed) {
                            done = true;
                            buf.limit(0);
                            throw ((Failed) event).error;
                        } else {
                            SocketTimeoutException timeout = new SocketTimeoutException("HttpEngine read timeout");
                            synchronized (bufferLock) {
                                done = true;
                                terminalError = timeout;
                            }
                            cancel();
                            // The body timed out on the engine. Skip it for the cooldown so the caller's retry, which
                            // starts a new request and keeps its own partial-file and checksum checks, runs on OkHttp
                            // instead of waiting on the same engine again. Bytes already delivered stay from this
                            // response; nothing switches streams mid-body. One slow body is not a confirmed engine
                            // stall, so other bodies still streaming on the engine keep their normal read timeout.
                            Http3.suspendAfterBodyTimeout(liveness.clock.nanoTime());
                            throw timeout;
                        }
                    }
                    int count = Math.min(length, buf.remaining());
                    buf.get(target, offset, count);
                    return count;
                } finally {
                    synchronized (bufferLock) {
                        reading = false;
                        if (closed || (done && (terminalError != null || !buf.hasRemaining()))) {
                            releaseBufferLocked();
                        }
                    }
                }
            }

            @Override
            public int available() {
                synchronized (bufferLock) {
                    return closed || done || terminalError != null || buffer == null || reading ? 0 : buffer.remaining();
                }
            }

            @Override
            public void close() {
                boolean shouldCancel;
                synchronized (bufferLock) {
                    if (closed) {
                        return;
                    }
                    closed = true;
                    shouldCancel = !done;
                    releaseBufferLocked();
                }
                if (shouldCancel) {
                    cancel();
                }
            }
        }
    }
}
