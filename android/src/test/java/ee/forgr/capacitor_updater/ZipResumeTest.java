package ee.forgr.capacitor_updater;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import androidx.work.Data;
import com.google.common.util.concurrent.ListenableFuture;
import java.io.*;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.Request;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE)
public class ZipResumeTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private File cacheDownloadsDir;

    @Before
    public void setUp() {
        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(new Logger("zip-resume-test"));
        CryptoCipher.setLogger(new Logger("zip-resume-test"));
        DownloadService.zipInlineRetryBaseDelayMs = 0L;
        DownloadService.zipInlineRetryMaxRetries = DownloadService.MAX_ZIP_INLINE_RETRIES;
        DownloadService.zipUsableSpaceProvider = null;
        DownloadService.zipCallFactoryOverride = null;
        cacheDownloadsDir = new File(RuntimeEnvironment.getApplication().getCacheDir(), "capgo_downloads");
        clearZipPartials(cacheDownloadsDir);
    }

    @After
    public void tearDown() {
        DownloadService.setHttpsOnly(true);
        DownloadService.zipInlineRetryBaseDelayMs = DownloadService.ZIP_INLINE_RETRY_BASE_DELAY_MS;
        DownloadService.zipInlineRetryMaxRetries = DownloadService.MAX_ZIP_INLINE_RETRIES;
        DownloadService.zipUsableSpaceProvider = null;
        DownloadService.zipCallFactoryOverride = null;
        clearZipPartials(cacheDownloadsDir);
    }

    private static void clearZipPartials(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] files = dir.listFiles((d, name) -> DownloadService.isZipPartialFileName(name));
        if (files != null) {
            for (File f : files) {
                f.delete();
            }
        }
    }

    private static List<File> listZipPartialTmpFiles(File dir) {
        if (dir == null || !dir.isDirectory()) return Collections.emptyList();
        File[] files = dir.listFiles(
            (d, name) -> name.startsWith(DownloadService.ZIP_PARTIAL_PREFIX) && name.endsWith(DownloadService.ZIP_PARTIAL_SUFFIX)
        );
        return files == null ? Collections.emptyList() : Arrays.asList(files);
    }

    private static byte[] patternPayload(int size, long seed) {
        byte[] out = new byte[size];
        long state = seed;
        for (int i = 0; i < size; i++) {
            state = state * 6364136223846793005L + 1442695040888963407L;
            out[i] = (byte) (state >>> 33);
        }
        return out;
    }

    private static String sha256(byte[] data) throws Exception {
        return CryptoCipher.sha256Hex(data, 0, data.length);
    }

    private String invokeHandleSingleFileDownload(
        String url,
        String id,
        File docs,
        String dest,
        String version,
        String checksum,
        AtomicBoolean stopped
    ) throws Throwable {
        DownloadService service = mock(DownloadService.class, CALLS_REAL_METHODS);
        doReturn(RuntimeEnvironment.getApplication()).when(service).getApplicationContext();
        doReturn(Data.EMPTY).when(service).getInputData();
        doAnswer((inv) -> stopped != null && stopped.get())
            .when(service)
            .isStopped();
        doReturn(mock(ListenableFuture.class)).when(service).setProgressAsync(any(Data.class));
        Method method = DownloadService.class.getDeclaredMethod(
            "handleSingleFileDownload",
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            String.class
        );
        method.setAccessible(true);
        try {
            return (String) method.invoke(service, url, id, docs.getAbsolutePath(), dest, version, "", checksum, "");
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private interface RequestHandler {
        void handle(String requestLine, Map<String, String> headers, OutputStream out, Socket socket) throws IOException;
    }

    private static final class LoopbackServer implements Closeable {

        final ServerSocket server;
        final Thread thread;
        volatile RequestHandler handler;
        final List<Map<String, String>> headersLog = new CopyOnWriteArrayList<>();

        LoopbackServer(RequestHandler handler) throws IOException {
            this.handler = handler;
            this.server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
            this.thread = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket socket = server.accept()) {
                        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                        String requestLine = in.readLine();
                        if (requestLine == null) continue;
                        Map<String, String> headers = new HashMap<>();
                        String line;
                        while ((line = in.readLine()) != null && !line.isEmpty()) {
                            int idx = line.indexOf(':');
                            if (idx > 0) {
                                headers.put(line.substring(0, idx).trim().toLowerCase(Locale.ROOT), line.substring(idx + 1).trim());
                            }
                        }
                        headersLog.add(headers);
                        this.handler.handle(requestLine, headers, socket.getOutputStream(), socket);
                    } catch (IOException ignored) {
                        if (server.isClosed()) return;
                    }
                }
            }, "zip-resume-test-http");
            this.thread.setDaemon(true);
            this.thread.start();
        }

        String url(String pathAndQuery) {
            return "http://127.0.0.1:" + server.getLocalPort() + pathAndQuery;
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    private static int awaitWireBytes(LinkedBlockingQueue<Integer> wireBytes) throws InterruptedException {
        Integer count = wireBytes.poll(5, TimeUnit.SECONDS);
        assertNotNull("Missing server byte count", count);
        return count;
    }

    private static RequestHandler rangeServer(byte[] body, String entityTag, Queue<Integer> dropAtOffsets, AtomicInteger requests) {
        return rangeServer(body, entityTag, dropAtOffsets, requests, null);
    }

    private static RequestHandler rangeServer(
        byte[] body,
        String entityTag,
        Queue<Integer> dropAtOffsets,
        AtomicInteger requests,
        Queue<Integer> wireBytesLog
    ) {
        return (reqLine, headers, out, socket) -> {
            requests.incrementAndGet();
            Integer dropAt = dropAtOffsets != null ? dropAtOffsets.poll() : null;
            int start = 0;
            String range = headers.get("range");
            if (range != null && range.startsWith("bytes=") && range.endsWith("-")) {
                int parsed = Integer.parseInt(range.substring(6, range.length() - 1));
                String ifRange = headers.get("if-range");
                if (ifRange == null || ifRange.equals(entityTag)) {
                    start = parsed;
                }
            }
            if (start >= body.length) {
                String resp =
                    "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" +
                    body.length +
                    "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                if (wireBytesLog != null) {
                    wireBytesLog.add(0);
                }
                return;
            }
            int status = start > 0 ? 206 : 200;
            int len = body.length - start;
            StringBuilder hdr = new StringBuilder();
            hdr.append("HTTP/1.1 ")
                .append(status)
                .append(status == 206 ? " Partial Content\r\n" : " OK\r\n");
            if (entityTag != null) hdr.append("ETag: ").append(entityTag).append("\r\n");
            if (status == 206) {
                hdr.append("Content-Range: bytes ")
                    .append(start)
                    .append("-")
                    .append(body.length - 1)
                    .append("/")
                    .append(body.length)
                    .append("\r\n");
            }
            hdr.append("Content-Length: ").append(len).append("\r\nConnection: close\r\n\r\n");
            out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();
            int toSend = dropAt != null ? Math.max(0, Math.min(len, dropAt - start)) : len;
            if (toSend > 0) {
                out.write(body, start, toSend);
            }
            out.flush();
            if (wireBytesLog != null) {
                wireBytesLog.add(toSend);
            }
            // Half-close cleanly (FIN, never SO_LINGER(0) RST) so the kernel delivers every flushed
            // byte before signaling premature EOF against Content-Length.
            socket.shutdownOutput();
        };
    }

    @Test
    public void partialIdentityKeyingStripsQueryAndFragment() {
        String sha = "a".repeat(64);
        String base = DownloadService.zipPartialFileName(HttpUrl.get("https://cdn.example.com/a.zip?sig=1"), "1.0.0", sha);
        assertEquals(
            base,
            DownloadService.zipPartialFileName(
                HttpUrl.get("https://cdn.example.com/a.zip?sig=2&exp=3#frag"),
                "1.0.0",
                sha.toUpperCase(Locale.ROOT)
            )
        );
        assertNotEquals(base, DownloadService.zipPartialFileName(HttpUrl.get("https://cdn.example.com/b.zip?sig=1"), "1.0.0", sha));
        assertNotEquals(base, DownloadService.zipPartialFileName(HttpUrl.get("https://cdn.example.com/a.zip?sig=1"), "1.0.1", sha));
        assertNotEquals(
            base,
            DownloadService.zipPartialFileName(HttpUrl.get("https://cdn.example.com/a.zip?sig=1"), "1.0.0", "b".repeat(64))
        );
        assertFalse(DownloadService.zipPartialFileName(HttpUrl.get("https://cdn.example.com/a.zip"), "../../x", sha).contains("/"));
        assertTrue(DownloadService.isZipPartialFileName(base));
        assertTrue(DownloadService.isZipPartialFileName(DownloadService.zipPartialMetaFile(new File(base)).getName()));
        assertFalse(DownloadService.isZipPartialFileName("temp_abc1234567.tmp"));
    }

    @Test
    public void onlyStrongEntityTagsAreAccepted() {
        assertTrue(DownloadService.isStrongEntityTag("\"strong\""));
        assertTrue(DownloadService.isStrongEntityTag("\"v1-abc_123\""));
        String[] invalid = {
            null,
            "",
            "\"",
            "plain",
            "W/\"weak\"",
            "\"unterminated",
            "\"one\", \"two\"",
            "\"a\"b\"",
            "\"sp ace\"",
            "\"line\n\"",
            "\"é\"",
            "\"" + "a".repeat(1024) + "\""
        };
        for (String tag : invalid) {
            assertFalse("Expected invalid ETag: " + tag, DownloadService.isStrongEntityTag(tag));
        }
    }

    @Test
    public void contentRangeParsingRejectsMalformedHeaders() {
        DownloadService.ContentRangeInfo full = DownloadService.parseContentRange("bytes 5-9/10");
        assertNotNull(full);
        assertEquals(5L, full.start);
        assertEquals(9L, full.end);
        assertEquals(10L, full.total);

        DownloadService.ContentRangeInfo unknownTotal = DownloadService.parseContentRange("bytes 5-9/*");
        assertNotNull(unknownTotal);
        assertEquals(-1L, unknownTotal.total);
        assertFalse(DownloadService.isValidZipContinuation(5L, "bytes 5-9/*", 5L));
        assertTrue(DownloadService.isValidZipContinuation(5L, "bytes 5-9/10", 5L));

        String[] malformed = {
            null,
            "",
            "items 5-9/10",
            "bytes 5-9",
            "bytes 5-9/",
            "bytes 5-9/-10",
            "bytes 5-9/+10",
            "bytes 5-9/ten",
            "bytes 5-9/0",
            "bytes 5-9/9",
            "bytes 9-5/10",
            "bytes -5-9/10",
            "bytes +5-9/10",
            "bytes 5-9-9/10",
            "bytes 5--9/10",
            "bytes /10",
            "bytes 5-9/99999999999999999999",
            "bytes 5-9/10/10"
        };
        for (String header : malformed) {
            assertNull("Expected malformed Content-Range to return null: " + header, DownloadService.parseContentRange(header));
        }
    }

    @Test
    public void zipRequestSetsIdentityEncodingAndIfRangeOnlyWhenResuming() {
        HttpUrl url = HttpUrl.get("https://cdn.example.com/bundle.zip");
        Request fresh = DownloadService.zipRequest(url, 0, true, "\"v1\"");
        assertNull(fresh.header("Range"));
        assertNull(fresh.header("Accept-Encoding"));
        assertNull(fresh.header("If-Range"));
        assertTrue(Http3.shouldUseEngine(fresh));

        Request resumedStrong = DownloadService.zipRequest(url, 1024, true, "\"v1\"");
        assertEquals("bytes=1024-", resumedStrong.header("Range"));
        assertEquals("identity", resumedStrong.header("Accept-Encoding"));
        assertEquals("\"v1\"", resumedStrong.header("If-Range"));
        assertFalse(Http3.shouldUseEngine(resumedStrong));

        Request resumedWeak = DownloadService.zipRequest(url, 1024, true, "W/\"weak\"");
        assertEquals("bytes=1024-", resumedWeak.header("Range"));
        assertEquals("identity", resumedWeak.header("Accept-Encoding"));
        assertNull(resumedWeak.header("If-Range"));
    }

    @Test
    public void inlineRetryRecoversDoubleMidStreamDropInSingleCall() throws Throwable {
        byte[] payload = patternPayload(512 * 1024, 11L);
        String checksum = sha256(payload);
        File docs = temporary.newFolder("docs-inline-double");
        int cut1 = payload.length / 3;
        int cut2 = (payload.length * 3) / 4;
        Queue<Integer> drops = new ConcurrentLinkedQueue<>(Arrays.asList(cut1, cut2));
        AtomicInteger reqs = new AtomicInteger();
        LinkedBlockingQueue<Integer> wireBytes = new LinkedBlockingQueue<>();

        try (LoopbackServer server = new LoopbackServer(rangeServer(payload, "\"v1\"", drops, reqs, wireBytes))) {
            String streamed = invokeHandleSingleFileDownload(
                server.url("/bundle.zip"),
                "inline0001",
                docs,
                "bundle.zip",
                "1.0.0",
                checksum,
                null
            );
            assertEquals(checksum, streamed);
            assertEquals(3, reqs.get());
            assertNull(server.headersLog.get(0).get("range"));
            assertEquals("bytes=" + cut1 + "-", server.headersLog.get(1).get("range"));
            assertEquals("identity", server.headersLog.get(1).get("accept-encoding"));
            assertEquals("\"v1\"", server.headersLog.get(1).get("if-range"));
            assertEquals("bytes=" + cut2 + "-", server.headersLog.get(2).get("range"));
            assertEquals("\"v1\"", server.headersLog.get(2).get("if-range"));
            long totalWireBytes = 0;
            for (int i = 0; i < 3; i++) {
                totalWireBytes += awaitWireBytes(wireBytes);
            }
            assertEquals(payload.length, totalWireBytes);
        }

        File out = new File(docs, "bundle.zip");
        assertTrue(out.isFile());
        assertArrayEquals(payload, Files.readAllBytes(out.toPath()));
        assertTrue("Finished download must leave no partial", listZipPartialTmpFiles(cacheDownloadsDir).isEmpty());
    }

    @Test
    public void crossAttemptResumeWithRotatedSignedUrlAfterInlineRetriesExhaust() throws Throwable {
        byte[] payload = patternPayload(512 * 1024, 22L);
        String checksum = sha256(payload);
        File docs = temporary.newFolder("docs-cross-attempt");
        int cut90 = (int) (payload.length * 0.90);
        // 3 drops exhaust the initial attempt + 2 inline retries.
        Queue<Integer> drops = new ConcurrentLinkedQueue<>(Arrays.asList(cut90, cut90, cut90));
        AtomicInteger reqs = new AtomicInteger();
        LinkedBlockingQueue<Integer> wireBytes = new LinkedBlockingQueue<>();

        try (LoopbackServer server = new LoopbackServer(rangeServer(payload, "\"v2\"", drops, reqs, wireBytes))) {
            assertThrows(DownloadService.DownloadRetryException.class, () ->
                invokeHandleSingleFileDownload(
                    server.url("/bundle.zip?sig=token1"),
                    "att1000001",
                    docs,
                    "dest1.zip",
                    "2.0.0",
                    checksum,
                    null
                )
            );
            assertEquals(3, reqs.get());
            List<File> partialsAfterAttempt1 = listZipPartialTmpFiles(cacheDownloadsDir);
            assertEquals(1, partialsAfterAttempt1.size());
            long partialBytes = partialsAfterAttempt1.get(0).length();
            assertEquals(cut90, partialBytes);

            // Second attempt uses a brand-new bundle ID and a rotated signed query string.
            String streamed = invokeHandleSingleFileDownload(
                server.url("/bundle.zip?sig=token2"),
                "att2000002",
                docs,
                "dest2.zip",
                "2.0.0",
                checksum,
                null
            );
            assertEquals(checksum, streamed);
            assertEquals(4, reqs.get());
            Map<String, String> resumeHeaders = server.headersLog.get(3);
            assertEquals("bytes=" + partialBytes + "-", resumeHeaders.get("range"));
            assertEquals("identity", resumeHeaders.get("accept-encoding"));
            assertEquals("\"v2\"", resumeHeaders.get("if-range"));
            for (int i = 0; i < 3; i++) {
                awaitWireBytes(wireBytes);
            }
            assertEquals(payload.length - partialBytes, awaitWireBytes(wireBytes));
        }

        File out = new File(docs, "dest2.zip");
        assertTrue(out.isFile());
        assertArrayEquals(payload, Files.readAllBytes(out.toPath()));
        assertTrue(listZipPartialTmpFiles(cacheDownloadsDir).isEmpty());
    }

    @Test
    public void changedEntityTagTriggersCleanRestartViaIfRangeWithoutSplicing() throws Throwable {
        byte[] v1 = patternPayload(400 * 1024, 33L);
        byte[] v2 = patternPayload(400 * 1024, 44L);
        String shaV2 = sha256(v2);
        File docs = temporary.newFolder("docs-etag-change");

        // Plant an 80% partial of v1 with ETag "etag-v1" under the key for v2 to simulate a remote object swap
        // on the same URL before checksum/ETag revalidation.
        AtomicInteger reqs = new AtomicInteger();
        try (LoopbackServer server = new LoopbackServer(rangeServer(v2, "\"etag-v2\"", null, reqs))) {
            HttpUrl url = HttpUrl.get(server.url("/bundle.zip"));
            File partial = new File(cacheDownloadsDir, DownloadService.zipPartialFileName(url, "3.0.0", shaV2));
            partial.getParentFile().mkdirs();
            Files.write(partial.toPath(), Arrays.copyOf(v1, (int) (v1.length * 0.80)));
            DownloadService.writeZipResumeMetadata(DownloadService.zipPartialMetaFile(partial), "3.0.0", true, "\"etag-v1\"");

            String streamed = invokeHandleSingleFileDownload(
                server.url("/bundle.zip"),
                "etag000001",
                docs,
                "clean.zip",
                "3.0.0",
                shaV2,
                null
            );
            assertEquals(shaV2, streamed);
            assertEquals("If-Range mismatch restarts in a single 200 OK request", 1, reqs.get());
            assertEquals("\"etag-v1\"", server.headersLog.get(0).get("if-range"));
            assertEquals("identity", server.headersLog.get(0).get("accept-encoding"));
        }

        File out = new File(docs, "clean.zip");
        assertArrayEquals(v2, Files.readAllBytes(out.toPath()));
        assertTrue(listZipPartialTmpFiles(cacheDownloadsDir).isEmpty());
    }

    @Test
    public void corruptedPartialTriggersOneCleanDownloadFromByteZero() throws Throwable {
        byte[] payload = patternPayload(300 * 1024, 55L);
        String checksum = sha256(payload);
        File docs = temporary.newFolder("docs-corrupt-partial");
        AtomicInteger reqs = new AtomicInteger();

        try (LoopbackServer server = new LoopbackServer(rangeServer(payload, null, null, reqs))) {
            HttpUrl url = HttpUrl.get(server.url("/bundle.zip"));
            File partial = new File(cacheDownloadsDir, DownloadService.zipPartialFileName(url, "4.0.0", checksum));
            partial.getParentFile().mkdirs();
            byte[] corruptPrefix = Arrays.copyOf(payload, payload.length / 2);
            corruptPrefix[0] ^= 0xFF;
            Files.write(partial.toPath(), corruptPrefix);

            String streamed = invokeHandleSingleFileDownload(
                server.url("/bundle.zip"),
                "crpt000001",
                docs,
                "recovered.zip",
                "4.0.0",
                checksum,
                null
            );
            assertEquals(checksum, streamed);
            assertEquals(2, reqs.get());
            assertEquals("bytes=" + corruptPrefix.length + "-", server.headersLog.get(0).get("range"));
            assertNull("Second request after bad resume checksum must restart cleanly from 0", server.headersLog.get(1).get("range"));
        }

        assertArrayEquals(payload, Files.readAllBytes(new File(docs, "recovered.zip").toPath()));
        assertTrue(listZipPartialTmpFiles(cacheDownloadsDir).isEmpty());
    }

    @Test
    public void httpStatusHandlingDistinguishes503Retry429KeepAnd404Delete() throws Throwable {
        byte[] payload = patternPayload(64 * 1024, 66L);
        String checksum = sha256(payload);
        File docs = temporary.newFolder("docs-http-status");

        // 1. 503 recovers inline on attempt 2.
        AtomicInteger attempts503 = new AtomicInteger();
        try (
            LoopbackServer server = new LoopbackServer((reqLine, headers, out, socket) -> {
                if (attempts503.incrementAndGet() == 1) {
                    out.write(
                        "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(
                            StandardCharsets.US_ASCII
                        )
                    );
                } else {
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Length: " + payload.length + "\r\nConnection: close\r\n\r\n").getBytes(
                            StandardCharsets.US_ASCII
                        )
                    );
                    out.write(payload);
                }
                out.flush();
            })
        ) {
            String streamed = invokeHandleSingleFileDownload(
                server.url("/b.zip"),
                "s503000001",
                docs,
                "ok503.zip",
                "5.0.0",
                checksum,
                null
            );
            assertEquals(checksum, streamed);
            assertEquals(2, attempts503.get());
        }

        // 1b. A 503 follow-up from byte 0 stays on OkHttp so the remaining inline budget is a call timeout.
        AtomicInteger attempts503Engine = new AtomicInteger();
        List<Request> followUpRequests = new CopyOnWriteArrayList<>();
        try (
            LoopbackServer server = new LoopbackServer((reqLine, headers, out, socket) -> {
                if (attempts503Engine.incrementAndGet() == 1) {
                    out.write(
                        "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(
                            StandardCharsets.US_ASCII
                        )
                    );
                } else {
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Length: " + payload.length + "\r\nConnection: close\r\n\r\n").getBytes(
                            StandardCharsets.US_ASCII
                        )
                    );
                    out.write(payload);
                }
                out.flush();
            })
        ) {
            okhttp3.OkHttpClient client = new okhttp3.OkHttpClient();
            DownloadService.zipCallFactoryOverride = (request) -> {
                followUpRequests.add(request);
                return client.newCall(request);
            };
            String streamed = invokeHandleSingleFileDownload(
                server.url("/b503okhttp.zip"),
                "s503okhttp1",
                docs,
                "ok503okhttp.zip",
                "5.0.1",
                checksum,
                null
            );
            assertEquals(checksum, streamed);
            assertEquals(2, followUpRequests.size());
            assertNotNull("fresh ZIP may still use the engine", followUpRequests.get(0).tag(Http3.Download.class));
            assertNull("deadline-bound follow-up must stay on OkHttp", followUpRequests.get(1).tag(Http3.Download.class));
        }

        // 2. 429 does NOT hammer inline (1 request) and preserves the partial.
        AtomicInteger attempts429 = new AtomicInteger();
        try (
            LoopbackServer server = new LoopbackServer((reqLine, headers, out, socket) -> {
                attempts429.incrementAndGet();
                out.write(
                    "HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
                );
                out.flush();
            })
        ) {
            HttpUrl url = HttpUrl.get(server.url("/b429.zip"));
            File partial = new File(cacheDownloadsDir, DownloadService.zipPartialFileName(url, "5.0.1", checksum));
            partial.getParentFile().mkdirs();
            Files.write(partial.toPath(), Arrays.copyOf(payload, 1024));

            assertThrows(DownloadService.DownloadRetryException.class, () ->
                invokeHandleSingleFileDownload(server.url("/b429.zip"), "s429000001", docs, "f429.zip", "5.0.1", checksum, null)
            );
            assertEquals(1, attempts429.get());
            assertTrue("429 must preserve partial for WorkManager backoff", partial.isFile());
            partial.delete();
        }

        // 3. 404 does NOT retry inline (1 request) and deletes the partial.
        AtomicInteger attempts404 = new AtomicInteger();
        try (
            LoopbackServer server = new LoopbackServer((reqLine, headers, out, socket) -> {
                attempts404.incrementAndGet();
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            })
        ) {
            HttpUrl url = HttpUrl.get(server.url("/b404.zip"));
            File partial = new File(cacheDownloadsDir, DownloadService.zipPartialFileName(url, "5.0.2", checksum));
            partial.getParentFile().mkdirs();
            Files.write(partial.toPath(), Arrays.copyOf(payload, 1024));
            File meta = DownloadService.zipPartialMetaFile(partial);
            DownloadService.writeZipResumeMetadata(meta, "5.0.2", true, "\"v1\"");

            RuntimeException ex = assertThrows(RuntimeException.class, () ->
                invokeHandleSingleFileDownload(server.url("/b404.zip"), "s404000001", docs, "f404.zip", "5.0.2", checksum, null)
            );
            assertFalse(ex instanceof DownloadService.DownloadRetryException);
            assertEquals(1, attempts404.get());
            assertFalse("404 must delete keyed partial", partial.exists());
            assertFalse("404 must delete keyed partial meta", meta.exists());
        }
    }

    @Test
    public void partialsExpireAfterTwoDaysAndStayBoundedToMaxCount() throws Exception {
        assertTrue("MAX_ZIP_PARTIALS must keep at least 2 recent partials", DownloadService.MAX_ZIP_PARTIALS >= 2);
        File dir = temporary.newFolder("partials-prune");
        long now = System.currentTimeMillis();

        File expired = new File(dir, DownloadService.ZIP_PARTIAL_PREFIX + "expired.tmp");
        File expiredMeta = DownloadService.zipPartialMetaFile(expired);
        File oldest = new File(dir, DownloadService.ZIP_PARTIAL_PREFIX + "oldest.tmp");
        File middle = new File(dir, DownloadService.ZIP_PARTIAL_PREFIX + "middle.tmp");
        File newest = new File(dir, DownloadService.ZIP_PARTIAL_PREFIX + "newest.tmp");
        File orphanMeta = new File(dir, DownloadService.ZIP_PARTIAL_PREFIX + "orphan.meta");

        Files.writeString(expired.toPath(), "a");
        Files.writeString(expiredMeta.toPath(), "1.0.0");
        Files.writeString(oldest.toPath(), "b");
        Files.writeString(middle.toPath(), "c");
        Files.writeString(newest.toPath(), "d");
        Files.writeString(orphanMeta.toPath(), "1.0.0");

        expired.setLastModified(now - DownloadService.ZIP_PARTIAL_MAX_AGE_MS - 60_000L);
        oldest.setLastModified(now - 20_000L);
        middle.setLastModified(now - 10_000L);
        newest.setLastModified(now - 1_000L);

        int deleted = DownloadService.pruneZipPartials(dir, DownloadService.MAX_ZIP_PARTIALS);
        assertEquals(2, deleted);
        assertFalse(expired.exists());
        assertFalse(expiredMeta.exists());
        assertFalse(oldest.exists());
        assertTrue(middle.exists());
        assertTrue(newest.exists());
        assertFalse(orphanMeta.exists());
    }

    @Test
    public void partialLargerThan512MiBIsPreservedAcrossClaimReleaseAndPrune() throws Exception {
        File dir = temporary.newFolder("partials-large");
        HttpUrl url = HttpUrl.get("https://cdn.example.com/large.zip");
        String sha = "d".repeat(64);
        long largeSize = 600L * 1024L * 1024L;

        File partial = new File(dir, DownloadService.zipPartialFileName(url, "8.0.0", sha));
        File meta = DownloadService.zipPartialMetaFile(partial);
        try (RandomAccessFile raf = new RandomAccessFile(partial, "rw")) {
            raf.setLength(largeSize);
        }
        DownloadService.writeZipResumeMetadata(meta, "8.0.0", true, "\"large-etag\"");

        File claimed = DownloadService.claimZipPartial(dir, url, "8.0.0", sha);
        assertEquals(partial, claimed);
        assertTrue("Claim must preserve >512 MiB partial", partial.isFile());
        assertEquals(largeSize, partial.length());
        assertTrue("Claim must preserve >512 MiB partial metadata", meta.isFile());

        DownloadService.releaseZipPartial(claimed);
        assertTrue("Release must preserve >512 MiB partial", partial.isFile());
        assertEquals(largeSize, partial.length());

        int deleted = DownloadService.pruneZipPartials(dir, DownloadService.MAX_ZIP_PARTIALS);
        assertEquals(0, deleted);
        assertTrue("Prune must preserve >512 MiB partial within count and age limits", partial.isFile());
        assertEquals(largeSize, partial.length());
    }

    @Test
    public void claimingSecondVersionDoesNotEvictWaitingRetryPartial() throws Exception {
        File dir = temporary.newFolder("partials-multi-version");
        HttpUrl url = HttpUrl.get("https://cdn.example.com/app.zip");
        long now = System.currentTimeMillis();

        File partialA = DownloadService.claimZipPartial(dir, url, "1.0.0", "a".repeat(64));
        assertNotNull(partialA);
        Files.writeString(partialA.toPath(), "partial-a");
        partialA.setLastModified(now - 20_000L);
        DownloadService.releaseZipPartial(partialA);
        assertTrue(partialA.isFile());

        // Second version starts while version A is waiting in WorkManager retry backoff.
        File partialB = DownloadService.claimZipPartial(dir, url, "2.0.0", "b".repeat(64));
        assertNotNull(partialB);
        assertTrue("Claiming version B must not evict version A's waiting partial", partialA.isFile());
        Files.writeString(partialB.toPath(), "partial-b");
        partialB.setLastModified(now - 10_000L);
        DownloadService.releaseZipPartial(partialB);
        assertTrue(partialA.isFile());
        assertTrue(partialB.isFile());

        // Third version keeps the newest idle partial (B) and evicts the oldest (A) to stay bounded.
        File partialC = DownloadService.claimZipPartial(dir, url, "3.0.0", "c".repeat(64));
        assertNotNull(partialC);
        assertFalse("Oldest idle partial must be evicted once cap is exceeded", partialA.exists());
        assertTrue("Most recent waiting partial must be kept", partialB.isFile());
        DownloadService.releaseZipPartial(partialC);
    }

    @Test
    public void blockedRedirectPreservesBlockedRedirectErrorPrefix() throws Exception {
        File docs = temporary.newFolder("docs-blocked-redirect");
        String checksum = "e".repeat(64);
        AtomicInteger calls = new AtomicInteger();

        DownloadService.zipCallFactoryOverride = (request) -> {
            Call call = mock(Call.class);
            try {
                when(call.execute()).thenAnswer((inv) -> {
                    calls.incrementAndGet();
                    throw new DownloadService.BlockedRedirectException();
                });
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return call;
        };

        RuntimeException ex = assertThrows(RuntimeException.class, () ->
            invokeHandleSingleFileDownload("https://cdn.example.com/redirect.zip", "redir00001", docs, "redir.zip", "9.0.0", checksum, null)
        );
        assertFalse("Blocked redirect must not be retryable", ex instanceof DownloadService.DownloadRetryException);
        assertNotNull(ex.getMessage());
        assertTrue("Expected blocked_redirect: prefix, got: " + ex.getMessage(), ex.getMessage().startsWith("blocked_redirect: "));
        assertEquals("Blocked redirect must not retry inline", 1, calls.get());
    }

    @Test
    public void http503WithRetryAfterSkipsInlineRetryAndPreservesPartial() throws Throwable {
        assertTrue(DownloadService.hasRetryAfterHeader("30"));
        assertTrue(DownloadService.hasRetryAfterHeader("Wed, 21 Oct 2026 07:28:00 GMT"));
        assertFalse(DownloadService.hasRetryAfterHeader(null));
        assertFalse(DownloadService.hasRetryAfterHeader(""));
        assertFalse(DownloadService.hasRetryAfterHeader("   "));

        byte[] payload = patternPayload(64 * 1024, 88L);
        String checksum = sha256(payload);
        File docs = temporary.newFolder("docs-503-retry-after");
        AtomicInteger attempts = new AtomicInteger();

        try (
            LoopbackServer server = new LoopbackServer((reqLine, headers, out, socket) -> {
                attempts.incrementAndGet();
                out.write(
                    (
                        "HTTP/1.1 503 Service Unavailable\r\n" +
                        "Retry-After: 30\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    ).getBytes(StandardCharsets.US_ASCII)
                );
                out.flush();
            })
        ) {
            HttpUrl url = HttpUrl.get(server.url("/b503ra.zip"));
            File partial = new File(cacheDownloadsDir, DownloadService.zipPartialFileName(url, "5.1.0", checksum));
            partial.getParentFile().mkdirs();
            Files.write(partial.toPath(), Arrays.copyOf(payload, 2048));

            assertThrows(DownloadService.DownloadRetryException.class, () ->
                invokeHandleSingleFileDownload(server.url("/b503ra.zip"), "s503ra0001", docs, "f503ra.zip", "5.1.0", checksum, null)
            );
            assertEquals("503 with Retry-After must skip inline retries", 1, attempts.get());
            assertTrue("503 with Retry-After must preserve partial", partial.isFile());
            assertEquals(2048L, partial.length());
            partial.delete();
        }
    }

    @Test
    public void inlineRetryBackoffDelayAppliesBoundedJitter() {
        assertEquals(0L, DownloadService.computeZipInlineRetryDelayMs(0L, 1));
        assertEquals(0L, DownloadService.computeZipInlineRetryDelayMs(250L, 0));

        Set<Long> attempt1Values = new HashSet<>();
        Set<Long> attempt2Values = new HashSet<>();
        for (int i = 0; i < 64; i++) {
            long d1 = DownloadService.computeZipInlineRetryDelayMs(250L, 1);
            assertTrue("Attempt 1 delay out of +/-20% bounds: " + d1, d1 >= 200L && d1 <= 300L);
            attempt1Values.add(d1);

            long d2 = DownloadService.computeZipInlineRetryDelayMs(250L, 2);
            assertTrue("Attempt 2 delay out of +/-20% bounds: " + d2, d2 >= 400L && d2 <= 600L);
            attempt2Values.add(d2);
        }
        assertTrue("Expected jitter variation on attempt 1", attempt1Values.size() > 1);
        assertTrue("Expected jitter variation on attempt 2", attempt2Values.size() > 1);
    }

    @Test
    public void mismatchedEtagOn206RestartsCleanlyForBothKeyedAndUnkeyedFiles() throws Throwable {
        byte[] v1 = patternPayload(128 * 1024, 91L);
        byte[] v2 = patternPayload(128 * 1024, 92L);
        String shaV2 = sha256(v2);
        int offset = v1.length / 2;

        // Server ignores If-Range and returns 206 with a mismatched strong ETag when Range is present,
        // and 200 OK with v2 when Range is omitted.
        RequestHandler ignoringIfRangeServer = (reqLine, headers, out, socket) -> {
            String range = headers.get("range");
            if (range != null) {
                int len = v2.length - offset;
                String hdr =
                    "HTTP/1.1 206 Partial Content\r\n" +
                    "ETag: \"etag-v2\"\r\n" +
                    "Content-Range: bytes " +
                    offset +
                    "-" +
                    (v2.length - 1) +
                    "/" +
                    v2.length +
                    "\r\n" +
                    "Content-Length: " +
                    len +
                    "\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write(v2, offset, len);
            } else {
                String hdr =
                    "HTTP/1.1 200 OK\r\n" + "ETag: \"etag-v2\"\r\n" + "Content-Length: " + v2.length + "\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                out.write(v2);
            }
            out.flush();
        };

        // 1. Keyed partial
        File docsKeyed = temporary.newFolder("docs-mismatch-206-keyed");
        try (LoopbackServer server = new LoopbackServer(ignoringIfRangeServer)) {
            HttpUrl url = HttpUrl.get(server.url("/keyed.zip"));
            File partial = new File(cacheDownloadsDir, DownloadService.zipPartialFileName(url, "10.0.0", shaV2));
            partial.getParentFile().mkdirs();
            Files.write(partial.toPath(), Arrays.copyOf(v1, offset));
            DownloadService.writeZipResumeMetadata(DownloadService.zipPartialMetaFile(partial), "10.0.0", true, "\"etag-v1\"");

            String streamed = invokeHandleSingleFileDownload(
                server.url("/keyed.zip"),
                "mk206key01",
                docsKeyed,
                "keyed.zip",
                "10.0.0",
                shaV2,
                null
            );
            assertEquals(shaV2, streamed);
            assertEquals(2, server.headersLog.size());
            assertEquals("bytes=" + offset + "-", server.headersLog.get(0).get("range"));
            assertNull("Keyed partial must restart from byte 0 after mismatched-ETag 206", server.headersLog.get(1).get("range"));
            assertArrayEquals(v2, Files.readAllBytes(new File(docsKeyed, "keyed.zip").toPath()));
        }

        // 2. Unkeyed legacy temp file (temp_<id>.tmp + update_<id>.dat)
        File docsUnkeyed = temporary.newFolder("docs-mismatch-206-unkeyed");
        String legacyId = "mk206leg01";
        File legacyTemp = new File(docsUnkeyed, "temp_" + legacyId + ".tmp");
        File legacyInfo = new File(docsUnkeyed, "update_" + legacyId + ".dat");
        Files.write(legacyTemp.toPath(), Arrays.copyOf(v1, offset));
        DownloadService.writeZipResumeMetadata(legacyInfo, "10.0.1", true, "\"etag-v1\"");

        try (LoopbackServer server = new LoopbackServer(ignoringIfRangeServer)) {
            String streamed = invokeHandleSingleFileDownload(
                server.url("/unkeyed.zip"),
                legacyId,
                docsUnkeyed,
                "unkeyed.zip",
                "10.0.1",
                shaV2,
                null
            );
            assertEquals(shaV2, streamed);
            assertEquals(2, server.headersLog.size());
            assertEquals("bytes=" + offset + "-", server.headersLog.get(0).get("range"));
            assertNull("Unkeyed temp file must restart from byte 0 after mismatched-ETag 206", server.headersLog.get(1).get("range"));
            assertArrayEquals(v2, Files.readAllBytes(new File(docsUnkeyed, "unkeyed.zip").toPath()));
            assertFalse(legacyTemp.exists());
            assertFalse(legacyInfo.exists());
        }
    }

    @Test
    public void requiredZipDiskSpaceSubtractsResumedBytesAndAllowsTightResume() throws Throwable {
        long size = 200L * 1024L * 1024L;
        long offset = 180L * 1024L * 1024L;
        assertEquals(size * 2L, DownloadService.requiredZipDiskSpaceBytes(size, false, 0L));
        assertEquals(size * 2L - offset, DownloadService.requiredZipDiskSpaceBytes(size, true, offset));
        assertEquals(size, DownloadService.requiredZipDiskSpaceBytes(size, true, size));
        assertEquals(0L, DownloadService.requiredZipDiskSpaceBytes(-1L, true, offset));

        byte[] payload = patternPayload(256 * 1024, 99L);
        String checksum = sha256(payload);
        int partialLen = (payload.length * 4) / 5;
        long requiredForResume = DownloadService.requiredZipDiskSpaceBytes(payload.length, true, partialLen);
        assertTrue(requiredForResume < payload.length * 2L);
        // Tight free space: enough for remaining bytes + extraction, but strictly less than 2x full payload.
        long tightFreeSpace = requiredForResume + 1024L;
        assertTrue(tightFreeSpace < payload.length * 2L);

        File docs = temporary.newFolder("docs-tight-disk");
        AtomicInteger reqs = new AtomicInteger();
        try (LoopbackServer server = new LoopbackServer(rangeServer(payload, "\"disk-v1\"", null, reqs))) {
            HttpUrl url = HttpUrl.get(server.url("/tight.zip"));
            File partial = new File(cacheDownloadsDir, DownloadService.zipPartialFileName(url, "11.0.0", checksum));
            partial.getParentFile().mkdirs();
            Files.write(partial.toPath(), Arrays.copyOf(payload, partialLen));
            DownloadService.writeZipResumeMetadata(DownloadService.zipPartialMetaFile(partial), "11.0.0", true, "\"disk-v1\"");

            AtomicInteger spaceChecks = new AtomicInteger();
            DownloadService.zipUsableSpaceProvider = (dir) ->
                spaceChecks.getAndIncrement() == 0 ? DownloadService.MIN_ZIP_FREE_BYTES : tightFreeSpace;
            String streamed = invokeHandleSingleFileDownload(
                server.url("/tight.zip"),
                "disk000001",
                docs,
                "tight.zip",
                "11.0.0",
                checksum,
                null
            );
            assertEquals(checksum, streamed);
            assertEquals(1, reqs.get());
            assertTrue(spaceChecks.get() >= 1);
            assertEquals("bytes=" + partialLen + "-", server.headersLog.get(0).get("range"));
            assertArrayEquals(payload, Files.readAllBytes(new File(docs, "tight.zip").toPath()));
        }
    }

    @Test
    public void matching416WithRetryAfterStillVerifiesCompletePartial() throws Throwable {
        byte[] payload = patternPayload(65536, 107L);
        String checksum = sha256(payload);
        File docs = temporary.newFolder("docs-complete-range");
        try (
            LoopbackServer server = new LoopbackServer((line, headers, out, socket) -> {
                String response =
                    "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */65536\r\n" +
                    "Retry-After: 120\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.US_ASCII));
            })
        ) {
            String url = server.url("/complete.zip");
            File partial = new File(cacheDownloadsDir, DownloadService.zipPartialFileName(HttpUrl.get(url), "12.0.0", checksum));
            partial.getParentFile().mkdirs();
            Files.write(partial.toPath(), new byte[payload.length]);
            assertThrows(DownloadService.DownloadRetryException.class, () ->
                invokeHandleSingleFileDownload(url, "verify0001", docs, "attempt.zip", "12.0.0", checksum, null)
            );
            assertFalse(partial.exists());
            assertEquals(1, server.headersLog.size());
            Files.write(partial.toPath(), payload);
            assertEquals(checksum, invokeHandleSingleFileDownload(url, "verify0002", docs, "attempt.zip", "12.0.0", checksum, null));
            assertEquals(2, server.headersLog.size());
            assertArrayEquals(payload, Files.readAllBytes(new File(docs, "attempt.zip").toPath()));
        }
    }

    @Test
    public void mismatched416AfterTruncatedRestartDefersToNextAttempt() throws Throwable {
        assertRejectedRange(false);
    }

    @Test
    public void mismatched416WithRetryAfterDefersImmediately() throws Throwable {
        assertRejectedRange(true);
    }

    private void assertRejectedRange(boolean retryAfter) throws Throwable {
        byte[] payload = patternPayload(256 * 1024, 106L);
        String checksum = sha256(payload);
        File docs = temporary.newFolder("docs-rejected-range");
        RequestHandler clean = rangeServer(payload, null, new ConcurrentLinkedQueue<>(List.of(payload.length / 2)), new AtomicInteger());
        try (
            LoopbackServer server = new LoopbackServer((line, headers, out, socket) -> {
                if (headers.containsKey("range")) {
                    String response =
                        "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */1000\r\n" +
                        (retryAfter ? "Retry-After: 120\r\n" : "") +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n";
                    out.write(response.getBytes(StandardCharsets.US_ASCII));
                } else {
                    clean.handle(line, headers, out, socket);
                }
            })
        ) {
            String url = server.url("/rejected.zip");
            File partial = new File(cacheDownloadsDir, DownloadService.zipPartialFileName(HttpUrl.get(url), "12.0.0", checksum));
            partial.getParentFile().mkdirs();
            Files.write(partial.toPath(), Arrays.copyOf(payload, 65536));
            File meta = DownloadService.zipPartialMetaFile(partial);
            DownloadService.writeZipResumeMetadata(meta, "12.0.0", true);
            assertThrows(DownloadService.DownloadRetryException.class, () ->
                invokeHandleSingleFileDownload(url, "reject0001", docs, "attempt.zip", "12.0.0", checksum, null)
            );
            assertEquals(retryAfter ? 1 : 3, server.headersLog.size());
            assertEquals("bytes=65536-", server.headersLog.get(0).get("range"));
            if (!retryAfter) {
                assertNull(server.headersLog.get(1).get("range"));
                assertEquals("bytes=131072-", server.headersLog.get(2).get("range"));
            }
            assertFalse(partial.exists());
            assertFalse(meta.exists());
            assertFalse(new File(docs, "attempt.zip").exists());
        }
    }

    @Test
    public void secondBadResumeInOneAttemptDeletesPartialAndRetriesCleanly() throws Throwable {
        assertSecondBadResume(false);
    }

    @Test
    public void secondInvalidContinuationDropsPartialBeforeNextAttempt() throws Throwable {
        assertSecondBadResume(true);
    }

    private void assertSecondBadResume(boolean invalidRange) throws Throwable {
        byte[] payload = patternPayload(256 * 1024, 105L);
        String checksum = sha256(payload);
        int half = payload.length / 2;
        byte[] badTail = new byte[payload.length - half];
        Arrays.fill(badTail, (byte) 9);
        File docs = temporary.newFolder("docs-second-bad-resume");
        AtomicInteger reqCount = new AtomicInteger();

        try (
            LoopbackServer server = new LoopbackServer((reqLine, headers, out, socket) -> {
                int current = reqCount.incrementAndGet();
                String range = headers.get("range");
                if (current == 1 || current == 3) {
                    int start =
                        range != null && range.startsWith("bytes=") && range.endsWith("-")
                            ? Integer.parseInt(range.substring(6, range.length() - 1))
                            : 0;
                    int len = payload.length - start;
                    String hdr =
                        "HTTP/1.1 206 Partial Content\r\n" +
                        "Content-Range: bytes " +
                        (invalidRange && current == 3 ? start + 1 : start) +
                        "-" +
                        (payload.length - 1) +
                        "/" +
                        payload.length +
                        "\r\n" +
                        "Content-Length: " +
                        len +
                        "\r\nConnection: close\r\n\r\n";
                    out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                    if (current == 1) {
                        out.write(payload, start, len);
                    } else {
                        out.write(badTail, badTail.length - len, len);
                    }
                    out.flush();
                } else if (current == 2) {
                    String hdr = "HTTP/1.1 200 OK\r\n" + "Content-Length: " + payload.length + "\r\nConnection: close\r\n\r\n";
                    out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                    out.write(payload, 0, half);
                    out.flush();
                    socket.shutdownOutput();
                } else {
                    String hdr = "HTTP/1.1 200 OK\r\n" + "Content-Length: " + payload.length + "\r\nConnection: close\r\n\r\n";
                    out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                    out.write(payload);
                    out.flush();
                }
            })
        ) {
            HttpUrl url = HttpUrl.get(server.url("/second-bad.zip"));
            File partial = new File(cacheDownloadsDir, DownloadService.zipPartialFileName(url, "12.0.0", checksum));
            partial.getParentFile().mkdirs();
            byte[] badPrefix = new byte[half];
            Arrays.fill(badPrefix, (byte) 1);
            Files.write(partial.toPath(), badPrefix);

            DownloadService.DownloadRetryException ex = assertThrows(DownloadService.DownloadRetryException.class, () ->
                invokeHandleSingleFileDownload(server.url("/second-bad.zip"), "sbr0000001", docs, "attempt1.zip", "12.0.0", checksum, null)
            );
            assertEquals(invalidRange ? "invalid_content_range" : "resumed_checksum_mismatch", ex.getMessage());
            assertEquals(3, reqCount.get());
            assertFalse("Second bad resume must not publish archive", new File(docs, "attempt1.zip").exists());
            assertTrue("Second bad resume must leave no partial", listZipPartialTmpFiles(cacheDownloadsDir).isEmpty());

            String streamed = invokeHandleSingleFileDownload(
                server.url("/second-bad.zip"),
                "sbr0000002",
                docs,
                "attempt2.zip",
                "12.0.0",
                checksum,
                null
            );
            assertEquals(checksum, streamed);
            assertEquals(4, reqCount.get());
            assertNull("Next attempt after second bad resume must start cleanly from byte 0", server.headersLog.get(3).get("range"));
            assertArrayEquals(payload, Files.readAllBytes(new File(docs, "attempt2.zip").toPath()));
        }
    }

    @Test
    public void concurrentClaimReturnsNullWhilePartialIsActive() throws Exception {
        File dir = temporary.newFolder("partials-claim");
        HttpUrl url = HttpUrl.get("https://cdn.example.com/app.zip");
        String sha = "c".repeat(64);

        File first = DownloadService.claimZipPartial(dir, url, "6.0.0", sha);
        assertNotNull(first);
        assertNull("Concurrent download must not share an active partial", DownloadService.claimZipPartial(dir, url, "6.0.0", sha));
        DownloadService.releaseZipPartial(first);

        File reclaimed = DownloadService.claimZipPartial(dir, url, "6.0.0", sha);
        assertNotNull(reclaimed);
        DownloadService.releaseZipPartial(reclaimed);
    }

    @Test
    public void stoppedWorkerAbortsInlineRetryPromptly() throws Exception {
        DownloadService.zipInlineRetryBaseDelayMs = 5_000L;
        byte[] payload = patternPayload(64 * 1024, 77L);
        String checksum = sha256(payload);
        File docs = temporary.newFolder("docs-stop-abort");
        AtomicBoolean stopped = new AtomicBoolean(false);
        AtomicInteger reqs = new AtomicInteger();

        try (
            LoopbackServer server = new LoopbackServer((reqLine, headers, out, socket) -> {
                reqs.incrementAndGet();
                out.write(
                    "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
                );
                out.flush();
                // Flip stopped shortly after the 503 arrives so the worker is inside the 5s inline backoff sleep.
                Thread stopper = new Thread(() -> {
                    try {
                        Thread.sleep(100L);
                    } catch (InterruptedException ignored) {}
                    stopped.set(true);
                });
                stopper.setDaemon(true);
                stopper.start();
            })
        ) {
            long startMs = System.currentTimeMillis();
            DownloadService.DownloadRetryException ex = assertThrows(DownloadService.DownloadRetryException.class, () ->
                invokeHandleSingleFileDownload(server.url("/stop.zip"), "stop000001", docs, "stop.zip", "7.0.0", checksum, stopped)
            );
            long elapsedMs = System.currentTimeMillis() - startMs;
            assertEquals("download_stopped", ex.getMessage());
            assertEquals(1, reqs.get());
            assertTrue("Stopped worker must abort without sleeping 5s, elapsed=" + elapsedMs, elapsedMs < 2_500L);
        }
    }
}
