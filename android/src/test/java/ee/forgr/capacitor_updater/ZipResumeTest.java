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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
        cacheDownloadsDir = new File(RuntimeEnvironment.getApplication().getCacheDir(), "capgo_downloads");
        clearZipPartials(cacheDownloadsDir);
    }

    @After
    public void tearDown() {
        DownloadService.setHttpsOnly(true);
        DownloadService.zipInlineRetryBaseDelayMs = DownloadService.ZIP_INLINE_RETRY_BASE_DELAY_MS;
        DownloadService.zipInlineRetryMaxRetries = DownloadService.MAX_ZIP_INLINE_RETRIES;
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

    private static RequestHandler rangeServer(byte[] body, String entityTag, Queue<Integer> dropAtOffsets, AtomicInteger requests) {
        return rangeServer(body, entityTag, dropAtOffsets, requests, null);
    }

    private static RequestHandler rangeServer(
        byte[] body,
        String entityTag,
        Queue<Integer> dropAtOffsets,
        AtomicInteger requests,
        List<Integer> wireBytesLog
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
        List<Integer> wireBytes = new CopyOnWriteArrayList<>();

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
            for (int n : wireBytes) {
                totalWireBytes += n;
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
        List<Integer> wireBytes = new CopyOnWriteArrayList<>();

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
            assertEquals(payload.length - partialBytes, wireBytes.get(3).longValue());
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
        File dir = temporary.newFolder("partials-prune");
        long now = System.currentTimeMillis();

        File expired = new File(dir, DownloadService.ZIP_PARTIAL_PREFIX + "expired.tmp");
        File expiredMeta = DownloadService.zipPartialMetaFile(expired);
        File older = new File(dir, DownloadService.ZIP_PARTIAL_PREFIX + "older.tmp");
        File newest = new File(dir, DownloadService.ZIP_PARTIAL_PREFIX + "newest.tmp");
        File orphanMeta = new File(dir, DownloadService.ZIP_PARTIAL_PREFIX + "orphan.meta");

        Files.writeString(expired.toPath(), "a");
        Files.writeString(expiredMeta.toPath(), "1.0.0");
        Files.writeString(older.toPath(), "b");
        Files.writeString(newest.toPath(), "c");
        Files.writeString(orphanMeta.toPath(), "1.0.0");

        expired.setLastModified(now - DownloadService.ZIP_PARTIAL_MAX_AGE_MS - 60_000L);
        older.setLastModified(now - 10_000L);
        newest.setLastModified(now - 1_000L);

        int deleted = DownloadService.pruneZipPartials(dir, DownloadService.MAX_ZIP_PARTIALS);
        assertEquals(2, deleted);
        assertFalse(expired.exists());
        assertFalse(expiredMeta.exists());
        assertFalse(older.exists());
        assertTrue(newest.exists());
        assertFalse(orphanMeta.exists());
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
