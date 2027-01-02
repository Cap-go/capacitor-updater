package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.net.http.UrlRequest;
import android.net.http.UrlResponseInfo;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class Http3Test {

    private static final String FILE_URL = "https://cdn.example.com/1.0.0/files/main.js";
    // Warmth is tracked per connection (scheme, host, effective port).
    private static final String HOST = "https://cdn.example.com:443";
    private static final String EDGE = "https://edge.example.net:443";
    private static final String API = "https://api.example.com:443";

    /** Records what reached the engine path instead of opening a real HttpEngine. */
    static final class FakeTransport implements Http3.Transport {

        final List<Request> requests = new ArrayList<>();
        int connectTimeoutMs;
        int readTimeoutMs;

        @Override
        public Response execute(Request request, int connectTimeoutMs, int readTimeoutMs, okhttp3.Call call) {
            requests.add(request);
            this.connectTimeoutMs = connectTimeoutMs;
            this.readTimeoutMs = readTimeoutMs;
            return new Response.Builder()
                .request(request)
                .protocol(Protocol.QUIC)
                .code(200)
                .message("OK")
                .body(ResponseBody.create("engine", MediaType.get("text/plain")))
                .build();
        }
    }

    private Context context;

    @Before
    public void setUp() {
        Http3.resetForTest();
        context = RuntimeEnvironment.getApplication();
    }

    @After
    public void tearDown() {
        Http3.resetForTest();
        DownloadService.setHttpsOnly(true);
        DownloadService.setAllowHttpsToHttpRedirect(false);
    }

    private static Request download(String url) {
        return Http3.markDownload(new Request.Builder().url(url)).build();
    }

    /** Runs the interceptor with a chain whose proceed() is the OkHttp path. */
    private static Response intercept(Request request, AtomicInteger okHttpCalls) throws IOException {
        Interceptor.Chain chain = mock(Interceptor.Chain.class);
        when(chain.request()).thenReturn(request);
        when(chain.connectTimeoutMillis()).thenReturn(1234);
        when(chain.readTimeoutMillis()).thenReturn(5678);
        when(chain.proceed(any(Request.class))).thenAnswer((invocation) -> {
            okHttpCalls.incrementAndGet();
            return new Response.Builder()
                .request(invocation.getArgument(0))
                .protocol(Protocol.HTTP_2)
                .code(200)
                .message("OK")
                .body(ResponseBody.create("okhttp", MediaType.get("text/plain")))
                .build();
        });
        return new Http3.EngineInterceptor().intercept(chain);
    }

    private FakeTransport initWith(int sdkInt, int extension) {
        FakeTransport fake = new FakeTransport();
        Http3.init(context, null, sdkInt, extension, (ctx, logger) -> fake);
        return fake;
    }

    @Test
    public void httpEngineAvailabilityFollowsApiLevelAndSExtension() {
        assertTrue(Http3.isHttpEngineAvailable(34, 0));
        assertTrue(Http3.isHttpEngineAvailable(36, 0));
        assertTrue(Http3.isHttpEngineAvailable(31, 7));
        assertTrue(Http3.isHttpEngineAvailable(33, 13));
        assertFalse(Http3.isHttpEngineAvailable(33, 6));
        assertFalse(Http3.isHttpEngineAvailable(30, 13));
        assertFalse(Http3.isHttpEngineAvailable(24, 0));
    }

    @Test
    public void taggedHttpsDownloadsUseTheEngineWithTheChainTimeouts() throws Exception {
        FakeTransport fake = initWith(34, 0);
        AtomicInteger okHttp = new AtomicInteger();
        Request request = Http3.markDownload(new Request.Builder().url(FILE_URL).header("Range", "bytes=10-")).build();

        try (Response response = intercept(request, okHttp)) {
            assertEquals("engine", response.body().string());
            assertEquals(Protocol.QUIC, response.protocol());
        }
        assertEquals(0, okHttp.get());
        assertEquals(1, fake.requests.size());
        assertEquals("bytes=10-", fake.requests.get(0).header("Range"));
        assertEquals(1234, fake.connectTimeoutMs);
        assertEquals(5678, fake.readTimeoutMs);
    }

    @Test
    public void olderDevicesNeverBuildTheEngineAndStayOnOkHttp() throws Exception {
        AtomicInteger factoryCalls = new AtomicInteger();
        Http3.init(context, null, 33, 6, (ctx, logger) -> {
            factoryCalls.incrementAndGet();
            return new FakeTransport();
        });
        assertEquals(0, factoryCalls.get());
        assertNull(Http3.transport());

        AtomicInteger okHttp = new AtomicInteger();
        try (Response response = intercept(download(FILE_URL), okHttp)) {
            assertEquals("okhttp", response.body().string());
        }
        assertEquals(1, okHttp.get());
    }

    @Test
    public void engineStartupFailureFallsBackToOkHttp() throws Exception {
        Http3.init(context, null, 34, 0, (ctx, logger) -> {
            throw new IllegalStateException("no engine");
        });
        assertNull(Http3.transport());
        AtomicInteger okHttp = new AtomicInteger();
        try (Response response = intercept(download(FILE_URL), okHttp)) {
            assertEquals("okhttp", response.body().string());
        }
        assertEquals(1, okHttp.get());

        // A device that reports the extension but cannot link the classes.
        Http3.resetForTest();
        Http3.init(context, null, 34, 0, (ctx, logger) -> {
            throw new NoClassDefFoundError("android/net/http/HttpEngine");
        });
        assertNull(Http3.transport());
    }

    @Test
    public void engineIsBuiltOncePerProcess() {
        AtomicInteger factoryCalls = new AtomicInteger();
        Http3.TransportFactory factory = (ctx, logger) -> {
            factoryCalls.incrementAndGet();
            return new FakeTransport();
        };
        Http3.init(context, null, 34, 0, factory);
        Http3.init(context, null, 34, 0, factory);
        assertEquals(1, factoryCalls.get());
        assertNotNull(Http3.transport());
    }

    @Test
    public void apiCallsBodiesAndPlainHttpStayOnOkHttp() throws Exception {
        FakeTransport fake = initWith(34, 0);
        List<Request> requests = List.of(
            // Untagged GET: update check / channel list style calls.
            new Request.Builder().url("https://api.capgo.app/channel_self").build(),
            // Tagged but with a body.
            Http3.markDownload(
                new Request.Builder().url(FILE_URL).post(RequestBody.create("{}", MediaType.get("application/json")))
            ).build(),
            // Tagged plain http: a local dev server, and HTTP/3 needs TLS anyway.
            download("http://127.0.0.1:3192/bundle.zip")
        );
        AtomicInteger okHttp = new AtomicInteger();
        for (Request request : requests) {
            intercept(request, okHttp).close();
        }
        assertEquals(requests.size(), okHttp.get());
        assertTrue(fake.requests.isEmpty());
    }

    @Test
    public void http3FalseKeepsDownloadsOnOkHttp() throws Exception {
        FakeTransport fake = initWith(34, 0);
        Http3.setEnabled(false);
        AtomicInteger okHttp = new AtomicInteger();
        intercept(download(FILE_URL), okHttp).close();
        assertEquals(1, okHttp.get());
        assertTrue(fake.requests.isEmpty());
    }

    @Test
    public void recoveredPolicyCanBuildEngineWithoutChangingZipOptOut() throws Exception {
        Http3.restoreSavedOption(false);
        assertFalse(Http3.isEnabled());
        var config = mock(com.getcapacitor.PluginConfig.class);
        when(config.getBoolean("http3", true)).thenReturn(true);
        var service = worker(
            new androidx.work.Data.Builder()
                .putBoolean(DownloadService.IS_MANIFEST, true)
                .putString(DownloadService.ID, "http3retry")
                .build()
        );
        var policy = DownloadService.class.getDeclaredField("recoveredTransport");
        policy.setAccessible(true);
        policy.set(service, new DownloadService.ManifestTransport(androidx.work.Data.EMPTY, config));
        var transport = new FakeTransport();
        try (var engine = org.mockito.Mockito.mockStatic(HttpEngineTransport.class)) {
            engine.when(() -> HttpEngineTransport.create(any(), any())).thenReturn(transport);
            service.doWork();
            assertSame(transport, Http3.transport());
        }
        assertFalse(Http3.isEnabled());
    }

    @Test
    public void disabledAtInitDoesNotBuildTheEngine() {
        Http3.setEnabled(false);
        AtomicInteger factoryCalls = new AtomicInteger();
        Http3.init(context, null, 34, 0, (ctx, logger) -> {
            factoryCalls.incrementAndGet();
            return new FakeTransport();
        });
        assertEquals(0, factoryCalls.get());
        assertNull(Http3.transport());
    }

    @Test
    public void aZipRetryAfterAnEngineBodyFailureStaysOnOkHttp() throws Exception {
        initWith(34, 0);
        HttpUrl zip = HttpUrl.get("https://cdn.example.com/bundle.zip");
        assertTrue(Http3.shouldUseEngine(DownloadService.zipRequest(zip, 0, true)));
        Request fallback = DownloadService.zipRequest(zip, 0, false);
        assertFalse("an OkHttp fallback retry skips the engine", Http3.shouldUseEngine(fallback));
        Request resumed = DownloadService.zipRequest(zip, 42, true);
        assertFalse("a resumed Range request requires identity encoding and skips the engine", Http3.shouldUseEngine(resumed));
        assertEquals("bytes=42-", resumed.header("Range"));
        assertEquals("identity", resumed.header("Accept-Encoding"));
        assertFalse("no process-wide cooldown is needed for this", Http3.isSuspended(System.nanoTime()));

        // The progress file keeps the version on its first line and the fallback on the next one.
        java.io.File info = java.io.File.createTempFile("update_", ".dat");
        try {
            DownloadService.markZipOkHttpFallback(info, "1.2.3");
            try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.FileReader(info))) {
                assertEquals("1.2.3", reader.readLine());
                assertEquals(DownloadService.ZIP_OKHTTP_FALLBACK, reader.readLine());
            }
        } finally {
            assertTrue(info.delete());
        }
    }

    @Test
    public void onlyEngineResponsesAreMarkedAsServedByTheEngine() {
        Request plain = new Request.Builder().url(FILE_URL).build();
        Response okhttp = new Response.Builder().request(plain).protocol(Protocol.HTTP_2).code(200).message("OK").build();
        assertFalse(Http3.servedByEngine(okhttp));
        assertFalse(Http3.servedByEngine(null));
        Request engine = plain.newBuilder().tag(Http3.ServedByEngine.class, Http3.ServedByEngine.TAG).build();
        assertTrue(Http3.servedByEngine(okhttp.newBuilder().request(engine).build()));
    }

    @Test
    public void zipAndManifestRequestsOnTheSharedClientReachTheEngine() throws Exception {
        FakeTransport fake = initWith(34, 0);
        try (Response response = DownloadService.executeZipRequest(HttpUrl.get("https://cdn.example.com/bundle.zip"), 0)) {
            assertEquals("engine", response.body().string());
        }
        assertEquals(1, fake.requests.size());
        Request sent = fake.requests.get(0);
        assertNull(sent.header("Range"));
        assertTrue(sent.header("User-Agent").startsWith("CapacitorUpdater/"));
        // The zip client keeps its 60s floor.
        assertTrue(fake.readTimeoutMs >= 60_000);
    }

    @Test
    public void protocolNamesMapToOkHttpProtocols() {
        assertEquals(Protocol.QUIC, Http3.protocolFor("h3"));
        assertEquals(Protocol.QUIC, Http3.protocolFor("h3-29"));
        assertEquals(Protocol.QUIC, Http3.protocolFor("quic/1+spdy/3"));
        assertEquals(Protocol.HTTP_2, Http3.protocolFor("h2"));
        assertEquals(Protocol.HTTP_1_0, Http3.protocolFor("http/1.0"));
        assertEquals(Protocol.HTTP_1_1, Http3.protocolFor("http/1.1"));
        assertEquals(Protocol.HTTP_1_1, Http3.protocolFor("h3-unknown"));
        assertEquals(Protocol.HTTP_1_1, Http3.protocolFor("quic-unknown"));
        assertEquals(Protocol.HTTP_1_1, Http3.protocolFor(""));
        assertEquals(Protocol.HTTP_1_1, Http3.protocolFor(null));
    }

    @Test
    public void decodedBodiesDropContentEncodingAndLength() {
        List<Map.Entry<String, String>> encoded = List.of(
            new SimpleEntry<>("content-encoding", "br"),
            new SimpleEntry<>("Content-Length", "3"),
            new SimpleEntry<>("Content-Type", "text/javascript"),
            new SimpleEntry<>("alt-svc", "h3=\":443\"")
        );
        okhttp3.Headers headers = Http3.responseHeaders(encoded);
        assertNull(headers.get("Content-Encoding"));
        assertNull(headers.get("Content-Length"));
        assertEquals("text/javascript", headers.get("Content-Type"));
        assertEquals("h3=\":443\"", headers.get("Alt-Svc"));

        okhttp3.Headers plain = Http3.responseHeaders(
            List.of(new SimpleEntry<>("Content-Length", "7"), new SimpleEntry<>("Content-Range", "bytes 10-16/17"))
        );
        assertEquals("7", plain.get("Content-Length"));
        assertEquals("bytes 10-16/17", plain.get("Content-Range"));

        // identity is no coding at all: the length still describes the body, so the disk-space check keeps it.
        okhttp3.Headers identity = Http3.responseHeaders(
            List.of(new SimpleEntry<>("Content-Encoding", " Identity "), new SimpleEntry<>("Content-Length", "42"))
        );
        assertEquals("42", identity.get("Content-Length"));
        assertNotNull(identity.get("Content-Encoding"));
    }

    @Test
    public void engineRedirectsFollowTheSamePolicyAsTheNetworkInterceptor() {
        assertNull(Http3.redirectError("https://a.example/x", "https://b.example/y", true, false));
        IOException httpsOnly = Http3.redirectError("https://a.example/x", "http://b.example/y", true, true);
        assertNotNull(httpsOnly);
        assertTrue(httpsOnly.getMessage().contains("httpsOnly"));
        assertTrue(
            Http3.redirectError("https://a.example/x", "http://b.example/y", false, false) instanceof
                DownloadService.BlockedRedirectException
        );
        assertNull(Http3.redirectError("https://a.example/x", "http://b.example/y", false, true));
        assertNotNull(Http3.redirectError("https://a.example/x", "not a url", false, true));
    }

    // EngineCall: the callback bridge, driven the way HttpEngine drives it.

    private static UrlResponseInfo info() {
        return mock(UrlResponseInfo.class);
    }

    @Test
    public void engineCallStreamsTheBodyAcrossReads() throws Exception {
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null);
        UrlRequest request = mock(UrlRequest.class);
        UrlResponseInfo info = info();
        byte[][] chunks = { "hello ".getBytes(StandardCharsets.UTF_8), "h3".getBytes(StandardCharsets.UTF_8) };
        AtomicInteger reads = new AtomicInteger();
        doAnswer((invocation) -> {
            call.onResponseStarted(request, info);
            return null;
        })
            .when(request)
            .start();
        doAnswer((invocation) -> {
            ByteBuffer buffer = invocation.getArgument(0);
            int index = reads.getAndIncrement();
            if (index < chunks.length) {
                buffer.put(chunks[index]);
                call.onReadCompleted(request, info, buffer);
            } else {
                call.onSucceeded(request, info);
            }
            return null;
        })
            .when(request)
            .read(any(ByteBuffer.class));

        call.start(request);
        assertSame(info, call.awaitResponse(1000));
        try (InputStream body = call.bodyStream(1000)) {
            assertEquals("hello h3", new String(body.readAllBytes(), StandardCharsets.UTF_8));
        }
        verify(request, never()).cancel();
    }

    @Test
    public void engineCallTimesOutWaitingForHeadersAndCancels() throws Exception {
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null);
        UrlRequest request = mock(UrlRequest.class);
        call.start(request);
        try {
            call.awaitResponse(300);
            fail("expected a timeout");
        } catch (SocketTimeoutException expected) {
            verify(request).cancel();
        }
    }

    @Test
    public void engineRedirectPinsManifestEvenIfTheFinalResponseIsMultiplexed() throws Exception {
        ManifestConcurrency policy = new ManifestConcurrency(false, 5000);
        try {
            Request original = download(FILE_URL).newBuilder().tag(ManifestConcurrency.class, policy).build();
            HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(
                FILE_URL,
                null,
                new HttpEngineTransport.Liveness(),
                Http3.STALL_MS,
                original
            );
            UrlRequest request = mock(UrlRequest.class);
            call.start(request);
            for (int i = 0; i < ManifestConcurrency.MULTIPLEXED_PROBE_RESPONSES; i++) policy.observe(Protocol.HTTP_2);
            assertEquals(256, policy.limit());
            call.onRedirectReceived(request, info(), "https://edge.example.net/file");
            verify(request).followRedirect();
            assertEquals(32, policy.limit());
            UrlResponseInfo storage = info();
            when(storage.getNegotiatedProtocol()).thenReturn("h2");
            call.onResponseStarted(request, storage);
            policy.observe(Http3.protocolFor(call.awaitResponse(1000).getNegotiatedProtocol()));
            for (int i = 0; i < ManifestConcurrency.MULTIPLEXED_PROBE_RESPONSES; i++) policy.observe(Protocol.HTTP_2);
            assertEquals(32, policy.limit());
        } finally {
            policy.executor().shutdownNow();
        }
    }

    @Test
    public void engineCallBlocksRedirectsTheUpdaterWouldRefuse() throws Exception {
        DownloadService.setHttpsOnly(true);
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null);
        UrlRequest request = mock(UrlRequest.class);
        UrlResponseInfo info = info();
        doAnswer((invocation) -> {
            call.onCanceled(request, info);
            return null;
        })
            .when(request)
            .cancel();
        call.start(request);
        call.onRedirectReceived(request, info, "http://evil.example/bundle.zip");
        verify(request, never()).followRedirect();
        try {
            call.awaitResponse(1000);
            fail("expected the redirect to be refused");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("httpsOnly"));
        }

        HttpEngineTransport.EngineCall allowed = new HttpEngineTransport.EngineCall(FILE_URL, null);
        UrlRequest allowedRequest = mock(UrlRequest.class);
        allowed.start(allowedRequest);
        allowed.onRedirectReceived(allowedRequest, info, "https://cdn2.example.com/bundle.zip");
        verify(allowedRequest).followRedirect();
    }

    @Test
    public void closingTheBodyEarlyCancelsTheRequest() throws Exception {
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null);
        UrlRequest request = mock(UrlRequest.class);
        UrlResponseInfo info = info();
        call.start(request);
        call.onResponseStarted(request, info);
        call.awaitResponse(1000);
        call.bodyStream(1000).close();
        verify(request).cancel();
    }

    @Test
    public void engineFailuresSurfaceAsIOExceptions() throws Exception {
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null);
        UrlRequest request = mock(UrlRequest.class);
        UrlResponseInfo info = info();
        AtomicReference<ByteBuffer> pending = new AtomicReference<>();
        doAnswer((invocation) -> {
            pending.set(invocation.getArgument(0));
            call.onFailed(request, info, mock(android.net.http.HttpException.class));
            return null;
        })
            .when(request)
            .read(any(ByteBuffer.class));
        call.start(request);
        call.onResponseStarted(request, info);
        call.awaitResponse(1000);
        try (InputStream body = call.bodyStream(1000)) {
            body.read();
            fail("expected the failure to propagate");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().startsWith("HttpEngine request failed"));
        }
        assertNotNull(pending.get());
    }

    @Test
    public void engineNetworkErrorsKeepTheDownloadRetryContract() {
        int[] retryable = {
            android.net.http.NetworkException.ERROR_CONNECTION_RESET,
            android.net.http.NetworkException.ERROR_CONNECTION_CLOSED,
            android.net.http.NetworkException.ERROR_NETWORK_CHANGED,
            android.net.http.NetworkException.ERROR_INTERNET_DISCONNECTED,
            android.net.http.NetworkException.ERROR_ADDRESS_UNREACHABLE,
            android.net.http.NetworkException.ERROR_QUIC_PROTOCOL_FAILED,
            android.net.http.NetworkException.ERROR_TIMED_OUT,
            android.net.http.NetworkException.ERROR_CONNECTION_TIMED_OUT,
            android.net.http.NetworkException.ERROR_CONNECTION_REFUSED,
            android.net.http.NetworkException.ERROR_HOSTNAME_NOT_RESOLVED
        };
        for (int code : retryable) {
            IOException mapped = HttpEngineTransport.networkError(code, "net error " + code, null);
            assertTrue("code " + code + " -> " + mapped, DownloadService.isRetryableManifestError(mapped));
        }
        assertTrue(
            HttpEngineTransport.networkError(android.net.http.NetworkException.ERROR_TIMED_OUT, "t", null) instanceof SocketTimeoutException
        );
        assertTrue(
            HttpEngineTransport.networkError(android.net.http.NetworkException.ERROR_HOSTNAME_NOT_RESOLVED, "h", null) instanceof
                java.net.UnknownHostException
        );
        // TLS failures and anything else the engine reports as ERROR_OTHER are not retried.
        assertFalse(
            DownloadService.isRetryableManifestError(
                HttpEngineTransport.networkError(android.net.http.NetworkException.ERROR_OTHER, "cert", null)
            )
        );
    }

    @Test
    public void connectionResetAfterPartialProgressIsRetryable() throws Exception {
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null);
        UrlRequest request = mock(UrlRequest.class);
        UrlResponseInfo info = info();
        android.net.http.NetworkException reset = mock(android.net.http.NetworkException.class);
        when(reset.getErrorCode()).thenReturn(android.net.http.NetworkException.ERROR_CONNECTION_RESET);
        when(reset.getMessage()).thenReturn("net::ERR_CONNECTION_RESET");
        AtomicInteger reads = new AtomicInteger();
        doAnswer((invocation) -> {
            ByteBuffer buffer = invocation.getArgument(0);
            if (reads.getAndIncrement() == 0) {
                buffer.put("partial".getBytes(StandardCharsets.UTF_8));
                call.onReadCompleted(request, info, buffer);
            } else {
                call.onFailed(request, info, reset);
            }
            return null;
        })
            .when(request)
            .read(any(ByteBuffer.class));
        call.start(request);
        call.onResponseStarted(request, info);
        call.awaitResponse(1000);
        InputStream body = call.bodyStream(1000);
        byte[] first = new byte[7];
        assertEquals(7, body.read(first, 0, 7));
        assertEquals("partial", new String(first, StandardCharsets.UTF_8));
        try {
            body.read();
            fail("expected the reset to propagate");
        } catch (IOException expected) {
            assertTrue(expected instanceof java.net.SocketException);
            assertTrue(DownloadService.isRetryableManifestError(expected));
            assertSame(reset, expected.getCause());
        }
    }

    private DownloadService worker(androidx.work.Data input) {
        androidx.work.WorkerParameters params = mock(androidx.work.WorkerParameters.class);
        when(params.getInputData()).thenReturn(input);
        return new DownloadService(context, params);
    }

    @Test
    public void resumedWorkerRestoresTheHttp3OptionSavedWithTheJob() {
        // Engine already set up, so doWork's init() does not try to build a real HttpEngine.
        initWith(34, 0);
        androidx.work.Data disabled = new androidx.work.Data.Builder()
            .putBoolean(DownloadService.IS_MANIFEST, true)
            .putBoolean(DownloadService.HTTP3, false)
            .build();
        // Fresh process, no config loaded yet: the saved value applies.
        worker(disabled).doWork();
        assertFalse(Http3.isEnabled());

        // Jobs saved by an older plugin version have no http3 key: keep the current value.
        Http3.resetForTest();
        initWith(34, 0);
        worker(new androidx.work.Data.Builder().putBoolean(DownloadService.IS_MANIFEST, true).build()).doWork();
        assertTrue(Http3.isEnabled());
    }

    @Test
    public void loadedConfigWinsOverAStaleJobValue() {
        initWith(34, 0);
        // Plugin load read http3: false, then a job saved before the app update (http3 true) runs.
        Http3.setEnabled(false);
        androidx.work.Data staleEnabled = new androidx.work.Data.Builder()
            .putBoolean(DownloadService.IS_MANIFEST, true)
            .putBoolean(DownloadService.HTTP3, true)
            .build();
        worker(staleEnabled).doWork();
        assertFalse(Http3.isEnabled());

        // And the other way round.
        Http3.setEnabled(true);
        worker(
            new androidx.work.Data.Builder().putBoolean(DownloadService.IS_MANIFEST, true).putBoolean(DownloadService.HTTP3, false).build()
        ).doWork();
        assertTrue(Http3.isEnabled());
    }

    // Stall guard: HttpEngine's QUIC session can go silent mid-burst and the engine only notices after 6 to 40 s.
    // These tests run on a fake clock: each wait advances it by the poll slice, so no outcome depends on how the
    // test thread is scheduled.

    /** Fake time: a wait with nothing queued advances the clock by its whole slice, then runs {@link #onWait}. */
    private static final class FakeClock implements HttpEngineTransport.Clock {

        private final AtomicLong now = new AtomicLong(System.nanoTime());
        private final long origin = now.get();
        private volatile Runnable onWait = () -> {};

        @Override
        public long nanoTime() {
            return now.get();
        }

        @Override
        public Object poll(BlockingQueue<Object> events, long timeoutMs) {
            Object event = events.poll();
            if (event != null) {
                return event;
            }
            advance(timeoutMs);
            onWait.run();
            return events.poll();
        }

        void advance(long ms) {
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(ms));
        }

        long elapsedMs() {
            return TimeUnit.NANOSECONDS.toMillis(now.get() - origin);
        }
    }

    @Test
    public void busyEngineThatGoesSilentStallsWithinTheWindowAndCancels() throws Exception {
        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        liveness.mark(HOST);
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL + "?token=secret", null, liveness, 100);
        UrlRequest request = mock(UrlRequest.class);
        call.start(request);
        try {
            call.awaitResponse(10_000);
            fail("expected a stall");
        } catch (Http3.EngineStalledException expected) {
            long elapsedMs = clock.elapsedMs();
            assertTrue("stall seen after " + elapsedMs + " ms", elapsedMs >= 100 && elapsedMs <= 150);
            assertTrue(expected.getMessage().contains("cdn.example.com"));
            assertFalse("signed query must not reach the logs", expected.getMessage().contains("secret"));
            assertFalse(expected.getMessage().contains("/files/main.js"));
            verify(request).cancel();
        }
    }

    @Test
    public void firstRequestOnANewEngineKeepsTheNormalTimeout() throws Exception {
        FakeClock clock = new FakeClock();
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(
            FILE_URL + "?token=secret",
            null,
            new HttpEngineTransport.Liveness(clock),
            100
        );
        UrlRequest request = mock(UrlRequest.class);
        call.start(request);
        try {
            call.awaitResponse(500);
            fail("expected a timeout");
        } catch (SocketTimeoutException expected) {
            assertFalse("the first handshake of a process is not a stall", expected instanceof Http3.EngineStalledException);
            assertTrue(clock.elapsedMs() >= 500);
            assertFalse("signed query must not reach the logs", expected.getMessage().contains("secret"));
        }
    }

    @Test
    public void loneRequestAfterAQuietPeriodKeepsTheNormalTimeout() throws Exception {
        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        liveness.mark(HOST);
        clock.advance(250);
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 100);
        UrlRequest request = mock(UrlRequest.class);
        call.start(request);
        try {
            call.awaitResponse(500);
            fail("expected a timeout");
        } catch (SocketTimeoutException expected) {
            assertFalse("a slow first handshake is not a stall", expected instanceof Http3.EngineStalledException);
        }
    }

    @Test
    public void slowHandshakeToANewHostIsNotAStallWhileTheEngineWasBusy() throws Exception {
        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        // The engine was just busy on another host, then a download to a new CDN host waits on its handshake.
        liveness.mark(API);
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 100);
        UrlRequest request = mock(UrlRequest.class);
        call.start(request);
        try {
            call.awaitResponse(500);
            fail("expected a timeout");
        } catch (SocketTimeoutException expected) {
            assertFalse("connection setup to a new host is not an engine stall", expected instanceof Http3.EngineStalledException);
            assertTrue(clock.elapsedMs() >= 500);
        }
        assertFalse("a slow new connection must not turn HTTP/3 off for every download", Http3.isSuspended(clock.nanoTime()));
    }

    @Test
    public void redirectToANewHostDisarmsTheHeaderStall() throws Exception {
        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        liveness.mark(HOST);
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 100);
        UrlRequest request = mock(UrlRequest.class);
        call.start(request);
        // The warm host answers with a redirect to a host the engine has not reached yet.
        call.onRedirectReceived(request, info(), "https://edge.example.net/1.0.0/files/main.js");
        verify(request).followRedirect();
        try {
            call.awaitResponse(500);
            fail("expected a timeout");
        } catch (SocketTimeoutException expected) {
            assertFalse("the redirect target is still setting up its connection", expected instanceof Http3.EngineStalledException);
        }
    }

    @Test
    public void redirectToAnotherPortOfAWarmHostDisarmsTheHeaderStall() throws Exception {
        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        liveness.mark(HOST);
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 100);
        UrlRequest request = mock(UrlRequest.class);
        call.start(request);
        // Same host, new port: the engine has never connected there, so its handshake gets the normal header budget.
        call.onRedirectReceived(request, info(), "https://cdn.example.com:8443/1.0.0/files/main.js");
        verify(request).followRedirect();
        try {
            call.awaitResponse(500);
            fail("expected a timeout");
        } catch (SocketTimeoutException expected) {
            assertFalse("a new port is a new connection, not an engine stall", expected instanceof Http3.EngineStalledException);
        }
        assertFalse(Http3.isSuspended(clock.nanoTime()));
    }

    @Test
    public void redirectToAHostThatWentQuietBeforeTheRedirectKeepsTheNormalTimeout() throws Exception {
        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 500);
        UrlRequest request = mock(UrlRequest.class);
        long waitStart = clock.elapsedMs();
        AtomicBoolean markedTarget = new AtomicBoolean();
        AtomicBoolean redirected = new AtomicBoolean();
        // Another request reaches the target early in this wait; the redirect to it only comes 900 ms later.
        clock.onWait = () -> {
            long elapsed = clock.elapsedMs() - waitStart;
            if (elapsed >= 100 && markedTarget.compareAndSet(false, true)) {
                liveness.mark(EDGE);
            }
            if (elapsed >= 1000 && redirected.compareAndSet(false, true)) {
                call.onRedirectReceived(request, info(), "https://edge.example.net/1.0.0/files/main.js");
            }
        };
        call.start(request);
        try {
            call.awaitResponse(3000);
            fail("expected a timeout");
        } catch (SocketTimeoutException expected) {
            assertTrue("the redirect happened during the wait", redirected.get());
            assertFalse(
                "a target quiet for longer than the stall window before the redirect is cold",
                expected instanceof Http3.EngineStalledException
            );
        }
        assertFalse(Http3.isSuspended(clock.nanoTime()));
    }

    @Test
    public void coldRedirectTargetThatAnswersOnceDuringItsWaitKeepsTheNormalTimeout() throws Exception {
        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 500);
        UrlRequest request = mock(UrlRequest.class);
        long waitStart = clock.elapsedMs();
        AtomicBoolean redirected = new AtomicBoolean();
        AtomicBoolean markedTarget = new AtomicBoolean();
        // The target was never reached before the redirect; one callback for it arrives after the hop starts, then
        // everything goes quiet for longer than the stall window.
        clock.onWait = () -> {
            long elapsed = clock.elapsedMs() - waitStart;
            if (elapsed >= 100 && redirected.compareAndSet(false, true)) {
                call.onRedirectReceived(request, info(), "https://edge.example.net/1.0.0/files/main.js");
            }
            if (elapsed >= 200 && markedTarget.compareAndSet(false, true)) {
                liveness.mark(EDGE);
            }
        };
        call.start(request);
        try {
            call.awaitResponse(3000);
            fail("expected a timeout");
        } catch (SocketTimeoutException expected) {
            assertTrue("the target was marked after its hop started", markedTarget.get());
            assertFalse("a cold hop stays cold for its whole wait", expected instanceof Http3.EngineStalledException);
        }
        assertFalse(Http3.isSuspended(clock.nanoTime()));
    }

    @Test
    public void coldRedirectBeforeTheWaitStaysColdWhenTheTargetAnswersBeforeTheWait() throws Exception {
        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 500);
        UrlRequest request = mock(UrlRequest.class);
        call.start(request);
        // The redirect reaches a target never seen before; another request reaches it 50 ms later, and the header
        // wait only starts 100 ms after the redirect.
        clock.advance(100);
        call.onRedirectReceived(request, info(), "https://edge.example.net/1.0.0/files/main.js");
        clock.advance(50);
        liveness.mark(EDGE);
        clock.advance(50);
        try {
            call.awaitResponse(3000);
            fail("expected a timeout");
        } catch (SocketTimeoutException expected) {
            assertFalse("the redirect-time verdict stays cold", expected instanceof Http3.EngineStalledException);
        }
        assertFalse(Http3.isSuspended(clock.nanoTime()));
    }

    @Test
    public void warmFirstHopStaysWarmWhenAnotherRequestOnTheHostAnswersAsTheWaitStarts() throws Exception {
        FakeClock fake = new FakeClock();
        AtomicReference<Runnable> onNextNanoTime = new AtomicReference<>();
        // Runs a hook right after reading the time that becomes the wait start, like a racing callback thread.
        HttpEngineTransport.Clock clock = new HttpEngineTransport.Clock() {
            @Override
            public long nanoTime() {
                long now = fake.nanoTime();
                Runnable hook = onNextNanoTime.getAndSet(null);
                if (hook != null) {
                    hook.run();
                }
                return now;
            }

            @Override
            public Object poll(BlockingQueue<Object> events, long timeoutMs) {
                return fake.poll(events, timeoutMs);
            }
        };
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        // The host answered 100 ms before this wait: the first hop is warm.
        liveness.mark(HOST);
        fake.advance(100);
        AtomicReference<Thread> racerRef = new AtomicReference<>();
        AtomicBoolean heldMonitor = new AtomicBoolean();
        AtomicBoolean racerBlocked = new AtomicBoolean();
        AtomicBoolean published = new AtomicBoolean();
        AtomicBoolean publishedBeforeFirstStallPoll = new AtomicBoolean();
        AtomicBoolean barrierPassed = new AtomicBoolean();
        // Barrier between releasing the initial monitor and the first stall poll: the cancel check runs there, outside
        // the monitor. Let the racer publish first, so a verdict deferred to that poll would see its mark and go cold.
        okhttp3.Call gate = mock(okhttp3.Call.class);
        when(gate.isCanceled()).thenAnswer((invocation) -> {
            if (barrierPassed.compareAndSet(false, true)) {
                Thread racer = racerRef.get();
                if (racer != null) {
                    racer.join(5000);
                }
                publishedBeforeFirstStallPoll.set(published.get());
            }
            return false;
        });
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, gate, liveness, 500);
        HttpEngineTransport.EngineCall other = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 500);
        call.start(mock(UrlRequest.class));
        UrlRequest otherRequest = mock(UrlRequest.class);
        UrlResponseInfo otherInfo = info();
        onNextNanoTime.set(() -> {
            // The wait start is read while next() holds the liveness monitor.
            heldMonitor.set(Thread.holdsLock(liveness));
            // Another request on the same host publishes 1 ms after the wait start was read.
            Thread racer = new Thread(() -> {
                fake.advance(1);
                other.onResponseStarted(otherRequest, otherInfo);
                published.set(true);
            });
            racerRef.set(racer);
            racer.start();
            // Wait until the racer is parked on the monitor, so its callback is ordered after the wait start.
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (racer.getState() != Thread.State.BLOCKED && racer.isAlive() && System.nanoTime() - until < 0) {
                Thread.onSpinWait();
            }
            racerBlocked.set(racer.getState() == Thread.State.BLOCKED);
        });
        try {
            call.awaitResponse(3000);
            fail("expected a timeout");
        } catch (SocketTimeoutException expected) {
            assertTrue("the warm verdict uses activity from before the wait", expected instanceof Http3.EngineStalledException);
        }
        assertTrue("the wait start is read under the liveness monitor", heldMonitor.get());
        assertTrue("the racing callback waited for the monitor", racerBlocked.get());
        assertTrue("the racing callback published before the first stall poll", publishedBeforeFirstStallPoll.get());
        Thread racer = racerRef.get();
        racer.join(5000);
        assertFalse(racer.isAlive());
        assertTrue("the racing callback published once the monitor was released", published.get());
    }

    @Test
    public void coldFirstHopThatAnswersOnceDuringItsWaitKeepsTheNormalTimeout() throws Exception {
        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 500);
        UrlRequest request = mock(UrlRequest.class);
        long waitStart = clock.elapsedMs();
        AtomicBoolean marked = new AtomicBoolean();
        clock.onWait = () -> {
            if (clock.elapsedMs() - waitStart >= 100 && marked.compareAndSet(false, true)) {
                liveness.mark(HOST);
            }
        };
        call.start(request);
        try {
            call.awaitResponse(3000);
            fail("expected a timeout");
        } catch (SocketTimeoutException expected) {
            assertTrue(marked.get());
            assertFalse("activity after the wait began does not make the first hop warm", expected instanceof Http3.EngineStalledException);
        }
        assertFalse(Http3.isSuspended(clock.nanoTime()));
    }

    @Test
    public void progressOnOtherRequestsKeepsAWaitingRequestOnTheEngine() throws Exception {
        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        liveness.mark(HOST);
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 100);
        UrlRequest request = mock(UrlRequest.class);
        UrlResponseInfo info = info();
        long waitStart = clock.elapsedMs();
        // Other requests make progress on every wait, then this one gets its headers well past the stall window.
        clock.onWait = () -> {
            liveness.mark(HOST);
            if (clock.elapsedMs() - waitStart >= 400) {
                call.onResponseStarted(request, info);
            }
        };
        call.start(request);
        assertSame(info, call.awaitResponse(5000));
        verify(request, never()).cancel();
    }

    @Test
    public void headersQueuedBeforeALatePollAreNotDroppedAsAStall() throws Exception {
        FakeClock clock = new FakeClock();
        AtomicReference<HttpEngineTransport.EngineCall> holder = new AtomicReference<>();
        UrlRequest request = mock(UrlRequest.class);
        UrlResponseInfo info = info();
        // The wait times out empty, the headers callback lands right after, and the waiting thread only resumes
        // well past the stall window (a GC or scheduling pause).
        HttpEngineTransport.Clock racy = new HttpEngineTransport.Clock() {
            private boolean raced;

            @Override
            public long nanoTime() {
                return clock.nanoTime();
            }

            @Override
            public Object poll(BlockingQueue<Object> events, long timeoutMs) {
                if (!raced) {
                    raced = true;
                    clock.advance(timeoutMs);
                    holder.get().onResponseStarted(request, info);
                    clock.advance(300);
                    return null;
                }
                return clock.poll(events, timeoutMs);
            }
        };
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(racy);
        liveness.mark(HOST);
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 100);
        holder.set(call);
        call.start(request);
        assertSame(info, call.awaitResponse(10_000));
        verify(request, never()).cancel();
    }

    @Test
    public void aDelayedBodyTimeoutNeverShortensALaterStallCooldown() {
        long cooldown = TimeUnit.MILLISECONDS.toNanos(Http3.STALL_COOLDOWN_MS);
        long bodyTimeoutSample = 1_000_000_000L;
        long stallAt = bodyTimeoutSample + TimeUnit.SECONDS.toNanos(5);
        // The confirmed stall writes first; the body timeout sampled its clock earlier but writes afterwards.
        Http3.suspendAfterStall(stallAt);
        Http3.suspendAfterBodyTimeout(bodyTimeoutSample);
        long afterEarlierDeadline = bodyTimeoutSample + cooldown + 1;
        assertTrue("new downloads keep the later cooldown", Http3.isSuspended(afterEarlierDeadline));
        assertTrue(Http3.isStallConfirmed(afterEarlierDeadline));
        assertFalse(Http3.isSuspended(stallAt + cooldown));
        // A later body timeout still extends the reroute window without confirming a stall.
        Http3.suspendAfterBodyTimeout(stallAt + cooldown);
        assertTrue(Http3.isSuspended(stallAt + cooldown + 1));
        assertFalse(Http3.isStallConfirmed(stallAt + cooldown + 1));
    }

    @Test
    public void bodyReadsOnlyTripOnceAStallIsConfirmed() throws Exception {
        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        UrlRequest request = mock(UrlRequest.class);
        UrlResponseInfo info = info();

        HttpEngineTransport.EngineCall slow = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 100);
        slow.start(request);
        slow.onResponseStarted(request, info);
        slow.awaitResponse(1000);
        assertFalse(Http3.isSuspended(clock.nanoTime()));
        try (InputStream body = slow.bodyStream(400)) {
            body.read();
            fail("expected the read timeout");
        } catch (SocketTimeoutException expected) {
            assertFalse("a slow body alone is not a stall", expected instanceof Http3.EngineStalledException);
            assertTrue(clock.elapsedMs() >= 400);
            verify(request).cancel();
        }
        // The read timeout moves the caller's retry to OkHttp instead of the same engine.
        assertTrue("a body read timeout skips the engine for the cooldown", Http3.isSuspended(clock.nanoTime()));
        assertFalse(Http3.shouldUseEngine(Http3.markDownload(new Request.Builder().url(FILE_URL)).build()));
        assertFalse("one slow body is not a confirmed engine stall", Http3.isStallConfirmed(clock.nanoTime()));

        // Another body already on the engine keeps its full read timeout after that ordinary timeout.
        HttpEngineTransport.EngineCall other = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 100);
        UrlRequest otherRequest = mock(UrlRequest.class);
        other.start(otherRequest);
        other.onResponseStarted(otherRequest, info);
        other.awaitResponse(1000);
        long otherStart = clock.elapsedMs();
        try (InputStream body = other.bodyStream(400)) {
            body.read();
            fail("expected the read timeout");
        } catch (SocketTimeoutException expected) {
            assertFalse("no early stall without a confirmed one", expected instanceof Http3.EngineStalledException);
            assertTrue(clock.elapsedMs() - otherStart >= 400);
        }

        // After a confirmed stall, a body on a silent engine trips the stall window instead of the full read timeout.
        Http3.suspendAfterStall(clock.nanoTime());
        assertTrue(Http3.isStallConfirmed(clock.nanoTime()));
        HttpEngineTransport.EngineCall stuck = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 100);
        UrlRequest stuckRequest = mock(UrlRequest.class);
        stuck.start(stuckRequest);
        stuck.onResponseStarted(stuckRequest, info);
        stuck.awaitResponse(1000);
        long before = clock.elapsedMs();
        try (InputStream body = stuck.bodyStream(10_000)) {
            body.read();
            fail("expected a stall");
        } catch (Http3.EngineStalledException expected) {
            assertTrue(clock.elapsedMs() - before < 1000);
            assertTrue(DownloadService.isRetryableManifestError(expected));
        }
    }

    @Test
    public void stalledEngineMovesTheDownloadToOkHttpAndCoolsDown() throws Exception {
        AtomicInteger engineCalls = new AtomicInteger();
        Http3.init(context, null, 34, 0, (ctx, logger) -> (request, connectTimeoutMs, readTimeoutMs, call) -> {
            engineCalls.incrementAndGet();
            throw new Http3.EngineStalledException("no progress");
        });
        AtomicInteger okHttp = new AtomicInteger();
        Response first = intercept(download(FILE_URL), okHttp);
        assertEquals(Protocol.HTTP_2, first.protocol());
        assertEquals(1, engineCalls.get());
        assertEquals(1, okHttp.get());
        assertTrue(Http3.isSuspended(System.nanoTime()));
        assertTrue("an engine stall is confirmed", Http3.isStallConfirmed(System.nanoTime()));

        Response second = intercept(download(FILE_URL), okHttp);
        assertEquals("cooldown skips the engine", 1, engineCalls.get());
        assertEquals(2, okHttp.get());
        assertEquals(Protocol.HTTP_2, second.protocol());
        long later = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Http3.STALL_COOLDOWN_MS + 1);
        assertFalse("the engine is used again after the cooldown", Http3.isSuspended(later));
    }

    @Test
    public void headerTimeoutOnAColdHostRetriesOnOkHttpWithoutSuspendingTheEngine() throws Exception {
        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        liveness.mark(API);
        HttpEngineTransport.EngineCall cold = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 100);
        cold.start(mock(UrlRequest.class));
        try {
            cold.awaitResponse(500);
            fail("expected a header timeout");
        } catch (Http3.EngineHeaderTimeoutException expected) {
            assertTrue(clock.elapsedMs() >= 500);
        }

        AtomicInteger engineCalls = new AtomicInteger();
        Http3.init(context, null, 34, 0, (ctx, logger) -> (request, connectTimeoutMs, readTimeoutMs, call) -> {
            engineCalls.incrementAndGet();
            throw HttpEngineTransport.networkError(android.net.http.NetworkException.ERROR_CONNECTION_TIMED_OUT, "no headers", null);
        });
        AtomicInteger okHttp = new AtomicInteger();
        Response first = intercept(download(FILE_URL), okHttp);
        assertEquals(Protocol.HTTP_2, first.protocol());
        assertEquals(1, engineCalls.get());
        assertEquals(1, okHttp.get());
        assertFalse("a cold host timeout must not turn HTTP/3 off for every download", Http3.isSuspended(System.nanoTime()));

        intercept(download(FILE_URL), okHttp);
        assertEquals("the next download still tries the engine", 2, engineCalls.get());
    }

    @Test
    public void headerWaitBudgetAddsTheTimeoutsAndCapsAtTenMinutes() {
        assertEquals(15_000, HttpEngineTransport.headerWaitBudgetMs(5_000, 10_000));
        assertEquals("two 360 s timeouts must not wait 720 s", 600_000, HttpEngineTransport.headerWaitBudgetMs(360_000, 360_000));
        assertEquals(600_000, HttpEngineTransport.headerWaitBudgetMs(600_000, 1));
        assertEquals(600_000, HttpEngineTransport.headerWaitBudgetMs(Integer.MAX_VALUE, Integer.MAX_VALUE));
        assertEquals("0 keeps meaning no timeout, like OkHttp", 0, HttpEngineTransport.headerWaitBudgetMs(0, 10_000));
        assertEquals(0, HttpEngineTransport.headerWaitBudgetMs(10_000, 0));
    }

    @Test
    public void bodyReadTimeoutIsCappedAtTenMinutes() {
        assertEquals(20_000, HttpEngineTransport.bodyReadTimeoutMs(20_000));
        assertEquals(600_000, HttpEngineTransport.bodyReadTimeoutMs(600_000));
        assertEquals("a 900 s responseTimeout must not wait 900 s per chunk", 600_000, HttpEngineTransport.bodyReadTimeoutMs(900_000));
        assertEquals(600_000, HttpEngineTransport.bodyReadTimeoutMs(Integer.MAX_VALUE));
        assertEquals("0 keeps meaning no timeout, like OkHttp", 0, HttpEngineTransport.bodyReadTimeoutMs(0));
    }

    @Test
    public void bodyStreamPoolsAndReusesDirectReadBufferWithoutDoubleReturn() throws Exception {
        HttpEngineTransport.clearReadBufferPoolForTest();
        AtomicReference<ByteBuffer> firstBuffer = new AtomicReference<>();
        AtomicReference<ByteBuffer> secondBuffer = new AtomicReference<>();

        for (int run = 0; run < 2; run++) {
            AtomicReference<ByteBuffer> capture = run == 0 ? firstBuffer : secondBuffer;
            HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null);
            UrlRequest request = mock(UrlRequest.class);
            UrlResponseInfo info = info();
            AtomicInteger reads = new AtomicInteger();
            doAnswer((invocation) -> {
                ByteBuffer buf = invocation.getArgument(0);
                capture.compareAndSet(null, buf);
                if (reads.getAndIncrement() == 0) {
                    buf.put("ok".getBytes(StandardCharsets.UTF_8));
                    call.onReadCompleted(request, info, buf);
                } else {
                    call.onSucceeded(request, info);
                }
                return null;
            })
                .when(request)
                .read(any(ByteBuffer.class));

            call.start(request);
            call.onResponseStarted(request, info);
            call.awaitResponse(1000);
            InputStream body = call.bodyStream(1000);
            assertEquals("ok", new String(body.readAllBytes(), StandardCharsets.UTF_8));
            assertEquals("reading again after EOF still returns -1", -1, body.read());
            assertEquals("buffer returned to pool at EOF", 1, HttpEngineTransport.readBufferPoolSizeForTest());
            body.close();
            body.close();
            assertEquals("closing repeatedly must never double-return the buffer", 1, HttpEngineTransport.readBufferPoolSizeForTest());
        }

        assertNotNull(firstBuffer.get());
        assertTrue(firstBuffer.get().isDirect());
        assertSame("second stream must reuse the pooled DirectByteBuffer", firstBuffer.get(), secondBuffer.get());
    }

    @Test
    public void readBufferPoolEnforcesCapacityCapAndRejectsInvalidBuffers() {
        HttpEngineTransport.clearReadBufferPoolForTest();
        List<ByteBuffer> acquired = new ArrayList<>();
        for (int i = 0; i < HttpEngineTransport.READ_BUFFER_POOL_MAX + 6; i++) {
            acquired.add(HttpEngineTransport.acquireReadBuffer());
        }
        assertEquals(0, HttpEngineTransport.readBufferPoolSizeForTest());
        for (ByteBuffer buf : acquired) {
            HttpEngineTransport.releaseReadBuffer(buf);
        }
        assertEquals(HttpEngineTransport.READ_BUFFER_POOL_MAX, HttpEngineTransport.readBufferPoolSizeForTest());

        HttpEngineTransport.clearReadBufferPoolForTest();
        HttpEngineTransport.releaseReadBuffer(null);
        HttpEngineTransport.releaseReadBuffer(ByteBuffer.allocate(32 * 1024));
        HttpEngineTransport.releaseReadBuffer(ByteBuffer.allocateDirect(1024));
        assertEquals(0, HttpEngineTransport.readBufferPoolSizeForTest());
    }

    @Test
    public void closingStreamWhileReadIsInFlightDoesNotReturnBufferToPool() throws Exception {
        HttpEngineTransport.clearReadBufferPoolForTest();
        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 100);
        UrlRequest request = mock(UrlRequest.class);
        UrlResponseInfo info = info();
        AtomicReference<ByteBuffer> inFlightBuf = new AtomicReference<>();
        // Simulate HttpEngine holding onto the buffer without invoking any callback before timeout/close.
        doAnswer((invocation) -> {
            inFlightBuf.set(invocation.getArgument(0));
            return null;
        })
            .when(request)
            .read(any(ByteBuffer.class));

        call.start(request);
        call.onResponseStarted(request, info);
        call.awaitResponse(1000);
        try (InputStream body = call.bodyStream(200)) {
            body.read();
            fail("expected read timeout while callback is still in flight");
        } catch (SocketTimeoutException expected) {
            // Expected timeout while UrlRequest.read(buffer) is still in flight.
        }
        assertNotNull(inFlightBuf.get());
        assertEquals(
            "buffer still owned by an in-flight UrlRequest.read() must not be pooled",
            0,
            HttpEngineTransport.readBufferPoolSizeForTest()
        );
        verify(request).cancel();
    }

    @Test
    public void readAfterNextThrowsNeverReturnsStalePooledBytes() throws Exception {
        HttpEngineTransport.clearReadBufferPoolForTest();

        // Prime the pool with a DirectByteBuffer containing bytes from an earlier response.
        ByteBuffer primed = HttpEngineTransport.acquireReadBuffer();
        primed.put("STALE_OTHER_RESPONSE".getBytes(StandardCharsets.UTF_8));
        HttpEngineTransport.releaseReadBuffer(primed);
        assertEquals(1, HttpEngineTransport.readBufferPoolSizeForTest());

        FakeClock clock = new FakeClock();
        HttpEngineTransport.Liveness liveness = new HttpEngineTransport.Liveness(clock);
        Http3.suspendAfterStall(clock.nanoTime());
        HttpEngineTransport.EngineCall call = new HttpEngineTransport.EngineCall(FILE_URL, null, liveness, 100);
        UrlRequest request = mock(UrlRequest.class);
        UrlResponseInfo info = info();
        AtomicReference<ByteBuffer> seenBuffer = new AtomicReference<>();
        doAnswer((invocation) -> {
            seenBuffer.set(invocation.getArgument(0));
            return null;
        })
            .when(request)
            .read(any(ByteBuffer.class));

        call.start(request);
        call.onResponseStarted(request, info);
        call.awaitResponse(1000);
        try (InputStream body = call.bodyStream(10_000)) {
            try {
                body.read();
                fail("expected stall exception from next()");
            } catch (Http3.EngineStalledException expected) {
                // Expected stall while read is in flight.
            }
            assertSame("stream acquired the primed pooled buffer", primed, seenBuffer.get());
            assertEquals("no readable bytes after next() throws", 0, body.available());
            assertEquals("in-flight buffer was detached, not pooled", 0, HttpEngineTransport.readBufferPoolSizeForTest());
            byte[] probe = new byte[32];
            try {
                int n = body.read(probe, 0, probe.length);
                fail("subsequent read must fail instead of returning " + n + " stale bytes");
            } catch (Http3.EngineStalledException expected) {
                // Subsequent read replays the terminal error instead of returning stale bytes.
            }
        }
        assertEquals(0, HttpEngineTransport.readBufferPoolSizeForTest());
    }
}
