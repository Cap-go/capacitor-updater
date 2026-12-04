package ee.forgr.capacitor_updater;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.http.UrlRequest;
import androidx.work.Data;
import androidx.work.WorkerParameters;
import com.getcapacitor.PluginConfig;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLException;
import okhttp3.Call;
import okhttp3.Request;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

@RunWith(RobolectricTestRunner.class)
public class AndroidCoreHardeningTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @After
    public void tearDown() {
        DownloadService.setHttpsOnly(true);
        DownloadService.setAllowHttpsToHttpRedirect(false);
        DownloadService.setLogger(null);
        DownloadWorkerManager.setLogger(null);
        CryptoCipher.setLogger(null);
        DataManager.getInstance().clearAllManifests();
        CapgoUpdater.resetStatsFlushForTests();
    }

    // -------------------------------------------------------------------------
    // 1. CryptoCipher null logger & setLoggerIfAbsent
    // -------------------------------------------------------------------------

    @Test
    public void cryptoCipherHandlesNullLoggerWithoutNpe() throws Exception {
        CryptoCipher.setLogger(null);
        CryptoCipher.logChecksumInfo("label", null);
        CryptoCipher.logChecksumInfo("label", "abc");
        CryptoCipher.logChecksumInfo("label", "a".repeat(64));

        assertEquals("", CryptoCipher.calcChecksum(new File(temporary.getRoot(), "does-not-exist.bin")));
        CryptoCipher.BundleChecksum plain = CryptoCipher.decryptBundleChecksum("abc123", "");
        assertEquals("abc123", plain.plain);
        assertNull(plain.ciphertext);

        assertThrows(IOException.class, () ->
            CryptoCipher.decryptBundleChecksum("not-hex!", "-----BEGIN RSA PUBLIC KEY-----\nAAAA\n-----END RSA PUBLIC KEY-----")
        );
    }

    @Test
    public void cryptoCipherSetLoggerIfAbsentOnlySetsOnce() {
        CryptoCipher.setLogger(null);
        Logger first = new Logger("first");
        Logger second = new Logger("second");

        CryptoCipher.setLoggerIfAbsent(null);
        assertNull(CryptoCipher.getLogger());

        CryptoCipher.setLoggerIfAbsent(first);
        assertSame(first, CryptoCipher.getLogger());

        CryptoCipher.setLoggerIfAbsent(second);
        assertSame(first, CryptoCipher.getLogger());
    }

    @Test
    public void headlessConfigureInitializesCryptoCipherLogger() throws Exception {
        CryptoCipher.setLogger(null);
        Logger headlessLogger = new Logger("headless-crypto-test");
        CapgoUpdater updater = new CapgoUpdater(headlessLogger);
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = context.getSharedPreferences("headless-crypto-prefs", Context.MODE_PRIVATE);
        PackageInfo packageInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
        PluginConfig config = mock(PluginConfig.class);
        when(config.getString(anyString(), any())).thenAnswer((inv) -> inv.getArgument(1));
        when(config.getBoolean(anyString(), anyBoolean())).thenAnswer((inv) -> inv.getArgument(1));
        when(config.getInt(anyString(), anyInt())).thenAnswer((inv) -> inv.getArgument(1));

        Method configure = HeadlessUpdateWorker.class.getDeclaredMethod(
            "configure",
            CapgoUpdater.class,
            Context.class,
            PluginConfig.class,
            SharedPreferences.class,
            PackageInfo.class,
            String.class,
            Logger.class
        );
        configure.setAccessible(true);
        configure.invoke(null, updater, context, config, prefs, packageInfo, "1", headlessLogger);

        assertSame(headlessLogger, CryptoCipher.getLogger());
        updater.shutdown(false);
    }

    // -------------------------------------------------------------------------
    // 2. finishDownload RuntimeException/OutOfMemoryError & finalization safety net
    // -------------------------------------------------------------------------

    @Test
    public void finishDownloadCatchesRuntimeExceptionAndOutOfMemoryError() throws Exception {
        File docs = temporary.newFolder("docs-finish");
        Logger logger = new Logger("test");
        CapgoUpdater updater = spy(new CapgoUpdater(logger));
        updater.documentsDir = docs;
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("finish-oom-prefs", Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();

        File zipFile = new File(docs, "archive1.zip");
        writeSimpleZip(zipFile, "index.html", "hello");
        String checksum = CryptoCipher.calcChecksum(zipFile);

        doThrow(new RuntimeException("boom")).when(updater).unzip(anyString(), any(File.class), anyString());
        assertFalse(updater.finishDownload("id12345678", "archive1.zip", "1.0.1", "", checksum, false, false));
        assertFalse("Downloaded archive must be cleaned up on RuntimeException", zipFile.exists());
        verify(updater, times(1)).notifyListeners(org.mockito.ArgumentMatchers.eq("downloadFailed"), org.mockito.ArgumentMatchers.anyMap());

        File zipFile2 = new File(docs, "archive2.zip");
        writeSimpleZip(zipFile2, "index.html", "hello2");
        String checksum2 = CryptoCipher.calcChecksum(zipFile2);

        doThrow(new OutOfMemoryError("oom")).when(updater).unzip(anyString(), any(File.class), anyString());
        assertFalse(updater.finishDownload("id87654321", "archive2.zip", "1.0.2", "", checksum2, false, false));
        assertFalse("Downloaded archive must be cleaned up on OutOfMemoryError", zipFile2.exists());
        verify(updater, times(2)).notifyListeners(org.mockito.ArgumentMatchers.eq("downloadFailed"), org.mockito.ArgumentMatchers.anyMap());
        updater.shutdown(false);
    }

    @Test
    public void dispatchDownloadFinalizationSettlesOnUnexpectedThrowable() throws Exception {
        File docs = temporary.newFolder("docs-dispatch");
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.documentsDir = docs;
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("dispatch-prefs", Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();
        updater.saveBundleInfo("fin1234567", new BundleInfo("fin1234567", "1.0.0", BundleStatus.DOWNLOADING, new Date(), ""));

        Method register = CapgoUpdater.class.getDeclaredMethod("registerDownloadFinalization", String.class, boolean.class);
        register.setAccessible(true);
        Object finalization = register.invoke(updater, "fin1234567", false);

        Method dispatch = CapgoUpdater.class.getDeclaredMethod(
            "dispatchDownloadFinalization",
            finalization.getClass(),
            Runnable.class,
            Runnable.class
        );
        dispatch.setAccessible(true);

        CountDownLatch settled = new CountDownLatch(1);
        dispatch.invoke(
            updater,
            finalization,
            (Runnable) () -> {
                throw new AssertionError("unexpected fatal error");
            },
            (Runnable) settled::countDown
        );

        assertTrue("Cancelled/fallback settlement must run when completion throws Throwable", settled.await(5, TimeUnit.SECONDS));
        assertFalse("Finalization must be retired after Throwable", updater.hasPendingDownloadFinalizationForBundleId("fin1234567"));
        updater.shutdown(false);
    }

    // -------------------------------------------------------------------------
    // 3. Resumed ZIP HTTP 416 handling & permanent temp file cleanup + sweep
    // -------------------------------------------------------------------------

    @Test
    public void parseUnsatisfiedContentRangeTotalParsesValidAndRejectsInvalid() {
        assertEquals(1024L, DownloadService.parseUnsatisfiedContentRangeTotal("bytes */1024"));
        assertEquals(0L, DownloadService.parseUnsatisfiedContentRangeTotal("BYTES */0"));
        assertEquals(-1L, DownloadService.parseUnsatisfiedContentRangeTotal("bytes */*"));
        assertEquals(-1L, DownloadService.parseUnsatisfiedContentRangeTotal("bytes 0-10/20"));
        assertEquals(-1L, DownloadService.parseUnsatisfiedContentRangeTotal(null));
        assertEquals(-1L, DownloadService.parseUnsatisfiedContentRangeTotal(""));
    }

    @Test
    public void handleSingleFileDownload416ExactTotalRenamesDirectly() throws Exception {
        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(new Logger("test"));
        File docs = temporary.newFolder("docs-416-exact");
        String id = "zip416ex01";
        byte[] payload = "complete-zip-payload-bytes".getBytes(StandardCharsets.UTF_8);
        File tempFile = new File(docs, "temp_" + id + ".tmp");
        File infoFile = new File(docs, "update_" + id + ".dat");
        Files.write(tempFile.toPath(), payload);
        Files.writeString(infoFile.toPath(), "1.0.0\n");

        AtomicInteger requestCount = new AtomicInteger();
        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                requestCount.incrementAndGet();
                String response =
                    "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                    "Content-Range: bytes */" +
                    payload.length +
                    "\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.US_ASCII));
            })
        ) {
            invokeHandleSingleFileDownload(server.url(), id, docs.getAbsolutePath(), "final.zip", "1.0.0", "", "a".repeat(64), "");
        }

        assertEquals(1, requestCount.get());
        File finalArchive = new File(docs, "final.zip");
        assertTrue(finalArchive.isFile());
        assertArrayEquals(payload, Files.readAllBytes(finalArchive.toPath()));
        assertFalse(tempFile.exists());
        assertFalse(infoFile.exists());
    }

    @Test
    public void handleSingleFileDownload416MismatchDeletesAndRetriesFromZero() throws Exception {
        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(new Logger("test"));
        File docs = temporary.newFolder("docs-416-retry");
        String id = "zip416rt02";
        byte[] stalePartial = "stale-longer-bytes-from-old-attempt".getBytes(StandardCharsets.UTF_8);
        byte[] freshPayload = "fresh-zip-body".getBytes(StandardCharsets.UTF_8);
        File tempFile = new File(docs, "temp_" + id + ".tmp");
        File infoFile = new File(docs, "update_" + id + ".dat");
        Files.write(tempFile.toPath(), stalePartial);
        Files.writeString(infoFile.toPath(), "1.0.0\n");

        List<String> rangeHeaders = new ArrayList<>();
        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                String range = headers.get("range");
                rangeHeaders.add(range);
                if (range != null) {
                    String response =
                        "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                        "Content-Range: bytes */" +
                        freshPayload.length +
                        "\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n";
                    out.write(response.getBytes(StandardCharsets.US_ASCII));
                } else {
                    String header = "HTTP/1.1 200 OK\r\n" + "Content-Length: " + freshPayload.length + "\r\n" + "Connection: close\r\n\r\n";
                    out.write(header.getBytes(StandardCharsets.US_ASCII));
                    out.write(freshPayload);
                }
            })
        ) {
            invokeHandleSingleFileDownload(server.url(), id, docs.getAbsolutePath(), "fresh.zip", "1.0.0", "", "a".repeat(64), "");
        }

        assertEquals(2, rangeHeaders.size());
        assertEquals("bytes=" + stalePartial.length + "-", rangeHeaders.get(0));
        assertNull("Second request after 416 mismatch must start cleanly from byte 0", rangeHeaders.get(1));
        File finalArchive = new File(docs, "fresh.zip");
        assertTrue(finalArchive.isFile());
        assertArrayEquals(freshPayload, Files.readAllBytes(finalArchive.toPath()));
        assertFalse(tempFile.exists());
        assertFalse(infoFile.exists());
    }

    @Test
    public void handleSingleFileDownloadPermanentFailureDeletesTempAndInfoFiles() throws Exception {
        DownloadService.setHttpsOnly(false);
        DownloadService.setLogger(new Logger("test"));
        File docs = temporary.newFolder("docs-404");
        String id = "zip404fail";
        File tempFile = new File(docs, "temp_" + id + ".tmp");
        File infoFile = new File(docs, "update_" + id + ".dat");
        Files.writeString(tempFile.toPath(), "partial");
        Files.writeString(infoFile.toPath(), "1.0.0\n");

        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                String response = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.US_ASCII));
            })
        ) {
            InvocationTargetException ex = assertThrows(InvocationTargetException.class, () ->
                invokeHandleSingleFileDownload(server.url(), id, docs.getAbsolutePath(), "missing.zip", "1.0.0", "", "a".repeat(64), "")
            );
            assertTrue(ex.getCause().getMessage().contains("404"));
        }

        assertFalse("Permanent failure must delete temp_<id>.tmp", tempFile.exists());
        assertFalse("Permanent failure must delete update_<id>.dat", infoFile.exists());
    }

    @Test
    public void sweepAbandonedZipsRemovesOrphanedTempAndInfoFilesWhileProtectingActive() throws Exception {
        File docs = temporary.newFolder("docs-sweep");
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.documentsDir = docs;
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("sweep-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();

        String orphanId = "orphan0001";
        String activeId = "active0002";
        updater.saveBundleInfo(activeId, new BundleInfo(activeId, "2.0.0", BundleStatus.DOWNLOADING, new Date(), ""));

        File orphanTemp = new File(docs, "temp_" + orphanId + ".tmp");
        File orphanInfo = new File(docs, "update_" + orphanId + ".dat");
        File activeTemp = new File(docs, "temp_" + activeId + ".tmp");
        File activeInfo = new File(docs, "update_" + activeId + ".dat");
        File unrelated = new File(docs, "keep_me.tmp");

        Files.writeString(orphanTemp.toPath(), "x");
        Files.writeString(orphanInfo.toPath(), "1.0.0");
        Files.writeString(activeTemp.toPath(), "y");
        Files.writeString(activeInfo.toPath(), "2.0.0");
        Files.writeString(unrelated.toPath(), "z");

        updater.sweepAbandonedZips();

        assertFalse(orphanTemp.exists());
        assertFalse(orphanInfo.exists());
        assertTrue(activeTemp.exists());
        assertTrue(activeInfo.exists());
        assertTrue(unrelated.exists());
        updater.shutdown(false);
    }

    // -------------------------------------------------------------------------
    // 4. Retry cap, permanent IO exceptions, fail-fast on null context
    // -------------------------------------------------------------------------

    @Test
    public void downloadServiceCapsRetriesAndClassifiesPermanentIoExceptions() {
        assertTrue(DownloadService.shouldRetryWorkAttempt(0));
        assertTrue(DownloadService.shouldRetryWorkAttempt(DownloadService.MAX_ZIP_WORK_RETRIES - 1));
        assertFalse(DownloadService.shouldRetryWorkAttempt(DownloadService.MAX_ZIP_WORK_RETRIES));
        assertFalse(DownloadService.shouldRetryWorkAttempt(DownloadService.MAX_ZIP_WORK_RETRIES + 5));

        assertTrue(DownloadService.isPermanentZipIOException(new SSLException("handshake failed")));
        assertTrue(DownloadService.isPermanentZipIOException(new DownloadService.BlockedRedirectException()));
        assertTrue(DownloadService.isPermanentZipIOException(new MalformedURLException("bad url")));
        assertTrue(DownloadService.isPermanentZipIOException(new IOException(CapgoUpdater.httpsOnlyMessage("http://example.com"))));
        assertTrue(DownloadService.isPermanentZipIOException(new IOException("Invalid redirect location")));
        assertTrue(DownloadService.isPermanentZipIOException(new IOException("write failed: No space left on device")));

        assertFalse(DownloadService.isPermanentZipIOException(new SocketTimeoutException("read timed out")));
        assertFalse(DownloadService.isPermanentZipIOException(new SocketException("connection reset")));
    }

    @Test
    public void downloadAndDownloadManifestFailFastWhenContextIsNull() throws Exception {
        File docs = temporary.newFolder("docs-null-ctx");
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.documentsDir = docs;
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("null-ctx-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();
        updater.builtinMinimum = false;

        IOException zipErr = assertThrows(IOException.class, () ->
            updater.download("https://example.com/bundle.zip", "1.0.0", "", "a".repeat(64))
        );
        assertTrue(zipErr.getMessage().contains("No context"));

        JSONArray manifest = new JSONArray(
            "[{\"file_name\":\"index.html\",\"file_hash\":\"" + "a".repeat(64) + "\",\"download_url\":\"https://example.com/index.html\"}]"
        );
        IOException manifestErr = assertThrows(IOException.class, () ->
            updater.downloadManifest("https://example.com/update", "1.0.0", "", "", manifest)
        );
        assertTrue(manifestErr.getMessage().contains("No context"));
        assertTrue("Failing fast must not leave stale DOWNLOADING records", updater.list(true).isEmpty());
        updater.shutdown(false);
    }

    // -------------------------------------------------------------------------
    // 5. Low-RAM manifest concurrency, decode semaphore, DataManager peek, empty manifest, onStopped
    // -------------------------------------------------------------------------

    @Test
    public void manifestConcurrencyAdaptsToLowRamAndDecodePermitsAreBounded() {
        assertEquals(32, DownloadService.manifestMaxConcurrentFiles(false));
        int lowRam = DownloadService.manifestMaxConcurrentFiles(true);
        assertTrue("Low-RAM concurrency must be between 4 and 8, got " + lowRam, lowRam >= 4 && lowRam <= 8);

        assertEquals(2, DownloadService.manifestDecodePermits(1));
        assertEquals(2, DownloadService.manifestDecodePermits(2));
        assertEquals(4, DownloadService.manifestDecodePermits(4));
        assertEquals(4, DownloadService.manifestDecodePermits(16));
    }

    @Test
    public void dataManagerGetManifestPeeksWithoutClearing() throws Exception {
        JSONArray manifest = new JSONArray("[{\"file_name\":\"index.html\"}]");
        DataManager.getInstance().setManifest("dl-peek-1", manifest);

        assertSame(manifest, DataManager.getInstance().getManifest("dl-peek-1"));
        assertSame(manifest, DataManager.getInstance().getManifest("dl-peek-1"));
        DataManager.getInstance().clearManifest("dl-peek-1");
        assertNull(DataManager.getInstance().getManifest("dl-peek-1"));
    }

    @Test
    public void handleManifestDownloadRejectsEmptyManifest() throws Exception {
        DownloadService.setLogger(new Logger("test"));
        DownloadService worker = createDownloadServiceMock();
        Method method = DownloadService.class.getDeclaredMethod(
            "handleManifestDownload",
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            String.class,
            JSONArray.class
        );
        method.setAccessible(true);

        InvocationTargetException ex = assertThrows(InvocationTargetException.class, () ->
            method.invoke(
                worker,
                "id12345678",
                temporary.getRoot().getAbsolutePath(),
                "capgo_manifest_1234567890",
                "1.0.0",
                "",
                "",
                new JSONArray()
            )
        );
        assertTrue(ex.getCause().getMessage().contains("Manifest is empty"));
    }

    @Test
    public void onStoppedCancelsAllActiveCalls() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        WorkerParameters params = mock(WorkerParameters.class);
        when(params.getInputData()).thenReturn(Data.EMPTY);
        DownloadService service = new DownloadService(context, params);

        Call call1 = mock(Call.class);
        Call call2 = mock(Call.class);
        Field activeCallsField = DownloadService.class.getDeclaredField("activeCalls");
        activeCallsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<Call> activeCalls = (Set<Call>) activeCallsField.get(service);
        activeCalls.add(call1);
        activeCalls.add(call2);

        service.onStopped();

        verify(call1, times(1)).cancel();
        verify(call2, times(1)).cancel();
        assertTrue(activeCalls.isEmpty());
    }

    // -------------------------------------------------------------------------
    // 6. Unzip bomb limits, progress clamp, target cleanup & Brotli limits/errors
    // -------------------------------------------------------------------------

    @Test
    public void unzipEnforcesByteAndEntryLimitsClampsProgressAndCleansTargetOnFailure() throws Exception {
        File docs = temporary.newFolder("docs-unzip");
        List<Integer> percents = new ArrayList<>();
        CapgoUpdater updater = new CapgoUpdater(new Logger("test")) {
            @Override
            void notifyDownload(final String id, final int percent) {
                percents.add(percent);
            }
        };
        updater.documentsDir = docs;
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("unzip-test-prefs", Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();

        File validZip = new File(docs, "valid.zip");
        writeSimpleZip(validZip, "index.html", "hello world");
        File extracted = updater.unzip("u1", validZip, "capgo_unzip_valid");
        assertTrue(new File(extracted, "index.html").isFile());
        for (int p : percents) {
            assertTrue("Progress must stay within [75, 90], got " + p, p >= 75 && p <= 90);
        }

        // Byte bomb limit
        File bombTarget = new File(docs, "capgo_unzip_bytebomb");
        IOException byteErr = assertThrows(IOException.class, () -> updater.unzip("u2", validZip, "capgo_unzip_bytebomb", 1024, 5L, 100));
        assertNotNull("Original cause must be chained", byteErr.getCause());
        assertTrue(byteErr.getCause().getMessage().contains("maximum uncompressed size"));
        assertFalse("targetDirectory must be deleted on unzip failure", bombTarget.exists());

        // Entry count limit
        File manyEntriesZip = new File(docs, "many.zip");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(manyEntriesZip))) {
            for (int i = 0; i < 5; i++) {
                zos.putNextEntry(new ZipEntry("file" + i + ".txt"));
                zos.write('a');
                zos.closeEntry();
            }
        }
        File entryTarget = new File(docs, "capgo_unzip_entrybomb");
        IOException entryErr = assertThrows(IOException.class, () ->
            updater.unzip("u3", manyEntriesZip, "capgo_unzip_entrybomb", 1024, 1024 * 1024L, 3)
        );
        assertNotNull("Original cause must be chained", entryErr.getCause());
        assertTrue(entryErr.getCause().getMessage().contains("maximum entry count"));
        assertFalse("targetDirectory must be deleted on entry cap failure", entryTarget.exists());
        updater.shutdown(false);
    }

    @Test
    public void writeFileAtomicAndDecompressBrotliEnforceSizeCapAndErrorClassification() throws Exception {
        File dir = temporary.newFolder("brotli-test");
        File out = new File(dir, "out.bin");

        // Size cap on writeFileAtomic
        byte[] data = new byte[1024];
        IOException sizeErr = assertThrows(IOException.class, () ->
            DownloadService.writeFileAtomic(out, new ByteArrayInputStream(data), null, 512)
        );
        assertTrue(sizeErr.getMessage().contains("exceeds maximum uncompressed size"));
        assertFalse(out.exists());

        // Corrupt brotli with null logger must not NPE
        DownloadService.setLogger(null);
        File badBrotli = new File(dir, "corrupt.br");
        Files.write(badBrotli.toPath(), new byte[] { (byte) 0xff, (byte) 0xfe, (byte) 0xfd, 0x01, 0x02 });
        IOException brotliErr = assertThrows(IOException.class, () -> DownloadService.decompressBrotli(badBrotli, out, "corrupt.br", null));
        assertTrue(brotliErr.getMessage().contains("Brotli process failed"));

        // Valid empty brotli stream with wrong checksum must preserve Checksum verification failed (not Brotli)
        File emptyBrotli = new File(dir, "empty.br");
        Files.write(emptyBrotli.toPath(), new byte[] { 0x06 });
        IOException checksumErr = assertThrows(IOException.class, () ->
            DownloadService.decompressBrotli(emptyBrotli, out, "empty.br", "f".repeat(64))
        );
        assertTrue(checksumErr.getMessage().contains("Checksum verification failed"));
        assertFalse("Checksum mismatch must not be wrapped as Brotli error", checksumErr.getMessage().contains("Brotli process failed"));
    }

    // -------------------------------------------------------------------------
    // 7. SharedPreferences.Editor per transaction
    // -------------------------------------------------------------------------

    @Test
    public void capgoUpdaterUsesFreshEditorPerTransaction() {
        SharedPreferences prefs = mock(SharedPreferences.class);
        SharedPreferences.Editor editor1 = mock(SharedPreferences.Editor.class);
        SharedPreferences.Editor editor2 = mock(SharedPreferences.Editor.class);
        when(editor1.putString(anyString(), anyString())).thenReturn(editor1);
        when(editor1.commit()).thenReturn(true);
        when(editor2.putString(anyString(), anyString())).thenReturn(editor2);
        when(editor2.commit()).thenReturn(true);
        when(prefs.edit()).thenReturn(editor1, editor2);

        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.prefs = prefs;
        updater.editor = mock(SharedPreferences.Editor.class);

        assertTrue(updater.saveBundleInfo("bundle0001", new BundleInfo("bundle0001", "1.0.0", BundleStatus.SUCCESS, new Date(), "")));
        assertTrue(updater.saveBundleInfo("bundle0002", new BundleInfo("bundle0002", "2.0.0", BundleStatus.SUCCESS, new Date(), "")));

        verify(prefs, times(2)).edit();
        verify(editor1, times(1)).commit();
        verify(editor2, times(1)).commit();
        verify(updater.editor, times(0)).commit();
        updater.shutdown(false);
    }

    // -------------------------------------------------------------------------
    // 8. getChannel / listChannels malformed URL & IOException in onResponse
    // -------------------------------------------------------------------------

    @Test
    public void channelAndLatestEndpointsHandleMalformedUrlsWithoutNpe() {
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("url-prefs", Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();
        updater.channelUrl = "not a valid url :::";

        AtomicReference<Map<String, Object>> listRes = new AtomicReference<>();
        updater.listChannels(listRes::set);
        assertNotNull(listRes.get());
        assertEquals("invalid_url", listRes.get().get("error"));

        AtomicReference<Map<String, Object>> getRes = new AtomicReference<>();
        updater.getChannel(getRes::set, updater.editor, "k1", "k2", "");
        assertNotNull(getRes.get());
        assertEquals("invalid_url", getRes.get().get("error"));

        AtomicReference<Map<String, Object>> latestRes = new AtomicReference<>();
        updater.getLatest("not a valid url :::", null, latestRes::set);
        assertNotNull(latestRes.get());
        assertEquals("invalid_url", latestRes.get().get("error"));
        updater.shutdown(false);
    }

    @Test
    public void getChannelAndListChannelsRouteBodyReadIoExceptionToCallback() throws Exception {
        DownloadService.setHttpsOnly(false);
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("channel-io-prefs", Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();

        try (
            TestHttpServer server = new TestHttpServer((requestLine, headers, out) -> {
                // Advertise 10000 bytes then abruptly close the socket to trigger IOException in responseBody.string()
                String truncated = "HTTP/1.1 200 OK\r\nContent-Length: 10000\r\nConnection: close\r\n\r\n{\"partial\":";
                out.write(truncated.getBytes(StandardCharsets.US_ASCII));
                out.flush();
            })
        ) {
            updater.channelUrl = server.url();

            CountDownLatch getLatch = new CountDownLatch(1);
            AtomicReference<Map<String, Object>> getRes = new AtomicReference<>();
            updater.getChannel(
                (res) -> {
                    getRes.set(res);
                    getLatch.countDown();
                },
                updater.editor,
                "k1",
                "k2",
                ""
            );
            assertTrue(getLatch.await(5, TimeUnit.SECONDS));
            assertEquals("network_error", getRes.get().get("error"));

            CountDownLatch listLatch = new CountDownLatch(1);
            AtomicReference<Map<String, Object>> listRes = new AtomicReference<>();
            updater.listChannels((res) -> {
                listRes.set(res);
                listLatch.countDown();
            });
            assertTrue(listLatch.await(5, TimeUnit.SECONDS));
            assertEquals("network_error", listRes.get().get("error"));
        }
        updater.shutdown(false);
    }

    // -------------------------------------------------------------------------
    // 9. Http3 / HttpEngineTransport fixes
    // -------------------------------------------------------------------------

    @Test
    public void http3ShouldForceIdentityEncodingForRangeBrotliAndTaggedRequests() {
        Request rangeReq = new Request.Builder().url("https://cdn.example.com/bundle.bin").header("Range", "bytes=100-").build();
        assertTrue(Http3.shouldForceIdentityEncoding(rangeReq));

        Request brReq = new Request.Builder().url("https://cdn.example.com/assets/app.js.br?sig=1").build();
        assertTrue(Http3.shouldForceIdentityEncoding(brReq));

        Request taggedReq = Http3.markIdentityEncoding(new Request.Builder().url("https://cdn.example.com/files/encrypted")).build();
        assertTrue(Http3.shouldForceIdentityEncoding(taggedReq));

        Request explicitHeaderReq = new Request.Builder()
            .url("https://cdn.example.com/assets/app.js.br")
            .header("Accept-Encoding", "gzip")
            .build();
        assertFalse(Http3.shouldForceIdentityEncoding(explicitHeaderReq));

        Request plainReq = new Request.Builder().url("https://cdn.example.com/assets/app.js").build();
        assertFalse(Http3.shouldForceIdentityEncoding(plainReq));
    }

    @Test
    public void httpEngineBodyStreamDrainsQueuedEventAndTranslatesIllegalStateException() throws Exception {
        // Case 1: SUCCEEDED already queued before BodyStream.read() -> never calls request.read()
        HttpEngineTransport.EngineCall call1 = new HttpEngineTransport.EngineCall("https://cdn.example.com/file.bin", null);
        UrlRequest urlReq1 = mock(UrlRequest.class);
        call1.start(urlReq1);
        call1.onSucceeded(urlReq1, null);
        InputStream stream1 = call1.bodyStream(1000);
        assertEquals(-1, stream1.read());
        verify(urlReq1, times(0)).read(any(ByteBuffer.class));

        // Case 2: request.read() throws IllegalStateException while Failed(SocketException) is already queued
        HttpEngineTransport.EngineCall call2 = new HttpEngineTransport.EngineCall("https://cdn.example.com/file.bin", null);
        UrlRequest urlReq2 = mock(UrlRequest.class);
        call2.start(urlReq2);
        doThrow(new IllegalStateException("Request already finished")).when(urlReq2).read(any(ByteBuffer.class));
        InputStream stream2 = call2.bodyStream(1000);
        IOException translated = assertThrows(IOException.class, stream2::read);
        assertTrue(translated.getMessage().contains("HttpEngine read failed"));

        // Case 3: request.read() throws IllegalStateException and queues Failed(SocketException) concurrently
        HttpEngineTransport.EngineCall call3 = new HttpEngineTransport.EngineCall("https://cdn.example.com/file.bin", null);
        UrlRequest urlReq3 = mock(UrlRequest.class);
        call3.start(urlReq3);
        org.mockito.Mockito.doAnswer((inv) -> {
            call3.onCanceled(urlReq3, null);
            throw new IllegalStateException("Request canceled");
        })
            .when(urlReq3)
            .read(any(ByteBuffer.class));
        InputStream stream3 = call3.bodyStream(1000);
        IOException canceledErr = assertThrows(IOException.class, stream3::read);
        assertEquals("Canceled", canceledErr.getMessage());
    }

    // -------------------------------------------------------------------------
    // 10. HeadlessUpdateWorker latest parsing & observer teardown on shutdown
    // -------------------------------------------------------------------------

    @Test
    public void headlessParseLatestUpdateTargetHandlesNullVersionManifestOnlyAndEmptyUrl() throws Exception {
        Map<String, Object> nullVersion = new HashMap<>();
        nullVersion.put("version", null);
        nullVersion.put("url", "https://example.com/update.zip");
        assertNull("Null version must not turn into \"null\"", HeadlessUpdateWorker.parseLatestUpdateTarget(nullVersion, "1.0.0"));

        Map<String, Object> emptyUrlNoManifest = new HashMap<>();
        emptyUrlNoManifest.put("version", "2.0.0");
        emptyUrlNoManifest.put("url", "");
        assertNull(HeadlessUpdateWorker.parseLatestUpdateTarget(emptyUrlNoManifest, "1.0.0"));

        Map<String, Object> emptyManifestNoUrl = new HashMap<>();
        emptyManifestNoUrl.put("version", "2.0.0");
        emptyManifestNoUrl.put("manifest", new JSONArray());
        assertNull(HeadlessUpdateWorker.parseLatestUpdateTarget(emptyManifestNoUrl, "1.0.0"));

        Map<String, Object> manifestOnly = new HashMap<>();
        manifestOnly.put("version", "2.0.0");
        manifestOnly.put(
            "manifest",
            new JSONArray(
                "[{\"file_name\":\"index.html\",\"file_hash\":\"" +
                    "a".repeat(64) +
                    "\",\"download_url\":\"https://example.com/index.html\"}]"
            )
        );
        HeadlessUpdateWorker.LatestUpdateTarget target = HeadlessUpdateWorker.parseLatestUpdateTarget(manifestOnly, "1.0.0");
        assertNotNull("Valid manifest-only response without url must be accepted", target);
        assertEquals("2.0.0", target.version);
        assertEquals("", target.url);
        assertNotNull(target.manifest);
        assertEquals(1, target.manifest.length());
    }

    @Test
    public void shutdownRunsRegisteredObserverTeardowns() throws Exception {
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        Field field = CapgoUpdater.class.getDeclaredField("activeObserverTeardowns");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<Runnable> teardowns = (Set<Runnable>) field.get(updater);

        AtomicBoolean tornDown = new AtomicBoolean(false);
        teardowns.add(() -> tornDown.set(true));

        updater.shutdown(false);
        assertTrue(tornDown.get());
        assertTrue(teardowns.isEmpty());
    }

    // -------------------------------------------------------------------------
    // 11. BundleInfo thread-safety, JSON escaping & hashCode
    // -------------------------------------------------------------------------

    @Test
    public void bundleInfoEscapesSpecialCharsMatchesHashCodeAndIsThreadSafe() throws Exception {
        BundleInfo info = new BundleInfo(
            "id\"1\\2\n3",
            "1.0.0-\"quoted\"\\slash\nline",
            BundleStatus.SUCCESS,
            new Date(1_700_000_000_000L),
            "abc",
            "https://example.com/?a=\"1\"&b=2",
            "line1\nline2 \"ok\" \\done"
        );
        String json = info.toString();
        BundleInfo roundTrip = BundleInfo.fromJSON(json);
        assertEquals(info.getId(), roundTrip.getId());
        assertEquals(info.getVersionName(), roundTrip.getVersionName());
        assertEquals(info.getStatus(), roundTrip.getStatus());
        assertEquals(info.getDownloaded(), roundTrip.getDownloaded());
        assertEquals(info.getLink(), roundTrip.getLink());
        assertEquals(info.getComment(), roundTrip.getComment());

        // hashCode must match equals (by id)
        BundleInfo sameIdDifferentVersion = new BundleInfo("same-id", "2.0.0", BundleStatus.PENDING, "", "");
        BundleInfo sameIdOriginalVersion = new BundleInfo("same-id", "1.0.0", BundleStatus.SUCCESS, "", "");
        assertEquals(sameIdOriginalVersion, sameIdDifferentVersion);
        assertEquals(sameIdOriginalVersion.hashCode(), sameIdDifferentVersion.hashCode());

        // Concurrent date formatting across threads
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<String>> calls = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                final long ts = 1_700_000_000_000L + i * 1000L;
                calls.add(() -> new BundleInfo("id" + ts, "1.0.0", BundleStatus.SUCCESS, new Date(ts), "").getDownloaded());
            }
            for (Future<String> f : pool.invokeAll(calls)) {
                String formatted = f.get(5, TimeUnit.SECONDS);
                assertTrue(
                    "Expected GMT ISO timestamp, got: " + formatted,
                    formatted.matches("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\+0000$")
                );
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // -------------------------------------------------------------------------
    // 12. Security, Crypto, Stats, DownloadWorkerManager, list(false)
    // -------------------------------------------------------------------------

    @Test
    public void strictPathContainmentRejectsBaseDirectoriesAndSymlinksAreNotTraversed() throws Exception {
        File docs = temporary.newFolder("docs-sec");
        File versions = new File(docs, "versions");
        assertTrue(versions.mkdirs());

        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.documentsDir = docs;

        Method assertDocs = CapgoUpdater.class.getDeclaredMethod("assertPathInsideDocumentsDir", File.class);
        assertDocs.setAccessible(true);
        InvocationTargetException docsEx = assertThrows(InvocationTargetException.class, () -> assertDocs.invoke(updater, docs));
        assertTrue(docsEx.getCause() instanceof IOException);

        Method assertBundle = CapgoUpdater.class.getDeclaredMethod("assertPathInsideBundleRoot", File.class);
        assertBundle.setAccessible(true);
        InvocationTargetException bundleEx = assertThrows(InvocationTargetException.class, () -> assertBundle.invoke(updater, versions));
        assertTrue(bundleEx.getCause() instanceof IOException);

        // Symlink inside sandbox pointing outside must not delete target outside sandbox
        File outsideDir = temporary.newFolder("outside-sandbox");
        File sentinel = new File(outsideDir, "sentinel.txt");
        Files.writeString(sentinel.toPath(), "keep");

        File bundleDir = new File(versions, "bundleSym01");
        assertTrue(bundleDir.mkdirs());
        Path symlink = bundleDir.toPath().resolve("escape-link");
        Files.createSymbolicLink(symlink, outsideDir.toPath());

        updater.deleteDirectory(bundleDir);
        assertFalse(bundleDir.exists());
        assertTrue("deleteDirectory must not traverse symlinks outside sandbox", sentinel.exists());
        updater.shutdown(false);
    }

    @Test
    public void cryptoCipherRefusesMissingSessionKeyWhenPublicKeySetAndAllowsEmptyManifestOutput() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        String pem = toPkcs1Pem((RSAPublicKey) kp.getPublic());

        File file = temporary.newFile("cipher.bin");
        Files.writeString(file.toPath(), "some-bytes");
        String hash = CryptoCipher.calcChecksum(file);

        // Missing/invalid session key with publicKey configured MUST throw (never silently skip)
        assertThrows(IOException.class, () -> CryptoCipher.decryptFile(file, pem, "", hash));
        assertThrows(IOException.class, () -> CryptoCipher.decryptFile(file, pem, "invalid", hash));

        // 0-byte manifest file decrypts validly with decryptManifestFile, while decryptFile rejects empty output
        byte[] aesKeyBytes = new byte[16];
        Arrays.fill(aesKeyBytes, (byte) 0x42);
        byte[] iv = new byte[16];
        Arrays.fill(iv, (byte) 0x24);
        SecretKey aesKey = new SecretKeySpec(aesKeyBytes, "AES");

        Cipher aesEnc = Cipher.getInstance("AES/CBC/PKCS5Padding");
        aesEnc.init(Cipher.ENCRYPT_MODE, aesKey, new IvParameterSpec(iv));
        byte[] encryptedEmpty = aesEnc.doFinal(new byte[0]);

        Cipher rsaEnc = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsaEnc.init(Cipher.ENCRYPT_MODE, (PrivateKey) kp.getPrivate());
        byte[] wrappedSessionKey = rsaEnc.doFinal(aesKeyBytes);

        String ivSessionKey = Base64.getEncoder().encodeToString(iv) + ":" + Base64.getEncoder().encodeToString(wrappedSessionKey);

        File encryptedFile = temporary.newFile("empty-manifest.enc");
        Files.write(encryptedFile.toPath(), encryptedEmpty);
        String cipherSha256 = CryptoCipher.calcChecksum(encryptedFile);

        File decryptedTarget = new File(temporary.getRoot(), "empty-manifest.dec");
        CryptoCipher.DecryptionSession session = new CryptoCipher.DecryptionSession(pem, ivSessionKey, kp.getPublic());
        session.decryptManifestFile(encryptedFile, decryptedTarget, cipherSha256);
        assertTrue(decryptedTarget.isFile());
        assertEquals(0L, decryptedTarget.length());
        assertTrue("Source partial must remain intact after direct decrypt to target", encryptedFile.length() == encryptedEmpty.length);
    }

    @Test
    public void finishDownloadAcceptsUppercaseChecksumAndReportsFailedVersionOnMismatch() throws Exception {
        File docs = temporary.newFolder("docs-checksum-case");
        CapgoUpdater updater = spy(new CapgoUpdater(new Logger("test")));
        updater.documentsDir = docs;
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("checksum-case-prefs", Context.MODE_PRIVATE);
        updater.prefs.edit().clear().commit();
        updater.editor = updater.prefs.edit();

        File zipFile = new File(docs, "upper.zip");
        writeSimpleZip(zipFile, "index.html", "uppercase-checksum-ok");
        String upperChecksum = CryptoCipher.calcChecksum(zipFile).toUpperCase(Locale.US);

        assertTrue(updater.finishDownload("upper00001", "upper.zip", "2.1.0", "", upperChecksum, false, false));

        File badZip = new File(docs, "bad.zip");
        writeSimpleZip(badZip, "index.html", "mismatch");
        assertFalse(updater.finishDownload("bad0000002", "bad.zip", "2.2.0", "", "0".repeat(64), false, false));
        verify(updater, times(1)).sendStats("checksum_fail", "2.2.0");
        updater.shutdown(false);
    }

    @Test
    public void statsRestoreSkipsMalformedEntriesAndFlushRecoversFromInvalidUrl() throws Exception {
        CapgoUpdater.configureStatsFlushForTests(null, false);
        File noBackup = temporary.newFolder("stats-nobackup");
        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.noBackupDir = noBackup;
        updater.documentsDir = noBackup;
        updater.prefs = RuntimeEnvironment.getApplication().getSharedPreferences("stats-hardening-prefs", Context.MODE_PRIVATE);
        updater.editor = updater.prefs.edit();

        File pendingFile = new File(noBackup, "capgo_pending_stats.json");
        Files.writeString(
            pendingFile.toPath(),
            "[\"malformed\", {\"action\":\"kept_event\",\"timestamp\":1}, 42, {\"action\":\"kept_two\",\"timestamp\":2}]"
        );
        updater.restorePendingStats();
        assertEquals(Arrays.asList("kept_event", "kept_two"), updater.pendingStatsActionsForTests());

        // Invalid URL during flushStatsQueue must requeue events and clear statsFlushInFlight
        updater.statsUrl = "not a valid url";
        updater.flushStatsQueueForTests();
        assertEquals(2, updater.pendingStatsCount());

        Field inFlightField = CapgoUpdater.class.getDeclaredField("statsFlushInFlight");
        inFlightField.setAccessible(true);
        AtomicBoolean inFlight = (AtomicBoolean) inFlightField.get(updater);
        assertFalse("statsFlushInFlight must be reset after RuntimeException", inFlight.get());
        updater.shutdown(false);
    }

    @Test
    public void downloadWorkerManagerHandlesNullLoggerAndListFalseHandlesNullListFiles() throws Exception {
        DownloadWorkerManager.setLogger(null);
        Context appContext = RuntimeEnvironment.getApplication();
        try (
            org.mockito.MockedStatic<androidx.work.WorkManager> wmStatic = org.mockito.Mockito.mockStatic(androidx.work.WorkManager.class)
        ) {
            wmStatic
                .when(() -> androidx.work.WorkManager.initialize(any(Context.class), any(androidx.work.Configuration.class)))
                .thenThrow(new IllegalStateException("already initialized"));
            androidx.work.WorkManager mockWm = mock(androidx.work.WorkManager.class);
            when(mockWm.getWorkInfosByTag(anyString())).thenThrow(new RuntimeException("workmanager boom"));
            wmStatic.when(() -> androidx.work.WorkManager.getInstance(any(Context.class))).thenReturn(mockWm);

            // Should not throw NPE when logger is null even if WorkManager throws
            assertFalse(DownloadWorkerManager.isVersionDownloading(appContext, "1.0.0"));
            assertTrue(DownloadWorkerManager.isBundleWorkUnfinished(appContext, "bundle0001"));
        }

        File docs = temporary.newFolder("docs-list");
        File versionsFile = new File(docs, "versions");
        Files.writeString(versionsFile.toPath(), "not-a-directory");

        CapgoUpdater updater = new CapgoUpdater(new Logger("test"));
        updater.documentsDir = docs;
        assertTrue(updater.list(false).isEmpty());
        updater.shutdown(false);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private DownloadService createDownloadServiceMock() {
        DownloadService service = mock(DownloadService.class);
        when(service.getApplicationContext()).thenReturn(RuntimeEnvironment.getApplication());
        when(service.getInputData()).thenReturn(Data.EMPTY);
        when(service.isStopped()).thenReturn(false);
        return service;
    }

    private void invokeHandleSingleFileDownload(
        String url,
        String id,
        String documentsDir,
        String dest,
        String version,
        String sessionKey,
        String checksum,
        String publicKey
    ) throws Exception {
        DownloadService service = createDownloadServiceMock();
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
        method.invoke(service, url, id, documentsDir, dest, version, sessionKey, checksum, publicKey);
    }

    private static void writeSimpleZip(File zipFile, String entryName, String content) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))) {
            zos.putNextEntry(new ZipEntry(entryName));
            zos.write(content.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
    }

    private static String toPkcs1Pem(RSAPublicKey key) {
        // Encode RSAPublicKey as PKCS#1 (SEQUENCE { INTEGER modulus, INTEGER publicExponent })
        byte[] mod = derInteger(key.getModulus().toByteArray());
        byte[] exp = derInteger(key.getPublicExponent().toByteArray());
        byte[] seqContent = new byte[mod.length + exp.length];
        System.arraycopy(mod, 0, seqContent, 0, mod.length);
        System.arraycopy(exp, 0, seqContent, mod.length, exp.length);
        byte[] pkcs1 = derSequence(seqContent);
        String b64 = Base64.getEncoder().encodeToString(pkcs1);
        return "-----BEGIN RSA PUBLIC KEY-----\n" + b64 + "\n-----END RSA PUBLIC KEY-----";
    }

    private static byte[] derInteger(byte[] value) {
        return derTag(0x02, value);
    }

    private static byte[] derSequence(byte[] value) {
        return derTag(0x30, value);
    }

    private static byte[] derTag(int tag, byte[] value) {
        byte[] len;
        if (value.length <= 0x7f) {
            len = new byte[] { (byte) value.length };
        } else if (value.length <= 0xff) {
            len = new byte[] { (byte) 0x81, (byte) value.length };
        } else {
            len = new byte[] { (byte) 0x82, (byte) (value.length >> 8), (byte) value.length };
        }
        byte[] out = new byte[1 + len.length + value.length];
        out[0] = (byte) tag;
        System.arraycopy(len, 0, out, 1, len.length);
        System.arraycopy(value, 0, out, 1 + len.length, value.length);
        return out;
    }

    private interface HttpHandler {
        void handle(String requestLine, Map<String, String> headers, OutputStream out) throws IOException;
    }

    private static final class TestHttpServer implements AutoCloseable {

        private final ServerSocket serverSocket;
        private final Thread thread;
        private volatile boolean closed;

        TestHttpServer(HttpHandler handler) throws IOException {
            this.serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            this.thread = new Thread(() -> {
                while (!closed) {
                    try (Socket socket = serverSocket.accept()) {
                        socket.setSoTimeout(3000);
                        InputStream in = socket.getInputStream();
                        StringBuilder sb = new StringBuilder();
                        int prev = -1;
                        int b;
                        while ((b = in.read()) != -1) {
                            sb.append((char) b);
                            if (sb.length() >= 4 && sb.substring(sb.length() - 4).equals("\r\n\r\n")) {
                                break;
                            }
                            prev = b;
                        }
                        String raw = sb.toString();
                        String[] lines = raw.split("\r\n");
                        String requestLine = lines.length > 0 ? lines[0] : "";
                        Map<String, String> headers = new HashMap<>();
                        for (int i = 1; i < lines.length; i++) {
                            int idx = lines[i].indexOf(':');
                            if (idx > 0) {
                                headers.put(lines[i].substring(0, idx).trim().toLowerCase(Locale.ROOT), lines[i].substring(idx + 1).trim());
                            }
                        }
                        OutputStream out = socket.getOutputStream();
                        handler.handle(requestLine, headers, out);
                        out.flush();
                    } catch (IOException ignored) {
                        if (closed) {
                            break;
                        }
                    }
                }
            });
            this.thread.setDaemon(true);
            this.thread.start();
        }

        String url() {
            return "http://127.0.0.1:" + serverSocket.getLocalPort() + "/test";
        }

        @Override
        public void close() throws IOException {
            closed = true;
            serverSocket.close();
        }
    }
}
